package app.pupu.watch.core.room

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.PlaybackRender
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

    // Screen share events
    data class ScreenShareStarted(
        val participantId: ParticipantId,
        val screenShareId: String,
        val sourceId: SourceId?,
        val sourceType: app.pupu.watch.core.source.SourceType,
    ) : RoomEvent

    data class ScreenShareStopped(val participantId: ParticipantId) : RoomEvent

    // §66 audio share events
    data class AudioShareStarted(
        val participantId: ParticipantId,
        val audioShareId: String,
    ) : RoomEvent

    data class AudioShareStopped(val participantId: ParticipantId) : RoomEvent

    // §124 multi-view events: the id comes from the engine (backend mints it with
    // crypto.randomUUID), the participant resolves to the stream's owner on apply.
    data class PlaybackStreamStarted(
        val sourceId: String,
        val participantId: ParticipantId,
        val url: String,
        val title: String?,
        val render: PlaybackRender,
        val localFile: LocalFileShare?,
        val positionMs: Long,
    ) : RoomEvent

    data class PlaybackStreamStopped(val sourceId: String) : RoomEvent

    // Remote control events
    data class CursorPositionChanged(
        val participantId: ParticipantId,
        val x: Float,
        val y: Float,
    ) : RoomEvent

    data class MouseClickEvent(
        val participantId: ParticipantId,
        val button: Int,
        val x: Float,
        val y: Float,
    ) : RoomEvent

    data class KeyboardInputEvent(
        val participantId: ParticipantId,
        val key: String,
        val type: String,
        val modifiers: List<String>,
    ) : RoomEvent
}
