package app.pupu.watch.core.playback

/**
 * Wire format of a web-source frame on the direct channel (master-spec §122, plan slice 2 in
 * `docs/WEB-SOURCE-PLAN.md`).
 *
 * One frame is one binary DataChannel message:
 *
 * ```
 *  byte 0       type      = [TYPE_FRAME]
 *  byte 1       flags     (bit 0 [FLAG_CONTINUED] — another fragment of this frame follows)
 *  bytes 2..3   seq       big-endian u16, wraps at 65536
 *  bytes 4..7   length    big-endian u32, payload bytes in this message
 *  bytes 8..    payload   one JPEG fragment
 * ```
 *
 * Frames share the channel with file windows (§121), which keep their own 4-byte big-endian
 * offset prefix; the page knows which format it is parsing from `PupuP2P.pageMode`. Fragments
 * exist because a DataChannel message is capped (the file path already stays at 128 KB) and a
 * detailed 1280×720 JPEG can be larger than one message.
 *
 * The whole format lives here, not in the page: the page is a dumb pipe that forwards bytes,
 * so the header is built and parsed by code this repository can test without a browser.
 */
object PageFrameWire {
    const val TYPE_FRAME = 0x01
    const val FLAG_CONTINUED = 0x01
    const val HEADER_BYTES = 8

    /** One message never carries more than this (Chromium's cap is 256 KB; stay at half). */
    const val MAX_FRAGMENT_BYTES = 128 * 1024

    const val SEQ_MODULO = 65536

    /** Frames per second announced in `page_meta` before the first frame (plan slice 2). */
    const val DEFAULT_FPS = 5

    /** Builds one wire message carrying `length` bytes of [payload] starting at [offset]. */
    fun encode(seq: Int, flags: Int, payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= payload.size) { "Bad fragment range" }
        val out = ByteArray(HEADER_BYTES + length)
        out[0] = TYPE_FRAME.toByte()
        out[1] = (flags and 0xFF).toByte()
        out[2] = ((seq ushr 8) and 0xFF).toByte()
        out[3] = (seq and 0xFF).toByte()
        out[4] = ((length ushr 24) and 0xFF).toByte()
        out[5] = ((length ushr 16) and 0xFF).toByte()
        out[6] = ((length ushr 8) and 0xFF).toByte()
        out[7] = (length and 0xFF).toByte()
        payload.copyInto(out, destinationOffset = HEADER_BYTES, startIndex = offset, endIndex = offset + length)
        return out
    }

    /** @return the frame carried by [bytes], or null when it is not a frame or is truncated. */
    fun decode(bytes: ByteArray): PageFrameChunk? {
        if (bytes.size < HEADER_BYTES) return null
        if ((bytes[0].toInt() and 0xFF) != TYPE_FRAME) return null
        val flags = bytes[1].toInt() and 0xFF
        val seq = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        val length = ((bytes[4].toInt() and 0xFF) shl 24) or
            ((bytes[5].toInt() and 0xFF) shl 16) or
            ((bytes[6].toInt() and 0xFF) shl 8) or
            (bytes[7].toInt() and 0xFF)
        if (length < 0 || length != bytes.size - HEADER_BYTES) return null
        return PageFrameChunk(seq, flags, bytes.copyOfRange(HEADER_BYTES, bytes.size))
    }

    /** True when [seq] follows [other] on the wrapping u16 timeline (65535 → 0 is "newer"). */
    fun isNewer(seq: Int, other: Int): Boolean {
        val diff = (seq - other) and 0xFFFF
        return diff in 1..0x7FFF
    }
}

/** One decoded message: the frame it belongs to, its flags and this fragment's payload. */
class PageFrameChunk(val seq: Int, val flags: Int, val payload: ByteArray)

/** What the owner announces before the first frame (`page_meta`), so the viewer can size its surface. */
data class PageStreamMeta(val width: Int, val height: Int, val fps: Int)

/**
 * Owner side of the stream: decides whether the next captured snapshot may go out. No send
 * without a viewer (`page_on`), never faster than `fps`, and never a second frame while the
 * previous one is still unacknowledged — a slow viewer must not build a queue at the owner
 * (plan slice 2). The ack timeout is the escape hatch: a channel that died without `page_off`
 * would otherwise stall the stream forever, so after [ackTimeoutMs] the lost frame is abandoned
 * and the stream moves on with a fresh sequence number.
 */
