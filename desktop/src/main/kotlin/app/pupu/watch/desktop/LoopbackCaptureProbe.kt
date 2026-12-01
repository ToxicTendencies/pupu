package app.pupu.watch.desktop

import app.pupu.watch.core.playback.AudioStreamSpec
import java.util.Collections
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import kotlin.math.sin

/**
 * Live §66 probe: does WASAPI loopback really hear the system? It records for a few
 * seconds while a440 Hz tone is played through the shared-mode output (any application's
 * sound reaches loopback the same way) and compares the levels.
 *
 * Run: `gradlew :desktop:probeLoopbackCapture -PprobeSeconds=5`
 * Prints `LOOPBACK_CAPTURE_OK …` when the tone is clearly above the baseline.
 */
fun main(args: Array<String>) {
    val seconds = (args.getOrNull(0)?.toIntOrNull() ?: 5).coerceIn(3, 30)
    val levels = Collections.synchronizedList(mutableListOf<Double>())
    var status: String? = null
    val loopback = WasapiLoopback(
        onFrame = { frame ->
            var sum = 0.0
            for (sample in frame) sum += sample.toDouble() * sample.toDouble()
            levels.add(kotlin.math.sqrt(sum / frame.size))
        },
        onStatus = { message -> status = message },
    )

    loopback.start()
    // Baseline first second — whatever the machine hums at.
    Thread.sleep(1_000)
    val baselineFrames = levels.size
    if (baselineFrames < 10) {
        println("LOOPBACK_BAD: only $baselineFrames frames in the first second — ${status ?: "no packets"}")
        kotlin.system.exitProcess(1)
    }

    // The tone runs while the probe keeps recording; shared mode mixes it into the stream.
    val tone = Thread({ playTone(440, ((seconds - 2) * 1_000).coerceAtMost(3_000)) }, "probe-tone").apply {
        isDaemon = true
        start()
    }
    Thread.sleep((seconds - 1) * 1_000L)
    loopback.stop()
    tone.join(5_000)

    synchronized(levels) {
        val all = levels.toList()
        val baseline = all.take(baselineFrames)
        val duringTone = all.drop(baselineFrames + 5) // skip the tone's ramp-in packet
        if (baseline.isEmpty() || duringTone.isEmpty()) {
            println("LOOPBACK_BAD: not enough frames (${all.size})")
            kotlin.system.exitProcess(1)
        }
        val baselineRms = baseline.average()
        val toneRms = duringTone.average()
        val frames = all.size
        // The tone must be unmistakable: both clearly louder than the baseline and
        // clearly present in absolute terms (the machine's baseline may already be loud).
        if (toneRms < maxOf(baselineRms * 4.0, 500.0)) {
            println(
                "LOOPBACK_BAD frames=$frames baseline=%.0f tone=%.0f status=%s".format(baselineRms, toneRms, status ?: "ok"),
            )
            kotlin.system.exitProcess(1)
        }
        println(
            "LOOPBACK_CAPTURE_OK frames=$frames baseline=%.0f tone=%.0f elapsed=%ds flag=0x%x status=%s"
                .format(baselineRms, toneRms, seconds, loopback.activeFlag, status ?: "ok"),
        )
    }
}

/** One sine the shared-mode engine mixes into whatever loopback records. */
private fun playTone(frequencyHz: Int, millis: Int) {
    val format = AudioFormat(AudioStreamSpec.SAMPLE_RATE.toFloat(), 16, 1, true, false)
    val info = DataLine.Info(SourceDataLine::class.java, format)
    runCatching {
        val line = AudioSystem.getLine(info) as SourceDataLine
        line.open(format)
        line.start()
        val samples = AudioStreamSpec.SAMPLE_RATE * millis / 1_000
        val bytes = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val value = (sin(2.0 * Math.PI * frequencyHz * i / AudioStreamSpec.SAMPLE_RATE) * 20_000).toInt().toShort()
            bytes[i * 2] = (value.toInt() and 0xFF).toByte()
            bytes[i * 2 + 1] = (value.toInt() shr 8).toByte()
        }
        line.write(bytes, 0, bytes.size)
        line.drain()
        line.close()
    }
}
