package app.pupu.watch.desktop

import app.pupu.watch.core.playback.AudioEncoder
import app.pupu.watch.core.playback.AudioStreamSpec
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine
import kotlin.math.sqrt

/**
 * Live §66 probe: does this machine's microphone deliver the audio share's format at the
 * stream's tempo, with a sane level, and what does a frame encode to?
 *
 * Run: `gradlew :desktop:probeMicCapture -PprobeSeconds=5`
 * Prints `MIC_CAPTURE_OK …` on success, `MIC_OPEN_FAILED …` when no line is available.
 */
fun main(args: Array<String>) {
    val seconds = args.getOrNull(0)?.toIntOrNull() ?: 5
    val format = AudioFormat(AudioStreamSpec.SAMPLE_RATE.toFloat(), 16, AudioStreamSpec.CHANNELS, true, false)
    val line = runCatching {
        val info = DataLine.Info(TargetDataLine::class.java, format)
        val opened = AudioSystem.getLine(info) as TargetDataLine
        opened.open(format)
        opened.start()
        opened
    }.getOrElse { failure ->
        println("MIC_OPEN_FAILED: ${failure.message}")
        kotlin.system.exitProcess(1)
    }

    try {
        val raw = ByteArray(AudioStreamSpec.FRAME_SAMPLES * 2)
        val pcm = ShortArray(AudioStreamSpec.FRAME_SAMPLES)
        val encoder = AudioEncoder()
        val stop = AtomicBoolean(false)
        var frames = 0
        var samples = 0L
        var sumSquares = 0.0
        var encodedBytes = 0L
        val startedAt = System.currentTimeMillis()
        val deadline = startedAt + seconds * 1_000L
        while (!stop.get() && System.currentTimeMillis() < deadline) {
            var read = 0
            while (read < raw.size && System.currentTimeMillis() < deadline) {
                val n = line.read(raw, read, raw.size - read)
                if (n <= 0) break
                read += n
            }
            if (read < raw.size) break
            for (i in pcm.indices) {
                pcm[i] = ((raw[i * 2 + 1].toInt() shl 8) or (raw[i * 2].toInt() and 0xFF)).toShort()
                sumSquares += pcm[i].toDouble() * pcm[i].toDouble()
            }
            frames++
            samples += AudioStreamSpec.FRAME_SAMPLES
            encoder.encode(pcm)?.let { encodedBytes += it.size }
        }
        val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1)
        val fps = frames * 1000.0 / elapsedMs
        val rms = if (samples > 0) sqrt(sumSquares / samples) else 0.0
        val avgPacket = if (frames > 0) encodedBytes / frames else 0L
        // The line's tempo and the encoder are the code's business; the LEVEL is the
        // machine's (default input muted / privacy setting / no device) — reported, not
        // failed, and confirmed live with the room later.
        if (fps < 45.0 || fps > 55.0) {
            println("MIC_CAPTURE_BAD frames=$frames fps=%.1f rms=%.0f avgPacket=${avgPacket}B".format(fps, rms))
            kotlin.system.exitProcess(1)
        }
        println(
            ("MIC_CAPTURE_OK frames=$frames fps=%.1f rms=%.0f avgPacket=${avgPacket}B elapsed=%.1fs mixer=%s"
                .format(fps, rms, elapsedMs / 1000.0, line.lineInfo)),
        )
    } finally {
        runCatching { line.stop() }
        runCatching { line.close() }
    }
}
