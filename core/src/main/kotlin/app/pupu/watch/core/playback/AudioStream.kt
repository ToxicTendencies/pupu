package app.pupu.watch.core.playback

import org.concentus.OpusApplication
import org.concentus.OpusDecoder
import org.concentus.OpusEncoder

/**
 * The audio share (master-spec §66) on the direct channel: one Opus packet per message,
 * paced by the clock instead of the ack loop the frame streams use — audio is small,
 * ordered and useless when late, so a lost acknowledgement must never stall it.
 *
 * Wire format (one binary DataChannel message, no fragmentation — a20 ms packet at the
 * configured bitrate is a couple hundred bytes):
 *
 * ```
 *  byte 0       type      = [TYPE_AUDIO]
 *  byte 1       flags     (reserved, 0)
 *  bytes 2..3   seq       big-endian u16, wraps at 65536
 *  bytes 4..    payload   one Opus packet
 * ```
 *
 * The host routes on the type byte: `0x03` lands here, everything else keeps going to the
 * frame streams of §122/§123 ([PageFrameWire]).
 */
object AudioFrameWire {
    const val TYPE_AUDIO = 0x03
    const val HEADER_BYTES = 4
    const val SEQ_MODULO = 65536

    /** Builds one wire message carrying [packet] under sequence number [seq]. */
    fun encode(seq: Int, packet: ByteArray): ByteArray {
        val out = ByteArray(HEADER_BYTES + packet.size)
        out[0] = TYPE_AUDIO.toByte()
        out[1] = 0
        out[2] = ((seq ushr 8) and 0xFF).toByte()
        out[3] = (seq and 0xFF).toByte()
        packet.copyInto(out, destinationOffset = HEADER_BYTES)
        return out
    }

    /** @return the packet carried by [bytes], or null when it is not audio or truncated. */
    fun decode(bytes: ByteArray): AudioPacketChunk? {
        if (bytes.size <= HEADER_BYTES) return null
        if ((bytes[0].toInt() and 0xFF) != TYPE_AUDIO) return null
        val seq = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        return AudioPacketChunk(seq, bytes.copyOfRange(HEADER_BYTES, bytes.size))
    }

    /** True when [seq] follows [other] on the wrapping u16 timeline (65535 → 0 is "newer"). */
    fun isNewer(seq: Int, other: Int): Boolean {
        val diff = (seq - other) and 0xFFFF
        return diff in 1..0x7FFF
    }
}

/** One decoded audio message: its sequence number and the Opus packet it carries. */
class AudioPacketChunk(val seq: Int, val packet: ByteArray)

/** The stream parameters both ends agree on without signalling (§66). */
object AudioStreamSpec {
    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 1

    /** 20 ms — Opus's natural frame;960 mono samples at 48 kHz. */
    const val FRAME_SAMPLES = 960
    const val INTERVAL_MS = 20L

    /** Voice-grade bitrate:≈ 24 kbps → ~60 bytes per packet on the wire. */
    const val BITRATE_BPS = 24_000

    /** Comfortable ceiling for one encoded packet at this bitrate. */
    const val MAX_PACKET_BYTES = 400

    /** Packets buffered before playback starts —80 ms of jitter protection. */
    const val START_PACKETS = 4

    /** Beyond this depth (~500 ms) the stream is hopelessly behind: jump to the newest. */
    const val MAX_PACKETS = 25
}

/**
 * Owner side of the audio stream: `page_on`/`page_off` on the `audio` channel decide
 * whether anybody listens, and [INTERVAL_MS] decides how often a captured frame may go
 * out. Unlike [PageFramePump] there is no per-frame ack — see the class doc of
 * [AudioFrameWire] for why.
 */
class AudioStreamGate {
    private var viewerCount = 0
    private var lastClaimedAtMs = 0L

    /** How many viewers asked for audio with `page_on`. */
    val viewers: Int
        get() = synchronized(this) { viewerCount }

    /** @return true when this was the first viewer — the capture should start. */
    @Synchronized
    fun viewerAttached(): Boolean {
        viewerCount++
        return viewerCount == 1
    }

    /** @return true when the last viewer left — the capture should stop. */
    @Synchronized
    fun viewerDetached(): Boolean {
        if (viewerCount > 0) viewerCount--
        return viewerCount == 0
    }

    /** The channel itself died: nobody is listening until a new `page_on` arrives. */
    @Synchronized
    fun channelClosed() {
        viewerCount = 0
    }

    /** True when [claim] would succeed right now — the capture can skip its tick entirely. */
    @Synchronized
    fun isDue(nowMs: Long): Boolean = mayClaim(nowMs)

    /** Reserves the next20 ms slot, or null when nobody listens or the slot is not ripe. */
    @Synchronized
    fun claim(nowMs: Long): Boolean {
        if (!mayClaim(nowMs)) return false
        lastClaimedAtMs = nowMs
        return true
    }

    private fun mayClaim(nowMs: Long): Boolean {
        if (viewerCount <= 0) return false
        if (lastClaimedAtMs != 0L && nowMs - lastClaimedAtMs < AudioStreamSpec.INTERVAL_MS) return false
        return true
    }
}

