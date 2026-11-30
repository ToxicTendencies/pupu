package app.pupu.watch.core

import app.pupu.watch.core.chat.ChatMessage
import app.pupu.watch.core.chat.ChatMessageKind
import app.pupu.watch.core.chat.ChatWireCodec
import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.InternetRoomClient
import app.pupu.watch.core.network.InternetRoomCreateOptions
import app.pupu.watch.core.network.InternetRoomEntry
import app.pupu.watch.core.network.InternetRoomSession
import app.pupu.watch.core.network.RoomWireListener
import app.pupu.watch.core.network.WireMessage
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomSettings
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

fun main(args: Array<String>) {
    val endpoint = requireNotNull(args.firstOrNull()) { "WebSocket endpoint argument required" }
    val identities = IdentityService()
    val ownerIdentity = identities.createInstallation(GuestProfile("Owner"))
    val guestIdentity = identities.createInstallation(GuestProfile("Guest"))
    val roomId = RoomId("internet-chat-room")
    val ownerInbox = LinkedBlockingQueue<WireMessage>()

    InternetRoomSession(
        endpoints = BackendEndpoints(endpoint),
        identity = ownerIdentity,
        roomId = roomId,
        participantId = "chat-owner",
        nickname = "Owner",
        identityService = identities,
        timeoutPerEndpointMs = 2_000,
        listener = RoomWireListener { message -> ownerInbox.offer(message) },
    ).use { owner ->
        owner.connect(InternetRoomEntry.CREATE, createOptions = InternetRoomCreateOptions(RoomSettings()))

        InternetRoomClient(endpoint, guestIdentity, identities.createSessionId()).use { guest ->
            guest.connectAndAuthenticate()
            guest.joinRoom(roomId, "chat-guest", "Guest")
            check(guest.awaitMessage("room_joined") != null)
            guest.awaitMessage("room_snapshot")
            val joinHistory = requireNotNull(guest.awaitMessage("chat_history")) { "Join must deliver chat history" }
            val history = ChatWireCodec.decodeHistoryPayload(joinHistory.payload)
            check(history.isNotEmpty()) { "Room creation must seed chat history" }
            val joinSystem = requireNotNull(guest.awaitMessage("chat_message")) { "Join must broadcast a system chat message" }
            val joinSystemMessage = ChatWireCodec.decodeMessagePayload(joinSystem.payload)
            check(joinSystemMessage.kind == ChatMessageKind.SYSTEM && joinSystemMessage.text.orEmpty().contains("Guest")) {
                "System message must announce the join"
            }

            owner.sendChatText("текст от владельца")
            val ownerMessage = requireNotNull(awaitOwnerChat(ownerInbox) { it.text == "текст от владельца" })
            check(ownerMessage.kind == ChatMessageKind.TEXT)
            val guestReceived = requireNotNull(awaitGuestChat(guest) { it.text == "текст от владельца" })
            check(guestReceived.authorNickname == "Owner")

            guest.sendChatText(roomId, "ответ гостя")
            val ownerSeesGuest = requireNotNull(awaitOwnerChat(ownerInbox) { it.text == "ответ гостя" })
            check(ownerSeesGuest.authorInstallationId == guestIdentity.installationId)

            owner.sendChatImage("https://example.com/pic.png", 800, 600)
            val image = requireNotNull(awaitOwnerChat(ownerInbox) { it.kind == ChatMessageKind.IMAGE })
            check(image.imageUrl == "https://example.com/pic.png" && image.width == 800)

            owner.sendChatImage("ftp://bad.example/x.png")
            val badImage = requireNotNull(awaitOwnerError(ownerInbox))
            check(badImage.payload["code"] == "CHAT_IMAGE_INVALID")

            guest.requestChatHistory(roomId)
            val requested = requireNotNull(guest.awaitMessage("chat_history"))
            val requestedMessages = ChatWireCodec.decodeHistoryPayload(requested.payload)
            check(requestedMessages.any { it.text == "текст от владельца" })
            check(requestedMessages.any { it.text == "ответ гостя" })
            check(requestedMessages.any { it.kind == ChatMessageKind.IMAGE })

            // Permission gating over the internet transport.
            owner.roomCommand(mapOf(
                "type" to "set_default_permission",
                "permission" to Permission.CHAT.name,
                "allowed" to false,
            ))
            waitUntilOwnerSnapshot(ownerInbox) { it.permissions.defaults.getValue(Permission.CHAT) == false }
            guest.sendChatText(roomId, "не должно пройти")
            val denied = requireNotNull(guest.awaitMessage("error")) { "Denied chat must return an error" }
            check(denied.payload["code"] == "CHAT_REQUIRED")
            owner.sendChatText("владелец всегда может")
            check(awaitOwnerChat(ownerInbox) { it.text == "владелец всегда может" } != null) {
                "Owner bypasses chat permission"
            }
        }
    }

    println("INTERNET_CHAT_INTEGRATION_OK")
}

private fun awaitOwnerChat(inbox: LinkedBlockingQueue<WireMessage>, predicate: (ChatMessage) -> Boolean): ChatMessage? {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = inbox.poll(500, TimeUnit.MILLISECONDS) ?: continue
        if (message.type == "chat_message") {
            val decoded = runCatching { ChatWireCodec.decodeMessagePayload(message.payload) }.getOrNull() ?: continue
            if (predicate(decoded)) return decoded
        }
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

private fun awaitGuestChat(client: InternetRoomClient, predicate: (ChatMessage) -> Boolean): ChatMessage? {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = client.awaitMessage("chat_message", 500) ?: continue
        val decoded = runCatching { ChatWireCodec.decodeMessagePayload(message.payload) }.getOrNull() ?: continue
        if (predicate(decoded)) return decoded
    }
    return null
}

private fun waitUntilOwnerSnapshot(inbox: LinkedBlockingQueue<WireMessage>, predicate: (app.pupu.watch.core.room.RoomState) -> Boolean) {
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline) {
        val message = inbox.poll(500, TimeUnit.MILLISECONDS) ?: continue
        if (message.type != "room_snapshot") continue
        val decoded = runCatching { app.pupu.watch.core.network.RoomWireCodec.decodeSnapshot(message.payload) }.getOrNull() ?: continue
        if (predicate(decoded)) return
    }
    error("Timed out waiting for owner room snapshot condition")
}
