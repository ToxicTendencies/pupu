package app.pupu.watch.core.room

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.source.SourceType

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

    // Screen share commands. They carry the actor's installation id (that is what the wire
    // has) and the engine resolves the participant from it — same shape as the backend.
    data class ShareScreen(
        val actorInstallationId: InstallationId,
        val screenShareId: String,
        val sourceId: SourceId?,
        val sourceType: SourceType,
        val atMs: Long,
    ) : RoomCommand

    data class StopShareScreen(val actorInstallationId: InstallationId, val atMs: Long) : RoomCommand

    // §66 audio screen share: same shape as the screen commands, no source type.
    data class ShareAudio(
        val actorInstallationId: InstallationId,
        val audioShareId: String,
        val atMs: Long,
    ) : RoomCommand

    data class StopShareAudio(val actorInstallationId: InstallationId, val atMs: Long) : RoomCommand

    // §124 multi-view: publish one more stream next to the primary playback. The wire codec
    // decodes the source description (render/localFile like `playback_start`); url, title
    // and position are validated in the engine, exactly like the backend's decide.
    data class PlaybackStreamStart(
        val actorInstallationId: InstallationId,
        val url: String,
        val title: String?,
        val localFile: LocalFileShare?,
        val render: PlaybackRender,
        val positionMs: Long?,
        val atMs: Long,
    ) : RoomCommand

    data class PlaybackStreamStop(
        val actorInstallationId: InstallationId,
        val sourceId: String,
        val atMs: Long,
    ) : RoomCommand

    // Remote control commands
    data class CursorPosition(
        val participantId: ParticipantId,
        val x: Float,
        val y: Float,
        val atMs: Long,
    ) : RoomCommand

    data class MouseClick(
        val participantId: ParticipantId,
        val button: Int,
        val x: Float,
        val y: Float,
        val atMs: Long,
    ) : RoomCommand

    data class KeyboardInput(
        val participantId: ParticipantId,
        val key: String,
        val type: String, // "keydown", "keyup", "keypress"
        val modifiers: List<String> = emptyList(),
        val atMs: Long,
    ) : RoomCommand
}
