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
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.room.RoomSettings
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Protocol 1.7 end to end: Kotlin builds the `p2p_*` payloads, the backend relays them between
 * two real participants, and nothing but SDP/ICE addressing travels over the room socket.
 */
fun main(args: Array<String>) {
    val endpoint = requireNotNull(args.firstOrNull()) { "WebSocket endpoint argument required" }
    val identities = IdentityService()
    val ownerIdentity = identities.createInstallation(GuestProfile("Owner"))
    val guestIdentity = identities.createInstallation(GuestProfile("Guest"))
    val roomId = RoomId("internet-p2p-room")
    val ownerInbox = LinkedBlockingQueue<WireMessage>()

    InternetRoomSession(
        endpoints = BackendEndpoints(endpoint),
        identity = ownerIdentity,
        roomId = roomId,
        participantId = "p2p-owner",
        nickname = "Owner",
        identityService = identities,
        timeoutPerEndpointMs = 2_000,
        listener = RoomWireListener { message -> ownerInbox.offer(message) },
    ).use { owner ->
        owner.connect(InternetRoomEntry.CREATE, createOptions = InternetRoomCreateOptions(RoomSettings()))

        InternetRoomClient(endpoint, guestIdentity, identities.createSessionId()).use { guest ->
            guest.connectAndAuthenticate()
            guest.joinRoom(roomId, "p2p-guest", "Guest")
            check(guest.awaitMessage("room_joined") != null)
            guest.awaitMessage("room_snapshot")
            guest.awaitMessage("chat_history")

            // The owner publishes a local file so p2p_want has an authoritative target.
            owner.startPlayback(
                url = "http://192.168.1.5:49152/pupu-file/token-1",
                title = "video.mp4",
                localFile = LocalFileShare(
                    fileId = "file-1",
                    name = "video.mp4",
                    sizeBytes = 1234,
                    mime = "video/mp4",
                ),
            )
            check(awaitOwnerType(ownerInbox, "playback_state") != null) { "owner must see its own source" }
            guest.awaitMessage("playback_state")

            // 1. A viewer asks for the file without naming an owner: the server resolves it.
            guest.p2pWant(roomId, "file-1")
            val want = requireNotNull(awaitOwnerType(ownerInbox, "p2p_want")) { "owner must receive p2p_want" }
            check(want.payload["fromInstallationId"] == guestIdentity.installationId.value) {
                "p2p_want must carry the guest installation, was ${want.payload["fromInstallationId"]}"
            }
            check(want.payload["fileId"] == "file-1")

            // 2. Offer travels guest → owner, answer travels back, candidates both ways.
            val offerSdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\n"
            guest.p2pOffer(roomId, ownerIdentity.installationId.value, offerSdp)
            val offer = requireNotNull(awaitOwnerType(ownerInbox, "p2p_offer")) { "owner must receive p2p_offer" }
            check(offer.payload["fromInstallationId"] == guestIdentity.installationId.value)
            check(offer.payload["sdp"] == offerSdp)
            check(offer.payload["toInstallationId"] == null) { "addressing must not be echoed back" }

            owner.p2pAnswer(guestIdentity.installationId.value, "v=0 answer")
            val answer = requireNotNull(awaitGuestType(guest, "p2p_answer")) { "guest must receive p2p_answer" }
            check(answer.payload["fromInstallationId"] == ownerIdentity.installationId.value)
            check(answer.payload["sdp"] == "v=0 answer")

            val candidate = mapOf("candidate" to "candidate:1 1 udp 1 192.168.1.5 49152 typ host", "sdpMid" to "0")
            owner.p2pCandidate(guestIdentity.installationId.value, candidate)
            val seen = requireNotNull(awaitGuestType(guest, "p2p_candidate")) { "guest must receive p2p_candidate" }
            @Suppress("UNCHECKED_CAST")
            check((seen.payload["candidate"] as? Map<String, Any?>)?.get("sdpMid") == "0")

            guest.p2pCandidate(roomId, ownerIdentity.installationId.value, candidate)
            check(awaitOwnerType(ownerInbox, "p2p_candidate") != null) { "owner must receive the guest candidate" }

            // 3. Closing the channel reaches the peer.
            guest.p2pClosed(roomId, ownerIdentity.installationId.value, "done")
            val closed = requireNotNull(awaitOwnerType(ownerInbox, "p2p_closed")) { "owner must receive p2p_closed" }
            check(closed.payload["reason"] == "done")
            check(closed.payload["fromInstallationId"] == guestIdentity.installationId.value)

            // 4. The server refuses to relay to someone who is not in the room.
            guest.p2pOffer(roomId, "i_does_not_exist", "v=0")
            val refused = requireNotNull(awaitGuestType(guest, "error")) { "unknown target must be refused" }
            check(refused.payload["code"] == "PARTICIPANT_NOT_FOUND") {
                "expected PARTICIPANT_NOT_FOUND, was ${refused.payload["code"]}"
            }
        }
    }

    println("INTERNET_P2P_SIGNAL_INTEGRATION_OK")
}

private fun awaitOwnerType(inbox: LinkedBlockingQueue<WireMessage>, type: String): WireMessage? {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = inbox.poll(500, TimeUnit.MILLISECONDS) ?: continue
        if (message.type == type) return message
    }
    return null
}

private fun awaitGuestType(client: InternetRoomClient, type: String): WireMessage? {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = client.awaitMessage(type, 500) ?: continue
        return message
    }
    return null
}
