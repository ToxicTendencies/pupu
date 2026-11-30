package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.lan.LanRoomClient
import app.pupu.watch.core.network.lan.LanRoomHost
import app.pupu.watch.core.network.lan.LanRoomHostOptions
import app.pupu.watch.core.network.string
import app.pupu.watch.core.playback.FileMediaSource
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.LocalMediaServer
import app.pupu.watch.core.playback.PlaybackRuleViolation
import app.pupu.watch.core.playback.PlaybackState
import app.pupu.watch.core.playback.PlaybackWireCodec
import app.pupu.watch.core.playback.isLocalFileUrl
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomEngine
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/**
 * §121/§143 local file over LAN: the owner serves the file from its own device, the viewer reads
 * it straight from the owner (Range/Seek included) — no room server carries a single byte.
 */
fun main() {
    val file = File(System.getProperty("java.io.tmpdir"), "pupu-local-file-integration.mp4")
    val bytes = ByteArray(512 * 1024 + 7) { (it % 251).toByte() }
    file.writeBytes(bytes)
    file.deleteOnExit()

    val identities = IdentityService()
    val ownerIdentity = identities.createInstallation(GuestProfile("Owner"))
    val guestIdentity = identities.createInstallation(GuestProfile("Guest"))
    val ownerParticipant = Participant(
        id = ParticipantId("owner-p"),
        installationId = ownerIdentity.installationId,
        sessionId = identities.createSessionId(),
        nickname = "Owner",
        joinedAtMs = System.currentTimeMillis(),
    )
    val roomId = RoomId("lan-local-file-room")
    val initial = RoomEngine().create(roomId, ownerParticipant, System.currentTimeMillis())

    LocalMediaServer(
        bindAddress = InetAddress.getLoopbackAddress(),
        advertisedAddress = InetAddress.getLoopbackAddress(),
    ).use { media ->
        val shared = FileMediaSource(file)
        val url = media.share(shared)
        check(isLocalFileUrl(url)) { "share() must produce a local-file url, got $url" }
        check(url.startsWith("http://")) { "url must stay http so PlaybackRules.validateUrl accepts it" }

        val host = LanRoomHost(
            initial,
            ownerIdentity,
            ownerParticipant.sessionId,
            options = LanRoomHostOptions(bindAddress = InetAddress.getLoopbackAddress()),
        )
        host.use {
            host.start()
            val ad = host.advertisement("LAN local file")
            LanRoomClient(InetAddress.getLoopbackAddress(), ad, guestIdentity, identities.createSessionId()).use { guest ->
                guest.connect()
                guest.join(roomId, ParticipantId("guest-p"), "Guest")
                check(guest.awaitMessage("room_joined") != null) { "LAN join must succeed" }
                guest.decodeSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
                requireNotNull(guest.awaitMessage("playback_state"))

                // The owner publishes their file; every viewer learns the descriptor, not the bytes.
                val share = LocalFileShare(
                    fileId = "file-1",
                    name = file.name,
                    sizeBytes = file.length(),
                    mime = shared.contentType,
                )
                val started = host.startPlaybackLocal(url, file.name, share)
                check(started.source?.localFile == share) { "owner must publish the localFile descriptor" }
                val broadcast = requireNotNull(guest.awaitPlayback { it.source?.localFile != null })
                check(broadcast.source?.localFile?.name == file.name)
                check(broadcast.source?.localFile?.sizeBytes == file.length())
                check(broadcast.source?.url == url)

                // Viewer streams the owner's file directly: full body must be byte-identical.
                val full = httpGet(url)
                check(full.status == 200) { "full GET must be 200, was ${full.status}" }
                check(full.body.contentEquals(bytes)) { "streamed bytes must match the owner's file" }
                check(full.headers["content-type"] == shared.contentType) {
                    "content type must be preserved, was ${full.headers["content-type"]}"
                }

                // §54/§143 seek: a ranged request returns exactly that window with a correct Content-Range.
                val window = httpGet(url, range = "bytes=1000-1999")
                check(window.status == 206) { "ranged GET must be 206, was ${window.status}" }
                check(window.headers["content-range"] == "bytes 1000-1999/${bytes.size}") {
                    "content-range must describe the window, was ${window.headers["content-range"]}"
                }
                check(window.body.size == 1000) { "window must be 1000 bytes, was ${window.body.size}" }
                check(window.body.contentEquals(bytes.copyOfRange(1000, 2000))) { "window bytes must match" }

                // Open-ended range (players probe the tail this way).
                val tail = httpGet(url, range = "bytes=${bytes.size - 10}-")
                check(tail.status == 206 && tail.body.size == 10) { "open-ended range must return the tail" }

                // Unknown token is a plain 404, never a leaked file.
                val missing = httpGet(url.substringBeforeLast('/') + "not-a-token")
                check(missing.status == 404) { "unknown token must be 404, was ${missing.status}" }

                // §57: the source lives on the owner's device — once the owner is gone the room
                // must close it instead of leaving an unreachable ORPHANED source behind.
                host.executeLocal(RoomCommand.SetIndividualPermission(
                    ownerIdentity.installationId, guestIdentity.installationId, Permission.SERVICE_VIDEO, true,
                ))
                guest.awaitMessage("room_snapshot")
                guest.playbackStart(roomId, url, file.name, share)
                check(guest.awaitPlayback { it.source?.localFile != null } != null)

                // §57 guard: publishing such a URL without its descriptor would hide the real
                // owner, and queue_next rebuilds the source without a descriptor — both refused.
                val bare = runCatching { host.startPlaybackLocal(url, file.name) }.exceptionOrNull()
                check(bare is PlaybackRuleViolation && bare.code == "PLAYBACK_LOCAL_FILE_REQUIRED") {
                    "local-file URL without a descriptor must be refused, was $bare"
                }
                val queued = runCatching { host.addToPlaybackQueueLocal(url, file.name) }.exceptionOrNull()
                check(queued is PlaybackRuleViolation && queued.code == "PLAYBACK_LOCAL_FILE_QUEUE") {
                    "local-file URL must not enter the queue, was $queued"
                }

                guest.close()
                waitUntil { host.playbackState().source == null }
                check(host.playbackState().source == null) {
                    "local file source must close when its owner leaves, was ${host.playbackState().source?.state}"
                }
            }
        }

        // Revoking the share stops serving the bytes immediately.
        media.revokeAll()
        check(media.sharedCount == 0)
        val gone = httpGet(url)
        check(gone.status == 404) { "revoked share must stop serving, was ${gone.status}" }
    }

    println("LAN_LOCAL_FILE_INTEGRATION_OK")
}

private class HttpResult(val status: Int, val headers: Map<String, String>, val body: ByteArray)

private fun httpGet(url: String, range: String? = null): HttpResult {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 5_000
    connection.readTimeout = 10_000
    if (range != null) connection.setRequestProperty("Range", range)
    return try {
        val status = connection.responseCode
        val headers = connection.headerFields
            .filterKeys { it != null }
            .map { it.key.lowercase() to it.value.joinToString(", ") }
            .toMap()
        val body = (if (status >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes() }
            ?: ByteArray(0)
        HttpResult(status, headers, body)
    } finally {
        connection.disconnect()
    }
}

private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(condition).getOrDefault(false)) return
        Thread.sleep(50)
    }
    error("Timed out waiting for condition")
}

private fun LanRoomClient.awaitPlayback(predicate: (PlaybackState) -> Boolean): PlaybackState? {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = awaitMessage("playback_state", 500) ?: continue
        val decoded = runCatching { PlaybackWireCodec.decode(message["payload"].asObject("payload")) }.getOrNull() ?: continue
        if (predicate(decoded)) return decoded
    }
    return null
}
