package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.playback.FileMediaSource
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.MediaCache
import app.pupu.watch.core.playback.PlaybackSource
import app.pupu.watch.core.playback.RemoteMediaSource
import app.pupu.watch.core.source.SourceState
import java.io.File
import java.nio.file.Files
import java.util.Base64

/**
 * Routing of the page's `P:` messages and the viewer loop around them: the player page knows
 * nothing about transports, so every decision — where a window goes, which sender a frame
 * reaches, which URL the player opens — is made here.
 */
fun main() {
    val dir = Files.createTempDirectory("pupu-p2p-page").toFile()
    val controller = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val signals = mutableListOf<String>()
    val puts = mutableListOf<Triple<Long, ByteArray, String?>>()
    val wants = mutableListOf<Pair<Long, Int>>()
    val connects = mutableListOf<String>()
    val pageSends = mutableListOf<String>()
    var closed = 0
    val sink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) {
            signals += type
        }

        override fun put(off: Long, b64: String, peer: String?) {
            puts += Triple(off, Base64.getDecoder().decode(b64), peer)
        }

        override fun want(off: Long, len: Int) {
            wants += off to len
        }

        override fun connect(toInstallationId: String, fileId: String, channel: String) {
            connects += "$toInstallationId/$fileId"
        }

        override fun closeChannel(channel: String) {
            closed++
        }

        override fun frame(messageB64: String, channel: String) = Unit

        override fun pageSend(json: String, channel: String) {
            pageSends += json
        }

        override fun pageMode(on: Boolean, channel: String) = Unit
    }
    controller.p2pPageSink = sink

    try {
        // 1. A framed window from the owner lands in the viewer's cache.
        val cache = MediaCache(File(dir, "cache"), maxBytes = 1024L * 1024, chunkBytes = 64L * 1024)
        val window = "привет из канала".toByteArray(Charsets.UTF_8)
        controller.attachP2pViewer(
            RemoteMediaSource(window.size.toLong(), "video/mp4", cache, { _, _ -> }),
        )
        controller.onP2pPageMessage(
            """{"t":"deliver","off":0,"b64":"${Base64.getEncoder().encodeToString(window)}"}""",
        )
        check(cache.read(0, window.size.toLong())?.contentEquals(window) == true) {
            "a delivered window must be readable from the viewer cache"
        }

        // 2. A window the viewer asked for is read out of this device's own file and returned.
        val ownerFile = File(dir, "owner.mp4").apply { writeBytes(ByteArray(4096) { (it % 251).toByte() }) }
        controller.attachP2pOwner(FileMediaSource(ownerFile))
        controller.onP2pPageMessage("""{"t":"need","off":100,"len":64}""")
        waitUntil { puts.isNotEmpty() }
        val (off, body, _) = puts.first()
        check(off == 100L) { "the answer must carry the requested offset, was $off" }
        check(body.contentEquals(ByteArray(64) { ((100 + it) % 251).toByte() })) {
            "the answer must be the file bytes at that offset"
        }

        // 3. A window beyond the file yields nothing instead of an exception on the bridge thread.
        controller.onP2pPageMessage("""{"t":"need","off":999999,"len":64}""")
        Thread.sleep(200)
        check(puts.size == 1) { "an out-of-range read must not answer" }

        // 4. Signalling frames reach the room sender; with no internet session the honest
        //    transport error is reported rather than silence.
        controller.onP2pPageMessage("""{"t":"offer","toInstallationId":"i_target","sdp":"v=0"}""")
        waitUntil { !controller.state().error.isNullOrBlank() }
        check(controller.state().error!!.contains("интернет-комнате")) {
            "an offer with no internet session must say so, was ${controller.state().error}"
        }

        // 5. Room-relayed frames are pushed into the page unchanged.
        controller.p2pSignalHandler?.onSignal("candidate", "i_peer", mapOf("candidate" to mapOf("sdpMid" to "0")))
        check(signals.contains("candidate")) { "relayed signalling must reach the page sink" }

        // 6. Malformed and unknown messages are ignored, never thrown at the bridge.
        controller.onP2pPageMessage("not json at all")
        controller.onP2pPageMessage("""{"t":"somethingElse"}""")
        controller.onP2pPageMessage("""{"t":"deliver","off":0,"b64":"!!!"}""")
        check(signals.size == 1) { "junk must not produce page traffic" }

        // 7. Leaving the room drops both ends of the channel.
        controller.attachP2pViewer(null)
        controller.attachP2pOwner(null)
        controller.onP2pPageMessage("""{"t":"need","off":0,"len":16}""")
        Thread.sleep(200)
        check(puts.size == 1) { "an owner-less device must not answer window requests" }

        // 8. The URL the player opens: a published URL for everything but an internet room's
        //    local file, loopback for the viewer of one.
        val share = LocalFileShare(fileId = "file-9", name = "video.mp4", sizeBytes = 4096, mime = "video/mp4")
        val remoteSource = PlaybackSource(
            id = SourceId("src-9"),
            url = "http://192.168.1.5:49152/pupu-file/published",
            title = "video.mp4",
            ownerInstallationId = InstallationId("i_owner"),
            ownerNickname = "Owner",
            state = SourceState.ACTIVE,
            playing = true,
            positionMs = 0L,
            anchorAtMs = 0L,
            rate = 1.0,
            startedAtMs = 0L,
            localFile = share,
        )
        val ordinary = remoteSource.copy(localFile = null)
        check(controller.playableUrlFor(ordinary, ActiveTransport.INTERNET) == ordinary.url) {
            "a plain URL must be played as published"
        }
        check(controller.playableUrlFor(remoteSource, ActiveTransport.LAN_HOST) == remoteSource.url) {
            "LAN rooms keep the owner's direct URL"
        }
        controller.startP2pViewer(share, "i_owner")
        val loopback = controller.playableUrlFor(remoteSource, ActiveTransport.INTERNET)
        check(loopback.startsWith("http://127.0.0.1:") && loopback.contains("/pupu-file/")) {
            "an internet room's local file must play from this device's loopback server, was $loopback"
        }

        // 9. Reading through the viewer opens the peer exactly once and then only asks for
        //    windows; the bytes come back through the page's deliver message.
        val viewer = requireNotNull(controller.p2pViewer) { "the viewer source must be installed" }
        val fileBytes = ByteArray(4096) { (it % 251).toByte() }
        val readBack = arrayOfNulls<ByteArray>(1)
        val reader = Thread {
            readBack[0] = viewer.openStream(0).use { stream ->
                val buffer = ByteArray(fileBytes.size)
                var total = 0
                while (total < buffer.size) {
                    val n = stream.read(buffer, total, buffer.size - total)
                    if (n <= 0) break
                    total += n
                }
                buffer.copyOf(total)
            }
        }.apply { isDaemon = true; start() }

        waitUntil { wants.isNotEmpty() }
        val firstWant = wants.first()
        check(firstWant.first == 0L) { "the first window must start at 0, was $firstWant" }
        controller.onP2pPageMessage(
            """{"t":"deliver","off":0,"b64":"${Base64.getEncoder().encodeToString(fileBytes)}"}""",
        )
        reader.join(10_000)
        check(!reader.isAlive) { "the read must finish once the window arrives" }
        check(readBack[0]?.contentEquals(fileBytes) == true) { "the reader must get the owner's bytes" }

        waitUntil { connects.size >= 1 }
        check(connects.first() == "i_owner/file-9") { "the peer must open towards the file owner, was $connects" }
        Thread.sleep(200)
        check(connects.size == 1) { "the peer must be opened once per source, was $connects" }

        // 10. §123 multi-peer: two viewers on one channel — each installationId moves the
        //     pump exactly once (repeats and late `closed`s are no-ops) and a window request
        //     comes back to the viewer that asked for it.
        controller.attachP2pOwner(FileMediaSource(ownerFile))
        controller.onP2pPageMessage("""{"t":"page_on","ch":"media","peer":"i_v1"}""")
        check(controller.pageStreamActive()) { "the first viewer must start the stream" }
        val metasAfterFirst = pageSends.size
        check(metasAfterFirst >= 1) { "the first viewer must be announced page_meta" }
        controller.onP2pPageMessage("""{"t":"page_on","ch":"media","peer":"i_v1"}""")
        check(pageSends.size == metasAfterFirst) { "a repeated page_on must not re-announce" }
        controller.onP2pPageMessage("""{"t":"page_on","ch":"media","peer":"i_v2"}""")
        check(controller.pageStreamActive()) { "the second viewer must be attached too" }
        controller.onP2pPageMessage("""{"t":"page_off","ch":"media","peer":"i_v1"}""")
        controller.onP2pPageMessage("""{"t":"page_off","ch":"media","peer":"i_v1"}""")
        controller.onP2pPageMessage("""{"t":"closed","ch":"media","peer":"i_v1"}""")
        check(controller.pageStreamActive()) {
            "one viewer's teardown must not silence the others"
        }
        controller.onP2pPageMessage("""{"t":"closed","ch":"media","peer":"i_v2"}""")
        check(!controller.pageStreamActive()) { "the last viewer leaving must stop the stream" }

        controller.onP2pPageMessage("""{"t":"need","off":200,"len":32,"peer":"i_v1"}""")
        waitUntil { puts.size >= 2 }
        check(puts.last().third == "i_v1") {
            "the window answer must reach the viewer that asked, was ${puts.last().third}"
        }

        // 11. Leaving the room closes the channel and drops the viewer source.
        controller.close()
        check(closed >= 1) { "leaving must close the page channel" }
        check(controller.p2pViewer == null) { "leaving must drop the viewer source" }
    } finally {
        runCatching { controller.close() }
        runCatching { dir.deleteRecursively() }
    }

    println("CLIENT_P2P_PAGE_ROUTING_OK")
}

private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(condition).getOrDefault(false)) return
        Thread.sleep(25)
    }
    error("Timed out waiting for condition")
}
