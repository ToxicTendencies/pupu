package app.pupu.watch.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.JFrame
import kotlin.system.exitProcess

/**
 * Live probe for §122 plan slice 3 («захват: desktop; замерить частоту/размер»): opens a real
 * site in the embedded Chromium and captures it at the stream's cadence, reporting what the
 * pipeline really delivers — capture size, JPEG bytes per frame, achieved fps, the navigations
 * the site reports, and whether the first frame carries an actual picture (a blank capture is
 * the classic screenshot failure mode, and it would silently stream a black rectangle).
 *
 * `gradlew -q :desktop:probePageCapture -PprobeUrl=https://example.com -PprobeSeconds=10`
 */
fun main(args: Array<String>) {
    val url = args.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "https://example.com"
    val seconds = (args.getOrNull(1)?.toIntOrNull() ?: 10).coerceIn(3, 120)
    System.setProperty("java.awt.headless", "false")

    val engine = JcefVideoEngine(onStatus = { println("[status] $it") })
    val frames = AtomicInteger()
    val totalBytes = AtomicLong()
    val minBytes = AtomicLong(Long.MAX_VALUE)
    val maxBytes = AtomicLong(0)
    val captureSizes = ConcurrentLinkedQueue<String>()
    val navigations = ConcurrentLinkedQueue<String>()
    val sampleJpeg = AtomicReference<ByteArray>()

    // Measure the raw pipeline: no room, no viewers — the probe is the "viewer" here.
    val dueChecks = AtomicInteger()
    engine.captureDue = { dueChecks.incrementAndGet(); true }
    engine.captureIntervalMs = { 200L }
    engine.onCaptureSize = { w, h -> captureSizes += "${w}x$h" }
    engine.onSiteState = { u -> navigations += u; println("[nav] $u") }
    engine.onPageFrame = { jpeg ->
        frames.incrementAndGet()
        totalBytes.addAndGet(jpeg.size.toLong())
        minBytes.updateAndGet { old -> minOf(old, jpeg.size.toLong()) }
        maxBytes.updateAndGet { old -> maxOf(old, jpeg.size.toLong()) }
        // The LAST frame decides "blank": the first one often lands while the page is still
        // loading, which would flag a perfectly working capture as empty.
        sampleJpeg.set(jpeg)
    }

    val frameRef = AtomicReference<JFrame>()
    // Swing rule (and JOGL's): the window is created AND realized on the EDT — a GLCanvas
    // added to a window realized by another thread fails chooseGraphicsConfiguration.
    javax.swing.SwingUtilities.invokeAndWait {
        val frame = JFrame("Pupu page capture probe")
        frame.contentPane.layout = BorderLayout()
        frame.contentPane.add(engine.siteContainer, BorderLayout.CENTER)
        frame.defaultCloseOperation = JFrame.EXIT_ON_CLOSE
        frame.size = Dimension(1_280, 720)
        frame.isVisible = true
        frameRef.set(frame)
    }

    engine.openSite(url)
    // The GLCanvas only paints (and only then creates the native browser) once it has real
    // bounds; the panel does this via showVideoCard("SITE") — the probe has no panel.
    engine.onSiteCardShown()
    // Warm-up: CEF init (bundle already on disk), page load, first paint, first capture cycle.
    Thread.sleep(8_000)
    engine.onSiteCardShown()
    frames.set(0)
    totalBytes.set(0)
    minBytes.set(Long.MAX_VALUE)
    maxBytes.set(0)
    sampleJpeg.set(null)

    Thread.sleep(seconds * 1_000L)

    val captured = frames.get()
    val avg = if (captured > 0) totalBytes.get() / captured else 0L
    val blank = sampleJpeg.get()?.let(::looksBlank)
    println("=== page capture probe ===")
    println("url: $url")
    println("capture size: " + (captureSizes.distinct().joinToString(", ").ifEmpty { "нет данных" }))
    println(
        "frames: $captured in ${seconds}s → " +
            "%.1f fps (cadence 5 fps)".format(captured.toDouble() / seconds),
    )
    println(
        "jpeg: avg ${avg / 1024} KB, " +
            "min ${if (captured > 0) minBytes.get() / 1024 else 0} KB, " +
            "max ${maxBytes.get() / 1024} KB",
    )
    println("navigations: " + (navigations.distinct().joinToString(", ").ifEmpty { "нет данных" }))
    println("due checks (capture loop ticks): ${dueChecks.get()}")
    println("last frame blank: " + (blank?.let { if (it) "ДА — захват пустой" else "нет" } ?: "нет кадра"))
    reportMask(engine, sampleJpeg.get())
    // Orderly teardown: dispose the window on the EDT and let it drain before the JVM dies,
    // so JOGL/CEF teardown does not race System.exit and spew half-printed EDT exceptions.
    engine.shutdown()
    Thread.sleep(400)
    javax.swing.SwingUtilities.invokeAndWait { frameRef.get()?.dispose() }
    Thread.sleep(200)
    exitProcess(0)
}

/** Samples a grid of luminances; a near-uniform image means the capture never painted. */
private fun looksBlank(jpeg: ByteArray): Boolean {
    val image = ImageIO.read(ByteArrayInputStream(jpeg)) ?: return true
    var min = 255
    var max = 0
    var x = 0
    while (x < image.width) {
        var y = 0
        while (y < image.height) {
            val rgb = image.getRGB(x, y)
            val l = (((rgb shr 16) and 0xFF) + ((rgb shr 8) and 0xFF) + (rgb and 0xFF)) / 3
            if (l < min) min = l
            if (l > max) max = l
            y += 32
        }
        x += 32
    }
    return max - min < 8
}

/**
 * §62 live check: the page pushed its sensitive fields, so the OUTGOING frame must be black
 * over them (and only over them — the sample outside the rectangle must still be the page).
 */
private fun reportMask(engine: JcefVideoEngine, jpeg: ByteArray?) {
    val mask = engine.currentMask
    println("mask rects pushed by the page: ${mask?.rects?.size ?: 0}")
    if (mask == null || mask.rects.isEmpty() || jpeg == null) return
    val image = ImageIO.read(ByteArrayInputStream(jpeg)) ?: return
    val rect = app.pupu.watch.core.playback.PageMask.scaled(mask, image.width, image.height).first()
    fun luma(x: Int, y: Int): Int {
        val rgb = image.getRGB(x.coerceIn(0, image.width - 1), y.coerceIn(0, image.height - 1))
        return (((rgb shr 16) and 0xFF) + ((rgb shr 8) and 0xFF) + (rgb and 0xFF)) / 3
    }
    val cx = (rect.x + rect.w / 2).toInt()
    val cy = (rect.y + rect.h / 2).toInt()
    var inside = 0
    var samples = 0
    for (dx in intArrayOf(-12, 0, 12)) {
        for (dy in intArrayOf(-6, 0, 6)) {
            inside += luma(cx + dx, cy + dy)
            samples++
        }
    }
    inside /= samples
    val outside = luma((rect.x - 30).toInt(), cy)
    val masked = inside < 40
    println(
        "mask check: rect=${rect.x.toInt()},${rect.y.toInt()} ${rect.w.toInt()}x${rect.h.toInt()} " +
            "inside=$inside outside=$outside → " +
            if (masked) "MASKED_OK" else "MASK_FAIL — поле не закрашено",
    )
}
