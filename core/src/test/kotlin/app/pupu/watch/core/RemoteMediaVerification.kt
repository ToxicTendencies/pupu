package app.pupu.watch.core

import app.pupu.watch.core.playback.MediaCache
import app.pupu.watch.core.playback.RemoteMediaSource
import java.io.File
import java.io.IOException

/**
 * §121/§56/§143 for the viewer side of a shared local file: the bytes come from the owner on
 * demand, land in a size-capped cache and are served back through the same `MediaSource`
 * interface the owner itself uses.
 */
fun main() {
    val remote = ByteArray(3 * 1024 * 1024 + 137) { ((it * 31) % 251).toByte() }
    val root = File(System.getProperty("java.io.tmpdir"), "pupu-remote-media-${System.nanoTime()}")
    root.deleteOnExit()

    // 1. Sequential read of a file far larger than the cache: every window is fetched on demand
    //    and the cache evicts as it fills, so this exercises §56 eviction together with streaming.
    val cache = MediaCache(root, maxBytes = 512L * 1024, chunkBytes = 64L * 1024)
    var requests = 0L
    lateinit var source: RemoteMediaSource
    source = RemoteMediaSource(
        length = remote.size.toLong(),
        contentType = "video/mp4",
        cache = cache,
        requestRange = { offset, length ->
            requests++
            val from = offset.toInt()
            val to = minOf(from + length.toInt(), remote.size)
            source.deliver(offset, remote.copyOfRange(from, to))
        },
        fetchTimeoutMs = 5_000,
    )

    val streamed = source.openStream(0).use { it.readBytes() }
    check(streamed.contentEquals(remote)) { "streamed bytes must match the owner's file" }
    check(requests > 0) { "the viewer must actually ask the owner for the bytes" }
    check(cache.sizeBytes() <= 512L * 1024) {
        "cache must respect its ${cache.sizeBytes()} byte limit (512 KB configured)"
    }

    // 2. §54 seek: a window far ahead is fetched and served correctly, not the whole prefix.
    val before = requests
    val window = source.openStream(1_500_000L).use { stream ->
        val buffer = ByteArray(4096)
        val read = stream.read(buffer)
        buffer.copyOf(read)
    }
    check(window.contentEquals(remote.copyOfRange(1_500_000, 1_500_000 + window.size))) {
        "seek window must match the owner's file at that offset"
    }
    check(requests > before) { "a seek past the cache must request new bytes" }

    // 3. End of stream: reading past the last byte stops instead of looping or over-reading.
    source.openStream(remote.size.toLong() - 1).use { stream ->
        check(stream.read() >= 0) { "the last byte must be readable" }
        check(stream.read() == -1) { "reading past the end must return -1" }
    }

    // 4. Missing ranges are reported as chunk windows on a fresh cache.
    val probeDir = File(System.getProperty("java.io.tmpdir"), "pupu-remote-probe-${System.nanoTime()}")
    probeDir.deleteOnExit()
    val probe = MediaCache(probeDir, maxBytes = 1024L * 1024, chunkBytes = 64L * 1024)
    val firstMiss = probe.missingRange(0, 100)
    check(firstMiss?.first == 0L && firstMiss.second in 1..64L * 1024) {
        "first miss must start at the window start and stay inside one chunk, was $firstMiss"
    }
    probe.write(0, ByteArray(64 * 1024))
    check(probe.read(0, 100) != null) { "written bytes must be readable" }
    check(probe.missingRange(0, 100) == null) { "a covered window has no misses" }
    check(probe.missingRange(64L * 1024, 10) == (64L * 1024 to 10L)) { "next miss starts at the next chunk" }

    // 5. The owner can answer late: the reader waits for the window instead of failing.
    val slowDir = File(System.getProperty("java.io.tmpdir"), "pupu-remote-slow-${System.nanoTime()}")
    slowDir.deleteOnExit()
    val slowCache = MediaCache(slowDir, maxBytes = 1024L * 1024, chunkBytes = 64L * 1024)
    lateinit var slow: RemoteMediaSource
    slow = RemoteMediaSource(
        length = remote.size.toLong(),
        contentType = "video/mp4",
        cache = slowCache,
        requestRange = { offset, length ->
            Thread {
                val from = offset.toInt()
                val to = minOf(from + length.toInt(), remote.size)
                Thread.sleep(150)
                slow.deliver(offset, remote.copyOfRange(from, to))
            }.apply { isDaemon = true; start() }
        },
        fetchTimeoutMs = 5_000,
    )
    val late = slow.openStream(0).use { stream ->
        val buffer = ByteArray(1024)
        val read = stream.read(buffer)
        buffer.copyOf(read)
    }
    check(late.contentEquals(remote.copyOfRange(0, late.size))) { "late delivery must still be correct" }

    // 6. An owner that never answers must fail with an honest error, not hang forever.
    val deadDir = File(System.getProperty("java.io.tmpdir"), "pupu-remote-dead-${System.nanoTime()}")
    deadDir.deleteOnExit()
    val deadCache = MediaCache(deadDir, maxBytes = 1024L * 1024, chunkBytes = 64L * 1024)
    val dead = RemoteMediaSource(
        length = remote.size.toLong(),
        contentType = "video/mp4",
        cache = deadCache,
        requestRange = { _, _ -> },
        fetchTimeoutMs = 300,
    )
    val failure = runCatching { dead.openStream(0).use { it.readBytes() } }.exceptionOrNull()
    check(failure is IOException) { "a silent owner must surface an IOException, was $failure" }

    // 7. Leaving the room clears everything (§56).
    cache.clear()
    check(cache.sizeBytes() == 0L) { "clear() must drop the whole cache" }

    println("REMOTE_MEDIA_OK")
}
