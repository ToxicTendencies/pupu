package app.pupu.watch.core

import app.pupu.watch.core.chat.ChatMessageKind
import app.pupu.watch.core.chat.ChatWireCodec
import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.lan.LanRoomClient
import app.pupu.watch.core.network.lan.LanRoomHost
import app.pupu.watch.core.network.lan.LanRoomHostOptions
import app.pupu.watch.core.network.string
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
    val roomId = RoomId("lan-chat-room")
    val initial = RoomEngine().create(roomId, ownerParticipant, System.currentTimeMillis())
    val localChatEnvelopes = java.util.Collections.synchronizedList(mutableListOf<Map<String, Any?>>())
    val host = LanRoomHost(
        initial,
        ownerIdentity,
        ownerParticipant.sessionId,
        options = LanRoomHostOptions(bindAddress = InetAddress.getLoopbackAddress()),
        chatListener = app.pupu.watch.core.network.lan.LanRoomChatListener { envelope -> localChatEnvelopes += envelope },
    )
    host.use {
        host.start()
        val ad = host.advertisement("LAN chat")
        val guestParticipant = ParticipantId("guest-p")
        LanRoomClient(InetAddress.getLoopbackAddress(), ad, guestIdentity, identities.createSessionId()).use { guest ->
            guest.connect()
            guest.join(roomId, guestParticipant, "Guest")
            check(guest.awaitMessage("room_joined") != null) { "LAN join must succeed" }
            val joined = guest.decodeSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            check(joined.participants.size == 2)

            // Join pushes current history first, then broadcasts the join system message.
            val joinHistory = guest.awaitMessage("chat_history")
            check(joinHistory != null) { "LAN join must deliver chat history" }
            val joinSystem = guest.awaitMessage("chat_message")
            check(joinSystem != null) { "LAN join must broadcast a system chat message" }
            val joinSystemDecoded = ChatWireCodec.decodeMessagePayload(joinSystem["payload"].asObject("payload"))
            check(joinSystemDecoded.kind == ChatMessageKind.SYSTEM && joinSystemDecoded.text.orEmpty().contains("Guest")) {
                "System message must announce the join"
            }

            // Guest sends a text message that reaches the authoritative host store and broadcasts.
            guest.sendChatText(roomId, "привет из LAN")
            val broadcast = guest.awaitMessage("chat_message")
            check(broadcast != null) { "LAN chat message must broadcast back to the sender" }
            val decoded = ChatWireCodec.decodeMessagePayload(broadcast["payload"].asObject("payload"))
            check(decoded.kind == ChatMessageKind.TEXT && decoded.text == "привет из LAN")
            check(decoded.authorInstallationId == guestIdentity.installationId)
            check(host.chatHistory().any { it.text == "привет из LAN" })

            // The hosting device has no client socket to itself — its UI relies on the
            // local chat listener receiving the same wire envelope as remote clients.
            val localDeadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < localDeadline &&
                localChatEnvelopes.none {
                    runCatching { ChatWireCodec.decodeMessagePayload(it["payload"].asObject("payload")) }
                        .getOrNull()?.text == "привет из LAN"
                }
            ) {
                Thread.sleep(50)
            }
            val localEcho = localChatEnvelopes.firstOrNull {
                runCatching { ChatWireCodec.decodeMessagePayload(it["payload"].asObject("payload")) }
                    .getOrNull()?.text == "привет из LAN"
            }
            check(localEcho != null) { "Host UI listener must receive guest chat messages" }
            val localDecoded = ChatWireCodec.decodeMessagePayload(localEcho["payload"].asObject("payload"))
            check(localDecoded.authorInstallationId == guestIdentity.installationId)

            // The host device appends its own message locally and it broadcasts to the guest.
            host.sendChatTextLocal("ответ хоста")
            val fromHost = guest.awaitMessage("chat_message")
            check(fromHost != null) { "Host local chat message must reach LAN clients" }
            val hostDecoded = ChatWireCodec.decodeMessagePayload(fromHost["payload"].asObject("payload"))
            check(hostDecoded.text == "ответ хоста")
            check(hostDecoded.authorInstallationId == ownerIdentity.installationId)

            // History request returns the full ring buffer.
            guest.requestChatHistory(roomId)
            val requested = requireNotNull(guest.awaitMessage("chat_history"))
            val requestedMessages = ChatWireCodec.decodeHistoryPayload(requested["payload"].asObject("payload"))
            check(requestedMessages.any { it.text == "привет из LAN" })
            check(requestedMessages.any { it.text == "ответ хоста" })

            // Image validation: non-http/non-data schemes are rejected with a coded error.
            guest.sendChatImage(roomId, "ftp://example.com/x.png")
            val badImage = guest.awaitMessage("error")
            check(badImage != null) { "Invalid LAN image URL must be rejected" }
            check(badImage["payload"].asObject("payload").string("code") == "CHAT_IMAGE_INVALID")

            // Permission gating: disabling CHAT denies ordinary participants but not the owner.
            host.executeLocal(RoomCommand.SetDefaultPermission(ownerIdentity.installationId, Permission.CHAT, false))
            val snapshotMessage = guest.awaitMessage("room_snapshot")
            check(snapshotMessage != null)
            guest.sendChatText(roomId, "не должно пройти")
            val denied = requireNotNull(guest.awaitMessage("error"))
            check(denied["payload"].asObject("payload").string("code") == "CHAT_REQUIRED") {
                "LAN participant must be denied CHAT when the default permission is off"
            }
            host.sendChatTextLocal("владелец может")
            check(host.chatHistory().any { it.text == "владелец может" }) { "Owner bypasses chat permission" }

            // §126 (разрез 2): reactions ride the same wire — broadcast to clients, echoed to
            // the host listener (same envelope hook), and NEVER appended to the history.
            val historyBefore = host.chatHistory().size
            guest.sendReaction(roomId, "🔥")
            val guestReaction = requireNotNull(guest.awaitMessage("reaction")) { "LAN reaction must broadcast" }
            val guestPayload = guestReaction["payload"].asObject("payload")
            check(guestPayload.string("emoji") == "🔥") { "The emoji must survive the wire" }
            check(guestPayload.string("nickname") == "Guest") { "The host stamps the nickname" }
            val localDeadline2 = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < localDeadline2 &&
                localChatEnvelopes.none { (it["payload"].asObject("payload")["emoji"] as? String) == "🔥" }
            ) {
                Thread.sleep(50)
            }
            check(localChatEnvelopes.any { (it["payload"].asObject("payload")["emoji"] as? String) == "🔥" }) {
                "Host UI listener must receive reactions"
            }
            check(host.chatHistory().size == historyBefore) { "A reaction must never enter the chat history" }

            // The host's own reaction reaches LAN clients through the same broadcast.
            host.sendReactionLocal("🙂")
            val fromHostReaction = requireNotNull(guest.awaitMessage("reaction")) { "Host reaction must reach clients" }
            check(fromHostReaction["payload"].asObject("payload").string("emoji") == "🙂")

            // Reactions are independent of the (disabled) chat right — §77 separates them,
            // and an empty emoji is rejected with its own code.
            guest.sendReaction(roomId, "")
            val badReaction = requireNotNull(guest.awaitMessage("error")) { "Empty emoji must be refused" }
            check(badReaction["payload"].asObject("payload").string("code") == "REACTIONS_INVALID") {
                "Wrong code: ${badReaction["payload"].asObject("payload").string("code")}"
            }

            // §77 «отключить полностью»: the REACTIONS right gates a participant on LAN too.
            host.executeLocal(RoomCommand.SetDefaultPermission(ownerIdentity.installationId, Permission.REACTIONS, false))
            check(guest.awaitMessage("room_snapshot") != null)
            guest.sendReaction(roomId, "👍")
            val deniedReaction = requireNotNull(guest.awaitMessage("error")) { "Disabled reactions must deny" }
            check(deniedReaction["payload"].asObject("payload").string("code") == "REACTIONS_REQUIRED") {
                "Wrong code: ${deniedReaction["payload"].asObject("payload").string("code")}"
            }
        }
    }

    println("LAN_CHAT_INTEGRATION_OK")
}
