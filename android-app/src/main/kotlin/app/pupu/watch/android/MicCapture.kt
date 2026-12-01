package app.pupu.watch.android

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import app.pupu.watch.client.RoomClientController
import app.pupu.watch.core.playback.AudioStreamSpec

/**
 * §66 (plan slice6а): the microphone feeding the audio share on Android — `AudioRecord`
 * at the stream's fixed format (48 kHz mono16-bit) on its own thread. Process scope, like
 * [ScreenShareService]'s controller: a rotation must not cut the speaker off mid-share.
 *
 * Frames are only ENCODED when the gate allows it (somebody listens); the recorder is
 * drained either way while it runs, so a viewer attaching later starts on fresh audio.
 * The RECORD_AUDIO grant is the activity's job — without it the constructor throws and
 * this object simply stays idle.
 */
object MicCapture {
    @Volatile
    var controller: RoomClientController? = null

    @Volatile
    private var running = false

    private var thread: Thread? = null

    val active: Boolean
        get() = running

    fun start() {
        if (running) return
        val minBuffer = AudioRecord.getMinBufferSize(
            AudioStreamSpec.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return
        val record = runCatching {
            @Suppress("DEPRECATION")
            val opened = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                AudioStreamSpec.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, AudioStreamSpec.FRAME_SAMPLES * 4),
            )
            if (opened.state != AudioRecord.STATE_INITIALIZED) {
                opened.release()
                null
            } else {
                opened.startRecording()
                opened
            }
        }.getOrNull() ?: return
        running = true
        thread = Thread({
            val raw = ByteArray(AudioStreamSpec.FRAME_SAMPLES * 2)
            val pcm = ShortArray(AudioStreamSpec.FRAME_SAMPLES)
            try {
                while (running) {
                    var read = 0
                    while (read < raw.size && running) {
                        val n = record.read(raw, read, raw.size - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read < raw.size) break
                    // Little-endian PCM16 → shorts.
                    for (i in pcm.indices) {
                        pcm[i] = ((raw[i * 2 + 1].toInt() shl 8) or (raw[i * 2].toInt() and 0xFF)).toShort()
                    }
                    val owner = controller ?: break
                    if (owner.audioFrameDue()) owner.audioFrameReady(pcm)
                }
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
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
