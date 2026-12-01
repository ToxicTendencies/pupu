package app.pupu.watch.core.protocol

data class ProtocolVersion(val major: Int, val minor: Int) {
    init {
        require(major >= 0 && minor >= 0)
    }

    fun isCompatibleWith(other: ProtocolVersion): Boolean = major == other.major
}

data class ClientCapabilities(
    val protocol: ProtocolVersion,
    val features: Set<String>,
)

data class VersionedEnvelope<T>(
    val protocol: ProtocolVersion,
    val messageId: String,
    val type: String,
    val sentAtMs: Long,
    val payload: T,
)

object Protocol {
    val CURRENT = ProtocolVersion(1, 8)
    const val FEATURE_ROOM_CORE = "room-core-v1"
    const val FEATURE_RECONNECT = "reconnect-v1"
    const val FEATURE_ROOM_PRIVACY = "room-privacy-v1"
    const val FEATURE_ROOM_ADMISSION = "room-admission-v1"
    const val FEATURE_ROOM_INVITE = "room-invite-v1"
    const val FEATURE_ROOM_TEMPLATE_PERMISSIONS = "room-template-permissions-v1"
    const val FEATURE_CLIENT_CARRIED_ROOM_RECOVERY = "client-carried-room-recovery-v1"
    const val FEATURE_CHAT = "chat-v1"
    const val FEATURE_PLAYBACK = "playback-v1"
    const val FEATURE_LOCAL_FILE = "local-file-v1"
    const val FEATURE_P2P = "p2p-v1"
    const val FEATURE_WEB_SOURCE = "web-source-v1"

    /**
     * Named DataChannels of the player page (§121–§123, §66): `media` carries file windows
     * and web-source frames, `screen` carries screen-share frames, `audio` carries the
     * audio-share stream. Signalling messages tag their channel with `ch` so the receiving
     * page applies them to the right peer.
     */
    const val P2P_CHANNEL_MEDIA = "media"
    const val P2P_CHANNEL_SCREEN = "screen"
    const val P2P_CHANNEL_AUDIO = "audio"
}
