package app.pupu.watch.client

import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.playback.FileMediaSource
import app.pupu.watch.core.playback.MediaCache
import app.pupu.watch.core.playback.RemoteMediaSource
import java.io.File
import java.nio.file.Files
import java.util.Base64

/**
 * Routing of the page's `P:` messages: the player page knows nothing about transports, so every
 * decision — where a window goes, which sender a frame reaches — is made here.
 */
fun main() {
    val dir = Files.createTempDirectory("pupu-p2p-page").toFile()
    val controller = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val signals = mutableListOf<String>()
    val puts = mutableListOf<Pair<Long, ByteArray>>()
    val sink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) {
            signals += type
        }

        override fun put(off: Long, b64: String) {
            puts += off to Base64.getDecoder().decode(b64)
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
        val (off, body) = puts.first()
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
