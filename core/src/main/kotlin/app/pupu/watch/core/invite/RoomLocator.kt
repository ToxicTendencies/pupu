package app.pupu.watch.core.invite

import app.pupu.watch.core.RoomId
import java.security.SecureRandom

/** Human-enterable room code. New internet rooms use the code itself as their opaque RoomId. */
object RoomLocator {
    private const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    private val random = SecureRandom()

    fun newRoomId(length: Int = 10): RoomId {
        require(length in 8..24)
        return RoomId(buildString(length) { repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } })
    }

    fun normalizeCode(raw: String): String = raw
        .trim()
        .uppercase()
        .filterNot { it == '-' || it.isWhitespace() }

    fun fromCode(raw: String): RoomId {
        val code = normalizeCode(raw)
        require(code.length in 3..128) { "Invalid room code" }
        require(code.all { it.isLetterOrDigit() || it == '_' || it == '.' }) { "Invalid room code" }
        return RoomId(code)
    }

    fun displayCode(roomId: RoomId): String {
        val raw = roomId.value
        return if (raw.length == 10 && raw.all { it in ALPHABET }) "${raw.take(5)}-${raw.drop(5)}" else raw
    }

    fun link(roomId: RoomId, inviteToken: String? = null): String = buildString {
        append("pupuwatch://room/")
        append(roomId.value)
        if (!inviteToken.isNullOrBlank()) append("?invite=").append(inviteToken)
    }

    fun parse(value: String): ParsedRoomLocator {
        val trimmed = value.trim()
        if (!trimmed.startsWith("pupuwatch://room/", ignoreCase = true)) {
            return ParsedRoomLocator(fromCode(trimmed), null)
        }
        val rest = trimmed.substringAfter("pupuwatch://room/")
        val code = rest.substringBefore('?')
        val query = rest.substringAfter('?', "")
        val invite = query.split('&')
            .mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 } }
            .firstOrNull { it[0] == "invite" }
            ?.get(1)
            ?.takeIf { it.isNotBlank() }
        return ParsedRoomLocator(fromCode(code), invite)
    }
}

data class ParsedRoomLocator(val roomId: RoomId, val inviteToken: String?)
