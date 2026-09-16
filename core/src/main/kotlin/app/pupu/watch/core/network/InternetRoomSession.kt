package app.pupu.watch.core.network

import app.pupu.watch.core.RoomId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.RoomSettings
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** How the first membership of an internet room is established. Reconnects always use RESUME. */
enum class InternetRoomEntry { CREATE, JOIN }

data class InternetRoomCreateOptions(
    val settings: RoomSettings = RoomSettings(),
    val password: String? = null,
    val permissions: app.pupu.watch.core.rights.PermissionPolicy = app.pupu.watch.core.rights.PermissionPolicy(),
)

data class InternetRoomJoinOptions(
    val password: String? = null,
    val inviteToken: String? = null,
)

sealed interface InternetRoomEntryOutcome {
    data class Joined(val room: RoomState) : InternetRoomEntryOutcome
    data class PendingApproval(val requestId: String) : InternetRoomEntryOutcome
}

class RoomJoinRejectedException(val reason: String) : IllegalStateException("Room join rejected: $reason")

/**
 * Long-lived internet room transport. It owns connection replacement after network loss, creates a
 * fresh session identity for each socket, and resumes the same room participant after authentication.
 * Product/UI code talks to this object instead of manually rebuilding WebSockets.
 */
class InternetRoomSession(
    private val endpoints: BackendEndpoints,
    private val identity: LocalIdentity,
    private val roomId: RoomId,
    private val participantId: String,
    private val nickname: String,
    private val identityService: IdentityService = IdentityService(),
    private val connector: InternetRoomConnector = InternetRoomConnector(identityService),
    private val supervisor: ConnectionSupervisor = ConnectionSupervisor(),
    private val listener: RoomWireListener = RoomWireListener {},
    private val stateListener: ConnectionStateListener = ConnectionStateListener {},
    private val timeoutPerEndpointMs: Long = 4_000,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val reconnecting = AtomicBoolean(false)
    private val tokenCounter = AtomicLong(0)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pupu-internet-reconnect").also { it.isDaemon = true }
    }
    private val statusScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pupu-backend-status").also { it.isDaemon = true }
    }
    private val lock = Any()

    @Volatile private var active: ConnectedInternetRoomClient? = null
    @Volatile private var activeToken: Long = 0
    @Volatile var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set
    @Volatile var lastSnapshot: RoomState? = null
        private set
    @Volatile var successfulReconnects: Long = 0
        private set

    fun connect(
        entry: InternetRoomEntry,
        timeoutMs: Long = 12_000,
        createOptions: InternetRoomCreateOptions = InternetRoomCreateOptions(),
        joinOptions: InternetRoomJoinOptions = InternetRoomJoinOptions(),
    ): RoomState = when (val outcome = beginEntry(entry, timeoutMs, createOptions, joinOptions)) {
        is InternetRoomEntryOutcome.Joined -> outcome.room
        is InternetRoomEntryOutcome.PendingApproval -> {
            val joined = awaitAdmission(timeoutMs)
            joined.room
        }
    }

    fun beginEntry(
        entry: InternetRoomEntry,
        timeoutMs: Long = 12_000,
        createOptions: InternetRoomCreateOptions = InternetRoomCreateOptions(),
        joinOptions: InternetRoomJoinOptions = InternetRoomJoinOptions(),
    ): InternetRoomEntryOutcome {
        check(!closed.get()) { "Internet room session is closed" }
        updateState(ConnectionState.CONNECTING)
        val wakeHint: ScheduledFuture<*> = statusScheduler.schedule({
            if (!closed.get() && connectionState == ConnectionState.CONNECTING) {
                updateState(ConnectionState.STARTING_BACKEND)
            }
        }, 2_500, TimeUnit.MILLISECONDS)
        val (token, connected) = try { openConnection() } finally { wakeHint.cancel(false) }
        synchronized(lock) {
            active = connected
            activeToken = token
        }
        try {
            when (entry) {
                InternetRoomEntry.CREATE -> connected.client.createRoom(
                    roomId, participantId, nickname, createOptions.settings, createOptions.password, createOptions.permissions,
                )
                InternetRoomEntry.JOIN -> connected.client.joinRoom(
                    roomId, participantId, nickname, joinOptions.password, joinOptions.inviteToken,
                )
            }
            if (entry == InternetRoomEntry.JOIN) {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (true) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
                    val pending = connected.client.awaitMessage("room_join_pending", minOf(remainingMs, 100))
                    if (pending != null) {
                        supervisor.connected()
                        updateState(ConnectionState.CONNECTED)
                        return InternetRoomEntryOutcome.PendingApproval(pending.payload["requestId"] as String)
                    }
                    val joined = connected.client.awaitMessage("room_joined", minOf(remainingMs, 100))
                    if (joined != null) break
                    val error = connected.client.awaitMessage("error", 1)
                    if (error != null) throw IllegalStateException("${error.payload["code"]}: ${error.payload["message"]}")
                    if (System.nanoTime() >= deadline) error("room_join timed out")
                }
            } else {
                requireNotNull(connected.client.awaitMessage("room_created", timeoutMs)) { "room_created timed out" }
            }
            val snapshotMessage = requireNotNull(connected.client.awaitMessage("room_snapshot", timeoutMs)) { "Initial room snapshot timed out" }
            val snapshot = connected.client.decodeRoomSnapshot(snapshotMessage)
            lastSnapshot = snapshot
            supervisor.connected()
            updateState(ConnectionState.CONNECTED)
            return InternetRoomEntryOutcome.Joined(snapshot)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    fun awaitAdmission(timeoutMs: Long = 60_000): InternetRoomEntryOutcome.Joined {
        val client = requireConnected()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            client.awaitMessage("room_join_rejected", 100)?.let {
                throw RoomJoinRejectedException(it.payload["reason"] as? String ?: "REJECTED")
            }
            client.awaitMessage("room_joined", 100)?.let {
                val snapshotMessage = requireNotNull(client.awaitMessage("room_snapshot", timeoutMs)) { "Approved room snapshot timed out" }
                val snapshot = client.decodeRoomSnapshot(snapshotMessage)
                lastSnapshot = snapshot
                return InternetRoomEntryOutcome.Joined(snapshot)
            }
        }
        error("Room approval timed out")
    }

    fun roomCommand(command: Map<String, Any?>, expectedRevision: Long? = null): String =
        requireConnected().roomCommand(roomId, command, expectedRevision)

    fun decideAdmission(requestId: String, approve: Boolean, timeoutMs: Long = 3_000) {
        val client = requireConnected()
        client.decideAdmission(roomId, requestId, approve)
        requireNotNull(client.awaitMessage("room_admission_decision_ack", timeoutMs)) { "Admission decision timed out" }
    }

    fun createInviteToken(timeoutMs: Long = 3_000): String {
        val client = requireConnected()
        client.createInvite(roomId)
        val message = requireNotNull(client.awaitMessage("room_invite_created", timeoutMs)) { "Invite creation timed out" }
        return message.payload["inviteToken"] as? String ?: error("Missing invite token")
    }

    fun setRoomPassword(password: String?, timeoutMs: Long = 3_000) {
        val client = requireConnected()
        client.setRoomPassword(roomId, password)
        requireNotNull(client.awaitMessage("room_password_set_ack", timeoutMs)) { "Password update timed out" }
    }

    fun requestPendingAdmissions(): String = requireConnected().requestPendingAdmissions(roomId)

    fun requestSnapshot(): String = requireConnected().requestSnapshot(roomId)
    fun ping(): String = requireConnected().ping()

    /** Clean room leave. This intentionally suppresses automatic reconnect. */
    fun leave(timeoutMs: Long = 3_000) {
        val client = synchronized(lock) { active?.client } ?: return
        runCatching {
            client.leaveRoom(roomId, participantId)
            client.awaitMessage("room_left", timeoutMs)
        }
        close()
    }

    internal fun abortTransportForTest() {
        synchronized(lock) { active?.client }?.abortTransport()
    }

    private fun openConnection(): Pair<Long, ConnectedInternetRoomClient> {
        val token = tokenCounter.incrementAndGet()
        val connected = connector.connect(
            endpoints = endpoints,
            identity = identity,
            timeoutPerEndpointMs = timeoutPerEndpointMs,
            listener = RoomWireListener(::handleMessage),
            stateListener = ConnectionStateListener { state -> handleClientState(token, state) },
        )
        return token to connected
    }

    private fun requireConnected(): InternetRoomClient {
        check(connectionState == ConnectionState.CONNECTED) { "Internet room is not connected: $connectionState" }
        return synchronized(lock) { active?.client } ?: error("Missing active internet client")
    }

    private fun handleMessage(message: WireMessage) {
        if (message.type == "room_snapshot") {
            runCatching { RoomWireCodec.decodeSnapshot(message.payload) }.onSuccess { lastSnapshot = it }
        }
        listener.onMessage(message)
    }

    private fun handleClientState(token: Long, state: ConnectionState) {
        if (closed.get() || token != activeToken) return
        when (state) {
            ConnectionState.RECONNECTING, ConnectionState.FAILED -> beginReconnect()
            else -> Unit
        }
    }

    private fun beginReconnect() {
        if (closed.get() || !reconnecting.compareAndSet(false, true)) return
        supervisor.connectionLost(System.currentTimeMillis())
        updateState(ConnectionState.RECONNECTING)
        try {
            worker.execute {
                var attempt = 0
                try {
                    while (!closed.get()) {
                        if (supervisor.update(System.currentTimeMillis()) == ConnectionState.FAILED) {
                            updateState(ConnectionState.FAILED)
                            return@execute
                        }
                        val opened = runCatching { openConnection() }.getOrNull()
                        if (opened != null) {
                            val (newToken, replacement) = opened
                            val resumed = runCatching {
                                replacement.client.resumeRoom(roomId, participantId)
                                requireNotNull(replacement.client.awaitMessage("room_resumed", timeoutPerEndpointMs))
                                val snapshotMessage = requireNotNull(replacement.client.awaitMessage("room_snapshot", timeoutPerEndpointMs))
                                replacement.client.decodeRoomSnapshot(snapshotMessage)
                            }
                            if (resumed.isSuccess) {
                                val previous = synchronized(lock) {
                                    val old = active
                                    active = replacement
                                    activeToken = newToken
                                    old
                                }
                                if (previous !== replacement) runCatching { previous?.close() }
                                lastSnapshot = resumed.getOrThrow()
                                successfulReconnects++
                                supervisor.connected()
                                updateState(ConnectionState.CONNECTED)
                                return@execute
                            }
                            runCatching { replacement.close() }
                        }
                        Thread.sleep(supervisor.retryDelayMs(attempt++))
                    }
                } finally {
                    reconnecting.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            reconnecting.set(false)
        }
    }

    private fun updateState(value: ConnectionState) {
        if (connectionState == value) return
        connectionState = value
        stateListener.onStateChanged(value)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        reconnecting.set(false)
        activeToken = -1
        val current = synchronized(lock) {
            val old = active
            active = null
            old
        }
        runCatching { current?.close() }
        worker.shutdownNow()
        statusScheduler.shutdownNow()
        worker.awaitTermination(1, TimeUnit.SECONDS)
        statusScheduler.awaitTermination(1, TimeUnit.SECONDS)
        updateState(ConnectionState.DISCONNECTED)
    }
}
