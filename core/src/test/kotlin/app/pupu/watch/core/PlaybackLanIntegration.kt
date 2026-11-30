package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.lan.LanRoomClient
import app.pupu.watch.core.network.lan.LanRoomHost
import app.pupu.watch.core.network.lan.LanRoomHostOptions
import app.pupu.watch.core.network.string
import app.pupu.watch.core.playback.PlaybackWireCodec
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomEngine
import java.net.InetAddress

fun main() {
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
    val roomId = RoomId("lan-playback-room")
    val initial = RoomEngine().create(roomId, ownerParticipant, System.currentTimeMillis())
    val host = LanRoomHost(
        initial,
        ownerIdentity,
        ownerParticipant.sessionId,
        options = LanRoomHostOptions(bindAddress = InetAddress.getLoopbackAddress()),
    )
    host.use {
        host.start()
        val ad = host.advertisement("LAN playback")
        val guestParticipant = ParticipantId("guest-p")
        LanRoomClient(InetAddress.getLoopbackAddress(), ad, guestIdentity, identities.createSessionId()).use { guest ->
            guest.connect()
            guest.join(roomId, guestParticipant, "Guest")
            check(guest.awaitMessage("room_joined") != null) { "LAN join must succeed" }
            guest.decodeSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))

            // Join delivers the initial empty playback state.
            val initialMessage = guest.awaitMessage("playback_state")
            check(initialMessage != null) { "LAN join must deliver playback state" }
            val initialPlayback = PlaybackWireCodec.decode(initialMessage["payload"].asObject("payload"))
            check(initialPlayback.source == null)

            // Permission gating: guest cannot start a source when SERVICE_VIDEO default is off.
            guest.playbackStart(roomId, "https://example.com/guest.mp4")
            val deniedStart = requireNotNull(guest.awaitMessage("error"))
            check(deniedStart["payload"].asObject("payload").string("code") == "SERVICE_VIDEO_REQUIRED") {
                "Guest must be denied playback_start without SERVICE_VIDEO"
            }

            // Owner starts a source locally; the guest receives the broadcast.
            val started = host.startPlaybackLocal("https://example.com/a.mp4", "Первый")
            check(started.source?.url == "https://example.com/a.mp4")
            check(started.source?.ownerInstallationId == ownerIdentity.installationId)
            check(started.source?.playing == true)
            val startBroadcast = requireNotNull(guest.awaitPlayback { it.source?.url == "https://example.com/a.mp4" })
            check(startBroadcast.source?.title == "Первый")

            // Any room member can control playback: the guest pauses and everyone sees it.
            guest.playbackCommand(roomId, "pause")
            waitUntil { host.playbackState().source?.playing == false }
            check(guest.awaitPlayback { it.source?.playing == false } != null)

            // Owner controls playback: pause, seek, rate — all broadcast.
            host.playbackCommandLocal("pause")
            val paused = host.playbackState()
            check(paused.source?.playing == false)
            check(guest.awaitPlayback { it.source?.playing == false } != null)

            host.playbackCommandLocal("seek", positionMs = 9_000)
            check(host.playbackState().source?.positionMs == 9_000L)
            check(guest.awaitPlayback { it.source?.positionMs == 9_000L } != null)

            host.playbackCommandLocal("rate", rate = 1.25)
            check(host.playbackState().source?.rate == 1.25)

            // Queue: owner adds an item and advances to it.
            host.addToPlaybackQueueLocal("https://example.com/b.mp4", "Второй")
            check(host.playbackState().queue.size == 1)
            host.playbackQueueNextLocal()
            val next = host.playbackState()
            check(next.source?.url == "https://example.com/b.mp4")
            check(next.source?.playing == true)
            check(next.source?.positionMs == 0L)
            check(guest.awaitPlayback { it.source?.url == "https://example.com/b.mp4" } != null)

            // Queue add is gated for participants without ADD_TO_QUEUE.
            guest.playbackQueueAdd(roomId, "https://example.com/c.mp4")
            val deniedAdd = requireNotNull(guest.awaitMessage("error"))
            check(deniedAdd["payload"].asObject("payload").string("code") == "ADD_TO_QUEUE_REQUIRED")

            // Suggestions: guest suggests, owner acts with play_next.
            guest.playbackSuggest(roomId, "https://example.com/s.mp4", "Предложение")
            waitUntil { host.playbackState().suggestions.size == 1 }
            val suggested = host.playbackState()
            check(suggested.suggestions.size == 1)
            val suggestionId = suggested.suggestions.first().id
            guest.playbackSuggestionAction(roomId, suggestionId, "reject")
            val deniedAction = requireNotNull(guest.awaitMessage("error"))
            check(deniedAction["payload"].asObject("payload").string("code") == "SOURCE_OWNER_REQUIRED")
            host.playbackSuggestionActionLocal(suggestionId, "play_next")
            check(host.playbackState().queue.first().url == "https://example.com/s.mp4")
            check(host.playbackState().suggestions.isEmpty())

            // Room owner can stop a foreign source; source owner can stop their own.
            host.stopPlaybackLocal()
            check(host.playbackState().source == null)
            check(guest.awaitPlayback { it.source == null } != null)

            // Guest receives a source, then loses connectivity → ORPHANED; owner claims it.
            host.executeLocal(RoomCommand.SetIndividualPermission(
                ownerIdentity.installationId, guestIdentity.installationId, Permission.SERVICE_VIDEO, true,
            ))
            guest.awaitMessage("room_snapshot")
            guest.playbackStart(roomId, "https://example.com/guest-owned.mp4")
            check(guest.awaitPlayback { it.source?.url == "https://example.com/guest-owned.mp4" } != null)
            guest.close()
            waitUntil { host.playbackState().source?.state?.name == "ORPHANED" }
            val orphaned = host.playbackState()
            check(orphaned.source?.state?.name == "ORPHANED") {
                "Guest source must become ORPHANED after disconnect, was ${orphaned.source?.state}"
            }
            host.claimPlaybackLocal()
            val claimed = host.playbackState()
            check(claimed.source?.state?.name == "ACTIVE")
            check(claimed.source?.ownerInstallationId == ownerIdentity.installationId)
        }
    }

    println("LAN_PLAYBACK_INTEGRATION_OK")
}

private fun waitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(condition).getOrDefault(false)) return
        Thread.sleep(50)
    }
    error("Timed out waiting for condition")
}

private fun LanRoomClient.awaitPlayback(
    predicate: (app.pupu.watch.core.playback.PlaybackState) -> Boolean,
): app.pupu.watch.core.playback.PlaybackState? {
    val deadline = System.nanoTime() + 3_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = awaitMessage("playback_state", 500) ?: continue
        val decoded = runCatching { PlaybackWireCodec.decode(message["payload"].asObject("payload")) }.getOrNull() ?: continue
        if (predicate(decoded)) return decoded
    }
    return null
}
