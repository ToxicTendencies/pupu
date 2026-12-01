package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.playback.PageFrameWire
import app.pupu.watch.core.room.RoomLifecycle
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.ScreenShareInfo
import app.pupu.watch.core.source.SourceType
import java.nio.file.Files
import java.util.Base64

/**
 * Screen-share transport (master-spec §123, plan slice 1 of `docs/SCREEN-SHARE-PLAN.md`):
 * the 'screen' channel runs next to the media channel with its own pump and inbox, so a
 * share never disturbs an ongoing viewing. Two controllers are wired through fake pages —
 * a fake sharer hands bytes over and the viewer stacks them, exactly like the §122 probe,
 * but everything is tagged with its channel.
 */
fun main() {
    channelSeparation()
    snapshotDecisions()
    twoViewers()

    println("SCREEN_SHARE_STREAM_OK")
}

/** The whole stream between a sharer and a viewer, plus proof the channels stay apart. */
private fun channelSeparation() {
    val dir = Files.createTempDirectory("pupu-screen-share").toFile()
    val owner = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val viewer = RoomClientController(dir.resolve("viewer"), BackendEndpoints("ws://127.0.0.1:1/ws"))

    val ownerControl = mutableListOf<Pair<String, String>>() // channel to json
    val viewerControl = mutableListOf<Pair<String, String>>()
    val ownerFrames = mutableListOf<Pair<String, String>>() // channel to wire message
    val ownerClosed = mutableListOf<String>()
    val viewerModes = mutableListOf<Pair<Boolean, String>>()
    val viewerConnects = mutableListOf<String>()
    var pipeOpen = true

    val screenFrames = mutableListOf<ByteArray>()
    val mediaFrames = mutableListOf<ByteArray>()
    viewer.onScreenFrame = { screenFrames += it }
    viewer.onPageFrame = { mediaFrames += it }

    owner.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun connect(toInstallationId: String, fileId: String, channel: String) = Unit
        override fun closeChannel(channel: String) {
            ownerClosed += channel
            if (pipeOpen) viewer.onP2pPageMessage(Json.stringify(mapOf("t" to "closed", "ch" to channel)))
        }

        override fun frame(messageB64: String, channel: String) {
            ownerFrames += channel to messageB64
            if (!pipeOpen) return
            // The viewer's page forwards the framed message to its host with its channel.
            viewer.onP2pPageMessage(
                Json.stringify(mapOf("t" to "page_frame", "b64" to messageB64, "ch" to channel)),
            )
        }

        override fun pageSend(json: String, channel: String) {
            ownerControl += channel to json
            if (pipeOpen) {
                val tagged = Json.parseObject(json).toMutableMap()
                tagged["ch"] = channel
                viewer.onP2pPageMessage(Json.stringify(tagged))
            }
        }

        override fun pageMode(on: Boolean, channel: String) = Unit
    }

    viewer.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun frame(messageB64: String, channel: String) = Unit
        override fun pageMode(on: Boolean, channel: String) { viewerModes += on to channel }

        override fun connect(toInstallationId: String, fileId: String, channel: String) {
            viewerConnects += "$toInstallationId/$fileId@$channel"
        }

        override fun closeChannel(channel: String) {
            if (pipeOpen) owner.onP2pPageMessage(Json.stringify(mapOf("t" to "closed", "ch" to channel)))
        }

        override fun pageSend(json: String, channel: String) {
            viewerControl += channel to json
            val tagged = Json.parseObject(json).toMutableMap()
            tagged["ch"] = channel
            owner.onP2pPageMessage(Json.stringify(tagged))
        }
    }

    try {
        val share = ScreenShareInfo(
            id = "ss-1",
            sourceType = SourceType.FULL_SCREEN,
            sourceId = null,
            sharedByInstallationId = InstallationId("i_sharer"),
        )

        // 1. The viewer attaches to the screen channel: mode, peer and page_on all name it.
        viewer.startScreenViewer(share)
        check(viewerModes == listOf(true to P2P_CHANNEL_SCREEN)) {
            "the page must switch the screen channel to frame parsing, was $viewerModes"
        }
        check(viewerConnects == listOf("i_sharer/ss-1@screen")) {
            "the peer must open towards the sharer on the screen channel, was $viewerConnects"
        }
        check(viewerControl.any { it.first == P2P_CHANNEL_SCREEN && it.second.contains("page_on") }) {
            "the viewer must ask for the stream, was $viewerControl"
        }
        check(viewer.state().error == null) {
            "attaching without an internet session must not raise a transport error, was ${viewer.state().error}"
        }

        // 2. page_on on the screen channel arms the SHARER's screen pump — and only that one:
        //    the media pump (a web source of ours) must stay untouched.
        check(owner.screenFrameDue()) { "the screen pump must be armed by page_on" }
        check(!owner.pageFrameDue()) { "the media pump must not be armed by a screen page_on" }

        // 3. A screen frame travels end to end, tagged with its channel (150 KB → 2 fragments).
        val jpeg = ByteArray(150 * 1024) { (it % 251).toByte() }
        check(owner.screenFrameReady(jpeg)) { "the first screen frame must go out" }
        check(ownerFrames.size == 2 && ownerFrames.all { it.first == P2P_CHANNEL_SCREEN }) {
            "every fragment must leave on the screen channel, was $ownerFrames"
        }
        check(screenFrames.size == 1 && screenFrames[0].contentEquals(jpeg)) {
            "the viewer must stack the sharer's bytes"
        }
        check(mediaFrames.isEmpty()) { "a screen frame must not land in the media inbox" }
        check(viewerControl.any { it.first == P2P_CHANNEL_SCREEN && it.second.contains("page_ack") }) {
            "the frame must be confirmed on its own channel, was $viewerControl"
        }

        // 4. The fps gate applies to the screen pump too.
        check(!owner.screenFrameReady(jpeg)) { "a frame 0 ms after the last one must be dropped" }
        Thread.sleep(250)
        check(owner.screenFrameReady(jpeg)) { "the next frame may go out once fps allows" }

        // 5. A frame that arrives WITHOUT a channel tag still belongs to the media stream
        //    (older page builds) — the two inboxes never mix. Use a complete frame: a lone
        //    fragment of the screen frame would (correctly) wait for its continuation.
        val untagged = Base64.getEncoder().encodeToString(
            PageFrameWire.encode(7, 0, ByteArray(64) { it.toByte() }),
        )
        viewer.onP2pPageMessage(Json.stringify(mapOf("t" to "page_frame", "b64" to untagged)))
        check(mediaFrames.size == 1) { "an untagged frame must go to the media inbox" }
        check(screenFrames.size == 2) { "the screen inbox must keep only screen frames" }

        // 6. Stopping the share (snapshot-driven) tears the viewer down on its own channel.
        val roomWithoutShare = RoomState(
            id = RoomId("r1"),
            lifecycle = RoomLifecycle.ACTIVE,
            primaryOwnerInstallationId = InstallationId("i_owner"),
            createdAtMs = 0L,
        )
        viewer.onRoomScreenShareChanged(roomWithoutShare)
        check(viewerControl.any { it.first == P2P_CHANNEL_SCREEN && it.second.contains("page_off") }) {
            "the sharer must be told to stop, was $viewerControl"
        }
        check(viewerModes.last() == (false to P2P_CHANNEL_SCREEN)) {
            "the screen channel must parse file windows again, was $viewerModes"
        }
        check(viewerModes.all { it.second == P2P_CHANNEL_SCREEN }) {
            "the teardown must not touch the media channel, was $viewerModes"
        }
        check(!owner.screenFrameDue()) { "the sharer must stop producing screen frames" }
        check(!owner.screenFrameReady(jpeg)) { "no viewer, no screen frames" }

        // 7. A dead screen channel reconnects on its own (bounded backoff, same as §122).
        viewer.startScreenViewer(share)
        val connectsBefore = viewerConnects.size
        viewer.onP2pPageMessage(Json.stringify(mapOf("t" to "closed", "ch" to P2P_CHANNEL_SCREEN)))
        waitUntil(timeoutMs = 5_000) { viewerConnects.size > connectsBefore }
        check(viewerConnects.last().endsWith("@screen")) {
            "the reconnect must stay on the screen channel, was $viewerConnects"
        }
    } finally {
        runCatching { viewer.close() }
        runCatching { owner.close() }
        runCatching { dir.deleteRecursively() }
    }
}

