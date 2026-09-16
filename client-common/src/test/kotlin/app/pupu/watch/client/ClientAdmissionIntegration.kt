package app.pupu.watch.client

import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.room.RoomAccessMode
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomVisibility
import java.nio.file.Files

fun main() {
    val ownerDir = Files.createTempDirectory("pupu-admission-owner").toFile()
    val guestDir = Files.createTempDirectory("pupu-admission-guest").toFile()
    val endpoints = BackendEndpoints("ws://127.0.0.1:1/ws")
    val owner = RoomClientController(ownerDir, endpoints)
    val guest = RoomClientController(guestDir, endpoints)
    try {
        guest.startLanDiscovery()
        owner.createLanRoom(
            RoomSettings(
                name = "Hidden secured LAN",
                visibility = RoomVisibility.HIDDEN,
                accessMode = RoomAccessMode.CLOSED,
                passwordRequired = true,
                manualApproval = true,
            ),
            password = "secret-pass",
        )
        waitUntilAdmission(5_000) { owner.state().room != null }
        val room = requireNotNull(owner.state().room)
        val inviteToken = owner.createInvite()
        val inviteLink = RoomLocator.link(room.id, inviteToken)

        // Hidden room must not appear in the ordinary LAN catalog.
        Thread.sleep(800)
        check(guest.state().localRooms.none { it.advertisement.roomId == room.id })

        // A locator resolves the hidden LAN beacon internally instead of falling back to the internet backend.
        guest.joinRoom(inviteLink, password = "secret-pass")
        waitUntilAdmission(6_000) { guest.state().awaitingApproval }
        waitUntilAdmission(6_000) { owner.state().pendingRequests.size == 1 }
        owner.approveJoin(owner.state().pendingRequests.single().requestId, true)
        waitUntilAdmission(6_000) { guest.state().room?.participants?.size == 2 && !guest.state().awaitingApproval }
        check(guest.state().activeTransport == ActiveTransport.LAN_CLIENT)
    } finally {
        owner.close()
        guest.close()
        ownerDir.deleteRecursively()
        guestDir.deleteRecursively()
    }
    println("CLIENT_ADMISSION_INTEGRATION_OK")
}

private fun waitUntilAdmission(timeoutMs: Long, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(20)
    }
    error("Timed out waiting for admission condition")
}
