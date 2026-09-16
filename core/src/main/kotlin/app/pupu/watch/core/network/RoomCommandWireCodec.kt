package app.pupu.watch.core.network

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomCommand

object RoomCommandWireCodec {
    fun decode(command: Map<String, Any?>, actor: InstallationId, atMs: Long): RoomCommand = when (val type = command.string("type")) {
        "kick" -> RoomCommand.Kick(actor, ParticipantId(command.string("targetParticipantId")), atMs)
        "ban" -> RoomCommand.Ban(actor, ParticipantId(command.string("targetParticipantId")), atMs)
        "unban" -> RoomCommand.Unban(actor, InstallationId(command.string("targetInstallationId")))
        "transfer_ownership" -> RoomCommand.TransferOwnership(actor, ParticipantId(command.string("targetParticipantId")))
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
