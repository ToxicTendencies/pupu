package app.pupu.watch.core.playback

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Chunked, size-capped local cache for a file that is being streamed straight from another
 * participant (master-spec §56: ~512 MB on Windows, ~256 MB on Android, oldest parts dropped
 * first, everything cleared when the room is left).
 *
 * Chunks are plain files under [root]; the index is the file name, so a partially filled window
 * is simply a set of missing files. Nothing here knows about the room or the network.
 */
class MediaCache(
    private val root: File,
    private val maxBytes: Long,
    private val chunkBytes: Long = DEFAULT_CHUNK_BYTES,
) : Closeable {
    init {
        require(chunkBytes > 0) { "chunkBytes must be positive" }
        require(maxBytes >= chunkBytes) { "maxBytes must fit at least one chunk" }
    }

    private val lock = Any()
    private var stamp = 0L

    /**
     * Running total kept in memory: without it every single write would have to list and stat the
     * whole chunk directory, and a full 512 MB cache is ~2000 files — that turns each frame into
     * thousands of syscalls.
     */
    private var totalBytes = 0L

    val directory: File get() = root

    /** Total bytes currently on disk. */
    fun sizeBytes(): Long = synchronized(lock) { totalBytes }

    /** All bytes of `[offset, offset+length)` are cached, or null. */
    fun read(offset: Long, length: Long): ByteArray? = synchronized(lock) {
        if (length <= 0 || length > Int.MAX_VALUE) return null
        val first = chunkIndex(offset)
        val last = chunkIndex(offset + length - 1)
        for (index in first..last) if (!chunkFile(index).isFile) return null
        val out = ByteArray(length.toInt())
        var written = 0
        for (index in first..last) {
            val bytes = chunkFile(index).readBytes()
            val from = if (index == first) (offset - index * chunkBytes).toInt() else 0
            if (from >= bytes.size) return null
            val take = minOf(bytes.size - from, out.size - written)
            System.arraycopy(bytes, from, out, written, take)
            written += take
        }
        if (written == out.size) out else null
    }

    /** First byte of `[offset, offset+length)` that is not cached, as a `(start, length)` pair. */
    fun missingRange(offset: Long, length: Long): Pair<Long, Long>? = synchronized(lock) {
        if (length <= 0) return null
        val end = offset + length
        var cursor = offset
        while (cursor < end) {
            val index = chunkIndex(cursor)
            if (!chunkFile(index).isFile) {
                val chunkStart = index * chunkBytes
                val start = maxOf(cursor, chunkStart)
                val stop = minOf(end, chunkStart + chunkBytes)
                return start to (stop - start)
            }
            cursor = minOf(end, (index + 1) * chunkBytes)
        }
        null
    }

    /** Stores [data] at [offset], then drops the oldest chunks until the cache fits again. */
    fun write(offset: Long, data: ByteArray) {
        if (data.isEmpty()) return
        synchronized(lock) {
            root.mkdirs()
            var position = offset
            var source = 0
            while (source < data.size) {
                val index = chunkIndex(position)
                val into = (position - index * chunkBytes).toInt()
                val take = minOf(data.size - source, chunkBytes.toInt() - into)
                val file = chunkFile(index)
                val existing = if (file.isFile) file.readBytes() else ByteArray(0)
                val merged = existing.copyOf(maxOf(existing.size, into + take))
                System.arraycopy(data, source, merged, into, take)
                totalBytes += merged.size - existing.size
                file.writeBytes(merged)
                // Strictly increasing stamps: without them several chunks written in the same
                // millisecond would tie, and LRU could evict the window we are reading right now.
                stamp = maxOf(System.currentTimeMillis(), stamp + 1)
                file.setLastModified(stamp)
                position += take
                source += take
            }
            trimLocked()
        }
    }

    /** Drops everything (spec §56: the cache is cleared when the room is left). */
    fun clear() {
        synchronized(lock) {
            files().forEach { runCatching { it.delete() } }
            totalBytes = 0
        }
    }

    override fun close() = clear()

    private fun files(): List<File> = root.listFiles()?.filter { it.isFile } ?: emptyList()

    private fun chunkIndex(offset: Long): Long = offset / chunkBytes

    private fun chunkFile(index: Long): File = File(root, "$index.part")

    /** Only walks the directory once the in-memory total says the cache is over its budget. */
    private fun trimLocked() {
        if (totalBytes <= maxBytes) return
        for (file in files().sortedBy { it.lastModified() }) {
            if (totalBytes <= maxBytes) break
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) totalBytes -= size
        }
    }

    companion object {
        const val DEFAULT_CHUNK_BYTES = 256L * 1024
    }
}

