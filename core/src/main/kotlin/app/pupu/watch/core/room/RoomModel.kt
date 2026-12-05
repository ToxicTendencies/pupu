package app.pupu.watch.core.room

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.rights.PermissionPolicy
import app.pupu.watch.core.source.ContentSource
import app.pupu.watch.core.source.SourceType

enum class RoomLifecycle { CREATING, ACTIVE, EMPTY_GRACE_PERIOD, DESTROYED }
enum class Presence { CONNECTED, RECONNECTING }
enum class RoomRole { PRIMARY_OWNER, TEMPORARY_OWNER, PARTICIPANT }

data class Participant(
    val id: ParticipantId,
    val installationId: InstallationId,
    val sessionId: SessionId,
    val nickname: String,
    val joinedAtMs: Long,
    val presence: Presence = Presence.CONNECTED,
)

/** An active screen share as the room knows it (master-spec §123): who shares, what kind of
 *  source, and the wire id viewers use to open their direct channel (`p2p_want`). */
data class ScreenShareInfo(
    val id: String,
    val sourceType: SourceType,
    val sourceId: SourceId?,
    val sharedByInstallationId: InstallationId,
)

/** An active audio share (master-spec §66): same contract as [ScreenShareInfo] without a
 *  source type — which sources feed the stream is the owner's local concern. */
data class AudioShareInfo(
    val id: String,
    val sharedByInstallationId: InstallationId,
)

/** §124 multi-view: the source half of a secondary playback stream — what to show and how
 *  it renders. Playing/position/owner live in [PlaybackStreamInfo]; the queue and the
 *  synced position stay with the primary `playback_state`. */
data class PlaybackStreamSource(
    val url: String,
    val title: String? = null,
    val render: PlaybackRender = PlaybackRender.MEDIA,
    val localFile: LocalFileShare? = null,
)

/** One independently controlled stream in [RoomState.playbackStreams] (§124). The id is
 *  minted by the engine and is what viewers use in `p2p_want` and the `src:<id>` channel. */
data class PlaybackStreamInfo(
    val source: PlaybackStreamSource,
    val playing: Boolean,
    val positionMs: Long,
    val ownerInstallationId: InstallationId,
)

data class RoomState(
    val id: RoomId,
    val lifecycle: RoomLifecycle,
    val primaryOwnerInstallationId: InstallationId,
    val temporaryOwnerInstallationId: InstallationId? = null,
    val participants: Map<ParticipantId, Participant> = emptyMap(),
    val bannedInstallations: Set<InstallationId> = emptySet(),
    val settings: RoomSettings = RoomSettings(),
    val permissions: PermissionPolicy = PermissionPolicy(),
    val sources: Map<SourceId, ContentSource> = emptyMap(),
    val emptySinceMs: Long? = null,
    val createdAtMs: Long,
    val revision: Long = 0,
    val screenShare: ScreenShareInfo? = null,
    /** §66: the active audio share (null = silent room); same snapshot contract. */
    val audioShare: AudioShareInfo? = null,
    /** §124 multi-view: secondary playback streams { sourceId → info }; a snapshot from an
     *  older backend has no key, which reads as an empty map (no streams). */
    val playbackStreams: Map<String, PlaybackStreamInfo> = emptyMap(),
    val remoteControlParticipantId: ParticipantId? = null,
) {
    /** Derived from [screenShare] — one source of truth for the active sharer. */
    val activeScreenShareInstallationId: InstallationId? get() = screenShare?.sharedByInstallationId

    val activeScreenShareSourceId: SourceId? get() = screenShare?.sourceId
    fun roleOf(installationId: InstallationId): RoomRole = when (installationId) {
        primaryOwnerInstallationId -> RoomRole.PRIMARY_OWNER
        temporaryOwnerInstallationId -> RoomRole.TEMPORARY_OWNER
        else -> RoomRole.PARTICIPANT
    }

    fun connectedParticipants(): List<Participant> =
        participants.values.filter { it.presence == Presence.CONNECTED }
}
