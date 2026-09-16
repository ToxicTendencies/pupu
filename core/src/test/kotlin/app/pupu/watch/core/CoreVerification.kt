package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.ConnectionState
import app.pupu.watch.core.network.lan.LanDiscoveryCodec
import app.pupu.watch.core.network.lan.LanRoomAdvertisement
import app.pupu.watch.core.network.ConnectionSupervisor
import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.protocol.ProtocolVersion
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.storage.FileIdentityStore
import app.pupu.watch.core.storage.FileRoomSnapshotStore
import app.pupu.watch.core.room.*
import app.pupu.watch.core.source.ContentSource
import app.pupu.watch.core.source.SourceState
import app.pupu.watch.core.source.SourceType
import java.nio.file.Files

private fun participant(
    id: String,
    installation: String,
    joinedAt: Long,
): Participant = Participant(
    id = ParticipantId(id),
    installationId = InstallationId(installation),
    sessionId = SessionId("session-$id"),
    nickname = id,
    joinedAtMs = joinedAt,
)

private fun expectViolation(block: () -> Unit) {
    try {
        block()
        error("Expected RoomRuleViolation")
    } catch (_: RoomRuleViolation) {
    }
}

fun main() {
    val engine = RoomEngine()
    var room = engine.create(RoomId("room-1"), participant("p1", "owner", 0), 0)
    check(room.lifecycle == RoomLifecycle.ACTIVE)

    room = engine.handle(room, RoomCommand.Join(ParticipantId("p2"), InstallationId("u2"), SessionId("s2"), "B", 10))
    room = engine.handle(room, RoomCommand.Join(ParticipantId("p3"), InstallationId("u3"), SessionId("s3"), "C", 20))

    room = engine.handle(room, RoomCommand.ConnectionLost(ParticipantId("p1"), 30))
    check(room.temporaryOwnerInstallationId == InstallationId("u2")) { "Oldest connected participant must become temporary owner" }

    room = engine.handle(room, RoomCommand.Reconnect(ParticipantId("p1"), SessionId("owner-new"), 40))
    check(room.temporaryOwnerInstallationId == null) { "Primary owner must automatically regain authority" }

    room = engine.handle(room, RoomCommand.SetDefaultPermission(InstallationId("owner"), Permission.SCREEN_SHARE, true))
    room = engine.handle(room, RoomCommand.SetIndividualPermission(InstallationId("owner"), InstallationId("u2"), Permission.SCREEN_SHARE, false))
    check(room.permissions.isAllowed(InstallationId("u3"), Permission.SCREEN_SHARE))
    check(!room.permissions.isAllowed(InstallationId("u2"), Permission.SCREEN_SHARE))

    room = engine.handle(room, RoomCommand.Ban(InstallationId("owner"), ParticipantId("p3"), 50))
    check(InstallationId("u3") in room.bannedInstallations)
    expectViolation {
        engine.handle(room, RoomCommand.Join(ParticipantId("p4"), InstallationId("u3"), SessionId("s4"), "C2", 60))
    }

    room = engine.handle(room, RoomCommand.Unban(InstallationId("owner"), InstallationId("u3")))
    check(InstallationId("u3") !in room.bannedInstallations)

    room = engine.handle(room, RoomCommand.TransferOwnership(InstallationId("owner"), ParticipantId("p2")))
    check(room.primaryOwnerInstallationId == InstallationId("u2"))
    expectViolation {
        engine.handle(room, RoomCommand.TransferOwnership(InstallationId("owner"), ParticipantId("p1")))
    }

    room = engine.handle(room, RoomCommand.Leave(ParticipantId("p1"), 100))
    room = engine.handle(room, RoomCommand.Leave(ParticipantId("p2"), 110))
    check(room.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD)
    room = engine.handle(room, RoomCommand.Tick(110 + 9 * 60 * 1000L))
    check(room.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD)
    room = engine.handle(room, RoomCommand.Tick(110 + 10 * 60 * 1000L))
    check(room.lifecycle == RoomLifecycle.DESTROYED)

    check(ProtocolVersion(1, 2).isCompatibleWith(ProtocolVersion(1, 9)))
    check(!ProtocolVersion(1, 2).isCompatibleWith(ProtocolVersion(2, 0)))

    val connection = ConnectionSupervisor()
    connection.beginInitialConnect(0)
    check(connection.update(1_000) == ConnectionState.CONNECTING)
    check(connection.update(3_000) == ConnectionState.STARTING_BACKEND)
    connection.connected()
    check(connection.state == ConnectionState.CONNECTED)
    connection.connectionLost(10_000)
    check(connection.state == ConnectionState.RECONNECTING)
    connection.connected()
    check(connection.state == ConnectionState.CONNECTED)

    var solo = engine.create(RoomId("solo"), participant("solo-p", "solo-owner", 0), 0)
    solo = engine.handle(solo, RoomCommand.ConnectionLost(ParticipantId("solo-p"), 1_000))
    check(solo.lifecycle == RoomLifecycle.ACTIVE) { "Short network loss must not empty the room immediately" }
    solo = engine.handle(solo, RoomCommand.ReconnectExpired(ParticipantId("solo-p"), 20_000))
    check(solo.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD)


    var tempTest = engine.create(RoomId("temp-room"), participant("tp1", "temp-owner", 0), 0)
    tempTest = engine.handle(tempTest, RoomCommand.Join(ParticipantId("tp2"), InstallationId("temp-u2"), SessionId("temp-s2"), "B", 10))
    tempTest = engine.handle(tempTest, RoomCommand.Join(ParticipantId("tp3"), InstallationId("temp-u3"), SessionId("temp-s3"), "C", 20))
    tempTest = engine.handle(tempTest, RoomCommand.ConnectionLost(ParticipantId("tp1"), 30))
    check(tempTest.temporaryOwnerInstallationId == InstallationId("temp-u2"))
    tempTest = engine.handle(tempTest, RoomCommand.ConnectionLost(ParticipantId("tp2"), 31))
    check(tempTest.temporaryOwnerInstallationId == InstallationId("temp-u3")) { "Disconnected temporary owner must be replaced" }

    var reconnectGroup = engine.create(RoomId("reconnect-group"), participant("rg1", "rg-owner", 0), 0)
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.Join(ParticipantId("rg2"), InstallationId("rg-u2"), SessionId("rg-s2"), "B", 10))
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.ConnectionLost(ParticipantId("rg1"), 20))
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.ConnectionLost(ParticipantId("rg2"), 21))
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.ReconnectExpired(ParticipantId("rg1"), 40_000))
    check(reconnectGroup.lifecycle == RoomLifecycle.ACTIVE) { "A reconnecting participant still counts as present" }
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.Reconnect(ParticipantId("rg2"), SessionId("rg-s2-new"), 40_001))
    check(reconnectGroup.temporaryOwnerInstallationId == InstallationId("rg-u2")) { "Returning participant must regain temporary ownership when primary is absent" }


    val protectedSettings = RoomSettings(
        name = "Protected",
        visibility = RoomVisibility.HIDDEN,
        accessMode = RoomAccessMode.CLOSED,
        passwordRequired = true,
        manualApproval = true,
    )
    var protectedRoom = engine.create(RoomId("protected"), participant("protected-owner", "protected-install", 0), 0, protectedSettings)
    val verifier = RoomPassword.create("password")
    val invite = RoomInvite.createToken()
    val candidate = AdmissionCandidate(
        "request-1", ParticipantId("protected-guest"), InstallationId("protected-guest-install"),
        SessionId("protected-session"), "Guest", 1,
    )
    check(RoomAdmission.evaluate(protectedRoom, RoomAdmissionSecrets(verifier), candidate, "password", null) ==
        AdmissionDecision.Reject(AdmissionRejectionReason.CLOSED_ROOM))
    val pendingDecision = RoomAdmission.evaluate(
        protectedRoom, RoomAdmissionSecrets(verifier, setOf(RoomInvite.hashToken(invite))), candidate, "password", invite
    )
    check(pendingDecision is AdmissionDecision.Pending)
    protectedRoom = engine.handle(protectedRoom, RoomCommand.SetRoomName(InstallationId("protected-install"), "Renamed"))
    check(protectedRoom.settings.name == "Renamed")

    val generatedRoomId = RoomLocator.newRoomId()
    val parsedLocator = RoomLocator.parse(RoomLocator.link(generatedRoomId, "invite-token"))
    check(parsedLocator.roomId == generatedRoomId && parsedLocator.inviteToken == "invite-token")

    val identityService = IdentityService()
    val localIdentity = identityService.createInstallation(GuestProfile("Tester", "avatar.png", "description"))
    val authSession = identityService.createSessionId()
    val nonce = "challenge-nonce"
    val signature = identityService.signAuthenticationChallenge(localIdentity, authSession, nonce)
    check(identityService.verifyAuthenticationProof(
        localIdentity.publicKeyBase64Url,
        localIdentity.installationId,
        authSession,
        nonce,
        signature,
    ))
    check(!identityService.verifyAuthenticationProof(
        localIdentity.publicKeyBase64Url,
        localIdentity.installationId,
        authSession,
        "different-nonce",
        signature,
    ))

    val tempDir = Files.createTempDirectory("pupu-core-verification").toFile()
    try {
        val identityStore = FileIdentityStore(tempDir.resolve("identity.properties"))
        identityStore.save(localIdentity)
        check(identityStore.load() == localIdentity) { "Durable identity round-trip failed" }

        val source = ContentSource(
            id = SourceId("source-1"),
            type = SourceType.SERVICE_VIDEO,
            ownerInstallationId = InstallationId("solo-owner"),
            state = SourceState.ACTIVE,
        )
        val storedRoom = solo.copy(
            sources = mapOf(source.id to source),
            permissions = solo.permissions.withDefault(Permission.SERVICE_VIDEO, true),
        )
        val roomStore = FileRoomSnapshotStore(tempDir.resolve("rooms"))
        roomStore.save(storedRoom)
        check(roomStore.load(storedRoom.id) == storedRoom) { "Durable room snapshot round-trip failed" }
        roomStore.delete(storedRoom.id)
        check(roomStore.load(storedRoom.id) == null)
    } finally {
        tempDir.deleteRecursively()
    }


    val lanAd = LanRoomAdvertisement(
        roomId = RoomId("lan-room"),
        name = "Living room",
        tcpPort = 45123,
        hostInstallationId = InstallationId("lan-host"),
        requiresPassword = true,
        requiresApproval = false,
    )
    check(LanDiscoveryCodec.decode(LanDiscoveryCodec.encode(lanAd)) == lanAd)

    println("CORE_VERIFICATION_OK")
}
