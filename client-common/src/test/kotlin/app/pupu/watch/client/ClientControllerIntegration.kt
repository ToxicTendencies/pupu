package app.pupu.watch.client

import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomVisibility
import java.nio.file.Files

fun main() {
    val aDir = Files.createTempDirectory("pupu-controller-a").toFile()
    val bDir = Files.createTempDirectory("pupu-controller-b").toFile()
    val endpoints = BackendEndpoints("ws://127.0.0.1:1/ws")
    val a = RoomClientController(aDir, endpoints)
    val b = RoomClientController(bDir, endpoints)
    try {
        b.startLanDiscovery()
        a.createLanRoom(RoomSettings(name = "Controller LAN", visibility = RoomVisibility.VISIBLE))
        waitUntil(5_000) { a.state().room != null }
        waitUntil(5_000) { b.state().localRooms.any { it.advertisement.name == "Controller LAN" } }
        val discovered = b.state().localRooms.first { it.advertisement.name == "Controller LAN" }
        b.joinLanRoom(discovered)
        waitUntil(7_000) { b.state().room?.participants?.size == 2 }
        waitUntil(7_000) { a.state().room?.participants?.size == 2 }
        check(b.state().room?.settings?.name == "Controller LAN")

        // The actual stage-1 controller must survive transport-host departure, not only the low-level session test.
        a.close()
        waitUntil(10_000) {
            b.state().connectionState == app.pupu.watch.core.network.ConnectionState.CONNECTED &&
                b.state().room?.participants?.size == 1
        }
        b.setRoomName("Migrated Controller LAN")
        waitUntil(5_000) { b.state().room?.settings?.name == "Migrated Controller LAN" }
    } finally {
        a.close()
        b.close()
        aDir.deleteRecursively()
        bDir.deleteRecursively()
    }
    println("CLIENT_CONTROLLER_INTEGRATION_OK")
}

private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(20)
    }
    error("Timed out waiting for client controller condition")
}
