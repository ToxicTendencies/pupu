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
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * Live probe for §124 разрез 4б: a stream's browser lives in a HIDDEN host panel — the owner
 * CAPTURES these streams and never shows them (the tiles belong to the viewers). The question
 * this answers: does Cef keep painting a widget that is in a displayable hierarchy but not
 * visible, and does `createScreenshot` deliver a real picture from it?
 *
 * Run (after `gradlew :desktop:fatJar`):
 * `java -cp desktop/build/libs/pupu-watch-desktop-*-all.jar app.pupu.watch.desktop.StreamSiteCaptureProbeKt <url> <seconds>`
 */
fun main(args: Array<String>) {
    val url = args.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "https://example.com"
    val seconds = (args.getOrNull(1)?.toIntOrNull() ?: 10).coerceIn(3, 120)
    System.setProperty("java.awt.headless", "false")

    val engine = JcefVideoEngine(onStatus = { println("[status] $it") })
    val frames = AtomicInteger()
    val siteFrames = AtomicInteger()
    val totalBytes = AtomicLong()
    val sample = AtomicReference<ByteArray>()
    val sizes = ConcurrentLinkedQueue<String>()

    engine.captureDue = { true } // the §122 site path, for side-by-side comparison
    engine.onPageFrame = { siteFrames.incrementAndGet() }
    engine.streamCaptureDue = { true }
    engine.onStreamCaptureSize = { sourceId, w, h -> sizes += "$sourceId ${w}x$h" }
    engine.onStreamFrame = { _, jpeg ->
        frames.incrementAndGet()
        totalBytes.addAndGet(jpeg.size.toLong())
        sample.set(jpeg)
    }

    val frameRef = AtomicReference<JFrame>()
    val frame2Ref = AtomicReference<JFrame>()
    // Swing rule (and JOGL's): the window is created AND realized on the EDT. The host must
    // be VISIBLE when the widget is added — a GLCanvas in an invisible parent fails
    // chooseGraphicsConfiguration (measured: GLException), exactly what the site probe's
    // comment warns about.
    SwingUtilities.invokeAndWait {
        engine.streamDock.isVisible = true
        val frame = JFrame("stream site probe")
        frame.contentPane.add(engine.streamDock, BorderLayout.CENTER)
        frame.defaultCloseOperation = JFrame.EXIT_ON_CLOSE
        frame.size = Dimension(400, 300)
        frame.isVisible = true
        frameRef.set(frame)
        // The working §122 path in its own window — the control group.
        val frame2 = JFrame("site probe (control)")
        frame2.contentPane.add(engine.siteContainer, BorderLayout.CENTER)
        frame2.size = Dimension(640, 360)
        frame2.isVisible = true
        frame2Ref.set(frame2)
    }

    engine.syncStreamSites(mapOf("probe" to url))
    engine.openSite(url)
    engine.onSiteCardShown()
    // Phase 1: the widget initializes while its host is visible.
    Thread.sleep(seconds * 1_000L)
    val phase1 = frames.get()

    // Phase 2: hide the host — does Cef KEEP painting an initialized browser that is no
    // longer visible? This decides the architecture: a one-time show to initialize, then a
    // permanently hidden capture host (if yes) vs. a tile-hosted widget (if no).
    SwingUtilities.invokeAndWait { engine.streamDock.isVisible = false }
    Thread.sleep(seconds * 1_000L)
    val phase2 = frames.get() - phase1

    val captured = frames.get()
    val blank = sample.get()?.let(::looksBlank)
    println("=== stream site probe (hidden host) vs site (control) ===")
    println("url: $url")
    println("capture sizes: " + (sizes.distinct().joinToString(", ").ifEmpty { "нет данных" }))
    println("phase1 (shown): $phase1 frames, phase2 (hidden): $phase2 frames")
    println("stream frames total: $captured, site frames (control): " + siteFrames.get())
    println("avg jpeg: " + if (captured > 0) totalBytes.get() / captured / 1024 else 0)
    println("last frame blank: " + (blank?.let { if (it) "ДА — захват пустой" else "нет" } ?: "нет кадра"))
    engine.shutdown()
    Thread.sleep(400)
    SwingUtilities.invokeAndWait {
        frameRef.get()?.dispose()
        frame2Ref.get()?.dispose()
    }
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