/**
 * Viewer side: reorders the arriving packets onto a steady 20 ms timeline and tells the
 * caller when a slot has no packet (→ packet loss concealment). The buffer starts only
 * once [AudioStreamSpec.START_PACKETS] packets have accumulated, so the first words are
 * not chopped by a slow start; a backlog beyond [AudioStreamSpec.MAX_PACKETS] means the
 * stream fell hopelessly behind and the newest packet becomes the new timeline.
 */
class AudioJitter {
    private val buffer = java.util.TreeMap<Long, ByteArray>()
    private var highestUnwrapped: Long? = null
    private var nextSeq: Long = 0
    private var started = false

    /** Packets waiting for their slot (diagnostics/tests). */
    val depth: Int
        get() = synchronized(this) { buffer.size }

    /** True once the start depth accumulated — playback slots are being served. */
    val isStarted: Boolean
        get() = synchronized(this) { started }

    @Synchronized
    fun accept(seq: Int, packet: ByteArray) {
        val unwrapped = unwrap(seq)
        val next = nextSeq
        if (started && unwrapped < next) return // late duplicate of an already played slot
        buffer[unwrapped] = packet
        if (!started && buffer.size >= AudioStreamSpec.START_PACKETS) {
            started = true
            nextSeq = buffer.firstKey()
        }
        // The stream jumped ahead (a gap the network never filled): resume at the newest.
        while (buffer.size > AudioStreamSpec.MAX_PACKETS) {
            buffer.remove(buffer.firstKey())
            if (started) nextSeq = maxOf(nextSeq, buffer.firstKey())
        }
        if (started && buffer.isNotEmpty() && buffer.firstKey() > nextSeq + AudioStreamSpec.MAX_PACKETS) {
            nextSeq = buffer.firstKey()
        }
    }

    /**
     * The packet for the next20 ms slot, or null when it has not arrived — the caller
     * conceals the gap ([AudioDecoder] with a null packet) and moves on.
     */
    @Synchronized
    fun pull(): ByteArray? {
        if (!started) return null
        val packet = buffer.remove(nextSeq)
        nextSeq++
        return packet
    }

    /** A new stream starts from a clean slate (attach/teardown, §123-style recovery). */
    @Synchronized
    fun reset() {
        buffer.clear()
        highestUnwrapped = null
        nextSeq = 0
        started = false
    }

    /** Folds a wrapping u16 onto the running unwrapped timeline of this stream. */
    private fun unwrap(seq: Int): Long {
        val highest = highestUnwrapped
        val raw = highestRaw
        if (highest == null || raw == null) {
            highestRaw = seq
            highestUnwrapped = seq.toLong()
            return seq.toLong()
        }
        val diff = (seq - raw) and 0xFFFF
        val delta = when {
            diff == 0 -> 0L
            diff < 0x8000 -> diff.toLong()
            else -> diff.toLong() - AudioFrameWire.SEQ_MODULO
        }
        val unwrapped = highest + delta
        if (unwrapped >= highest) {
            highestRaw = seq
            highestUnwrapped = unwrapped
        }
        return unwrapped
    }

    private var highestRaw: Int? = null
}

/** Owner side: PCM → one Opus packet. One encoder per stream — it is stateful. */
class AudioEncoder {
    private val opus = OpusEncoder(
        AudioStreamSpec.SAMPLE_RATE,
        AudioStreamSpec.CHANNELS,
        OpusApplication.OPUS_APPLICATION_VOIP,
    ).apply { bitrate = AudioStreamSpec.BITRATE_BPS }

    /** @return the encoded packet, or null when the codec refused the frame. */
    @Synchronized
    fun encode(pcm: ShortArray, offset: Int = 0, samples: Int = AudioStreamSpec.FRAME_SAMPLES): ByteArray? {
        val out = ByteArray(AudioStreamSpec.MAX_PACKET_BYTES)
        val written = runCatching { opus.encode(pcm, offset, samples, out, 0, out.size) }.getOrNull() ?: return null
        return if (written <= 0) null else out.copyOf(written)
    }
}

/**
 * Viewer side: one packet (or nothing, for packet loss concealment) → PCM. The decoder is
 * stateful across calls, which is exactly what Opus needs to hide a gap.
 */
class AudioDecoder {
    private val opus = OpusDecoder(AudioStreamSpec.SAMPLE_RATE, AudioStreamSpec.CHANNELS)

    /** @return [AudioStreamSpec.FRAME_SAMPLES] mono samples; [packet] null → concealed. */
    @Synchronized
    fun decode(packet: ByteArray?): ShortArray {
        val out = ShortArray(AudioStreamSpec.FRAME_SAMPLES)
        runCatching {
            if (packet == null) {
                opus.decode(null, 0, 0, out, 0, AudioStreamSpec.FRAME_SAMPLES, false)
            } else {
                opus.decode(packet, 0, packet.size, out, 0, AudioStreamSpec.FRAME_SAMPLES, false)
            }
        }
        return out
    }
}
