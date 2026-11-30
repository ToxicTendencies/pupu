package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.InternetRoomClient
import app.pupu.watch.core.network.InternetRoomCreateOptions
import app.pupu.watch.core.network.InternetRoomEntry
import app.pupu.watch.core.network.InternetRoomSession
import app.pupu.watch.core.network.RoomWireListener
import app.pupu.watch.core.network.WireMessage
import app.pupu.watch.core.playback.PlaybackState
import app.pupu.watch.core.playback.PlaybackWireCodec
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomSettings
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

fun main(args: Array<String>) {
    val endpoint = requireNotNull(args.firstOrNull()) { "WebSocket endpoint argument required" }
    val identities = IdentityService()
    val ownerIdentity = identities.createInstallation(GuestProfile("Owner"))
    val guestIdentity = identities.createInstallation(GuestProfile("Guest"))
    val roomId = RoomId("internet-playback-room")
    val ownerInbox = LinkedBlockingQueue<WireMessage>()

    InternetRoomSession(
        endpoints = BackendEndpoints(endpoint),
        identity = ownerIdentity,
        roomId = roomId,
        participantId = "playback-owner",
        nickname = "Owner",
        identityService = identities,
        timeoutPerEndpointMs = 2_000,
        listener = RoomWireListener { message -> ownerInbox.offer(message) },
    ).use { owner ->
        owner.connect(InternetRoomEntry.CREATE, createOptions = InternetRoomCreateOptions(RoomSettings()))

        InternetRoomClient(endpoint, guestIdentity, identities.createSessionId()).use { guest ->
            guest.connectAndAuthenticate()
            guest.joinRoom(roomId, "playback-guest", "Guest")
            check(guest.awaitMessage("room_joined") != null)
            guest.awaitMessage("room_snapshot")
            guest.awaitMessage("chat_history")

            // Join pushes playback state (empty source) to the guest.
            val initial = requireNotNull(guest.awaitMessage("playback_state")) { "Join must deliver playback state" }
            val initialPlayback = PlaybackWireCodec.decode(initial.payload)
            check(initialPlayback.source == null)

            // Permission gating over the internet transport.
            guest.playbackStart(roomId, "https://example.com/guest.mp4")
            val deniedStart = requireNotNull(guest.awaitMessage("error"))
            check(deniedStart.payload["code"] == "SERVICE_VIDEO_REQUIRED")

            // Owner starts a source; guest receives the broadcast.
            owner.startPlayback("https://example.com/a.mp4", "Интернет-видео")
            val ownerStart = requireNotNull(awaitOwnerPlayback(ownerInbox) { it.source?.url == "https://example.com/a.mp4" })
            check(ownerStart.source?.ownerNickname == "Owner")
            val guestStart = requireNotNull(awaitGuestPlayback(guest) { it.source?.url == "https://example.com/a.mp4" })
            check(guestStart.source?.title == "Интернет-видео")
            check(guestStart.serverTimeMs > 0L)

            // Any room member can control playback: the guest pauses and both sides see it.
            guest.playbackCommand(roomId, "pause")
            check(awaitOwnerPlayback(ownerInbox) { it.source?.playing == false } != null)
            check(awaitGuestPlayback(guest) { it.source?.playing == false } != null)

            // Owner controls: pause and seek are broadcast.
            owner.playbackCommand("pause")
            check(awaitOwnerPlayback(ownerInbox) { it.source?.playing == false } != null)
            check(awaitGuestPlayback(guest) { it.source?.playing == false } != null)

            owner.playbackCommand("seek", positionMs = 4_200)
            check(awaitOwnerPlayback(ownerInbox) { it.source?.positionMs == 4_200L } != null)

            // Queue: owner adds and advances.
            owner.addToPlaybackQueue("https://example.com/b.mp4", "Второй")
            val queued = requireNotNull(awaitOwnerPlayback(ownerInbox) { it.queue.size == 1 })
            val queueItemId = queued.queue.first().id
            owner.playbackQueueNext()
            val next = requireNotNull(awaitOwnerPlayback(ownerInbox) { it.source?.url == "https://example.com/b.mp4" })
            check(next.source?.playing == true)
            check(next.queue.isEmpty())

            // Queue item removal on an empty queue is rejected.
            owner.removeFromPlaybackQueue(queueItemId)
            // (item was consumed by queue_next; expect an error about the missing item)
            val missingItem = requireNotNull(awaitOwnerError(ownerInbox))
            check(missingItem.payload["code"] == "QUEUE_ITEM_REQUIRED")

            // Suggestions: guest suggests, owner queues it.
            guest.playbackSuggest(roomId, "https://example.com/s.mp4", "Предложение")
            val suggested = requireNotNull(awaitOwnerPlayback(ownerInbox) { it.suggestions.size == 1 })
            val suggestionId = suggested.suggestions.first().id
            owner.playbackSuggestionAction(suggestionId, "enqueue")
            val enqueued = requireNotNull(awaitOwnerPlayback(ownerInbox) { it.queue.size == 1 && it.suggestions.isEmpty() })
            check(enqueued.queue.first().url == "https://example.com/s.mp4")

            // Room owner (not the source owner) can stop the source.
            owner.stopPlayback()
            val stopped = requireNotNull(awaitOwnerPlayback(ownerInbox) { it.source == null })
            check(stopped.source == null)
            check(awaitGuestPlayback(guest) { it.source == null } != null)

            // Permission flip: SERVICE_VIDEO default off blocks owner-who-is-not-owner? Owner always bypasses.
            owner.roomCommand(mapOf(
                "type" to "set_default_permission",
                "permission" to Permission.SERVICE_VIDEO.name,
                "allowed" to false,
            ))
            owner.startPlayback("https://example.com/owner-again.mp4")
            check(awaitOwnerPlayback(ownerInbox) { it.source?.url == "https://example.com/owner-again.mp4" } != null) {
                "Room owner must bypass SERVICE_VIDEO default denial"
            }
        }
    }

    println("INTERNET_PLAYBACK_INTEGRATION_OK")
}

private fun awaitOwnerPlayback(inbox: LinkedBlockingQueue<WireMessage>, predicate: (PlaybackState) -> Boolean): PlaybackState? {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = inbox.poll(500, TimeUnit.MILLISECONDS) ?: continue
        if (message.type != "playback_state") continue
        val decoded = runCatching { PlaybackWireCodec.decode(message.payload) }.getOrNull() ?: continue
        if (predicate(decoded)) return decoded
    }
    return null
}

private fun awaitOwnerError(inbox: LinkedBlockingQueue<WireMessage>): WireMessage? {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = inbox.poll(500, TimeUnit.MILLISECONDS) ?: continue
        if (message.type == "error") return message
    }
    return null
}

private fun awaitGuestPlayback(client: InternetRoomClient, predicate: (PlaybackState) -> Boolean): PlaybackState? {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = client.awaitMessage("playback_state", 500) ?: continue
        val decoded = runCatching { PlaybackWireCodec.decode(message.payload) }.getOrNull() ?: continue
        if (predicate(decoded)) return decoded
    }
    return null
}
