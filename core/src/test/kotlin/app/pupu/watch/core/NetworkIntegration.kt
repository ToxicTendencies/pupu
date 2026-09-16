package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.InternetRoomClient
import app.pupu.watch.core.network.InternetRoomConnector
import app.pupu.watch.core.rights.Permission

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

    InternetRoomClient(endpoint, ownerIdentity, identities.createSessionId()).use { owner ->
        owner.connectAndAuthenticate()
        check(owner.connectionState.name == "CONNECTED")
        val roomId = RoomId("integration-room")
        owner.createRoom(roomId, "owner-participant", "Owner")
        check(owner.awaitMessage("room_created") != null)
        val ownerSnapshot = owner.decodeRoomSnapshot(requireNotNull(owner.awaitMessage("room_snapshot")))
        check(ownerSnapshot.primaryOwnerInstallationId == ownerIdentity.installationId)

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

            owner.roomCommand(roomId, mapOf(
                "type" to "set_default_permission",
                "permission" to Permission.SCREEN_SHARE.name,
                "allowed" to true,
            ))
            check(owner.awaitMessage("room_command_ack") != null)
            var updated = guest.decodeRoomSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            while (!updated.permissions.defaults.getValue(Permission.SCREEN_SHARE)) {
                updated = guest.decodeRoomSnapshot(requireNotNull(guest.awaitMessage("room_snapshot")))
            }
            check(updated.permissions.defaults.getValue(Permission.SCREEN_SHARE))
        }
    }

    println("NETWORK_INTEGRATION_OK")
}
