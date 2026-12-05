package app.pupu.watch.core.network

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.playback.PlaybackRules
import app.pupu.watch.core.playback.PlaybackWireCodec
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomVisibility
import app.pupu.watch.core.room.RoomAccessMode
import app.pupu.watch.core.source.SourceType

object RoomCommandWireCodec {
    fun decode(command: Map<String, Any?>, actor: InstallationId, atMs: Long): RoomCommand = when (val type = command.string("type")) {
        "kick" -> RoomCommand.Kick(actor, ParticipantId(command.string("targetParticipantId")), atMs)
        "ban" -> RoomCommand.Ban(actor, ParticipantId(command.string("targetParticipantId")), atMs)
        "unban" -> RoomCommand.Unban(actor, InstallationId(command.string("targetInstallationId")))
        "transfer_ownership" -> RoomCommand.TransferOwnership(actor, ParticipantId(command.string("targetParticipantId")))
        "set_room_name" -> RoomCommand.SetRoomName(actor, command.string("name"))
        "set_visibility" -> RoomCommand.SetVisibility(actor, RoomVisibility.valueOf(command.string("visibility")))
        "set_access_mode" -> RoomCommand.SetAccessMode(actor, RoomAccessMode.valueOf(command.string("accessMode")))
        "set_manual_approval" -> RoomCommand.SetManualApproval(actor, command.boolean("required"))
        "set_password_required" -> RoomCommand.SetPasswordRequired(actor, command.boolean("required"))
        "set_default_permission" -> RoomCommand.SetDefaultPermission(
            actor,
            Permission.valueOf(command.string("permission")),
            command.boolean("allowed"),
        )
        "set_individual_permission" -> RoomCommand.SetIndividualPermission(
            actor,
            InstallationId(command.string("targetInstallationId")),
            Permission.valueOf(command.string("permission")),
            command.boolean("allowed"),
        )
        // §123: the wire carries the actor's installation id (what the sender knows about
        // itself); the engine resolves the participant, exactly like the backend does.
        "share_screen" -> RoomCommand.ShareScreen(
            actorInstallationId = InstallationId(command.string("installationId")),
            screenShareId = command.string("screenShareId"),
            sourceId = command.optionalString("sourceId")?.let(::SourceId),
            sourceType = SourceType.valueOf(command.string("sourceType")),
            atMs = atMs,
        )
        "stop_share_screen" -> RoomCommand.StopShareScreen(
            actorInstallationId = InstallationId(command.string("installationId")),
            atMs = atMs,
        )
        // §66: audio screen share — same wire shape as the screen commands, no source type.
        "share_audio" -> RoomCommand.ShareAudio(
            actorInstallationId = InstallationId(command.string("installationId")),
            audioShareId = command.string("audioShareId"),
            atMs = atMs,
        )
        "stop_share_audio" -> RoomCommand.StopShareAudio(
            actorInstallationId = InstallationId(command.string("installationId")),
            atMs = atMs,
        )
        // §124 multi-view: sourceId is minted by the engine (backend mirrors with
        // crypto.randomUUID); the wire carries the source description only. render and
        // localFile are decoded exactly like `playback_start`, so both paths report the
        // same codes.
        "playback_stream_start" -> RoomCommand.PlaybackStreamStart(
            actorInstallationId = actor,
            url = command.string("url"),
            title = command.optionalString("title"),
            localFile = PlaybackWireCodec.decodeLocalFile(command["localFile"]),
            render = PlaybackRules.validateRender(command["render"]),
            positionMs = command.optionalLong("positionMs"),
            atMs = atMs,
        )
        "playback_stream_stop" -> RoomCommand.PlaybackStreamStop(
            actorInstallationId = actor,
            sourceId = command.string("sourceId"),
            atMs = atMs,
        )
        else -> throw WireFormatException("Unsupported room command: $type")
    }
}
