package app.pupu.watch.desktop

import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.SwingConstants
import kotlin.system.exitProcess

/**
 * Live probe for §123 plan slice 2: grabs the real screen, a cropped region and this very
 * window through the same code the sharer uses, and reports what actually comes out —
 * cadence, JPEG size, and whether the frames carry a picture at all.
 *
 * `gradlew -q :desktop:probeScreenCapture -PprobeSeconds=8`
 */
fun main(args: Array<String>) {
    val seconds = (args.getOrNull(0)?.toIntOrNull() ?: 8).coerceIn(3, 60)
    System.setProperty("java.awt.headless", "false")

    val capture = ScreenCapture()
    val frame = JFrame("Pupu screen capture probe").apply {
        contentPane = JLabel("Захват: этот фрейм виден зрителям", SwingConstants.CENTER).apply {
            font = Font("SansSerif", Font.BOLD, 22)
            isOpaque = true
            background = java.awt.Color(74, 158, 255)
        }
        defaultCloseOperation = JFrame.EXIT_ON_CLOSE
        size = Dimension(720, 320)
        isVisible = true
    }
    Thread.sleep(600) // let the window paint before anything is measured

    // 1. Full screen at the stream's cadence — the same loop (grab + encode-for-stream) the
    //    sharer runs, so the numbers below are exactly what a viewer would receive.
    val sizes = mutableListOf<Int>()
    var blackFrames = 0
    val started = System.currentTimeMillis()
    while (System.currentTimeMillis() - started < seconds * 1_000L) {
        val tick = System.currentTimeMillis()
        val shot = runCatching { capture.screen() }.getOrElse { failure ->
            println("screen capture failed: ${failure.message}")
            break
        }
        if (looksUniformlyBlack(shot)) blackFrames++
        val jpeg = encodeScreenFrame(shot)
        sizes += jpeg.size
        val elapsed = System.currentTimeMillis() - tick
        val sleep = 200 - elapsed
        if (sleep > 0) Thread.sleep(sleep)
    }
    val frames = sizes.size
    val avg = if (frames > 0) sizes.average().toLong() else 0L
    println("=== screen capture probe ===")
    println(
        "screen: ${frames} frames in ${seconds}s → " +
            "%.1f fps (cadence 5 fps)".format(frames.toDouble() / seconds) +
            ", jpeg avg ${avg / 1024} KB (min ${sizes.minOrNull()?.div(1024) ?: 0} KB, " +
            "max ${sizes.maxOrNull()?.div(1024) ?: 0} KB), black frames: $blackFrames",
    )

    // 2. Region: a plain crop of one grab (the selection overlay never lands in the frame).
    val bounds = ScreenCapture.virtualBounds()
    val region = java.awt.Rectangle(bounds.x + bounds.width / 4, bounds.y + bounds.height / 4, 400, 300)
    val cropped = runCatching { capture.region(region) }.getOrNull()
    println(
        "region 400x300: " + (cropped?.let { "${encodeScreenFrame(it).size / 1024} KB, ${it.width}x${it.height}" }
            ?: "FAILED"),
    )

    // 3. Application: grab this very probe window through the enumeration + foreground path.
    val own = capture.listWindows().firstOrNull { it.title == "Pupu screen capture probe" }
    if (own == null) {
        println("application: probe window not found in the window list")
    } else {
        val shot = runCatching { capture.application(ShareSurface.Application(own.handle, own.title)) }.getOrNull()
        val jpeg = shot?.let { encodeScreenFrame(it) }
        val black = shot?.let { looksUniformlyBlack(it) }
        println(
            "application «${own.title}»: " +
                (if (shot != null && jpeg != null) {
                    "${jpeg.size / 1024} KB, ${shot.width}x${shot.height}, black=$black"
                } else {
                    "FAILED"
                }),
        )
    }

    frame.dispose()
    exitProcess(0)
}

/** Single-colour frame: the source refused to render (or nothing was on screen). */
private fun looksUniformlyBlack(image: java.awt.image.BufferedImage): Boolean {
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
            y += 64
        }
        x += 64
    }
    return max - min < 8 && max < 16
}