/**
 * A file whose bytes come from another participant on demand: [openStream] serves whatever the
 * cache already holds and asks the owner for the rest through [requestRange], blocking until the
 * requested window arrives. It implements the same [MediaSource] the owner serves its own file
 * from, so the playback side (loopback `LocalMediaServer` → JavaFX/ExoPlayer) does not change.
 */
class RemoteMediaSource(
    override val length: Long,
    override val contentType: String,
    private val cache: MediaCache,
    private val requestRange: (offset: Long, length: Long) -> Unit,
    private val fetchTimeoutMs: Long = FETCH_TIMEOUT_MS,
) : MediaSource {

    private val arrivalLock = ReentrantLock()
    private val arrival = arrivalLock.newCondition()

    /** Lets the reader tell "an answer arrived" from "the owner is silent". */
    private val deliveredCount = java.util.concurrent.atomic.AtomicLong()

    /** Called by the transport when a requested window arrives from the owner. */
    fun deliver(offset: Long, data: ByteArray) {
        cache.write(offset, data)
        deliveredCount.incrementAndGet()
        arrivalLock.lock()
        try {
            arrival.signalAll()
        } finally {
            arrivalLock.unlock()
        }
    }

    override fun openStream(offset: Long): InputStream {
        require(offset in 0..length) { "offset out of range" }
        return object : InputStream() {
            private var position = offset

            override fun read(): Int {
                val single = ByteArray(1)
                return read(single, 0, 1).let { if (it <= 0) -1 else single[0].toInt() and 0xFF }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (position >= length) return -1
                val want = minOf(len.toLong(), length - position, COPY_BUFFER_BYTES).toInt()
                val window = requireWindow(position, want)
                System.arraycopy(window, 0, b, off, window.size)
                position += window.size
                return window.size
            }
        }
    }

    private fun requireWindow(offset: Long, want: Int): ByteArray {
        val deadline = System.currentTimeMillis() + fetchTimeoutMs
        var requestedAt = 0L
        var seenDeliveries = deliveredCount.get()
        while (true) {
            // Deadline first: the "missing range" hint can disagree with a short chunk file, and
            // that path must still terminate instead of spinning until the owner answers.
            if (System.currentTimeMillis() >= deadline) {
                throw IOException("Не удалось получить часть файла от владельца источника")
            }
            cache.read(offset, want.toLong())?.let { return it }
            // A null hint with a failed read means a short/torn chunk: re-request the window,
            // the owner's answer rewrites it whole.
            val missing = cache.missingRange(offset, want.toLong()) ?: (offset to want.toLong())
            // Ask again straight away while answers keep arriving. A fixed interval would cap the
            // stream at one window per tick — 64 KB per 100 ms is a slideshow, not video.
            val progressed = deliveredCount.get() != seenDeliveries
            val now = System.currentTimeMillis()
            if (progressed || now - requestedAt >= MIN_REQUEST_INTERVAL_MS) {
                val before = deliveredCount.get()
                requestedAt = now
                runCatching { requestRange(missing.first, missing.second) }
                seenDeliveries = before
            }
            arrivalLock.lock()
            try {
                arrival.await(50, TimeUnit.MILLISECONDS)
            } finally {
                arrivalLock.unlock()
            }
        }
    }

    override fun close() = Unit

    companion object {
        const val FETCH_TIMEOUT_MS = 15_000L
        private const val COPY_BUFFER_BYTES = 128L * 1024

        /** Floor between two requests when the owner is silent, so a dead channel cannot spin. */
        private const val MIN_REQUEST_INTERVAL_MS = 50L
    }
}
