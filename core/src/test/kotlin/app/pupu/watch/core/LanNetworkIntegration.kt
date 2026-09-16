package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.lan.LanRoomAdvertisement
import app.pupu.watch.core.network.lan.LanRoomClient
import app.pupu.watch.core.network.lan.LanRoomHost
import app.pupu.watch.core.network.lan.LanRoomHostOptions
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.Presence
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomEngine
import java.net.InetAddress

fun main() {
    val identities = IdentityService()
    val ownerIdentity = identities.createInstallation(GuestProfile("Owner"))
    val guestIdentity = identities.createInstallation(GuestProfile("Guest"))
    val ownerParticipant = Participant(
        id = ParticipantId("owner-p"),
        installationId = ownerIdentity.installationId,
        sessionId = identities.createSessionId(),
        nickname = "Owner",
        joinedAtMs = System.currentTimeMillis(),
    )
    val roomId = RoomId("lan-integration-room")
    val initial = RoomEngine().create(roomId, ownerParticipant, System.currentTimeMillis())
    val host = LanRoomHost(
        initial,
        ownerIdentity,
        ownerParticipant.sessionId,
        options = LanRoomHostOptions(bindAddress = InetAddress.getLoopbackAddress(), reconnectTimeoutMs = 2_000),
    )
    host.use {
        host.start()
        val ad = host.advertisement("LAN test")
        val guestParticipant = ParticipantId("guest-p")
        val firstSession = identities.createSessionId()
        LanRoomClient(InetAddress.getLoopbackAddress(), ad, guestIdentity, firstSession).use { guest ->
            guest.connect()
            guest.join(roomId, guestParticipant, "Guest")
            check(guest.awaitMessage("room_joined") != null)
            val joined = guest.decodeSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            check(joined.participants.size == 2)
            check(joined.participants.getValue(guestParticipant).presence == Presence.CONNECTED)

            guest.roomCommand(roomId, guestParticipant, mapOf(
                "type" to "set_default_permission",
                "permission" to Permission.SCREEN_SHARE.name,
                "allowed" to true,
            ))
            check(guest.awaitMessage("error") != null) { "Ordinary LAN participant must not get admin rights" }

            host.executeLocal(RoomCommand.SetDefaultPermission(ownerIdentity.installationId, Permission.SCREEN_SHARE, true))
            val updated = guest.decodeSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            check(updated.permissions.defaults.getValue(Permission.SCREEN_SHARE))
        }

        waitUntil(2_000) { host.snapshot().participants[guestParticipant]?.presence == Presence.RECONNECTING }

        LanRoomClient(InetAddress.getLoopbackAddress(), ad, guestIdentity, identities.createSessionId()).use { resumed ->
            resumed.connect()
            resumed.resume(roomId, guestParticipant)
            check(resumed.awaitMessage("room_resumed") != null)
            val snapshot = resumed.decodeSnapshot(requireNotNull(resumed.awaitMessage("room_snapshot")))
            check(snapshot.participants.getValue(guestParticipant).presence == Presence.CONNECTED)
        }

        // The discovery-advertised host identity is pinned into the secure handshake.
        val wrongAdvertisement = LanRoomAdvertisement(
            roomId = ad.roomId,
            name = ad.name,
            tcpPort = ad.tcpPort,
            hostInstallationId = InstallationId("i_not-the-real-host"),
            requiresPassword = false,
            requiresApproval = false,
        )
        val mismatch = runCatching {
            LanRoomClient(InetAddress.getLoopbackAddress(), wrongAdvertisement, guestIdentity, identities.createSessionId()).use { it.connect() }
        }
        check(mismatch.isFailure) { "Client must reject a LAN host whose identity differs from discovery" }
    }

    println("LAN_NETWORK_INTEGRATION_OK")
}

private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(10)
    }
    error("Timed out waiting for condition")
}
