package app.pupu.watch.core.network

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomVisibility
import app.pupu.watch.core.room.RoomAccessMode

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
        else -> throw WireFormatException("Unsupported room command: $type")
    }
}
