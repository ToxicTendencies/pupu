package app.pupu.watch.core

import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.boolean
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.network.long
import app.pupu.watch.core.network.optionalLong
import app.pupu.watch.core.network.optionalString
import app.pupu.watch.core.network.string
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomEngine
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.RoomVisibility
import app.pupu.watch.core.room.RoomAccessMode
import java.nio.file.Files
import java.nio.file.Path

fun main(args: Array<String>) {
    val fixturePath = Path.of(requireNotNull(args.firstOrNull()) { "Fixture path required" })
    val fixture = Json.parseObject(Files.readString(fixturePath))
    check(fixture.long("version") == 1L)
    val owner = fixture["owner"].asObject("owner")
    val engine = RoomEngine()
    var state = engine.create(
        RoomId(fixture.string("roomId")),
        Participant(
            ParticipantId(owner.string("participantId")),
            InstallationId(owner.string("installationId")),
            SessionId(owner.string("sessionId")),
            owner.string("nickname"),
            owner.long("joinedAtMs"),
        ),
        owner.long("joinedAtMs"),
    )
    val steps = fixture["steps"] as? List<*> ?: error("steps must be array")
    for ((index, rawStep) in steps.withIndex()) {
        val step = rawStep.asObject("step")
        state = engine.handle(state, decodeCommand(step["command"].asObject("command")))
        assertExpected(state, step["expect"].asObject("expect"), index)
    }
    println("CONFORMANCE_KOTLIN_OK")
}

private fun decodeCommand(value: Map<String, Any?>): RoomCommand = when (value.string("type")) {
    "join" -> RoomCommand.Join(
        ParticipantId(value.string("participantId")), InstallationId(value.string("installationId")),
        SessionId(value.string("sessionId")), value.string("nickname"), value.long("atMs"),
    )
    "leave" -> RoomCommand.Leave(ParticipantId(value.string("participantId")), value.long("atMs"))
    "connection_lost" -> RoomCommand.ConnectionLost(ParticipantId(value.string("participantId")), value.long("atMs"))
    "reconnect_expired" -> RoomCommand.ReconnectExpired(ParticipantId(value.string("participantId")), value.long("atMs"))
    "reconnect" -> RoomCommand.Reconnect(ParticipantId(value.string("participantId")), SessionId(value.string("newSessionId")), value.long("atMs"))
    "ban" -> RoomCommand.Ban(InstallationId(value.string("actorInstallationId")), ParticipantId(value.string("targetParticipantId")), value.long("atMs"))
    "unban" -> RoomCommand.Unban(InstallationId(value.string("actorInstallationId")), InstallationId(value.string("targetInstallationId")))
    "transfer_ownership" -> RoomCommand.TransferOwnership(InstallationId(value.string("actorInstallationId")), ParticipantId(value.string("targetParticipantId")))
    "set_room_name" -> RoomCommand.SetRoomName(InstallationId(value.string("actorInstallationId")), value.string("name"))
    "set_visibility" -> RoomCommand.SetVisibility(InstallationId(value.string("actorInstallationId")), RoomVisibility.valueOf(value.string("visibility")))
    "set_access_mode" -> RoomCommand.SetAccessMode(InstallationId(value.string("actorInstallationId")), RoomAccessMode.valueOf(value.string("accessMode")))
    "set_manual_approval" -> RoomCommand.SetManualApproval(InstallationId(value.string("actorInstallationId")), value.boolean("required"))
    "set_default_permission" -> RoomCommand.SetDefaultPermission(InstallationId(value.string("actorInstallationId")), Permission.valueOf(value.string("permission")), value.boolean("allowed"))
    "tick" -> RoomCommand.Tick(value.long("atMs"))
    else -> error("Unsupported conformance command ${value["type"]}")
}

private fun assertExpected(state: RoomState, expected: Map<String, Any?>, index: Int) {
    fun fail(label: String, actual: Any?, wanted: Any?): Nothing = error("Step $index $label: expected=$wanted actual=$actual")
    expected.optionalString("lifecycle")?.let { if (state.lifecycle.name != it) fail("lifecycle", state.lifecycle.name, it) }
    expected.optionalString("primaryOwnerInstallationId")?.let { if (state.primaryOwnerInstallationId.value != it) fail("primaryOwner", state.primaryOwnerInstallationId.value, it) }
    if (expected.containsKey("temporaryOwnerInstallationId")) {
        val wanted = expected.optionalString("temporaryOwnerInstallationId")
        val actual = state.temporaryOwnerInstallationId?.value
        if (actual != wanted) fail("temporaryOwner", actual, wanted)
    }
    expected.optionalLong("participantCount")?.let { if (state.participants.size.toLong() != it) fail("participantCount", state.participants.size, it) }
    expected.optionalLong("emptySinceMs")?.let { if (state.emptySinceMs != it) fail("emptySinceMs", state.emptySinceMs, it) }
    expected.optionalString("bannedContains")?.let { if (InstallationId(it) !in state.bannedInstallations) fail("bannedContains", state.bannedInstallations, it) }
    expected.optionalString("bannedNotContains")?.let { if (InstallationId(it) in state.bannedInstallations) fail("bannedNotContains", state.bannedInstallations, it) }
    (expected["presence"] as? Map<*, *>)?.forEach { (id, presence) ->
        val actual = state.participants[ParticipantId(id as String)]?.presence?.name
        if (actual != presence) fail("presence[$id]", actual, presence)
    }
    (expected["settings"] as? Map<*, *>)?.let { settings ->
        settings["name"]?.let { if (state.settings.name != it) fail("settings.name", state.settings.name, it) }
        settings["visibility"]?.let { if (state.settings.visibility.name != it) fail("settings.visibility", state.settings.visibility.name, it) }
        settings["accessMode"]?.let { if (state.settings.accessMode.name != it) fail("settings.accessMode", state.settings.accessMode.name, it) }
        settings["manualApproval"]?.let { if (state.settings.manualApproval != it) fail("settings.manualApproval", state.settings.manualApproval, it) }
    }
    (expected["defaultPermission"] as? Map<*, *>)?.forEach { (permission, allowed) ->
        val actual = state.permissions.defaults.getValue(Permission.valueOf(permission as String))
        if (actual != allowed) fail("defaultPermission[$permission]", actual, allowed)
    }
}
