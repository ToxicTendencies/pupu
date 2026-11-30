package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.InternetRoomCreateOptions
import app.pupu.watch.core.network.InternetRoomEntry
import app.pupu.watch.core.network.InternetRoomJoinOptions
import app.pupu.watch.core.network.InternetRoomSession
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomVisibility
import app.pupu.watch.core.storage.FileIdentityStore
import app.pupu.watch.core.storage.FileRecoveryCapsuleStore
import java.io.File

private val ROOM_ID = RoomId("restart-recovery-room")
private const val PASSWORD = "restart-test-password"

fun main(args: Array<String>) {
    val endpoint = requireNotNull(args.getOrNull(0)) { "endpoint required" }
    val dataDirectory = File(requireNotNull(args.getOrNull(1)) { "data directory required" })
    val phase = requireNotNull(args.getOrNull(2)) { "phase required" }
    dataDirectory.mkdirs()

    val identities = IdentityService()
    val identityStore = FileIdentityStore(File(dataDirectory, "identity.properties"))
    val identity = identityStore.load() ?: identities.createInstallation(GuestProfile("Recovery Owner")).also(identityStore::save)
    val capsuleStore = FileRecoveryCapsuleStore(File(dataDirectory, "room-recovery"))

    when (phase) {
        "create-and-leave" -> {
            InternetRoomSession(
                endpoints = BackendEndpoints(endpoint),
                identity = identity,
                recoveryStore = capsuleStore,
                roomId = ROOM_ID,
                participantId = "recovery-owner-one",
                nickname = identity.profile.nickname,
                identityService = identities,
                timeoutPerEndpointMs = 1_500,
            ).use { session ->
                val room = session.connect(
                    InternetRoomEntry.CREATE,
                    createOptions = InternetRoomCreateOptions(
                        settings = RoomSettings(name = "Restart recovery", visibility = RoomVisibility.HIDDEN, passwordRequired = true),
                        password = PASSWORD,
                    ),
                )
                check(room.primaryOwnerInstallationId == identity.installationId)
                check(!session.lastRecoveryCapsule.isNullOrBlank())
                session.leave()
            }
            check(!capsuleStore.load(ROOM_ID).isNullOrBlank()) { "Recovery capsule was not persisted after leave" }
            println("INTERNET_RECOVERY_PHASE_ONE_OK")
        }
        "restore-and-join" -> {
            check(!capsuleStore.load(ROOM_ID).isNullOrBlank()) { "Missing persisted recovery capsule" }
            InternetRoomSession(
                endpoints = BackendEndpoints(endpoint),
                identity = identity,
                recoveryStore = capsuleStore,
                roomId = ROOM_ID,
                participantId = "recovery-owner-two",
                nickname = identity.profile.nickname,
                identityService = identities,
                timeoutPerEndpointMs = 1_500,
            ).use { session ->
                val room = session.connect(
                    InternetRoomEntry.JOIN,
                    joinOptions = InternetRoomJoinOptions(password = PASSWORD),
                )
                check(room.settings.name == "Restart recovery")
                check(room.primaryOwnerInstallationId == identity.installationId)
                check(room.participants.values.single().installationId == identity.installationId)
            }
            println("INTERNET_RECOVERY_RESTART_OK")
        }
        else -> error("Unknown phase: $phase")
    }
}