/**
 * «Много зрителей» (§123 open question): one sharer, two viewers — both attach, ONE pump
 * slot produces ONE frame that reaches both, and one viewer's teardown leaves the other
 * listening. The page's own fan-out is proven by `scripts/page-p2p.test.mjs`; this covers
 * the Kotlin side: the idempotent attach sets and the shared gate. The pipes mimic the
 * page exactly — frames broadcast, `page_on/off` and `closed` stamped with the sender.
 */
private fun twoViewers() {
    val dir = Files.createTempDirectory("pupu-screen-two").toFile()
    val owner = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val v1 = RoomClientController(dir.resolve("v1"), BackendEndpoints("ws://127.0.0.1:1/ws"))
    val v2 = RoomClientController(dir.resolve("v2"), BackendEndpoints("ws://127.0.0.1:1/ws"))
    val viewers = listOf("i_v1" to v1, "i_v2" to v2)

    // The owner page's open peers: a viewer's connect adds one, its closeChannel drops it —
    // frames only go to peers whose connection is still up (§123 multi-peer).
    val openPeers = mutableSetOf<String>()

    val received1 = mutableListOf<ByteArray>()
    val received2 = mutableListOf<ByteArray>()
    v1.onScreenFrame = { received1 += it }
    v2.onScreenFrame = { received2 += it }

    owner.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun closeChannel(channel: String) = Unit
        override fun pageMode(on: Boolean, channel: String) = Unit

        override fun connect(toInstallationId: String, fileId: String, channel: String) = Unit

        // The page's fan-out: every frame reaches every OPEN viewer (§123 multi-peer).
        override fun frame(messageB64: String, channel: String) {
            if (channel != P2P_CHANNEL_SCREEN) return
            synchronized(openPeers) {
                for ((viewerId, viewer) in viewers) {
                    if (viewerId !in openPeers) continue
                    viewer.onP2pPageMessage(Json.stringify(mapOf("t" to "page_frame", "b64" to messageB64, "ch" to channel)))
                }
            }
        }

        override fun pageSend(json: String, channel: String) = Unit
    }

    for ((viewerId, viewer) in viewers) {
        viewer.p2pPageSink = object : P2pPageSink {
            override fun signal(type: String, payloadJson: String) = Unit
            override fun put(off: Long, b64: String, peer: String?) = Unit
            override fun want(off: Long, len: Int) = Unit
            override fun frame(messageB64: String, channel: String) = Unit
            override fun pageMode(on: Boolean, channel: String) = Unit

            override fun connect(toInstallationId: String, fileId: String, channel: String) {
                if (channel == P2P_CHANNEL_SCREEN) synchronized(openPeers) { openPeers += viewerId }
            }

            override fun closeChannel(channel: String) {
                if (channel == P2P_CHANNEL_SCREEN) synchronized(openPeers) { openPeers -= viewerId }
                // The page stamps the closed channel with its peer (§123 multi-peer).
                owner.onP2pPageMessage(Json.stringify(mapOf("t" to "closed", "ch" to channel, "peer" to viewerId)))
            }

            override fun pageSend(json: String, channel: String) {
                val tagged = Json.parseObject(json).toMutableMap()
                tagged["ch"] = channel
                tagged["peer"] = viewerId
                owner.onP2pPageMessage(Json.stringify(tagged))
            }
        }
    }

    try {
        val share = ScreenShareInfo(
            id = "ss-two",
            sourceType = SourceType.FULL_SCREEN,
            sourceId = null,
            sharedByInstallationId = InstallationId("i_sharer"),
        )
        v1.startScreenViewer(share)
        v2.startScreenViewer(share)
        waitUntil { owner.screenStreamActive() }

        // One gate slot, one frame, both viewers receive the identical bytes.
        check(owner.screenFrameDue()) { "both viewers must arm the gate" }
        val jpeg = ByteArray(64 * 1024) { (it % 251).toByte() }
        check(owner.screenFrameReady(jpeg)) { "the frame must go out" }
        waitUntil { received1.isNotEmpty() && received2.isNotEmpty() }
        check(received1[0].contentEquals(jpeg) && received2[0].contentEquals(jpeg)) {
            "each viewer must get the sharer's bytes"
        }

        // One viewer leaves (page_off + closed, both stamped with its peer): the other
        // keeps the gate open and keeps receiving.
        v1.teardownScreenViewer()
        check(owner.screenStreamActive()) { "one viewer's teardown must not silence the rest" }
        Thread.sleep(250)
        val second = ByteArray(64 * 1024) { ((it + 7) % 251).toByte() }
        check(owner.screenFrameReady(second)) { "the remaining viewer keeps the stream alive" }
        waitUntil { received2.size >= 2 }
        check(received2[1].contentEquals(second)) { "the second frame reaches the remaining viewer" }
        check(received1.size == 1) { "the departed viewer must not receive more frames" }

        v2.teardownScreenViewer()
        check(!owner.screenStreamActive()) { "the last viewer leaving must stop the stream" }
    } finally {
        runCatching { v1.close() }
        runCatching { v2.close() }
        runCatching { owner.close() }
        runCatching { dir.deleteRecursively() }
    }
}

