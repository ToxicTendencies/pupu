package app.pupu.watch.desktop

import app.pupu.watch.client.RoomClientController
import app.pupu.watch.core.playback.AudioStreamSpec
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine

/**
 * §66 (plan slice 6а): the microphone feeding the audio share on Windows/desktop — JVM
 * `TargetDataLine` at the stream's fixed format (48 kHz mono16-bit), read on its own
 * thread. Frames are only ENCODED when the gate allows it (somebody listens), but the
 * line is always drained while it runs so a viewer attaching later starts on fresh audio.
 */
internal class MicCapture(
    private val controller: RoomClientController,
    private val onStatus: (String) -> Unit,
) {
    @Volatile
    private var running = false

    private var thread: Thread? = null

    val active: Boolean
        get() = running

    fun start() {
        if (running) return
        val format = AudioFormat(AudioStreamSpec.SAMPLE_RATE.toFloat(), 16, AudioStreamSpec.CHANNELS, true, false)
        val line = runCatching {
            val info = DataLine.Info(TargetDataLine::class.java, format)
            val opened = AudioSystem.getLine(info) as TargetDataLine
            opened.open(format)
            opened.start()
            opened
        }.getOrElse { failure ->
            onStatus("Не удалось открыть микрофон: ${failure.message}")
            return
        }
        running = true
        thread = Thread({
            val raw = ByteArray(AudioStreamSpec.FRAME_SAMPLES * 2)
            val pcm = ShortArray(AudioStreamSpec.FRAME_SAMPLES)
            try {
                while (running) {
                    var read = 0
                    while (read < raw.size && running) {
                        val n = line.read(raw, read, raw.size - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read < raw.size) break
                    // Little-endian PCM16 → shorts (JVM lines deliver LE on every desktop OS).
                    for (i in pcm.indices) {
                        pcm[i] = ((raw[i * 2 + 1].toInt() shl 8) or (raw[i * 2].toInt() and 0xFF)).toShort()
                    }
                    if (controller.audioFrameDue()) controller.audioFrameReady(pcm)
                }
            } finally {
                runCatching { line.stop() }
                runCatching { line.close() }
            }
        }, "pupu-mic").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread = null
    }
}

/**
 * §66 viewer side: decoded PCM out of the shared stream. The line's own buffer does the
 * pacing — `write` blocks when the previous frames have not been played yet, so the20 ms
 * pull chain never has to carry a clock.
 */
internal class VoiceOutput {
    private val lock = Any()
    private var line: SourceDataLine? = null

    fun write(pcm: ShortArray) {
        try {
            val target = synchronized(lock) {
                line ?: run {
                    val format = AudioFormat(
                        AudioStreamSpec.SAMPLE_RATE.toFloat(), 16, AudioStreamSpec.CHANNELS, true, false,
                    )
                    val info = DataLine.Info(SourceDataLine::class.java, format)
                    val opened = AudioSystem.getLine(info) as SourceDataLine
                    // ~100 ms: enough to absorb scheduling jitter, small enough to stay live.
                    opened.open(format, AudioStreamSpec.FRAME_SAMPLES * 2 * 5)
                    opened.start()
                    line = opened
                    opened
                }
            }
            val bytes = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                bytes[i * 2] = (pcm[i].toInt() and 0xFF).toByte()
                bytes[i * 2 + 1] = (pcm[i].toInt() shr 8).toByte()
            }
            target.write(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            // A device that disappeared must not kill the pull chain; the next frame retries.
        }
    }

    fun close() {
        synchronized(lock) {
            runCatching { line?.stop() }
            runCatching { line?.close() }
            line = null
        }
    }
}
