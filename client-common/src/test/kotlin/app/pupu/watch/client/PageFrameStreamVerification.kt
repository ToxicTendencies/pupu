package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.playback.PageFrameInbox
import app.pupu.watch.core.playback.PageFramePump
import app.pupu.watch.core.playback.PageFrameResult
import app.pupu.watch.core.playback.PageFrameWire
import app.pupu.watch.core.playback.PageStreamMeta
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.playback.PlaybackSource
import app.pupu.watch.core.source.SourceState
import java.nio.file.Files
import java.util.Base64

/**
 * Web-source frame transport (master-spec §122, plan slice 2 in `docs/WEB-SOURCE-PLAN.md`):
 * the wire format, the owner's fps/ack policy, the viewer's reassembly — and the stream itself
 * between two real controllers whose "pages" are wired together by hand, so a fake owner hands
 * bytes over and the viewer stacks them back without any browser in the loop.
 */
fun main() {
    wireFormat()
    pumpPolicy()
    inboxReassembly()
    endToEnd()

    println("PAGE_FRAME_STREAM_OK")
}

private fun wireFormat() {
    val payload = ByteArray(1_000) { it.toByte() }
    val message = PageFrameWire.encode(seq = 65_535, flags = PageFrameWire.FLAG_CONTINUED, payload)
    check(message.size == PageFrameWire.HEADER_BYTES + payload.size) { "the header must be 8 bytes" }
    val chunk = requireNotNull(PageFrameWire.decode(message)) { "a well-formed message must decode" }
    check(chunk.seq == 65_535) { "the sequence must survive the round trip, was ${chunk.seq}" }
    check(chunk.flags == PageFrameWire.FLAG_CONTINUED) { "flags must survive the round trip" }
    check(chunk.payload.contentEquals(payload)) { "the payload must survive the round trip" }

    check(PageFrameWire.isNewer(0, 65_535)) { "the u16 sequence must wrap: 65535 → 0 is newer" }
    check(!PageFrameWire.isNewer(65_535, 0)) { "the wrap must be one-directional" }
    check(!PageFrameWire.isNewer(7, 7)) { "a sequence is not newer than itself" }

    check(PageFrameWire.decode(message.copyOf(4)) == null) { "a truncated header must be rejected" }
    check(PageFrameWire.decode(message.copyOf(message.size - 10)) == null) {
        "a payload shorter than the declared length must be rejected"
    }
    val wrongType = byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0)
    check(PageFrameWire.decode(wrongType) == null) { "a foreign message must not parse as a frame" }
    check(PageFrameWire.MAX_FRAGMENT_BYTES <= 128 * 1024) {
        "one message must stay inside the proven DataChannel window"
    }
}

private fun pumpPolicy() {
    val pump = PageFramePump(fps = 5) // 200 ms interval, 1500 ms ack timeout

    check(pump.claim(1_000) == null) { "without a viewer no frame may leave" }
    check(pump.viewerAttached()) { "the first viewer must start the capture" }
    check(!pump.viewerAttached()) { "a second viewer must not restart it" }

    check(pump.claim(1_000) == 0) { "the first frame takes sequence 0" }
    check(pump.claim(1_100) == null) { "an unacknowledged frame blocks the next one" }
    pump.ack(0)
    check(pump.claim(1_100) == null) { "fps still forbids a frame 100 ms after the last one" }
    check(pump.claim(1_200) == 1) { "once acked and aged, the next frame goes out" }

    pump.ack(0) // a late duplicate for an already-passed frame must be ignored
    check(pump.claim(1_450) == null) { "the outstanding frame is younger than the ack timeout" }
    check(pump.claim(2_701) == 2) { "an ack that never comes must not stall the stream forever" }

    pump.ack(1) // late ack for the abandoned frame: not the outstanding one, ignored
    check(pump.claim(2_850) == null) { "the new frame is still unacknowledged" }
    pump.ack(2)
    check(pump.claim(2_850) == null) { "fps forbids a frame 150 ms after the last one" }
    check(pump.claim(2_901) == 3) { "the stream keeps its pace" }

    check(!pump.viewerDetached()) { "one of two viewers leaving must keep the capture alive" }
    check(pump.viewerDetached()) { "the last viewer leaving must stop the capture" }
    check(pump.claim(4_000) == null) { "no viewer, no frame" }

    check(pump.viewerAttached())
    pump.channelClosed() // the channel died without page_off
    check(pump.viewers == 0) { "a dead channel must count as no viewers" }
    check(pump.claim(5_000) == null) { "frames must not be sent into a dead channel" }
}

