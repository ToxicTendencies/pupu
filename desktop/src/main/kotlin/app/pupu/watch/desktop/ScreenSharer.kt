package app.pupu.watch.desktop

import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Longest edge the screen stream keeps; a 1080p+ desktop is scaled down to this width. */
private const val STREAM_MAX_WIDTH = 1280

/** JPEG quality for screen frames — a static desktop lands at ~32 KB (≈1.3 Mbit/s @5 fps). */
private const val SCREEN_JPEG_QUALITY = 0.55f

/** Cheaper quality for the one re-encode of an oversized (moving) frame. */
private const val LOW_SCREEN_JPEG_QUALITY = 0.35f

/**
 * Frames above this size (video/animation on the shared screen) get one cheaper re-encode:
 * readability of text stays at q55 for static frames while motion cannot blow past the
 * corridor unnoticed. Delta coding remains the future fix (same note as §122).
 */
private const val MAX_SCREEN_FRAME_BYTES = 96 * 1024

/** Grab failures before the share ends itself instead of freezing the viewers (§123). */
private const val MAX_CONSECUTIVE_GRAB_FAILURES = 10

/** At most one grab-failure hint per this interval — not one per 200 ms tick. */
private const val FAILURE_NOTICE_INTERVAL_MS = 5_000L

/**
 * One screen frame as it leaves the device (§123): the raw 1080p+ desktop at JPEG q70 is
 * ~450 KB — far beyond the 0.2–0.8 Mbit/s corridor the plan keeps for a viewer at 5 fps —
 * so the frame is downscaled to [STREAM_MAX_WIDTH] and written at [SCREEN_JPEG_QUALITY].
 * Both the sharer and the probe call this, so what the probe measures is what viewers get.
 */
internal fun encodeScreenFrame(image: BufferedImage): ByteArray {
    val scaled = scaleToWidth(image, STREAM_MAX_WIDTH)
    val primary = Jpeg.encode(scaled, SCREEN_JPEG_QUALITY)
    return if (primary.size > MAX_SCREEN_FRAME_BYTES) {
        Jpeg.encode(scaled, LOW_SCREEN_JPEG_QUALITY)
    } else {
        primary
    }
}

private fun scaleToWidth(image: BufferedImage, maxWidth: Int): BufferedImage {
    if (image.width <= maxWidth) return image
    val height = (image.height.toLong() * maxWidth / image.width).toInt().coerceAtLeast(1)
    val out = BufferedImage(maxWidth, height, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    try {
        g.setRenderingHint(
            java.awt.RenderingHints.KEY_INTERPOLATION,
            java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR,
        )
        g.drawImage(image, 0, 0, maxWidth, height, null)
    } finally {
        g.dispose()
    }
    return out
}

/**
 * The sharer's capture loop (§123, plan slice 2): ticks at the stream's cadence, grabs the
 * chosen surface, JPEGs it and hands it to `screenFrameReady` — which applies the same pump
 * rules as every other frame stream (no viewer → no pixel, fps, ack gate). When the OS or
 * the app refuses to render (§65) the frame is black; the owner is told once, honestly.
 */
internal class ScreenSharer(
    private val controller: app.pupu.watch.client.RoomClientController,
    private val onStatus: (String) -> Unit,
) {
    private val capture = ScreenCapture()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pupu-screen-capture").apply { isDaemon = true }
    }

    @Volatile private var surface: ShareSurface? = null
    @Volatile private var warnedAboutBlack = false

    // Ticks run on this class' single scheduler thread, so plain fields are enough.
    private var consecutiveFailures = 0
    private var lastFailureNoticeAt = 0L

    val activeSurface: ShareSurface? get() = surface

    /** Remembers the surface and starts ticking; frames only go out once a viewer attaches. */
    fun start(surface: ShareSurface) {
        this.surface = surface
        warnedAboutBlack = false
        consecutiveFailures = 0
        schedule(50L)
    }

    /** Drops the surface; the next tick becomes a no-op (the snapshot stop closes the channel). */
    fun stop() {
        surface = null
    }

    fun shutdown() {
        surface = null
        scheduler.shutdownNow()
    }

    private fun schedule(delayMs: Long) {
        if (scheduler.isShutdown) return
        scheduler.schedule({
            runCatching { tick() }
            val next = controller.screenStreamIntervalMs().coerceIn(50L, 5_000L)
            schedule(next)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun tick() {
        val surface = surface ?: return
        if (!controller.screenCaptureWanted()) return
        val frame = runCatching { grab(surface) }.getOrElse { failure ->
            onGrabFailure(failure)
            return
        }
        consecutiveFailures = 0
        if (looksUniformlyBlack(frame)) {
            // §65: no bypass attempts — say what is happening instead.
            if (!warnedAboutBlack) {
                warnedAboutBlack = true
                onStatus("Это приложение запрещает захват изображения.")
            }
            return
        }
        val jpeg = encodeScreenFrame(frame)
        // The sharer sees the very JPEG the viewers get — even with nobody attached (the
        // pump sends nothing without a viewer, so the preview is the only live picture).
        runCatching { controller.onScreenPreview?.invoke(jpeg) }
        controller.screenFrameReady(jpeg)
    }

    /**
     * §123 «корректное завершение»: a grab that keeps failing ends the share instead of
     * freezing viewers on stale frames — the room snapshot then tells everyone why. Between
     * failures the owner sees a rate-limited hint, not one message per tick.
     */
    private fun onGrabFailure(failure: Throwable) {
        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_GRAB_FAILURES) {
            onStatus("Не удалось захватить изображение — показ остановлен.")
            surface = null
            runCatching { controller.stopScreenShare() }
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastFailureNoticeAt >= FAILURE_NOTICE_INTERVAL_MS) {
            lastFailureNoticeAt = now
            onStatus("Не удалось захватить изображение: ${failure.message}")
        }
    }

    private fun grab(surface: ShareSurface): BufferedImage = when (surface) {
        is ShareSurface.Screen -> surface.bounds?.let { capture.screen(it) } ?: capture.screen()
        is ShareSurface.Region -> capture.region(surface.rect)
        is ShareSurface.Application -> capture.application(surface)
    }

    /** §123 «область»: the live overlay moves the region while the share runs. */
    fun moveRegion(rect: Rectangle) {
        if (surface is ShareSurface.Region) surface = ShareSurface.Region(rect)
    }

    /** A single-colour frame means the source refused to render; a busy page never matches. */
    private fun looksUniformlyBlack(frame: BufferedImage): Boolean {
        var min = 255
        var max = 0
        var x = 0
        while (x < frame.width) {
            var y = 0
            while (y < frame.height) {
                val rgb = frame.getRGB(x, y)
                val l = (((rgb shr 16) and 0xFF) + ((rgb shr 8) and 0xFF) + (rgb and 0xFF)) / 3
                if (l < min) min = l
                if (l > max) max = l
                y += 64
            }
            x += 64
        }
        return max - min < 8 && max < 16
    }
}
