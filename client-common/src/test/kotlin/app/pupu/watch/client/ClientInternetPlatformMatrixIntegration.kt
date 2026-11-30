package app.pupu.watch.client

import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.ConnectionState
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomSettings
import java.nio.file.Files

/**
 * Logical platform matrix through the same controller used by Windows and Android shells.
 * This verifies shared room/network behaviour, not Android OS permission/multicast APIs.
 */
fun main(args: Array<String>) {
    val endpoint = requireNotNull(args.firstOrNull()) { "WebSocket endpoint argument required" }
    val pairs = listOf(
        "Windows" to "Windows",
        "Windows" to "Android",
        "Android" to "Windows",
        "Android" to "Android",
    )
    pairs.forEachIndexed { index, (ownerPlatform, guestPlatform) ->
        verifyPair(endpoint, index, ownerPlatform, guestPlatform)
    }
    println("CLIENT_INTERNET_PLATFORM_MATRIX_OK")
}

private fun verifyPair(endpoint: String, index: Int, ownerPlatform: String, guestPlatform: String) {
    val ownerDir = Files.createTempDirectory("pupu-matrix-owner-$index").toFile()
    val guestDir = Files.createTempDirectory("pupu-matrix-guest-$index").toFile()
    val endpoints = BackendEndpoints(endpoint)
    val owner = RoomClientController(ownerDir, endpoints)
    val guest = RoomClientController(guestDir, endpoints)
    try {
        owner.updateProfile("$ownerPlatform owner $index")
        guest.updateProfile("$guestPlatform guest $index")
        owner.createInternetRoom(RoomSettings(name = "$ownerPlatform->$guestPlatform $index"))
        waitUntil(8_000) { owner.state().connectionState == ConnectionState.CONNECTED && owner.state().room != null }
        val room = requireNotNull(owner.state().room)
        guest.joinRoom(RoomLocator.displayCode(room.id))
        waitUntil(8_000) { guest.state().connectionState == ConnectionState.CONNECTED && guest.state().room?.participants?.size == 2 }
        waitUntil(8_000) { owner.state().room?.participants?.size == 2 }

        check(guest.state().room?.primaryOwnerInstallationId == owner.identity.installationId)
        owner.setDefaultPermission(Permission.CHAT, false)
        waitUntil(5_000) { guest.state().room?.permissions?.defaults?.get(Permission.CHAT) == false }

        guest.leaveCurrent()
        waitUntil(5_000) { guest.state().room == null }
        waitUntil(5_000) { owner.state().room?.participants?.size == 1 }
        owner.leaveCurrent()
        waitUntil(5_000) { owner.state().room == null }
    } finally {
        owner.close()
        guest.close()
        ownerDir.deleteRecursively()
        guestDir.deleteRecursively()
    }
}

private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(20)
    }
    error("Timed out waiting for platform-matrix condition")
}
