package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.playback.PageFrameWire
import app.pupu.watch.core.room.PlaybackStreamInfo
import app.pupu.watch.core.room.PlaybackStreamSource
import app.pupu.watch.core.room.RoomLifecycle
import app.pupu.watch.core.room.RoomState
import java.nio.file.Files
import java.util.Base64

/**
 * §124 разрез 3 (мульти-памп владельца): every OWN stream keeps its own pump — viewer set,
 * fps gate and ack timeline — and frames onto its own `src:<sourceId>` channel. No browser
 * here: two capture loops run against two streams through the per-source API
 * (streamFrameDue/streamFrameReady), so the gates prove they are independent and the last
 * viewer unsubscribing stops exactly one of them. Section 10 adds the viewer side
 * (разрез 4): a watched stream's frames reassemble for its tile, an unwatched one's are
 * dropped.
 */
fun main() {
    val dir = Files.createTempDirectory("pupu-multi-pump").toFile()
    val controller = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))

    // channel → payload of every pageSend / framed message the owner produced
    val sent = mutableListOf<Pair<String, String>>()
    val framed = mutableListOf<Pair<String, String>>()
    controller.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun connect(toInstallationId: String, fileId: String, channel: String) = Unit
        override fun closeChannel(channel: String) = Unit
        override fun frame(messageB64: String, channel: String) { framed += channel to messageB64 }
        override fun pageSend(json: String, channel: String) { sent += channel to json }
        override fun pageMode(on: Boolean, channel: String) = Unit
    }

    val me = controller.identity.installationId
    val channelA = "src:mv-a"
    val channelB = "src:mv-b"

    fun metaCount(channel: String) = sent.count { it.first == channel && it.second.contains("page_meta") }
    fun framesOn(channel: String) = framed.count { it.first == channel }

    fun roomWith(vararg streams: Pair<String, InstallationId>) = RoomState(
        id = RoomId("r1"),
        lifecycle = RoomLifecycle.ACTIVE,
        primaryOwnerInstallationId = me,
        createdAtMs = 0L,
        playbackStreams = streams.associate { (sourceId, owner) ->
            sourceId to PlaybackStreamInfo(
                source = PlaybackStreamSource("https://example.com/$sourceId.mp4"),
                playing = true,
                positionMs = 0L,
                ownerInstallationId = owner,
            )
        },
    )

    try {
        // 1. The gate is configured BEFORE anyone watches: no viewer, no announcement.
        controller.configureStream("mv-a", 1_280, 720, 10)
        check(sent.isEmpty()) { "a configured stream with no viewers must announce nothing, was $sent" }
        check(!controller.streamActive("mv-a")) { "no viewer, no stream" }
        check(!controller.streamFrameDue("mv-a")) { "no viewer, nothing is due" }

        // 2. The first viewer of stream A arms ITS pump and gets page_meta on ITS channel
        //    with ITS configured values — and only that channel learns about it.
        controller.onP2pPageMessage("""{"t":"page_on","ch":"$channelA","peer":"i_v1"}""")
        check(controller.streamActive("mv-a")) { "the viewer must arm stream A" }
        check(!controller.streamActive("mv-b")) { "streams must not share a pump" }
        check(metaCount(channelA) == 1) { "the first viewer must be announced once, was $sent" }
        check(sent.first { it.first == channelA }.second.contains("\"fps\":10")) {
            "page_meta must carry this stream's fps, was ${sent.first { it.first == channelA }}"
        }
        check(controller.streamFrameIntervalMs("mv-a") == 100L) {
            "stream A must gate at its own 10 fps, was ${controller.streamFrameIntervalMs("mv-a")}"
        }

        // A snapshot that still holds OUR stream keeps its pump (reconcile must not eat it).
        controller.onRoomStreamsChanged(roomWith("mv-a" to me))
        check(controller.streamActive("mv-a")) { "a snapshot with our stream must keep its pump" }

        // 3. A frame goes out fragmented, on stream A's channel — and nowhere else.
        val jpeg = ByteArray(300 * 1024) { (it % 251).toByte() }
        check(controller.streamFrameReady("mv-a", jpeg)) { "the first frame must go out" }
        check(framesOn(channelA) == 3) { "300 KB must be cut into 3 messages on A, was ${framesOn(channelA)}" }
        check(framed.none { it.first != channelA }) {
            "A's bytes must not land in another channel, was ${framed.map { it.first }.distinct()}"
        }
        check(sent.none { it.first == "media" }) { "streams must never touch the main channel, was $sent" }

        // 4. The ack timeline of A: an unconfirmed frame blocks the next one even past fps;
        //    the ack releases it. (B is untouched by any of this — checked below.)
        Thread.sleep(150) // past A's 100 ms fps interval
        check(!controller.streamFrameReady("mv-a", jpeg)) { "an unconfirmed frame must hold stream A" }
        controller.onP2pPageMessage("""{"t":"page_ack","ch":"$channelA","seq":0}""")
        check(controller.streamFrameReady("mv-a", jpeg)) { "the ack must release stream A" }

        // 5. Stream B: its own gate (2 fps) and its own announcement — configured while it
        //    has no viewers, announced when the first one arrives.
        controller.configureStream("mv-b", 640, 360, 2)
        check(metaCount(channelB) == 0) { "a viewer-less stream must stay silent, was $sent" }
        check(controller.streamFrameIntervalMs("mv-b") == 500L) {
            "stream B must gate at its own 2 fps, was ${controller.streamFrameIntervalMs("mv-b")}"
        }
        controller.onP2pPageMessage("""{"t":"page_on","ch":"$channelB","peer":"i_v1"}""")
        check(controller.streamActive("mv-b")) { "the viewer must arm stream B" }
        check(metaCount(channelB) == 1) { "B must be announced on ITS channel, was $sent" }
        check(sent.first { it.first == channelB }.second.contains("\"w\":640")) {
            "B's page_meta must carry B's size, was ${sent.first { it.first == channelB }}"
        }

        // A holds an unconfirmed frame right now — B must claim anyway: separate pumps.
        check(controller.streamFrameReady("mv-b", jpeg)) { "B must claim while A is blocked" }
        check(framesOn(channelB) == 3) { "B's frame must land on B's channel, was ${framesOn(channelB)}" }
        controller.onP2pPageMessage("""{"t":"page_ack","ch":"$channelB","seq":0}""")

        // 6. Остановка по отписке всех зрителей: the last viewer of A leaves — A stops
        //    dead, B keeps flowing at its own pace.
        controller.onP2pPageMessage("""{"t":"page_off","ch":"$channelA","peer":"i_v1"}""")
        check(!controller.streamActive("mv-a")) { "the last viewer leaving must stop A" }
        check(!controller.streamFrameReady("mv-a", jpeg)) { "no viewer, no frames on A" }
        check(controller.streamActive("mv-b")) { "A's teardown must not touch B" }
        Thread.sleep(550) // past B's 500 ms fps interval and its outstanding ack
        check(controller.streamFrameReady("mv-b", jpeg)) { "B must keep flowing after A stopped" }

        // 7. The owner side of `closed`: one of two viewers dying keeps the stream alive,
        //    the last one stops it (page_off already did the clean version above).
        controller.onP2pPageMessage("""{"t":"page_on","ch":"$channelB","peer":"i_v2"}""")
        controller.onP2pPageMessage("""{"t":"closed","ch":"$channelB","peer":"i_v1"}""")
        check(controller.streamActive("mv-b")) { "one of two viewers leaving must keep B alive" }
        controller.onP2pPageMessage("""{"t":"closed","ch":"$channelB","peer":"i_v2"}""")
        check(!controller.streamActive("mv-b")) { "the last viewer's death must stop B" }

        // 8. Reconcile: a pump outlives its stream — or its ownership — only until the
        //    next snapshot.
        controller.onP2pPageMessage("""{"t":"page_on","ch":"$channelA","peer":"i_v3"}""")
        check(controller.streamActive("mv-a")) { "the rejoin must arm A again" }
        controller.onRoomStreamsChanged(roomWith("mv-b" to me))
        check(!controller.streamActive("mv-a")) { "a vanished stream must drop its pump" }
        controller.onP2pPageMessage("""{"t":"page_on","ch":"src:mv-x","peer":"i_v9"}""")
        check(controller.streamActive("mv-x")) { "a page_on must arm a pump until the snapshot says otherwise" }
        controller.onRoomStreamsChanged(roomWith("mv-x" to InstallationId("someone-else")))
        check(!controller.streamActive("mv-x")) {
            "a pump for a stream we do not own must not outlive the snapshot"
        }

        // 9. The boundary held throughout: everything the owner sent rode a `src:` channel.
        check(sent.all { it.first.startsWith("src:") }) {
            "every stream message must ride its dynamic channel, was ${sent.map { it.first }.distinct()}"
        }
        check(!controller.pageStreamActive()) {
            "the main page pump must never be touched by stream traffic"
        }

        // 10. §124 разрез 4 (viewer): a watched PAGE stream's frames reassemble on ITS inbox,
        //     ack rides ITS channel, and an unwatched stream's frame is dropped without one —
        //     this is what the tile draws.
        val streamFrames = mutableListOf<Pair<String, ByteArray>>()
        controller.onStreamFrame = { id, jpeg -> streamFrames += id to jpeg }
        fun wire(flags: Int, payload: ByteArray): String =
            Base64.getEncoder().encodeToString(PageFrameWire.encode(0, flags, payload))
        fun acksOn(channel: String) = sent.count { it.first == channel && it.second.contains("page_ack") }

        controller.watchStream("mv-f", "i_stream-owner")
        check(sent.any { it.first == "src:mv-f" && it.second.contains("page_on") }) {
            "watching must send page_on on the stream channel, was $sent"
        }

        val frameBytes = ByteArray(512) { (it % 251).toByte() }
        controller.onP2pPageMessage("""{"t":"page_frame","ch":"src:mv-f","b64":"${wire(0, frameBytes)}"}""")
        check(streamFrames.size == 1 && streamFrames[0].first == "mv-f" &&
            streamFrames[0].second.contentEquals(frameBytes)) {
            "the tile must receive exactly the owner's bytes, was ${streamFrames.map { it.first }}"
        }
        check(acksOn("src:mv-f") == 1) { "the frame must be acked on its own channel" }

        // A repeat is confirmed but never delivered twice.
        controller.onP2pPageMessage("""{"t":"page_frame","ch":"src:mv-f","b64":"${wire(0, frameBytes)}"}""")
        check(streamFrames.size == 1) { "a repeated frame must not deliver twice" }
        check(acksOn("src:mv-f") == 2) { "a repeated frame must still be acked" }

        // A fragment waits for its tail: no delivery, no ack.
        controller.onP2pPageMessage(
            """{"t":"page_frame","ch":"src:mv-f","b64":"${wire(PageFrameWire.FLAG_CONTINUED, ByteArray(100) { 1 })}"}""",
        )
        check(streamFrames.size == 1) { "a fragment must not deliver" }
        check(acksOn("src:mv-f") == 2) { "a fragment must not be acked" }

        // No inbox (never watched / already left) → the frame is dropped without an ack.
        controller.onP2pPageMessage("""{"t":"page_frame","ch":"src:mv-g","b64":"${wire(0, frameBytes)}"}""")
        check(streamFrames.size == 1 && acksOn("src:mv-g") == 0) {
            "an unwatched stream's frame must be dropped without an ack"
        }

        controller.unwatchStream("mv-f")
        controller.onP2pPageMessage("""{"t":"page_frame","ch":"src:mv-f","b64":"${wire(0, frameBytes)}"}""")
        check(streamFrames.size == 1 && acksOn("src:mv-f") == 2) {
            "a frame after unwatch must be dropped without an ack"
        }
        controller.onStreamFrame = null

        // 11. §41/§42 (разрез 7): the viewers' priorities tune THIS pump — the most
        //     demanding class wins, the ladder only ever REDUCES the configured base, and
        //     `page_meta` re-announces every move. A viewer without a priority (an old
        //     client) must keep the legacy full budget.
        controller.configureStream("mv-b", 640, 360, 10)
        check(controller.streamFps("mv-b") == 10) { "the configured base is what the ladder works from" }
        check(controller.streamScale("mv-b") == 1f) {
            "an unclassified stream keeps the legacy full size, was ${controller.streamScale("mv-b")}"
        }
        controller.onP2pPageMessage("""{"t":"page_on","ch":"$channelB","peer":"i_v1"}""")
        val metasBeforePriority = metaCount(channelB)

        // A viewer showing the source in a small tile right-sizes the wire at rest (§41)…
        controller.onP2pPageMessage("""{"t":"page_priority","ch":"$channelB","p":3,"peer":"i_v1"}""")
        check(controller.streamScale("mv-b") == TilePolicy.SMALL_SCALE) {
            "§41: every viewer sees it small → capture right-sized, was ${controller.streamScale("mv-b")}"
        }
        check(controller.streamFrameIntervalMs("mv-b") == 100L) { "§42: no load → the configured rate" }
        check(metaCount(channelB) == metasBeforePriority + 1) { "a class change re-announces, was $sent" }

        // …but a second viewer holding it in FOCUS wins: §41 serves the most demanding one.
        controller.onP2pPageMessage("""{"t":"page_on","ch":"$channelB","peer":"i_v2"}""")
        controller.onP2pPageMessage("""{"t":"page_priority","ch":"$channelB","p":1,"peer":"i_v2"}""")
        check(controller.streamScale("mv-b") == 1f) { "the focus viewer wins over the small one" }

        // That viewer leaves → the pump falls back to what the remaining viewers need.
        controller.onP2pPageMessage("""{"t":"page_off","ch":"$channelB","peer":"i_v2"}""")
        check(controller.streamScale("mv-b") == TilePolicy.SMALL_SCALE) {
            "losing the demanding viewer degrades to the rest"
        }

        // Loaded owner: §42.3 quality first, §42.4 fps second (relative to base 10 → 3),
        // the focus last — and its frames never go first (§45).
        controller.setStreamLoad(4)
        check(controller.streamScale("mv-b") == TilePolicy.REDUCED_SCALE) { "§42.3 quality of the second tier" }
        check(controller.streamFrameIntervalMs("mv-b") == 333L) {
            "§42.4 fps of the second tier (base 10 → 3), was ${controller.streamFrameIntervalMs("mv-b")}"
        }
        controller.onP2pPageMessage("""{"t":"page_priority","ch":"$channelB","p":1,"peer":"i_v1"}""")
        check(controller.streamScale("mv-b") == 1f && controller.streamFrameIntervalMs("mv-b") == 100L) {
            "§42.6: under the SAME load the focus keeps pixels and frames"
        }
        controller.setStreamLoad(6)
        check(controller.streamScale("mv-b") == TilePolicy.FOCUS_REDUCED_SCALE) { "§42.6: the focus's quality goes last" }
        check(controller.streamFrameIntervalMs("mv-b") == 100L) { "§45: frames matter more than pixels" }
        controller.setStreamLoad(0)
        check(controller.streamScale("mv-b") == 1f) { "the load lifting restores the full budget" }
        check(controller.streamFps("mv-b") == 10) { "the configured base must never drift" }
    } finally {
        runCatching { controller.close() }
        runCatching { dir.deleteRecursively() }
    }

    println("MULTI_STREAM_PUMP_OK")
}
