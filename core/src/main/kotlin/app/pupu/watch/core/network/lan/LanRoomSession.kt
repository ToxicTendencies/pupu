package app.pupu.watch.core.network.lan

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.network.ConnectionState
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.string
import app.pupu.watch.core.room.RoomState
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Maintains one participant's LAN room transport. If the current TCP host disappears, all surviving
 * clients deterministically elect the same replacement. The winner starts a new encrypted host and
 * advertises it; the others discover it and resume their existing memberships.
 */
class LanRoomSession(
    private val initialRoom: DiscoveredLanRoom,
    private val identity: LocalIdentity,
    private val participantId: ParticipantId,
    private val nickname: String,
    private val identityService: IdentityService = IdentityService(),
    private val directory: LanMigrationDirectory = MulticastLanMigrationDirectory(),
    private val hostOptions: LanRoomHostOptions = LanRoomHostOptions(),
    private val electionRoundTimeoutMs: Long = 2_500,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val migrating = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pupu-lan-migration").also { it.isDaemon = true }
    }
    private val lock = Any()

    @Volatile private var currentHostInstallationId: InstallationId = initialRoom.advertisement.hostInstallationId
    @Volatile private var client: LanRoomClient? = null
    @Volatile private var host: LanRoomHost? = null
    @Volatile private var advertiser: AutoCloseable? = null
    @Volatile var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set
    @Volatile var lastSnapshot: RoomState? = null
        private set
    @Volatile var migrationCount: Long = 0
        private set
    @Volatile var isTransportHost: Boolean = false
        private set

    fun join(timeoutMs: Long = 5_000): RoomState {
        check(!closed.get()) { "LAN room session is closed" }
        connectionState = ConnectionState.CONNECTING
        val snapshot = connectToHost(initialRoom, resume = false, timeoutMs = timeoutMs)
        connectionState = ConnectionState.CONNECTED
        return snapshot
    }

    private fun connectToHost(room: DiscoveredLanRoom, resume: Boolean, timeoutMs: Long): RoomState {
        val sessionId = identityService.createSessionId()
        val next = LanRoomClient(
            room.hostAddress,
            room.advertisement,
            identity,
            sessionId,
            listener = LanRoomWireListener(::handleMessage),
            disconnectListener = LanDisconnectListener(::onTransportLost),
        )
        next.connect(timeoutMs.toInt())
        if (resume) next.resume(room.advertisement.roomId, participantId)
        else next.join(room.advertisement.roomId, participantId, nickname)
        val ack = if (resume) "room_resumed" else "room_joined"
        requireNotNull(next.awaitMessage(ack, timeoutMs)) { "$ack timed out" }
        val snapshotMessage = requireNotNull(next.awaitMessage("room_snapshot", timeoutMs)) { "LAN room snapshot timed out" }
        val snapshot = next.decodeSnapshot(snapshotMessage)
        synchronized(lock) {
            val old = client
            client = next
            currentHostInstallationId = room.advertisement.hostInstallationId
            old?.close()
        }
        lastSnapshot = snapshot
        return snapshot
    }

    private fun handleMessage(message: Map<String, Any?>) {
        if (message.string("type") == "room_snapshot") {
            runCatching { app.pupu.watch.core.network.RoomWireCodec.decodeSnapshot(message["payload"].asObject("payload")) }
                .onSuccess { lastSnapshot = it }
        }
    }

    private fun onTransportLost() {
        if (closed.get() || !migrating.compareAndSet(false, true)) return
        connectionState = ConnectionState.RECONNECTING
        worker.execute {
            try {
                migrateAfterHostLoss()
            } finally {
                migrating.set(false)
            }
        }
    }

    private fun migrateAfterHostLoss() {
        var state = lastSnapshot ?: run {
            connectionState = ConnectionState.FAILED
            return
        }
        val excluded = linkedSetOf(currentHostInstallationId)
        while (!closed.get()) {
            when (val decision = LanHostMigration.decide(state, identity.installationId, excluded)) {
                LanMigrationDecision.NoCandidate -> {
                    connectionState = ConnectionState.FAILED
                    return
                }
                is LanMigrationDecision.BecomeHost -> {
                    val newSessionId = identityService.createSessionId()
                    val migratedResult = runCatching {
                        LanHostMigration.prepareNewHostState(
                            state,
                            participantId,
                            identity.installationId,
                            newSessionId,
                            System.currentTimeMillis(),
                        )
                    }
                    if (migratedResult.isFailure) {
                        excluded += decision.installationId
                        continue
                    }
                    val migrated = migratedResult.getOrThrow()
                    val newHostResult = runCatching {
                        LanRoomHost(migrated, identity, newSessionId, options = hostOptions).also { it.start() }
                    }
                    if (newHostResult.isFailure) {
                        excluded += decision.installationId
                        Thread.sleep(electionRoundTimeoutMs)
                        continue
                    }
                    val newHost = newHostResult.getOrThrow()
                    val adProvider = { newHost.advertisement(initialRoom.advertisement.name, initialRoom.advertisement.requiresPassword, initialRoom.advertisement.requiresApproval) }
                    val newAdvertiser = directory.advertise(adProvider)
                    synchronized(lock) {
                        client?.close()
                        client = null
                        host = newHost
                        advertiser = newAdvertiser
                        currentHostInstallationId = identity.installationId
                    }
                    lastSnapshot = newHost.snapshot()
                    isTransportHost = true
                    migrationCount++
                    connectionState = ConnectionState.CONNECTED
                    return
                }
                is LanMigrationDecision.WaitForHost -> {
                    val located = directory.awaitHost(initialRoom.advertisement.roomId, decision.installationId, electionRoundTimeoutMs)
                    if (located == null) {
                        excluded += decision.installationId
                        continue
                    }
                    val resumed = runCatching { connectToHost(located, resume = true, timeoutMs = electionRoundTimeoutMs) }
                    if (resumed.isSuccess) {
                        state = resumed.getOrThrow()
                        lastSnapshot = state
                        isTransportHost = false
                        migrationCount++
                        connectionState = ConnectionState.CONNECTED
                        return
                    }
                    excluded += decision.installationId
                }
            }
        }
    }

    fun snapshot(): RoomState? = if (isTransportHost) host?.snapshot() else lastSnapshot

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            runCatching { client?.close() }
            runCatching { advertiser?.close() }
            runCatching { host?.close() }
            client = null
            advertiser = null
            host = null
        }
        worker.shutdownNow()
        worker.awaitTermination(1, TimeUnit.SECONDS)
        connectionState = ConnectionState.DISCONNECTED
    }
}