class PageFramePump(
    var fps: Int = PageFrameWire.DEFAULT_FPS,
    private val ackTimeoutMs: Long = DEFAULT_ACK_TIMEOUT_MS,
) {
    private var viewerCount = 0
    private var lastSentAtMs = 0L
    private var lastSeq = -1
    private var outstandingSeq: Int? = null
    private var outstandingAtMs = 0L

    /** How many viewers asked for frames with `page_on`. */
    val viewers: Int
        get() = synchronized(this) { viewerCount }

    /** Minimum age of the previous frame before the next one may be claimed. */
    val intervalMs: Long
        get() = synchronized(this) { 1000L / fps.coerceIn(1, 60) }

    /** @return true when this was the first viewer — the capture should start. */
    @Synchronized
    fun viewerAttached(): Boolean {
        viewerCount++
        return viewerCount == 1
    }

    /** @return true when the last viewer left (`page_off`) — the capture should stop. */
    @Synchronized
    fun viewerDetached(): Boolean {
        if (viewerCount > 0) viewerCount--
        return viewerCount == 0
    }

    /** The channel itself died: nobody is watching until a new `page_on` arrives. */
    @Synchronized
    fun channelClosed() {
        viewerCount = 0
        outstandingSeq = null
    }

    /** Reserves the next sequence number, or null when this moment forbids a frame. */
    @Synchronized
    fun claim(nowMs: Long): Int? {
        if (!mayClaim(nowMs)) return null
        val seq = if (lastSeq < 0) 0 else (lastSeq + 1) % PageFrameWire.SEQ_MODULO
        lastSeq = seq
        lastSentAtMs = nowMs
        outstandingSeq = seq
        outstandingAtMs = nowMs
        return seq
    }

    /** True when [claim] would succeed right now — the capture can skip its tick entirely. */
    @Synchronized
    fun isDue(nowMs: Long): Boolean = mayClaim(nowMs)

    private fun mayClaim(nowMs: Long): Boolean {
        if (viewerCount <= 0) return false
        val outstanding = outstandingSeq
        if (outstanding != null && nowMs - outstandingAtMs < ackTimeoutMs) return false
        if (lastSentAtMs != 0L && nowMs - lastSentAtMs < intervalMs) return false
        return true
    }

    /** The viewer confirmed frame [seq]; older duplicates are ignored on the wrapping timeline. */
    @Synchronized
    fun ack(seq: Int) {
        val outstanding = outstandingSeq ?: return
        if (seq == outstanding || PageFrameWire.isNewer(seq, outstanding)) outstandingSeq = null
    }

    companion object {
        const val DEFAULT_ACK_TIMEOUT_MS = 1_500L
    }
}

/** Outcome of feeding one fragment to the viewer's inbox. */
sealed interface PageFrameResult {
    /** A fresh, complete frame: render [bytes] and confirm [ackSeq] to the owner. */
    class Delivered(val bytes: ByteArray, val ackSeq: Int) : PageFrameResult

    /** Complete but already superseded: drop the pixels, still confirm [ackSeq]. */
    class Stale(val ackSeq: Int) : PageFrameResult

    /** More fragments of this frame are expected; nothing to confirm yet. */
    data object Partial : PageFrameResult
}

/**
 * Viewer side of the stream: reassembles fragments, drops frames that are already late (a frame
 * arriving after a newer one was rendered is worthless) and hands complete fresh frames to the
 * render. Late frames are still acknowledged — the owner waits for an ack and must not stall
 * because a snapshot was dropped here.
 */
class PageFrameInbox {
    private var assemblingSeq: Int? = null
    private var parts = java.io.ByteArrayOutputStream()
    private var lastDeliveredSeq: Int? = null

    @Synchronized
    fun accept(chunk: PageFrameChunk): PageFrameResult {
        if (assemblingSeq != chunk.seq) {
            assemblingSeq = chunk.seq
            parts.reset()
        }
        parts.write(chunk.payload)
        if ((chunk.flags and PageFrameWire.FLAG_CONTINUED) != 0) return PageFrameResult.Partial
        val bytes = parts.toByteArray()
        assemblingSeq = null
        parts.reset()
        val last = lastDeliveredSeq
        if (last != null && !PageFrameWire.isNewer(chunk.seq, last)) return PageFrameResult.Stale(chunk.seq)
        lastDeliveredSeq = chunk.seq
        return PageFrameResult.Delivered(bytes, chunk.seq)
    }

    /** A new source starts from a clean slate: no partial frame, no remembered sequence. */
    @Synchronized
    fun reset() {
        assemblingSeq = null
        parts.reset()
        lastDeliveredSeq = null
    }
}
