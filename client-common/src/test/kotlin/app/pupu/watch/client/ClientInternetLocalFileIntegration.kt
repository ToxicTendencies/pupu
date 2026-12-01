package app.pupu.watch.client

import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.playback.FileMediaSource
import app.pupu.watch.core.room.RoomSettings
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/**
 * §121 end to end over a real backend, two controllers: the owner shares a file from its own
 * disk, the guest learns about it, opens the direct channel towards the owner and gets its
 * playback URL pointing at its own loopback server. WebRTC itself lives in the player page and
 * is covered by the page probe; what is verified here is everything around it.
 */
fun main(args: Array<String>) {
    val endpoint = requireNotNull(args.firstOrNull()) { "WebSocket endpoint argument required" }
    val ownerDir = Files.createTempDirectory("pupu-ilf-owner").toFile()
    val guestDir = Files.createTempDirectory("pupu-ilf-guest").toFile()
    val owner = RoomClientController(ownerDir, BackendEndpoints(endpoint))
    val guest = RoomClientController(guestDir, BackendEndpoints(endpoint))
    val ownerSignals = mutableListOf<String>()
    val guestConnects = mutableListOf<String>()

    owner.p2pPageSink = recordingSink(ownerSignals, mutableListOf())
    guest.p2pPageSink = recordingSink(mutableListOf(), guestConnects)

    try {
        owner.createInternetRoom(RoomSettings(name = "internet local file"))
        waitUntil(8_000) { owner.state().room != null }

        // The owner shares a file from its disk BEFORE the guest joins: the guest's join-time
        // playback_state then arrives while its transport is still NONE, which is exactly the
        // ordering that used to leave the viewer side un-built.
        val file = File(ownerDir, "video.mp4").apply { writeBytes(ByteArray(204_000) { (it % 251).toByte() }) }
        owner.startLocalFilePlayback(FileMediaSource(file), "video.mp4", "video/mp4")
        waitUntil(8_000) { owner.state().playback?.source?.localFile != null }

        val room = requireNotNull(owner.state().room)
        guest.joinRoom(RoomLocator.displayCode(room.id))
        waitUntil(8_000) { guest.state().room?.participants?.size == 2 }
        waitUntil(8_000) { owner.state().room?.participants?.size == 2 }

        // The guest must see the descriptor and build its viewer side from it.
        waitUntil(8_000) { guest.state().playback?.source?.localFile != null }
        val published = requireNotNull(guest.state().playback?.source)
        check(published.localFile?.fileId?.isNotEmpty() == true) { "the descriptor must reach the guest" }
        waitUntil(8_000) { guest.p2pViewer != null }

        // Both sides play from their own loopback server, never from the owner's LAN address.
        val guestUrl = guest.playableUrl(published)
        check(guestUrl.startsWith("http://127.0.0.1:") && guestUrl.contains("/pupu-file/")) {
            "the guest must play from its own loopback server, was $guestUrl"
        }
        val ownerUrl = owner.playableUrl(requireNotNull(owner.state().playback?.source))
        check(ownerUrl.startsWith("http://127.0.0.1:")) {
            "the owner must play its own file from loopback, was $ownerUrl"
        }

        // The owner's loopback URL really serves the file, byte for byte.
        val served = httpGet(ownerUrl)
        check(served.status == 200) { "the owner's loopback URL must serve the file, was ${served.status}" }
        check(served.body.contentEquals(file.readBytes())) { "the served bytes must match the file" }

        // Reading through the guest opens the peer exactly once and asks the owner over the wire.
        val viewer = requireNotNull(guest.p2pViewer)
        Thread {
            runCatching { viewer.openStream(0).use { stream -> stream.read(ByteArray(1024)) } }
        }.apply { isDaemon = true; start() }

        waitUntil(8_000) { guestConnects.isNotEmpty() }
        val expectedTarget = "${owner.identity.installationId.value}/${published.localFile!!.fileId}"
        check(guestConnects.first() == expectedTarget) {
            "the peer must open towards the file's owner, was $guestConnects expected $expectedTarget"
        }
        waitUntil(8_000) { ownerSignals.contains("p2p_want") }
        Thread.sleep(300)
        check(guestConnects.size == 1) { "one source must open one peer, was $guestConnects" }

        // Leaving tears the viewer down.
        guest.leaveCurrent()
        waitUntil(8_000) { guest.state().room == null }
        check(guest.p2pViewer == null) { "leaving the room must drop the viewer source" }
    } finally {
        runCatching { guest.close() }
        runCatching { owner.close() }
        runCatching { ownerDir.deleteRecursively() }
        runCatching { guestDir.deleteRecursively() }
    }

    println("CLIENT_INTERNET_LOCAL_FILE_OK")
}

private fun recordingSink(signals: MutableList<String>, connects: MutableList<String>) = object : P2pPageSink {
    override fun signal(type: String, payloadJson: String) {
        signals += type
    }

    override fun put(off: Long, b64: String, peer: String?) = Unit

    override fun want(off: Long, len: Int) = Unit

    override fun connect(toInstallationId: String, fileId: String, channel: String) {
        connects += "$toInstallationId/$fileId"
    }

    override fun closeChannel(channel: String) = Unit

    override fun frame(messageB64: String, channel: String) = Unit

    override fun pageSend(json: String, channel: String) = Unit

    override fun pageMode(on: Boolean, channel: String) = Unit
}

private class HttpResult(val status: Int, val body: ByteArray)

private fun httpGet(url: String): HttpResult {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 5_000
    connection.readTimeout = 10_000
    return try {
        val status = connection.responseCode
        val body = (if (status >= 400) connection.errorStream else connection.inputStream)
            ?.use { it.readBytes() } ?: ByteArray(0)
        HttpResult(status, body)
    } finally {
        connection.disconnect()
    }
}

private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(condition).getOrDefault(false)) return
        Thread.sleep(50)
    }
    error("Timed out waiting for condition")
}
