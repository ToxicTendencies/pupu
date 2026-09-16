package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.ConnectionState
import app.pupu.watch.core.network.lan.DiscoveredLanRoom
import app.pupu.watch.core.network.lan.LanMigrationDirectory
import app.pupu.watch.core.network.lan.LanRoomAdvertisement
import app.pupu.watch.core.network.lan.LanRoomHost
import app.pupu.watch.core.network.lan.LanRoomHostOptions
import app.pupu.watch.core.network.lan.LanRoomSession
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.Presence
import app.pupu.watch.core.room.RoomEngine
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

fun main() {
    val identities = IdentityService()
    val ownerIdentity = identities.createInstallation(GuestProfile("Owner"))
    val bIdentity = identities.createInstallation(GuestProfile("B"))
    val cIdentity = identities.createInstallation(GuestProfile("C"))
    val ownerParticipant = Participant(
        id = ParticipantId("owner"),
        installationId = ownerIdentity.installationId,
        sessionId = identities.createSessionId(),
        nickname = "Owner",
        joinedAtMs = System.currentTimeMillis(),
    )
    val roomId = RoomId("lan-migration-room")
    val initial = RoomEngine().create(roomId, ownerParticipant, System.currentTimeMillis())
    val initialHost = LanRoomHost(
        initial,
        ownerIdentity,
        ownerParticipant.sessionId,
        options = LanRoomHostOptions(bindAddress = InetAddress.getLoopbackAddress(), reconnectTimeoutMs = 1_200),
    )
    initialHost.start()

    val initialAd = initialHost.advertisement("Migration test")
    val discovered = DiscoveredLanRoom(initialAd, InetAddress.getLoopbackAddress(), System.currentTimeMillis())
    val directory = InMemoryMigrationDirectory(InetAddress.getLoopbackAddress())

    val b = LanRoomSession(
        discovered,
        bIdentity,
        ParticipantId("b"),
        "B",
        identities,
        directory,
        LanRoomHostOptions(bindAddress = InetAddress.getLoopbackAddress(), reconnectTimeoutMs = 1_200),
        electionRoundTimeoutMs = 600,
    )
    val c = LanRoomSession(
        discovered,
        cIdentity,
        ParticipantId("c"),
        "C",
        identities,
        directory,
        LanRoomHostOptions(bindAddress = InetAddress.getLoopbackAddress(), reconnectTimeoutMs = 1_200),
        electionRoundTimeoutMs = 600,
    )

    b.use {
        c.use {
            b.join()
            Thread.sleep(10) // deterministic joinedAt ordering: B precedes C.
            c.join()
            waitUntil(2_000) { b.lastSnapshot?.participants?.size == 3 && c.lastSnapshot?.participants?.size == 3 }

            // Simulate sudden death of the machine/process that held the LAN transport.
            initialHost.close()

            waitUntil(5_000) {
                b.connectionState == ConnectionState.CONNECTED &&
                    c.connectionState == ConnectionState.CONNECTED &&
                    b.migrationCount >= 1 && c.migrationCount >= 1
            }
            check(b.isTransportHost) { "The deterministic first surviving candidate must become LAN transport host" }
            check(!c.isTransportHost)

            val cSnapshot = requireNotNull(c.lastSnapshot)
            check(cSnapshot.participants.getValue(ParticipantId("b")).presence == Presence.CONNECTED)
            check(cSnapshot.participants.getValue(ParticipantId("c")).presence == Presence.CONNECTED)
            check(cSnapshot.temporaryOwnerInstallationId == bIdentity.installationId) {
                "Room ownership continuity must survive transport-host migration"
            }

            // The dead old host was inherited as RECONNECTING and must expire on the replacement host.
            waitUntil(3_000) { b.snapshot()?.participants?.containsKey(ParticipantId("owner")) == false }
            check(b.snapshot()?.participants?.size == 2)
        }
    }

    println("LAN_HOST_MIGRATION_OK")
}

private class InMemoryMigrationDirectory(
    private val address: InetAddress,
) : LanMigrationDirectory {
    private val advertisements = ConcurrentHashMap<InstallationId, () -> LanRoomAdvertisement>()

    override fun advertise(advertisement: () -> LanRoomAdvertisement): AutoCloseable {
        val id = advertisement().hostInstallationId
        advertisements[id] = advertisement
        return AutoCloseable { advertisements.remove(id, advertisement) }
    }

    override fun awaitHost(roomId: RoomId, expectedHost: InstallationId, timeoutMs: Long): DiscoveredLanRoom? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            val ad = advertisements[expectedHost]?.invoke()
            if (ad != null && ad.roomId == roomId) return DiscoveredLanRoom(ad, address, System.currentTimeMillis())
            Thread.sleep(10)
        }
        return null
    }
}

private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(10)
    }
    error("Timed out waiting for condition")
}
