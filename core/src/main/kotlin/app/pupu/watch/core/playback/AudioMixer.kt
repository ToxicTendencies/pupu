package app.pupu.watch.core.playback

/** Owner-side summing of the enabled audio sources into the one stream §66 sends (the
 * estimate in `docs/SCREEN-SHARE-PLAN.md`: sources are controlled separately, but a
 * single Opus stream leaves the device — no demux on the viewer side).
 *
 * Each source has its own reader thread (mic, loopback, …) that [submit]s20 ms frames
 * into a small per-source queue; the sender takes one frame from every enabled source
 * when the gate allows a slot and sums them with clamping. Queues are bounded — when no
 * viewer listens the gate never pulls, the readers keep draining their devices and the
 * overflow is dropped on the floor (nobody was going to hear it anyway).
 */
class AudioMixer {
    private val lock = Any()
    private val queues = HashMap<String, ArrayDeque<ShortArray>>()
    private val enabled = HashSet<String>()
    private var capacity = QUEUE_FRAMES

    /** Registers a source (idempotent) with an empty queue. */
    fun addSource(id: String) {
        synchronized(lock) {
            queues.getOrPut(id) { ArrayDeque() }
        }
    }

    fun setEnabled(id: String, on: Boolean) {
        synchronized(lock) {
            if (on) {
                enabled.add(id)
                queues.getOrPut(id) { ArrayDeque() }
            } else {
                enabled.remove(id)
                queues[id]?.clear()
            }
        }
    }

    fun isEnabled(id: String): Boolean = synchronized(lock) { id in enabled }

    /** One captured frame from a reader thread; the oldest frame goes if nobody consumes. */
    fun submit(id: String, frame: ShortArray) {
        synchronized(lock) {
            val queue = queues.getOrPut(id) { ArrayDeque() }
            if (queue.size >= capacity) queue.removeFirst()
            queue.addLast(frame.copyOf())
        }
    }

    /**
     * One mixed frame for [AudioStreamSpec.FRAME_SAMPLES] — every enabled source summed
     * with clamping (silence for a source that has not delivered yet).
     *
     * @return false when no enabled source produced anything — a stalled or silent set of
     * sources must not push pure-silence frames down the wire.
     */
    fun mixInto(out: ShortArray): Boolean {
        require(out.size == AudioStreamSpec.FRAME_SAMPLES) { "Frame-sized mix only" }
        synchronized(lock) {
            if (enabled.isEmpty()) return false
            var any = false
            java.util.Arrays.fill(out, 0.toShort())
            for (id in enabled) {
                val queue = queues[id] ?: continue
                if (queue.isEmpty()) continue
                val frame = queue.removeFirst()
                any = true
                for (i in out.indices) {
                    val mixed = out[i].toInt() + frame[i].toInt()
                    out[i] = mixed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }
            return any
        }
    }

    companion object {
        /** The microphone source (both platforms). */
        const val SOURCE_MIC = "mic"

        /** The system/loopback source (§66 «Системный звук»). */
        const val SOURCE_SYSTEM = "system"

        /** A single chosen application's sound (§66 «Звук приложения», Android per-UID). */
        const val SOURCE_APP = "app"

        /** Four frames (~80 ms) per source: enough to absorb reader jitter, small enough
         *  that an unconsumed stream overflows quickly instead of building a backlog. */
        const val QUEUE_FRAMES = 4
    }
}
