package app.pupu.watch.core.room

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.SessionId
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
    val activeScreenShareInstallationId: InstallationId? = null,
    val activeScreenShareSourceId: SourceId? = null,
    val remoteControlParticipantId: ParticipantId? = null,
) {
    fun roleOf(installationId: InstallationId): RoomRole = when (installationId) {
        primaryOwnerInstallationId -> RoomRole.PRIMARY_OWNER
        temporaryOwnerInstallationId -> RoomRole.TEMPORARY_OWNER
        else -> RoomRole.PARTICIPANT
    }

    fun connectedParticipants(): List<Participant> =
        participants.values.filter { it.presence == Presence.CONNECTED }
}
