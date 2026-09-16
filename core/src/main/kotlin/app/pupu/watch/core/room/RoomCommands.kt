package app.pupu.watch.core.room

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.rights.Permission

sealed interface RoomCommand {
    data class Join(
        val participantId: ParticipantId,
        val installationId: InstallationId,
        val sessionId: SessionId,
        val nickname: String,
        val atMs: Long,
    ) : RoomCommand

    data class Leave(val participantId: ParticipantId, val atMs: Long) : RoomCommand
    data class ConnectionLost(val participantId: ParticipantId, val atMs: Long) : RoomCommand
    data class ReconnectExpired(val participantId: ParticipantId, val atMs: Long) : RoomCommand
    data class Reconnect(
        val participantId: ParticipantId,
        val newSessionId: SessionId,
        val atMs: Long,
    ) : RoomCommand
    data class Kick(val actor: InstallationId, val target: ParticipantId, val atMs: Long) : RoomCommand
    data class Ban(val actor: InstallationId, val target: ParticipantId, val atMs: Long) : RoomCommand
    data class Unban(val actor: InstallationId, val targetInstallation: InstallationId) : RoomCommand
    data class TransferOwnership(val actor: InstallationId, val target: ParticipantId) : RoomCommand
    data class SetRoomName(val actor: InstallationId, val name: String) : RoomCommand
    data class SetVisibility(val actor: InstallationId, val visibility: RoomVisibility) : RoomCommand
    data class SetAccessMode(val actor: InstallationId, val accessMode: RoomAccessMode) : RoomCommand
    data class SetManualApproval(val actor: InstallationId, val required: Boolean) : RoomCommand
    data class SetPasswordRequired(val actor: InstallationId, val required: Boolean) : RoomCommand
    data class SetDefaultPermission(
        val actor: InstallationId,
        val permission: Permission,
        val allowed: Boolean,
    ) : RoomCommand
    data class SetIndividualPermission(
        val actor: InstallationId,
        val target: InstallationId,
        val permission: Permission,
        val allowed: Boolean,
    ) : RoomCommand
    data class Tick(val atMs: Long) : RoomCommand
}
