package app.pupu.watch.core.network

import app.pupu.watch.core.RoomId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.room.RoomState
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** How the first membership of an internet room is established. Reconnects always use RESUME. */
enum class InternetRoomEntry { CREATE, JOIN }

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
    private val lock = Any()

    @Volatile private var active: ConnectedInternetRoomClient? = null
    @Volatile private var activeToken: Long = 0
    @Volatile var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set
    @Volatile var lastSnapshot: RoomState? = null
        private set
    @Volatile var successfulReconnects: Long = 0
        private set

    fun connect(entry: InternetRoomEntry, timeoutMs: Long = 12_000): RoomState {
        check(!closed.get()) { "Internet room session is closed" }
        updateState(ConnectionState.CONNECTING)
        val (token, connected) = openConnection()
        synchronized(lock) {
            active = connected
            activeToken = token
        }
        try {
            when (entry) {
                InternetRoomEntry.CREATE -> connected.client.createRoom(roomId, participantId, nickname)
                InternetRoomEntry.JOIN -> connected.client.joinRoom(roomId, participantId, nickname)
            }
            val ackType = if (entry == InternetRoomEntry.CREATE) "room_created" else "room_joined"
            requireNotNull(connected.client.awaitMessage(ackType, timeoutMs)) { "$ackType timed out" }
            val snapshotMessage = requireNotNull(connected.client.awaitMessage("room_snapshot", timeoutMs)) { "Initial room snapshot timed out" }
            val snapshot = connected.client.decodeRoomSnapshot(snapshotMessage)
            lastSnapshot = snapshot
            supervisor.connected()
            updateState(ConnectionState.CONNECTED)
            return snapshot
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    fun roomCommand(command: Map<String, Any?>, expectedRevision: Long? = null): String =
        requireConnected().roomCommand(roomId, command, expectedRevision)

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
        worker.awaitTermination(1, TimeUnit.SECONDS)
        updateState(ConnectionState.DISCONNECTED)
    }
}