/** The snapshot is the single source of truth: attach only for a foreign share, in internet rooms. */
private fun snapshotDecisions() {
    val dir = Files.createTempDirectory("pupu-screen-snapshot").toFile()
    val controller = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val opened = mutableListOf<String>()
    controller.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun connect(toInstallationId: String, fileId: String, channel: String) {
            opened += "$toInstallationId/$fileId@$channel"
        }

        override fun closeChannel(channel: String) = Unit
        override fun frame(messageB64: String, channel: String) = Unit
        override fun pageSend(json: String, channel: String) = Unit
        override fun pageMode(on: Boolean, channel: String) = Unit
    }
    try {
        val base = RoomState(
            id = RoomId("r2"),
            lifecycle = RoomLifecycle.ACTIVE,
            primaryOwnerInstallationId = InstallationId("i_owner"),
            createdAtMs = 0L,
        )
        // No room connection yet: even a foreign share must not open a channel (the p2p
        // signalling exists only in internet rooms).
        controller.onRoomScreenShareChanged(
            base.copy(
                screenShare = ScreenShareInfo("ss-9", SourceType.REGION, null, InstallationId("i_other")),
            ),
        )
        check(opened.isEmpty()) { "without an internet session no channel may open, was $opened" }

        // Sharing our own screen never makes us a viewer of it.
        controller.onRoomScreenShareChanged(
            base.copy(
                screenShare = ScreenShareInfo(
                    "ss-9",
                    SourceType.FULL_SCREEN,
                    null,
                    InstallationId(controller.identity.installationId.value),
                ),
            ),
        )
        check(opened.isEmpty()) { "the sharer must not attach as a viewer, was $opened" }
        check(controller.state().screenShareActive) { "the room snapshot must surface the share" }
    } finally {
        runCatching { controller.close() }
        runCatching { dir.deleteRecursively() }
    }
}

private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(condition).getOrDefault(false)) return
        Thread.sleep(25)
    }
    error("Timed out waiting for condition")
}
