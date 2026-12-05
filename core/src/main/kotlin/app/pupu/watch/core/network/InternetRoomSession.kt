package app.pupu.watch.core.network

import app.pupu.watch.core.RoomId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.storage.RecoveryCapsuleStore
import java.util.UUID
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
    /**
     * Replaced when the backend refuses `room_resume` (its reconnect window expired) and the room
     * is re-entered through `room_join` instead — the membership id is an implementation detail.
     */
    private var participantId: String,
    private val nickname: String,
    private val identityService: IdentityService = IdentityService(),
    private val recoveryStore: RecoveryCapsuleStore? = null,
    /** Kept in memory only: lets an automatic re-entry satisfy a password/invite protected room. */
    private val rejoinPassword: String? = null,
    private val rejoinInviteToken: String? = null,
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
    @Volatile private var lastPingAtMs: Long = System.currentTimeMillis()
    @Volatile var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set
    @Volatile var lastSnapshot: RoomState? = null
        private set
    @Volatile var successfulReconnects: Long = 0
        private set
    /** User-facing reason of the last terminal failure; empty while everything is healthy. */
    @Volatile var lastFailureReason: String? = null
        private set
    /** True while this connection holds a room membership; gates the resync part of [refresh]. */
    @Volatile private var membershipActive: Boolean = false
    @Volatile var lastRecoveryCapsule: String? = recoveryStore?.load(roomId)
        private set

    init {
        statusScheduler.scheduleAtFixedRate(
            { runCatching { keepAlive() } },
            KEEPALIVE_PERIOD_MS, KEEPALIVE_PERIOD_MS, TimeUnit.MILLISECONDS,
        )
    }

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
                    roomId, participantId, nickname, joinOptions.password, joinOptions.inviteToken, lastRecoveryCapsule,
                )
            }
            if (entry == InternetRoomEntry.JOIN) {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (true) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1)
                    val pending = connected.client.awaitMessage("room_join_pending", minOf(remainingMs, 100))
                    if (pending != null) {
                        supervisor.connected()
                        lastFailureReason = null
                        membershipActive = false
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
            membershipActive = true
            supervisor.connected()
            lastFailureReason = null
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
        captureRecoveryCapsule(message)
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

    fun sendChatText(text: String): String = requireConnected().sendChatText(roomId, text)

    fun sendReaction(emoji: String): String = requireConnected().sendReaction(roomId, emoji)

    fun sendChatImage(imageUrl: String, width: Int? = null, height: Int? = null): String =
        requireConnected().sendChatImage(roomId, imageUrl, width, height)

    fun requestChatHistory(): String = requireConnected().requestChatHistory(roomId)

    fun startPlayback(
        url: String,
        title: String? = null,
        localFile: LocalFileShare? = null,
        render: PlaybackRender = PlaybackRender.MEDIA,
    ): String = requireConnected().playbackStart(roomId, url, title, localFile, render)

    fun stopPlayback(): String = requireConnected().playbackStop(roomId)

    fun playbackCommand(action: String, positionMs: Long? = null, rate: Double? = null): String =
        requireConnected().playbackCommand(roomId, action, positionMs, rate)

    fun claimPlayback(): String = requireConnected().playbackClaim(roomId)

    fun transferPlayback(target: app.pupu.watch.core.InstallationId): String =
        requireConnected().playbackTransfer(roomId, target.value)

    fun addToPlaybackQueue(url: String, title: String? = null): String =
        requireConnected().playbackQueueAdd(roomId, url, title)

    fun removeFromPlaybackQueue(queueItemId: String): String =
        requireConnected().playbackQueueRemove(roomId, queueItemId)

    fun moveInPlaybackQueue(queueItemId: String, toIndex: Int): String =
        requireConnected().playbackQueueMove(roomId, queueItemId, toIndex)

    fun playbackQueueNext(): String = requireConnected().playbackQueueNext(roomId)

    fun suggestPlayback(url: String, title: String? = null): String =
        requireConnected().playbackSuggest(roomId, url, title)

    fun playbackSuggestionAction(suggestionId: String, action: String): String =
        requireConnected().playbackSuggestionAction(roomId, suggestionId, action)

    fun requestPlaybackState(): String = requireConnected().playbackRequest(roomId)

    // --- P2P signalling (protocol 1.7): internet rooms only. LAN rooms read the owner's file ---
    // --- straight over their own TCP and never need a relay.                                 ---

    fun p2pWant(fileId: String): String = requireConnected().p2pWant(roomId, fileId)

    fun p2pOffer(toInstallationId: String, sdp: String, channel: String = app.pupu.watch.core.protocol.Protocol.P2P_CHANNEL_MEDIA): String =
        requireConnected().p2pOffer(roomId, toInstallationId, sdp, channel)

    fun p2pAnswer(toInstallationId: String, sdp: String, channel: String = app.pupu.watch.core.protocol.Protocol.P2P_CHANNEL_MEDIA): String =
        requireConnected().p2pAnswer(roomId, toInstallationId, sdp, channel)

    fun p2pCandidate(toInstallationId: String, candidate: Map<String, Any?>, channel: String = app.pupu.watch.core.protocol.Protocol.P2P_CHANNEL_MEDIA): String =
        requireConnected().p2pCandidate(roomId, toInstallationId, candidate, channel)

    fun p2pClosed(toInstallationId: String, reason: String?): String =
        requireConnected().p2pClosed(roomId, toInstallationId, reason)

    /** Clean room leave. This intentionally suppresses automatic reconnect. */
    fun leave(timeoutMs: Long = 3_000) {
        val client = synchronized(lock) { active?.client } ?: return
        runCatching {
            client.leaveRoom(roomId, participantId)
            // The wire listener already captures (and persists) the recovery capsule from room_left.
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
        when (message.type) {
            "room_snapshot", "room_recovery_capsule", "room_left" -> captureRecoveryCapsule(message)
        }
        if (message.type == "room_snapshot") {
            runCatching { RoomWireCodec.decodeSnapshot(message.payload) }.onSuccess { lastSnapshot = it }
        }
        listener.onMessage(message)
    }

    private fun captureRecoveryCapsule(message: WireMessage) {
        val capsule = message.payload["recoveryCapsule"] as? String ?: return
        if (!capsule.startsWith("prc1.") || capsule.length > 512 * 1024) return
        lastRecoveryCapsule = capsule
        runCatching { recoveryStore?.save(roomId, capsule) }
    }

    private fun handleClientState(token: Long, state: ConnectionState) {
        if (closed.get() || token != activeToken) return
        when (state) {
            ConnectionState.RECONNECTING, ConnectionState.FAILED -> beginReconnect()
            else -> Unit
        }
    }

    /**
     * Periodic liveness probe. A socket keeps reporting CONNECTED long after the device slept or
     * the network changed: no close frame ever arrives and chat/video simply stop moving. The
     * backend pings every 15 s, so a link that has not produced a single byte (protocol message or
     * pong) for [SILENT_CONNECTION_MS] is dropped, which funnels into the normal resume path.
     */
    private fun keepAlive() {
        if (closed.get() || connectionState != ConnectionState.CONNECTED) return
        val client = synchronized(lock) { active?.client } ?: return
        val now = System.currentTimeMillis()
        if (now - client.lastInboundAtMs >= SILENT_CONNECTION_MS) {
            runCatching { client.abortTransport() }
            return
        }
        if (now - lastPingAtMs >= PING_INTERVAL_MS) {
            lastPingAtMs = now
            // A failed write is the clearest possible proof that the socket is gone; do not wait
            // for the silence window to notice.
            if (runCatching { client.ping() }.isFailure) {
                runCatching { client.abortTransport() }
            }
        }
    }

    /**
     * «Обновить подключение»: proves the room is really attached to the backend and pulls a fresh
     * copy of everything the UI shows (room snapshot, chat history, playback, admission requests)
     * without leaving the room. When the socket no longer answers, the reconnect loop is restarted
     * instead of leaving the UI stuck on a dead connection.
     *
     * @return true when the connection answered and the local room copy was resynchronised.
     */
    fun refresh(timeoutMs: Long = 3_000): Boolean {
        if (closed.get()) return false
        val client = synchronized(lock) { active?.client }
        if (connectionState != ConnectionState.CONNECTED || client == null) {
            beginReconnect()
            return false
        }
        // Liveness is decided on the message counter, not on a timestamp: the answer can land in the
        // very millisecond the check started, and a `<=` timestamp comparison would then report a
        // perfectly healthy link as dead.
        val before = client.receivedCount
        runCatching { client.ping() }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline && client.receivedCount == before) {
            Thread.sleep(25)
        }
        if (client.receivedCount == before) {
            // Still claims CONNECTED but nothing comes back — treat the socket as lost.
            runCatching { client.abortTransport() }
            beginReconnect()
            return false
        }
        // Only a full member may ask for the room copy: while an admission request is still pending
        // the backend answers NOT_IN_ROOM, which the UI would surface as an error.
        if (membershipActive) {
            runCatching { client.requestSnapshot(roomId) }
            runCatching { client.requestChatHistory(roomId) }
            runCatching { client.playbackRequest(roomId) }
        }
        return true
    }

    private sealed interface ReenterOutcome {
        data class Entered(val snapshot: RoomState, val participantId: String) : ReenterOutcome
        data class Fatal(val reason: String) : ReenterOutcome
        data class Retry(val joinConflict: Boolean = false) : ReenterOutcome
    }

    /**
     * Re-establishes the membership on a freshly authenticated socket. `room_resume` is the fast
     * path that keeps the exact participant; when the backend refuses it (its reconnect window
     * expired, or the room was evicted and only the carried recovery capsule can restore it) the
     * room is re-entered through `room_join` — either way the user keeps the room instead of
     * recreating it.
     */
    private fun reenter(client: InternetRoomClient): ReenterOutcome {
        if (runCatching { client.resumeRoom(roomId, participantId, lastRecoveryCapsule) }.isFailure) {
            return ReenterOutcome.Retry()
        }
        val resumeAck = awaitAny(client, listOf("room_resumed", "error"), timeoutPerEndpointMs)
            ?: return ReenterOutcome.Retry()
        if (resumeAck.type == "room_resumed") {
            val snapshot = awaitSnapshot(client) ?: return ReenterOutcome.Retry()
            return ReenterOutcome.Entered(snapshot, participantId)
        }
        val resumeCode = resumeAck.payload["code"] as? String
        if (resumeCode == null || resumeCode !in REJOINABLE_RESUME_FAILURES) return ReenterOutcome.Retry()

        val freshParticipantId = "p_${UUID.randomUUID()}"
        val sent = runCatching {
            client.joinRoom(roomId, freshParticipantId, nickname, rejoinPassword, rejoinInviteToken, lastRecoveryCapsule)
        }
        if (sent.isFailure) return ReenterOutcome.Retry()
        val joinAck = awaitAny(client, listOf("room_joined", "room_join_pending", "error"), timeoutPerEndpointMs)
            ?: return ReenterOutcome.Retry()
        return when (joinAck.type) {
            "room_joined" -> {
                val snapshot = awaitSnapshot(client) ?: return ReenterOutcome.Retry()
                ReenterOutcome.Entered(snapshot, ownParticipantId(snapshot, freshParticipantId))
            }
            // Manual-approval room: stay on this socket and wait for the owner, exactly like the
            // first entry does, so an approval is not thrown away.
            "room_join_pending" -> awaitAdmission(client, freshParticipantId)
            else -> classifyJoinFailure(joinAck)
        }
    }

    /**
     * The backend may hand the existing membership back instead of the requested id (it reclaims
     * the slot of a reconnecting installation), so the real participant id always comes from the
     * snapshot — otherwise a later `room_resume`/`room_leave` would address a participant that
     * does not exist.
     */
    private fun ownParticipantId(snapshot: RoomState, fallback: String): String =
        snapshot.participants.values.firstOrNull { it.installationId == identity.installationId }?.id?.value ?: fallback

    private fun awaitAdmission(client: InternetRoomClient, freshParticipantId: String): ReenterOutcome {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ADMISSION_WAIT_MS)
        while (System.nanoTime() < deadline && !closed.get()) {
            if (client.connectionState != ConnectionState.CONNECTED) return ReenterOutcome.Retry()
            client.awaitMessage("room_join_rejected", 200)?.let { rejected ->
                val reason = rejected.payload["reason"] as? String ?: "REJECTED"
                return ReenterOutcome.Fatal("Владелец отклонил вход: $reason")
            }
            client.awaitMessage("room_joined", 200)?.let {
                val snapshot = awaitSnapshot(client) ?: return ReenterOutcome.Retry()
                return ReenterOutcome.Entered(snapshot, ownParticipantId(snapshot, freshParticipantId))
            }
        }
        return ReenterOutcome.Fatal("Владелец должен подтвердить вход в комнату")
    }

    private fun classifyJoinFailure(ack: WireMessage): ReenterOutcome {
        val code = ack.payload["code"] as? String ?: "ERROR"
        val detail = (ack.payload["message"] as? String)?.takeIf { it.isNotBlank() }
        return when (code) {
            // Another socket of this installation is still registered server-side; the backend
            // heartbeat retires it within seconds, so a short retry window is enough.
            "INSTALLATION_ALREADY_JOINED", "ADMISSION_ALREADY_PENDING" ->
                ReenterOutcome.Retry(joinConflict = true)
            "ROOM_EXPIRED" -> ReenterOutcome.Fatal("Комната устарела — её нужно создать заново")
            "ROOM_NOT_FOUND" -> ReenterOutcome.Fatal("Комната не найдена — войдите по коду заново")
            "BANNED" -> ReenterOutcome.Fatal("Вы заблокированы в этой комнате")
            "PASSWORD_REQUIRED", "BAD_PASSWORD" -> ReenterOutcome.Fatal("Комната под паролем — войдите в неё заново")
            "ROOM_CLOSED", "INVALID_INVITE" -> ReenterOutcome.Fatal("Закрытая комната — нужен код приглашения")
            else -> ReenterOutcome.Fatal(detail ?: code)
        }
    }

    private fun awaitAny(client: InternetRoomClient, types: List<String>, timeoutMs: Long): WireMessage? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            for (type in types) {
                client.awaitMessage(type, 25)?.let { return it }
            }
            if (System.nanoTime() >= deadline) return null
        }
    }

    private fun awaitSnapshot(client: InternetRoomClient): RoomState? =
        client.awaitMessage("room_snapshot", timeoutPerEndpointMs)?.let {
            runCatching { client.decodeRoomSnapshot(it) }.getOrNull()
        }

    private fun beginReconnect() {
        if (closed.get() || !reconnecting.compareAndSet(false, true)) return
        supervisor.connectionLost(System.currentTimeMillis())
        lastFailureReason = null
        updateState(ConnectionState.RECONNECTING)
        try {
            worker.execute {
                var attempt = 0
                var joinConflicts = 0
                try {
                    while (!closed.get()) {
                        val opened = runCatching { openConnection() }.getOrNull()
                        if (opened != null) {
                            val (newToken, replacement) = opened
                            when (val outcome = reenter(replacement.client)) {
                                is ReenterOutcome.Entered -> {
                                    if (outcome.participantId != participantId) participantId = outcome.participantId
                                    install(newToken, replacement, outcome.snapshot)
                                    return@execute
                                }
                                is ReenterOutcome.Fatal -> {
                                    runCatching { replacement.close() }
                                    lastFailureReason = outcome.reason
                                    updateState(ConnectionState.FAILED)
                                    return@execute
                                }
                                is ReenterOutcome.Retry -> {
                                    runCatching { replacement.close() }
                                    if (outcome.joinConflict && ++joinConflicts > MAX_JOIN_CONFLICT_RETRIES) {
                                        lastFailureReason = "Комната уже открыта с этого устройства"
                                        updateState(ConnectionState.FAILED)
                                        return@execute
                                    }
                                }
                            }
                        }
                        // Recovery never gives up on transient failures: the device may have slept
                        // for minutes, and a FAILED dead-end used to force the user to recreate the
                        // room. Only a terminal rejection (room gone, banned, password) stops it.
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

    private fun install(token: Long, connected: ConnectedInternetRoomClient, snapshot: RoomState) {
        // The session may have been closed while this attempt was in flight (entry failure, user
        // leaving): never resurrect a dead session.
        if (closed.get()) {
            runCatching { connected.close() }
            return
        }
        val previous = synchronized(lock) {
            val old = active
            active = connected
            activeToken = token
            old
        }
        if (previous !== connected) runCatching { previous?.close() }
        lastSnapshot = snapshot
        membershipActive = true
        lastFailureReason = null
        successfulReconnects++
        supervisor.connected()
        updateState(ConnectionState.CONNECTED)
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

    companion object {
        /** The backend pings every 15 s; no byte at all for this long means the socket is dead. */
        private const val SILENT_CONNECTION_MS = 45_000L
        private const val PING_INTERVAL_MS = 20_000L
        private const val KEEPALIVE_PERIOD_MS = 10_000L
        private const val ADMISSION_WAIT_MS = 120_000L
        private const val MAX_JOIN_CONFLICT_RETRIES = 8

        /** Refusals from `room_resume` that re-entering the room through `room_join` can fix. */
        private val REJOINABLE_RESUME_FAILURES = setOf(
            "PARTICIPANT_NOT_FOUND", "ROOM_NOT_FOUND", "ROOM_EXPIRED", "NOT_IN_ROOM", "NOT_RECONNECTING",
        )
    }
}
