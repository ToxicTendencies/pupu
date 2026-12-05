package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.playback.FileMediaSource
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.MediaCache
import app.pupu.watch.core.playback.PlaybackSource
import app.pupu.watch.core.playback.RemoteMediaSource
import app.pupu.watch.core.room.PlaybackStreamInfo
import app.pupu.watch.core.room.PlaybackStreamSource
import app.pupu.watch.core.room.RoomLifecycle
import app.pupu.watch.core.room.RoomState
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
    // §124 (разрез 2): what the dynamic `src:` channels were told — the fixed channels
    // keep their own lists above, so the two can never be confused in an assertion.
    val streamLog = mutableListOf<String>()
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
            if (channel.startsWith(P2P_CHANNEL_STREAM_PREFIX)) streamLog += "connect:$toInstallationId/$fileId@$channel"
        }

        override fun closeChannel(channel: String) {
            closed++
            if (channel.startsWith(P2P_CHANNEL_STREAM_PREFIX)) streamLog += "close@$channel"
        }

        override fun frame(messageB64: String, channel: String) = Unit

        override fun pageSend(json: String, channel: String) {
            pageSends += json
            if (channel.startsWith(P2P_CHANNEL_STREAM_PREFIX)) streamLog += "send:$json@$channel"
        }

        override fun pageMode(on: Boolean, channel: String) {
            if (channel.startsWith(P2P_CHANNEL_STREAM_PREFIX)) streamLog += "mode:$on@$channel"
        }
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

        // 11. §124 (разрез 2): a stream subscription rides its own dynamic `src:<sourceId>`
        //     channel — joined once, left independently, and never mixed into the main page.
        controller.watchStream("mv-1", "i_stream-owner")
        check(streamLog.contains("mode:true@${P2P_CHANNEL_STREAM_PREFIX}mv-1")) {
            "the stream channel must switch to page mode, was $streamLog"
        }
        check(streamLog.contains("connect:i_stream-owner/mv-1@${P2P_CHANNEL_STREAM_PREFIX}mv-1")) {
            "the peer must open on the stream's own channel, was $streamLog"
        }
        check(streamLog.contains("""send:{"t":"page_on"}@${P2P_CHANNEL_STREAM_PREFIX}mv-1""")) {
            "page_on must go out on the stream channel, was $streamLog"
        }
        val logAfterFirstWatch = streamLog.size
        controller.watchStream("mv-1", "i_stream-owner")
        check(streamLog.size == logAfterFirstWatch) { "a repeated watch must not re-open the channel" }

        controller.watchStream("mv-2", "i_stream-owner")
        check(streamLog.contains("connect:i_stream-owner/mv-2@${P2P_CHANNEL_STREAM_PREFIX}mv-2")) {
            "a second stream must get its own channel, was $streamLog"
        }

        // Our own stream is never a "view".
        controller.watchStream("mv-own", controller.identity.installationId.value)
        check(streamLog.none { it.contains("mv-own") }) {
            "our own stream must not be watched, was $streamLog"
        }

        // Isolation: a page_on on a stream channel must NOT move the main page pump —
        // section 10 left it stopped, and a stream viewer is not a main-page viewer.
        controller.onP2pPageMessage("""{"t":"page_on","ch":"${P2P_CHANNEL_STREAM_PREFIX}mv-1","peer":"i_v9"}""")
        check(!controller.pageStreamActive()) {
            "a stream viewer must not start the main page pump"
        }

        // A dead stream channel rejoins on its own (bounded backoff, same as §122/§123).
        val logBeforeRejoin = streamLog.size
        controller.onP2pPageMessage("""{"t":"closed","ch":"${P2P_CHANNEL_STREAM_PREFIX}mv-1"}""")
        waitUntil(timeoutMs = 5_000) { streamLog.size > logBeforeRejoin }
        check(streamLog.drop(logBeforeRejoin).any { it.startsWith("connect:i_stream-owner/mv-1@") }) {
            "the rejoin must stay on the same stream channel, was $streamLog"
        }

        // Leaving ONE stream leaves the others: unwatch mv-2 while mv-1 stays watched.
        controller.unwatchStream("mv-2")
        check(streamLog.contains("""send:{"t":"page_off"}@${P2P_CHANNEL_STREAM_PREFIX}mv-2""")) {
            "the owner must be told to stop, was $streamLog"
        }
        check(streamLog.contains("mode:false@${P2P_CHANNEL_STREAM_PREFIX}mv-2")) {
            "the stream channel must parse page frames again, was $streamLog"
        }
        check(streamLog.contains("close@${P2P_CHANNEL_STREAM_PREFIX}mv-2")) {
            "the stream channel must be closed, was $streamLog"
        }
        check(streamLog.none { (it.contains("page_off") || it.startsWith("close")) && it.contains("mv-1") }) {
            "leaving stream 2 must not touch stream 1, was $streamLog"
        }
        val logAfterUnwatch = streamLog.size
        Thread.sleep(1_300) // the cancelled rejoin timer of mv-2 must never fire
        check(streamLog.size == logAfterUnwatch) {
            "an unwatched stream must not reconnect, was $streamLog"
        }

        // The snapshot drops watches for streams that left the room — and only those.
        val roomWithStreams = RoomState(
            id = RoomId("r1"),
            lifecycle = RoomLifecycle.ACTIVE,
            primaryOwnerInstallationId = InstallationId("i_owner"),
            createdAtMs = 0L,
            playbackStreams = mapOf(
                "mv-1" to PlaybackStreamInfo(
                    source = PlaybackStreamSource("https://example.com/a.mp4"),
                    playing = true,
                    positionMs = 0L,
                    ownerInstallationId = InstallationId("i_stream-owner"),
                ),
            ),
        )
        controller.onRoomStreamsChanged(roomWithStreams)
        check(streamLog.none { it.contains("mv-1") && (it.contains("page_off") || it.startsWith("close")) }) {
            "a stream still in the snapshot must stay watched, was $streamLog"
        }
        controller.onRoomStreamsChanged(roomWithStreams.copy(playbackStreams = emptyMap()))
        check(streamLog.contains("""send:{"t":"page_off"}@${P2P_CHANNEL_STREAM_PREFIX}mv-1""")) {
            "a vanished stream must be left, was $streamLog"
        }
        check(streamLog.contains("close@${P2P_CHANNEL_STREAM_PREFIX}mv-1")) {
            "a vanished stream's channel must be closed, was $streamLog"
        }

        // 12. §41 (разрез 7): a class is announced on the stream's OWN channel, only for
        //     streams we actually watch, clamped to the wire's 1..3 — and re-announced on
        //     every (re)join, so the owner never wakes up to an unclassified stream.
        controller.watchStream("mv-3", "i_stream-owner")
        val priorityChannel = "${P2P_CHANNEL_STREAM_PREFIX}mv-3"
        val logBeforePriority = streamLog.size
        controller.setStreamPriorities(mapOf("mv-3" to 1, "mv-unknown" to 2))
        check(
            streamLog.drop(logBeforePriority) ==
                listOf("""send:{"t":"page_priority","p":1}@$priorityChannel"""),
        ) {
            "priority rides the watched stream's channel and only that, was $streamLog"
        }
        // An unchanged class says nothing; an out-of-range one clamps to the wire.
        controller.setStreamPriorities(mapOf("mv-3" to 1))
        check(streamLog.size == logBeforePriority + 1) { "no class change → no chatter, was $streamLog" }
        controller.setStreamPriorities(mapOf("mv-3" to 9))
        check(streamLog.last() == """send:{"t":"page_priority","p":3}@$priorityChannel""") {
            "the wire carries 1..3 only, was ${streamLog.last()}"
        }

        // A dead channel rejoins WITH its class (watchStream re-sends it after page_on).
        val logAtRejoin = streamLog.size
        controller.onP2pPageMessage("""{"t":"closed","ch":"$priorityChannel"}""")
        waitUntil(timeoutMs = 5_000) { streamLog.size > logAtRejoin }
        waitUntil(timeoutMs = 5_000) {
            streamLog.drop(logAtRejoin).any { it.contains("page_priority") }
        }
        val rejoinTail = streamLog.drop(logAtRejoin)
        val onPage = rejoinTail.indexOfFirst { it.contains("""{"t":"page_on"}""") }
        val priorityPage = rejoinTail.indexOfFirst { it.contains("page_priority") }
        check(onPage >= 0 && priorityPage > onPage) {
            "the rejoin must announce page_on first, then the class, was $rejoinTail"
        }

        // 13. Leaving the room closes the channel and drops the viewer source.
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
