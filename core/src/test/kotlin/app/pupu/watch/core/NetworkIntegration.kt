package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.ConnectionState
import app.pupu.watch.core.network.InternetRoomClient
import app.pupu.watch.core.network.InternetRoomConnector
import app.pupu.watch.core.network.InternetRoomEntry
import app.pupu.watch.core.network.InternetRoomCreateOptions
import app.pupu.watch.core.network.InternetRoomSession
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.rights.PermissionPolicy
import app.pupu.watch.core.room.RoomSettings

fun main(args: Array<String>) {
    val endpoint = requireNotNull(args.firstOrNull()) { "WebSocket endpoint argument required" }
    val unavailableEndpoint = args.getOrNull(1)
    val identities = IdentityService()
    val ownerIdentity = identities.createInstallation(GuestProfile("Owner"))
    val guestIdentity = identities.createInstallation(GuestProfile("Guest"))

    if (unavailableEndpoint != null) {
        InternetRoomConnector(identities).connect(
            BackendEndpoints(unavailableEndpoint, listOf(endpoint)),
            ownerIdentity,
            timeoutPerEndpointMs = 1_500,
        ).use { connected ->
            check(connected.endpoint == endpoint) { "Connector must fall back to the working endpoint" }
        }
    }

    val roomId = RoomId("integration-room")
    InternetRoomSession(
        endpoints = BackendEndpoints(endpoint),
        identity = ownerIdentity,
        roomId = roomId,
        participantId = "owner-participant",
        nickname = "Owner",
        identityService = identities,
        timeoutPerEndpointMs = 1_500,
    ).use { owner ->
        val initialPermissions = PermissionPolicy().withDefault(Permission.SERVICE_VIDEO, true)
        val ownerSnapshot = owner.connect(
            InternetRoomEntry.CREATE,
            createOptions = InternetRoomCreateOptions(RoomSettings(), null, initialPermissions),
        )
        check(owner.connectionState == ConnectionState.CONNECTED)
        check(ownerSnapshot.primaryOwnerInstallationId == ownerIdentity.installationId)
        check(ownerSnapshot.permissions.defaults.getValue(Permission.SERVICE_VIDEO))

        InternetRoomClient(endpoint, guestIdentity, identities.createSessionId()).use { guest ->
            guest.connectAndAuthenticate()
            guest.joinRoom(roomId, "guest-participant", "Guest")
            check(guest.awaitMessage("room_joined") != null)
            val joined = guest.decodeRoomSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            check(joined.participants.size == 2)

            guest.roomCommand(roomId, mapOf(
                "type" to "set_default_permission",
                "permission" to Permission.SCREEN_SHARE.name,
                "allowed" to true,
            ))
            val denied = requireNotNull(guest.awaitMessage("error"))
            check(denied.payload["code"] == "ADMIN_REQUIRED")

            owner.roomCommand(mapOf(
                "type" to "set_default_permission",
                "permission" to Permission.SCREEN_SHARE.name,
                "allowed" to true,
            ))
            var updated = guest.decodeRoomSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            while (!updated.permissions.defaults.getValue(Permission.SCREEN_SHARE)) {
                updated = guest.decodeRoomSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            }
            check(updated.permissions.defaults.getValue(Permission.SCREEN_SHARE))

            // Abrupt socket loss must not create a new participant. The session reauthenticates with
            // a fresh sessionId and resumes the existing owner membership automatically.
            owner.abortTransportForTest()
            waitUntil(8_000) { owner.successfulReconnects >= 1 && owner.connectionState == ConnectionState.CONNECTED }
            val resumed = requireNotNull(owner.lastSnapshot)
            check(resumed.participants.size == 2)
            check(resumed.participants.getValue(ParticipantId("owner-participant")).installationId == ownerIdentity.installationId)
            check(resumed.participants.getValue(ParticipantId("owner-participant")).presence.name == "CONNECTED")
            check(resumed.primaryOwnerInstallationId == ownerIdentity.installationId)

            // Commands remain usable after transparent resume.
            owner.roomCommand(mapOf(
                "type" to "set_default_permission",
                "permission" to Permission.WEB_SOURCE.name,
                "allowed" to true,
            ))
            var afterReconnect = guest.decodeRoomSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            while (!afterReconnect.permissions.defaults.getValue(Permission.WEB_SOURCE)) {
                afterReconnect = guest.decodeRoomSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            }

            // What the «Обновить подключение» button calls: prove the room is still attached and
            // pull a fresh copy of its state without leaving the room.
            check(owner.refresh(timeoutMs = 3_000)) { "Refresh must succeed on a healthy connection" }

            // Recovery is not one-shot: a second abrupt drop must resume the same membership again.
            owner.abortTransportForTest()
            waitUntil(8_000) { owner.successfulReconnects >= 2 && owner.connectionState == ConnectionState.CONNECTED }
            val resumedTwice = requireNotNull(owner.lastSnapshot)
            check(resumedTwice.participants.getValue(ParticipantId("owner-participant")).installationId == ownerIdentity.installationId)
            check(resumedTwice.participants.getValue(ParticipantId("owner-participant")).presence.name == "CONNECTED")
        }
    }

    println("NETWORK_INTEGRATION_OK")
}

private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(20)
    }
    error("Timed out waiting for condition")
}
