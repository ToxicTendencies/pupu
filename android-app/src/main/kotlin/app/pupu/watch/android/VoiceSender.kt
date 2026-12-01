package app.pupu.watch.android

import app.pupu.watch.client.RoomClientController
import app.pupu.watch.core.playback.AudioMixer
import app.pupu.watch.core.playback.AudioStreamSpec

/**
 * §66 owner side on Android: the shared mixer plus the sender thread (the desktop's
 * `PlaybackPanel` plays the same role). Every source — the microphone, the playback
 * capture — submits its20 ms frames here; whenever the gate allows a slot the sender
 * mixes one frame from each enabled source and hands it to the controller, which encodes
 * and fans it out. Process scope like the captures: a rotation must not stop the voice.
 */
object VoiceSender {
    @Volatile
    var controller: RoomClientController? = null

    val mixer = AudioMixer().apply {
        addSource(AudioMixer.SOURCE_MIC)
        addSource(AudioMixer.SOURCE_SYSTEM)
    }

    @Volatile
    private var running = false

    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            val frame = ShortArray(AudioStreamSpec.FRAME_SAMPLES)
            while (running) {
                val owner = controller ?: break
                if (owner.audioFrameDue() && mixer.mixInto(frame)) {
                    runCatching { owner.audioFrameReady(frame) }
                }
                Thread.sleep(5)
            }
        }, "pupu-voice-sender").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread = null
    }
}
