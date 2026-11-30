package app.pupu.watch.core.playback

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream

/**
 * Streaming WebM sanitizer for the transcode pipeline.
 *
 * Two ffmpeg-output defects abort Chromium's MSE chunk demuxer with
 * `Got a block with a timecode before the previous block`:
 *
 * 1. Cluster Timecode is written in the smallest *unsigned* width (one byte `0xB5` = 181 ms),
 *    while EBML defines Timecode as a *signed* integer, so Chromium reads 181 as -75.
 * 2. Blocks inside a cluster can be interleaved with decreasing relative timecodes (audio at
 *    101 ms before video at 100 ms). `WebMClusterParser::OnBlock` keeps one
 *    `last_block_timecode_` for *both* tracks and rejects any smaller relative timecode in file
 *    order, so the blocks of every cluster must be sorted by their relative timecode.
 *
 * The fixer widens only those Cluster Timecode values that would read negative, stably sorts the
 * cluster's SimpleBlocks by relative timecode, and restates the enclosing cluster size. The
 * Segment of a pipe has an "unknown" size and the stream carries no absolute offsets
 * (SeekHead/Cues are dropped if they ever appear), so nothing else has to be rewritten.
 */
object WebmTimecodeFixer {

    private const val ID_SEGMENT = 0x18538067
    private const val ID_CLUSTER = 0x1F43B675
    private const val ID_TIMECODE = 0xE7
    private const val ID_SIMPLE_BLOCK = 0xA3
    private const val ID_SEEK_HEAD = 0x114D9B74
    private const val ID_CUES = 0x1C53BB6B
    private const val MAX_CLUSTER_BODY = 64L * 1024 * 1024

    /** Wraps an ffmpeg WebM byte stream so Chromium can parse every cluster timecode. */
    fun wrap(source: InputStream): InputStream = Fixer(java.io.BufferedInputStream(source, 1 shl 16))

    private class Fixer(private val src: InputStream) : InputStream() {
        private var pending = ByteArray(0)
        private var pos = 0
        private var eof = false
        private var segmentSeen = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            require(off >= 0 && len >= 0 && off + len <= b.size) { "bad range" }
            if (len == 0) return 0
            while (pos >= pending.size && !eof) {
                try {
                    fill()
                } catch (_: EOFException) {
                    // ffmpeg died mid-element: everything already emitted ends on an element
                    // boundary, so the stream can simply stop instead of failing the response.
                    eof = true
                    pending = ByteArray(0)
                }
            }
            if (pos >= pending.size) return -1
            val n = minOf(len, pending.size - pos)
            System.arraycopy(pending, pos, b, off, n)
            pos += n
            return n
        }

        override fun close() {
            runCatching { src.close() }
        }

        /** Produces the next chunk of output: one top-level element per call. */
        private fun fill() {
            pos = 0
            if (!segmentSeen) {
                if (!copyUntilSegment()) { eof = true; pending = ByteArray(0); return }
                segmentSeen = true
                return
            }
            val header = readElementHeaderOrNull() ?: run { eof = true; pending = ByteArray(0); return }
            val (id, size, unknown, idBytes, sizeBytes) = header
            when {
                id == ID_CLUSTER && unknown ->
                    throw IllegalStateException("webm fixer: unexpected unknown-size cluster")
                id == ID_CLUSTER -> {
                    if (size > MAX_CLUSTER_BODY) throw IllegalStateException("webm fixer: cluster too large: $size")
                    val body = readExactly(size)
                    pending = rebuildCluster(idBytes, body)
                }
                // Positions inside SeekHead/Cues would go stale once clusters grow: drop them.
                id == ID_SEEK_HEAD || id == ID_CUES -> {
                    if (unknown) throw IllegalStateException("webm fixer: unknown-size index element")
                    readExactly(size) // consumed, emitted nothing
                    pending = ByteArray(0)
                }
                else -> {
                    val body = if (unknown) ByteArray(0) else readExactly(size)
                    pending = idBytes + sizeBytes + body
                }
            }
        }

        /** Copies leading elements, then the Segment header with an "unknown" size. */
        private fun copyUntilSegment(): Boolean {
            while (true) {
                val header = readElementHeaderOrNull() ?: return false
                val (id, size, unknown, idBytes, sizeBytes) = header
                if (id == ID_SEGMENT) {
                    pending = idBytes + UNKNOWN_SIZE_VINT
                    if (!unknown) readExactly(size) // a stated size is replaced; nothing else relies on it
                    return true
                }
                val body = if (unknown) ByteArray(0) else readExactly(size)
                pending = idBytes + sizeBytes + body
                return true
            }
        }

        private class ClusterChild(val bytes: ByteArray, val blockRel: Int?)

