package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.lan.LanRoomClient
import app.pupu.watch.core.network.lan.LanRoomHost
import app.pupu.watch.core.network.lan.LanRoomHostOptions
import app.pupu.watch.core.room.*
import java.net.InetAddress

fun main() {
    val identities = IdentityService()
    val ownerIdentity = identities.createInstallation(GuestProfile("Owner"))
    val guestIdentity = identities.createInstallation(GuestProfile("Guest"))
    val ownerParticipant = Participant(
        id = ParticipantId("owner-admission-p"),
        installationId = ownerIdentity.installationId,
        sessionId = identities.createSessionId(),
        nickname = "Owner",
        joinedAtMs = System.currentTimeMillis(),
    )
    val settings = RoomSettings(
        name = "Private LAN",
        visibility = RoomVisibility.HIDDEN,
        accessMode = RoomAccessMode.CLOSED,
        passwordRequired = true,
        manualApproval = true,
    )
    val roomId = RoomId("lan-admission-room")
    val initial = RoomEngine().create(roomId, ownerParticipant, System.currentTimeMillis(), settings)
    val passwordVerifier = RoomPassword.create("lan-secret")
    val initialSecrets = RoomAdmissionSecrets(passwordVerifier = passwordVerifier)
    val host = LanRoomHost(
        initial,
        ownerIdentity,
        ownerParticipant.sessionId,
        initialAdmissionSecrets = initialSecrets,
        options = LanRoomHostOptions(bindAddress = InetAddress.getLoopbackAddress()),
    )
    host.use {
        host.start()
        val invite = host.createInviteLocal()
        val ad = host.advertisement()
        check(ad.visibility == RoomVisibility.HIDDEN)
        check(ad.accessMode == RoomAccessMode.CLOSED)
        check(ad.requiresPassword && ad.requiresApproval)

        LanRoomClient(InetAddress.getLoopbackAddress(), ad, guestIdentity, identities.createSessionId()).use { guest ->
            guest.connect()
            guest.join(roomId, ParticipantId("guest-admission-p"), "Guest", password = "wrong", inviteToken = invite)
            val wrong = requireNotNull(guest.awaitMessage("room_join_rejected"))
            check(wrong["payload"].asObject("payload")["reason"] == "BAD_PASSWORD")

            guest.join(roomId, ParticipantId("guest-admission-p"), "Guest", password = "lan-secret", inviteToken = invite)
            val pending = requireNotNull(guest.awaitMessage("room_join_pending"))
            val requestId = pending["payload"].asObject("payload")["requestId"] as String
            waitUntilAdmission(2_000) { host.pendingAdmissionRequests().any { it.requestId == requestId } }
            host.decideAdmissionLocal(requestId, true)
            check(guest.awaitMessage("room_joined") != null)
            val material = requireNotNull(guest.awaitMessage("room_host_material"))
            val decodedSecrets = guest.decodeHostMaterial(material)
            check(decodedSecrets.passwordVerifier != null)
            check(RoomPassword.verify("lan-secret", requireNotNull(decodedSecrets.passwordVerifier)))
            val snapshot = guest.decodeSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            check(snapshot.participants.containsKey(ParticipantId("guest-admission-p")))
        }
    }
    println("LAN_ADMISSION_INTEGRATION_OK")
}

private fun waitUntilAdmission(timeoutMs: Long, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(10)
    }
    error("Timed out waiting for admission request")
}
