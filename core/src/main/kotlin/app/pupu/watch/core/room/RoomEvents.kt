package app.pupu.watch.core.room

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.rights.Permission

sealed interface RoomEvent {
    data class ParticipantJoined(val participant: Participant) : RoomEvent
    data class ParticipantLeft(val participantId: ParticipantId) : RoomEvent
    data class ParticipantReconnecting(val participantId: ParticipantId) : RoomEvent
    data class ParticipantReconnected(
        val participantId: ParticipantId,
        val newSessionId: SessionId,
    ) : RoomEvent
    data class ParticipantBanned(
        val participantId: ParticipantId,
        val installationId: InstallationId,
    ) : RoomEvent
    data class InstallationUnbanned(val installationId: InstallationId) : RoomEvent
    data class TemporaryOwnerChanged(val installationId: InstallationId?) : RoomEvent
    data class PrimaryOwnerChanged(val installationId: InstallationId) : RoomEvent
    data class RoomNameChanged(val name: String) : RoomEvent
    data class VisibilityChanged(val visibility: RoomVisibility) : RoomEvent
    data class AccessModeChanged(val accessMode: RoomAccessMode) : RoomEvent
    data class ManualApprovalChanged(val required: Boolean) : RoomEvent
    data class PasswordRequirementChanged(val required: Boolean) : RoomEvent
    data class DefaultPermissionChanged(val permission: Permission, val allowed: Boolean) : RoomEvent
    data class IndividualPermissionChanged(
        val installationId: InstallationId,
        val permission: Permission,
        val allowed: Boolean,
    ) : RoomEvent
    data class LifecycleChanged(
        val lifecycle: RoomLifecycle,
        val atMs: Long,
    ) : RoomEvent
}
