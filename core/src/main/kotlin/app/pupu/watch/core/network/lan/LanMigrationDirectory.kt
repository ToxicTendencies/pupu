package app.pupu.watch.core.network.lan

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.RoomId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

interface LanMigrationDirectory {
    fun advertise(advertisement: () -> LanRoomAdvertisement): AutoCloseable
    fun awaitHost(roomId: RoomId, expectedHost: InstallationId, timeoutMs: Long): DiscoveredLanRoom?
}

/** Production LAN migration directory backed by the same multicast discovery used by the room list. */
class MulticastLanMigrationDirectory : LanMigrationDirectory {
    override fun advertise(advertisement: () -> LanRoomAdvertisement): AutoCloseable =
        LanRoomAdvertiser(advertisement, intervalMs = 350).also { it.start() }

    override fun awaitHost(roomId: RoomId, expectedHost: InstallationId, timeoutMs: Long): DiscoveredLanRoom? {
        val found = AtomicReference<DiscoveredLanRoom?>(null)
        val latch = CountDownLatch(1)
        LanRoomBrowser { room ->
            if (room.advertisement.roomId == roomId && room.advertisement.hostInstallationId == expectedHost) {
                if (found.compareAndSet(null, room)) latch.countDown()
            }
        }.use { browser ->
            browser.start()
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
        return found.get()
    }
}