private fun inboxReassembly() {
    val inbox = PageFrameInbox()
    val whole = ByteArray(200_000) { (it % 251).toByte() }
    val cut = PageFrameWire.MAX_FRAGMENT_BYTES

    val head = PageFrameWire.decode(
        PageFrameWire.encode(7, PageFrameWire.FLAG_CONTINUED, whole, 0, cut),
    )!!
    val tail = PageFrameWire.decode(
        PageFrameWire.encode(7, 0, whole, cut, whole.size - cut),
    )!!

    check(inbox.accept(head) is PageFrameResult.Partial) { "an unfinished frame must wait" }
    val delivered = inbox.accept(tail)
    check(delivered is PageFrameResult.Delivered) { "a finished frame must be delivered, was $delivered" }
    check(delivered.bytes.contentEquals(whole)) { "the fragments must stack back into the original bytes" }
    check(delivered.ackSeq == 7) { "the ack must name the delivered frame" }

    val late = inbox.accept(tail) // the owner re-sent a frame we already rendered
    check(late is PageFrameResult.Stale) { "a repeated frame must be dropped as stale, was $late" }
    check(late.ackSeq == 7) { "a dropped frame must still be acked" }

    val fresh = inbox.accept(
        PageFrameWire.decode(PageFrameWire.encode(8, 0, ByteArray(16) { it.toByte() }))!!,
    )
    check(fresh is PageFrameResult.Delivered) { "the next frame must render" }

    inbox.reset()
    val afterReset = inbox.accept(
        PageFrameWire.decode(PageFrameWire.encode(8, 0, ByteArray(16) { it.toByte() }))!!,
    )
    check(afterReset is PageFrameResult.Delivered) { "a reset inbox must start from a clean slate" }
}

