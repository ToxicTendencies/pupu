package app.pupu.watch.core.chat

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.network.WireFormatException
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.long
import app.pupu.watch.core.network.obj
import app.pupu.watch.core.network.optionalLong
import app.pupu.watch.core.network.optionalString
import app.pupu.watch.core.network.string
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomState
import java.util.UUID

enum class ChatMessageKind { TEXT, IMAGE, SYSTEM }

data class ChatMessage(
    val id: String,
    val roomId: String,
    val kind: ChatMessageKind,
    val authorInstallationId: InstallationId?,
    val authorNickname: String?,
    val atMs: Long,
    val text: String? = null,
    val imageUrl: String? = null,
    val width: Int? = null,
    val height: Int? = null,
)

class ChatRuleViolation(val code: String, message: String) : IllegalArgumentException(message)

object ChatLimits {
    const val MAX_MESSAGES = 200
    const val MAX_TEXT_LENGTH = 2_000
    const val MAX_IMAGE_DATA_URL_LENGTH = 180_000
    const val MAX_IMAGE_URL_LENGTH = 2_048
}

object ChatRules {
    fun requirePermission(room: RoomState, installationId: InstallationId, permission: Permission) {
        val role = if (installationId == room.primaryOwnerInstallationId || installationId == room.temporaryOwnerInstallationId) {
            "OWNER"
        } else {
            "PARTICIPANT"
        }
        if (role == "OWNER") return
        if (!room.permissions.isAllowed(installationId, permission)) {
            throw ChatRuleViolation("${permission.name}_REQUIRED", "${permission.name} permission required")
        }
    }

    fun createText(
        roomId: String,
        installationId: InstallationId,
        nickname: String,
        text: String?,
        atMs: Long = System.currentTimeMillis(),
    ): ChatMessage {
        val normalized = text?.trim().orEmpty()
        if (normalized.isEmpty() || normalized.length > ChatLimits.MAX_TEXT_LENGTH) {
            throw ChatRuleViolation("CHAT_TEXT_INVALID", "Chat text must be 1..${ChatLimits.MAX_TEXT_LENGTH} characters")
        }
        return ChatMessage(
            id = UUID.randomUUID().toString(),
            roomId = roomId,
            kind = ChatMessageKind.TEXT,
            authorInstallationId = installationId,
            authorNickname = nickname,
            atMs = atMs,
            text = normalized,
        )
    }

    fun createImage(
        roomId: String,
        installationId: InstallationId,
        nickname: String,
        imageUrl: String?,
        width: Int? = null,
        height: Int? = null,
        atMs: Long = System.currentTimeMillis(),
    ): ChatMessage {
        if (imageUrl.isNullOrEmpty()) throw ChatRuleViolation("CHAT_IMAGE_INVALID", "Image reference is required")
        val isData = imageUrl.startsWith("data:image/")
        val isHttp = Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(imageUrl)
        when {
            isData -> if (imageUrl.length > ChatLimits.MAX_IMAGE_DATA_URL_LENGTH) {
                throw ChatRuleViolation("CHAT_IMAGE_TOO_LARGE", "Inline image exceeds 180 KB limit")
            }
            isHttp -> if (imageUrl.length > ChatLimits.MAX_IMAGE_URL_LENGTH) {
                throw ChatRuleViolation("CHAT_IMAGE_INVALID", "Image URL is too long")
            }
            else -> throw ChatRuleViolation("CHAT_IMAGE_INVALID", "Image must be http(s) URL or data:image URI")
        }
        return ChatMessage(
            id = UUID.randomUUID().toString(),
            roomId = roomId,
            kind = ChatMessageKind.IMAGE,
            authorInstallationId = installationId,
            authorNickname = nickname,
            atMs = atMs,
            imageUrl = imageUrl,
            width = width?.takeIf { it in 1..10_000 },
            height = height?.takeIf { it in 1..10_000 },
        )
    }

    fun createSystem(roomId: String, text: String, atMs: Long = System.currentTimeMillis()): ChatMessage {
        val normalized = text.trim()
        if (normalized.isEmpty() || normalized.length > ChatLimits.MAX_TEXT_LENGTH) {
            throw ChatRuleViolation("CHAT_TEXT_INVALID", "System message text is invalid")
        }
        return ChatMessage(
            id = UUID.randomUUID().toString(),
            roomId = roomId,
            kind = ChatMessageKind.SYSTEM,
            authorInstallationId = null,
            authorNickname = null,
            atMs = atMs,
            text = normalized,
        )
    }
}

/** Fixed-size per-room ring buffer mirroring the backend ChatStore. */
class ChatStore {
    private val rooms = LinkedHashMap<String, ArrayDeque<ChatMessage>>()

    @Synchronized
    fun history(roomId: String): List<ChatMessage> = rooms[roomId]?.toList() ?: emptyList()

    @Synchronized
    fun append(roomId: String, message: ChatMessage) {
        val list = rooms.getOrPut(roomId) { ArrayDeque() }
        list.addLast(message)
        while (list.size > ChatLimits.MAX_MESSAGES) list.removeFirst()
    }

    @Synchronized
    fun clear(roomId: String) {
        rooms.remove(roomId)
    }
}

object ChatWireCodec {
    fun encode(message: ChatMessage): Map<String, Any?> = linkedMapOf(
        "id" to message.id,
        "roomId" to message.roomId,
        "kind" to message.kind.name.lowercase(),
        "authorInstallationId" to message.authorInstallationId?.value,
        "authorNickname" to message.authorNickname,
        "atMs" to message.atMs,
        "text" to message.text,
        "imageUrl" to message.imageUrl,
        "width" to message.width,
        "height" to message.height,
    )

    fun decode(value: Map<String, Any?>): ChatMessage = ChatMessage(
        id = value.string("id"),
        roomId = value.string("roomId"),
        kind = when (val raw = value.string("kind")) {
            "text" -> ChatMessageKind.TEXT
            "image" -> ChatMessageKind.IMAGE
            "system" -> ChatMessageKind.SYSTEM
            else -> throw WireFormatException("Unknown chat message kind: $raw")
        },
        authorInstallationId = value.optionalString("authorInstallationId")?.let(::InstallationId),
        authorNickname = value.optionalString("authorNickname"),
        atMs = value.long("atMs"),
        text = value.optionalString("text"),
        imageUrl = value.optionalString("imageUrl"),
        width = value.optionalLong("width")?.toInt(),
        height = value.optionalLong("height")?.toInt(),
    )

    fun decodeMessagePayload(payload: Map<String, Any?>): ChatMessage = decode(payload.obj("message"))

    fun decodeHistoryPayload(payload: Map<String, Any?>): List<ChatMessage> =
        (payload["messages"] as? List<*>).orEmpty().map { item ->
            decode((item as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
                ?.asObject("chat message") ?: throw WireFormatException("Expected chat message object"))
        }
}