        private fun rebuildCluster(idBytes: ByteArray, body: ByteArray): ByteArray {
            val children = ArrayList<ClusterChild>()
            var tcIndex = -1
            var tcWidth = -1
            var tcValue = 0L
            var i = 0
            while (i < body.size) {
                val idLen = vintLength(body, i)
                val (size, sizeLen) = vintValue(body, i + idLen)
                val start = i
                val valueStart = i + idLen + sizeLen
                val end = valueStart + size.toInt()
                require(end <= body.size) { "webm fixer: truncated cluster child" }
                var rel: Int? = null
                if ((body[i].toInt() and 0xFF) == ID_SIMPLE_BLOCK && size >= 4) {
                    val trackLen = vintLength(body, valueStart)
                    if (size >= trackLen + 3) {
                        val hi = body[valueStart + trackLen].toInt()
                        val lo = body[valueStart + trackLen + 1].toInt() and 0xFF
                        rel = ((hi shl 8) or lo).toShort().toInt()
                    }
                }
                children.add(ClusterChild(body.copyOfRange(start, end), rel))
                if (body[i] == ID_TIMECODE.toByte() && size in 1..8) {
                    var v = 0L
                    for (k in 0 until size.toInt()) v = (v shl 8) or (body[valueStart + k].toLong() and 0xFFL)
                    tcIndex = children.size - 1
                    tcWidth = size.toInt()
                    tcValue = v
                }
                i = end
            }
            if (tcIndex < 0) return idBytes + sizeVint(body.size.toLong()) + body

            // Smallest *signed* width that holds the value ffmpeg wrote as unsigned.
            val safeWidth = when {
                tcValue < 128L -> 1
                tcValue < 32768L -> 2
                tcValue < 8388608L -> 3
                tcValue < 2147483648L -> 4
                else -> 8
            }
            val tcBytes = if (safeWidth > tcWidth) {
                byteArrayOf(ID_TIMECODE.toByte()) + sizeVint(safeWidth.toLong()) + beBytes(tcValue, safeWidth)
            } else {
                children[tcIndex].bytes
            }

            val out = ByteArrayOutputStream(body.size + 8)
            out.write(tcBytes)
            // Chromium keeps one last-relative-timecode for all tracks of a cluster: the
            // SimpleBlocks have to arrive in non-decreasing relative timecode order.
            children.filter { it.blockRel != null }.sortedBy { it.blockRel!! }.forEach { out.write(it.bytes) }
            children.forEachIndexed { idx, child ->
                if (idx != tcIndex && child.blockRel == null) out.write(child.bytes)
            }
            val rebuilt = out.toByteArray()
            return idBytes + sizeVint(rebuilt.size.toLong()) + rebuilt
        }

        private data class Header(
            val id: Int,
            val size: Long,
            val unknown: Boolean,
            val idBytes: ByteArray,
            val sizeBytes: ByteArray,
        )

        private fun readElementHeaderOrNull(): Header? {
            val first = src.read()
            if (first < 0) return null
            val idLen = vintLengthOf(first)
            val idBytes = ByteArray(idLen)
            idBytes[0] = first.toByte()
            for (k in 1 until idLen) idBytes[k] = readByteOrThrow().toByte()
            val id = idValue(idBytes)
            val sizeFirst = readByteOrThrow()
            val sizeLen = vintLengthOf(sizeFirst)
            val sizeBytes = ByteArray(sizeLen)
            sizeBytes[0] = sizeFirst.toByte()
            for (k in 1 until sizeLen) sizeBytes[k] = readByteOrThrow().toByte()
            val (value, _) = vintValue(sizeBytes, 0)
            val allOnes = (1L shl (7 * sizeLen)) - 1
            val unknown = value == allOnes
            return Header(id, if (unknown) -1L else value, unknown, idBytes, sizeBytes)
        }

        private fun readByteOrThrow(): Int = src.read().let { if (it < 0) throw EOFException("webm fixer: eof") else it }

        private fun readExactly(n: Long): ByteArray {
            require(n >= 0 && n <= Int.MAX_VALUE) { "webm fixer: bad length $n" }
            val out = ByteArray(n.toInt())
            var off = 0
            while (off < out.size) {
                val r = src.read(out, off, out.size - off)
                if (r < 0) throw EOFException("webm fixer: eof with ${out.size - off} bytes missing")
                off += r
            }
            return out
        }
    }

    private val UNKNOWN_SIZE_VINT = byteArrayOf(0x01, -1, -1, -1, -1, -1, -1, -1)

    private fun vintLengthOf(first: Int): Int {
        require(first != 0) { "webm fixer: invalid vint" }
        var mask = 0x80
        var len = 1
        while (first and mask == 0) { mask = mask ushr 1; len++ }
        return len
    }

    private fun vintLength(buf: ByteArray, at: Int): Int = vintLengthOf(buf[at].toInt() and 0xFF)

    /** Value of an EBML size vint (marker bits stripped) plus its byte length. */
    private fun vintValue(buf: ByteArray, at: Int): Pair<Long, Int> {
        val first = buf[at].toInt() and 0xFF
        val len = vintLengthOf(first)
        var value = 0L
        if (len == 8) {
            for (k in 1 until len) value = (value shl 8) or (buf[at + k].toLong() and 0xFFL)
        } else {
            value = (first and (0xFF shr len)).toLong()
            for (k in 1 until len) value = (value shl 8) or (buf[at + k].toLong() and 0xFFL)
        }
        return value to len
    }

    /** Element ID with its marker bits kept (EBML ids are read as unsigned vints). */
    private fun idValue(idBytes: ByteArray): Int {
        var v = 0
        for (b in idBytes) v = (v shl 8) or (b.toInt() and 0xFF)
        return v
    }

    /** Minimal EBML size vint for [value]; never uses the all-ones (unknown size) pattern. */
    internal fun sizeVint(value: Long): ByteArray {
        var len = 1
        while (len < 8 && value >= (1L shl (7 * len)) - 1) len++
        val out = ByteArray(len)
        var v = value
        for (k in len - 1 downTo 0) { out[k] = (v and 0xFF).toByte(); v = v ushr 8 }
        out[0] = (out[0].toInt() or (0x80 shr (len - 1))).toByte()
        return out
    }

    private fun beBytes(value: Long, width: Int): ByteArray {
        val out = ByteArray(width)
        var v = value
        for (k in width - 1 downTo 0) { out[k] = (v and 0xFF).toByte(); v = v ushr 8 }
        return out
    }
}