/** Two controllers, their "pages" wired to each other: the whole stream without a browser. */
private fun endToEnd() {
    val ownerDir = Files.createTempDirectory("pupu-page-owner").toFile()
    val viewerDir = Files.createTempDirectory("pupu-page-viewer").toFile()
    val owner = RoomClientController(ownerDir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val viewer = RoomClientController(viewerDir, BackendEndpoints("ws://127.0.0.1:1/ws"))

    val ownerControl = mutableListOf<String>() // page_meta / page_state → the viewer
    val viewerControl = mutableListOf<String>() // page_on / page_off / page_ack → the owner
    val ownerFrames = mutableListOf<String>() // framed messages the owner put on the wire
    val viewerModes = mutableListOf<Boolean>()
    val viewerConnects = mutableListOf<String>()
    var pipeOpen = true // when false, the channel drops everything (dead-peer simulation)

    val rendered = mutableListOf<ByteArray>()
    viewer.onPageFrame = { rendered += it }

    owner.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun connect(toInstallationId: String, fileId: String, channel: String) = Unit
        override fun closeChannel(channel: String) {
            if (pipeOpen) viewer.onP2pPageMessage("""{"t":"closed"}""")
        }

        override fun frame(messageB64: String, channel: String) {
            ownerFrames += messageB64
            if (!pipeOpen) return
            // The viewer's page forwards the framed message to its host, header included.
            viewer.onP2pPageMessage(Json.stringify(mapOf("t" to "page_frame", "b64" to messageB64)))
        }

        override fun pageSend(json: String, channel: String) {
            ownerControl += json
            if (pipeOpen) viewer.onP2pPageMessage(json)
        }

        override fun pageMode(on: Boolean, channel: String) = Unit
    }

    viewer.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun frame(messageB64: String, channel: String) = Unit
        override fun pageMode(on: Boolean, channel: String) { viewerModes += on }

        override fun connect(toInstallationId: String, fileId: String, channel: String) {
            viewerConnects += "$toInstallationId/$fileId"
        }

        override fun closeChannel(channel: String) {
            if (pipeOpen) owner.onP2pPageMessage("""{"t":"closed"}""")
        }

        override fun pageSend(json: String, channel: String) {
            viewerControl += json
            owner.onP2pPageMessage(json)
        }
    }

    try {
        val source = pageSource()

        // 1. The viewer joins a PAGE source: peer towards the owner, page_on queued for the
        //    channel, and the owner answers with page_meta before any frame exists.
        viewer.startPageViewer(source)
        check(viewerModes == listOf(true)) { "the page must switch to frame parsing, was $viewerModes" }
        check(viewerConnects == listOf("i_owner/src-web")) {
            "the peer must open towards the page owner, was $viewerConnects"
        }
        check(viewerControl.any { it.contains("page_on") }) { "the viewer must ask for the stream" }
        check(owner.pageStreamActive()) { "page_on must arm the owner's capture" }
        check(viewer.pageStreamMeta == PageStreamMeta(1_280, 720, 5)) {
            "page_meta must reach the viewer before the first frame, was ${viewer.pageStreamMeta}"
        }

        // 2. A snapshot from the fake owner travels whole: 300 KB needs several fragments,
        //    the viewer stacks them and confirms the frame back to the owner.
        val jpeg = ByteArray(300 * 1024) { (it % 251).toByte() }
        check(owner.pageFrameReady(jpeg)) { "the first frame must go out" }
        check(ownerFrames.size == 3) { "300 KB must be cut into 3 messages, was ${ownerFrames.size}" }
        check(rendered.size == 1 && rendered[0].contentEquals(jpeg)) {
            "the viewer must render exactly the owner's bytes"
        }
        check(viewerControl.count { it.contains("page_ack") } == 1) { "the frame must be confirmed once" }

        // 3. The capture cannot outrun fps.
        check(!owner.pageFrameReady(jpeg)) { "a frame 0 ms after the last one must be dropped" }
        Thread.sleep(250)
        check(owner.pageFrameReady(jpeg)) { "the next frame may go out once fps allows" }
        rendered.clear()

        // 4. A lost confirmation blocks the next frame, until the ack timeout frees the stream.
        Thread.sleep(250)
        pipeOpen = false // the ack of the frame just sent never arrives
        check(owner.pageFrameReady(jpeg)) { "the frame goes out before the ack goes missing" }
        pipeOpen = true
        Thread.sleep(250)
        check(!owner.pageFrameReady(jpeg)) { "an unconfirmed frame must hold the stream" }
        Thread.sleep(1_400) // past PageFramePump.DEFAULT_ACK_TIMEOUT_MS since that frame
        check(owner.pageFrameReady(jpeg)) { "the timeout must release a stream with a lost ack" }

        // 5. A re-sent frame is dropped as pixels but still confirmed.
        val before = rendered.size
        val acksBefore = viewerControl.count { it.contains("page_ack") }
        viewer.onP2pPageMessage(Json.stringify(mapOf("t" to "page_frame", "b64" to ownerFrames.last())))
        check(rendered.size == before) { "a repeated frame must not render twice" }
        check(viewerControl.count { it.contains("page_ack") } == acksBefore + 1) {
            "a repeated frame must still be confirmed"
        }

        // 6. The owner publishes what it shows; a change bumps the navigation counter.
        owner.publishPageState("https://example.org/")
        owner.publishPageState("https://example.org/")
        owner.publishPageState("https://example.org/next")
        val states = ownerControl.filter { it.contains("page_state") }
        check(states.size == 2) { "page_state must be sent once per navigation, was $states" }
        check(states[0].contains("\"nav\":1") && states[1].contains("\"nav\":2")) {
            "the nav counter must grow, was $states"
        }
        check(viewer.pageViewerUrl == "https://example.org/next") { "the viewer must see the URL" }

        // 7. The owner learns the real capture geometry and re-announces it.
        owner.configurePageStream(640, 360, 10)
        check(viewer.pageStreamMeta == PageStreamMeta(640, 360, 10)) {
            "a reconfigured stream must re-announce itself, was ${viewer.pageStreamMeta}"
        }
        check(owner.pageStreamActive()) { "the capture must still be armed" }

        // 8. The channel dies under the viewer: the owner stops, the viewer reconnects on its
        //    own (bounded backoff) and the stream resumes without anyone touching the room.
        viewer.onP2pPageMessage("""{"t":"closed"}""")
        owner.onP2pPageMessage("""{"t":"closed"}""")
        check(!owner.pageStreamActive()) { "a dead channel must stop the owner's capture" }
        waitUntil(timeoutMs = 5_000) { viewerConnects.size >= 2 }
        waitUntil(timeoutMs = 5_000) { owner.pageStreamActive() }
        check(viewerConnects.last() == "i_owner/src-web") { "the reconnect must target the same source" }
        check(viewerModes.last()) { "the page must be put back into frame parsing" }

        // 9. Leaving the stream: page_off, file-window parsing back, channel closed — and the
        //    owner refuses further frames.
        Thread.sleep(250) // let fps allow one frame so the refusal below is the viewer's doing
        viewer.teardownPageViewer()
        check(viewerControl.any { it.contains("page_off") }) { "the owner must be told to stop" }
        check(viewerModes.last() == false) { "the page must parse file windows again" }
        check(!owner.pageStreamActive()) { "page_off must stop the owner's capture" }
        check(!owner.pageFrameReady(jpeg)) { "no viewer, no frames" }
        check(rendered.isNotEmpty()) { "the stream must have rendered something before the teardown" }
    } finally {
        runCatching { viewer.close() }
        runCatching { owner.close() }
        runCatching { ownerDir.deleteRecursively() }
        runCatching { viewerDir.deleteRecursively() }
    }
}

private fun pageSource() = PlaybackSource(
    id = SourceId("src-web"),
    url = "https://example.org/",
    title = "Сайт",
    ownerInstallationId = InstallationId("i_owner"),
    ownerNickname = "Owner",
    state = SourceState.ACTIVE,
    playing = true,
    positionMs = 0L,
    anchorAtMs = 0L,
    rate = 1.0,
    startedAtMs = 0L,
    render = PlaybackRender.PAGE,
)

private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(condition).getOrDefault(false)) return
        Thread.sleep(25)
    }
    error("Timed out waiting for condition")
}
