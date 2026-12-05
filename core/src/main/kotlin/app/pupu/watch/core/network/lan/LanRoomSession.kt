package app.pupu.watch.core.network.lan

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.network.ConnectionState
import app.pupu.watch.core.network.ConnectionStateListener
import app.pupu.watch.core.network.RoomCommandWireCodec
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.string
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.RoomAdmissionSecrets
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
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
    initialSnapshot: RoomState? = null,
    initialAdmissionSecrets: RoomAdmissionSecrets = RoomAdmissionSecrets(),
    private val wireListener: LanRoomWireListener = LanRoomWireListener {},
    private val stateListener: LanRoomStateListener = LanRoomStateListener {},
    private val admissionListener: LanAdmissionRequestListener = LanAdmissionRequestListener {},
    private val connectionListener: ConnectionStateListener = ConnectionStateListener {},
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
    @Volatile var lastSnapshot: RoomState? = initialSnapshot
        private set
    @Volatile var migrationCount: Long = 0
        private set
    @Volatile var admissionSecrets: RoomAdmissionSecrets = initialAdmissionSecrets
        private set
    @Volatile var isTransportHost: Boolean = false
        private set


    /**
     * Adopts an already authenticated/joined LAN connection. This avoids a second transport
     * reconnect between interactive admission and the long-lived migration-aware session.
     * If the host disappears during the hand-off, the post-handoff liveness check starts
     * migration from the authoritative snapshot instead of failing the room entry.
     */
    fun adoptConnectedClient(existing: LanRoomClient, snapshot: RoomState): RoomState {
        check(!closed.get()) { "LAN room session is closed" }
        val freshest = existing.latestSnapshot()?.takeIf { it.id == snapshot.id && it.revision >= snapshot.revision } ?: snapshot
        existing.latestAdmissionSecrets()?.let { admissionSecrets = it }
        synchronized(lock) {
            check(client == null && host == null) { "LAN room session already has a transport" }
            client = existing
            currentHostInstallationId = initialRoom.advertisement.hostInstallationId
            lastSnapshot = freshest
            isTransportHost = false
        }
        existing.replaceListeners(
            LanRoomWireListener(::handleMessage),
            LanDisconnectListener(::onTransportLost),
        )
        // Re-read after callback hand-off: a final in-flight snapshot may have arrived while listeners changed.
        val postHandoff = existing.latestSnapshot()?.takeIf { it.id == freshest.id && it.revision > freshest.revision } ?: freshest
        if (postHandoff.revision > freshest.revision) lastSnapshot = postHandoff
        existing.latestAdmissionSecrets()?.let { admissionSecrets = it }
        runCatching { stateListener.onState(postHandoff) }
        if (existing.isConnected()) {
            updateConnectionState(ConnectionState.CONNECTED)
        } else {
            onTransportLost()
        }
        return postHandoff
    }

    fun join(
        timeoutMs: Long = 5_000,
        password: String? = null,
        inviteToken: String? = null,
    ): RoomState {
        check(!closed.get()) { "LAN room session is closed" }
        updateConnectionState(ConnectionState.CONNECTING)
        val snapshot = connectToHost(initialRoom, resume = false, timeoutMs = timeoutMs, password = password, inviteToken = inviteToken)
        updateConnectionState(ConnectionState.CONNECTED)
        return snapshot
    }

    fun resume(timeoutMs: Long = 5_000): RoomState {
        check(!closed.get()) { "LAN room session is closed" }
        require(lastSnapshot != null) { "Initial room snapshot is required for resume" }
        updateConnectionState(ConnectionState.CONNECTING)
        val snapshot = connectToHost(initialRoom, resume = true, timeoutMs = timeoutMs)
        updateConnectionState(ConnectionState.CONNECTED)
        return snapshot
    }

    private fun connectToHost(
        room: DiscoveredLanRoom,
        resume: Boolean,
        timeoutMs: Long,
        password: String? = null,
        inviteToken: String? = null,
    ): RoomState {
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
        else next.join(room.advertisement.roomId, participantId, nickname, password, inviteToken)
        val ack = if (resume) "room_resumed" else "room_joined"
        if (!resume) {
            next.awaitMessage("room_join_rejected", 50)?.let { rejected ->
                val reason = rejected["payload"].asObject("payload")["reason"] as? String ?: "REJECTED"
                error("LAN room join rejected: $reason")
            }
            next.awaitMessage("room_join_pending", 50)?.let {
                error("LAN room requires manual approval; use LanRoomClient for interactive admission flow")
            }
        }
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
        runCatching { stateListener.onState(snapshot) }
        return snapshot
    }

    private fun handleMessage(message: Map<String, Any?>) {
        when (message.string("type")) {
            "room_snapshot" -> runCatching { app.pupu.watch.core.network.RoomWireCodec.decodeSnapshot(message["payload"].asObject("payload")) }
                .onSuccess {
                    lastSnapshot = it
                    runCatching { stateListener.onState(it) }
                }
            "room_host_material" -> runCatching {
                LanAdmissionWireCodec.decode(message["payload"].asObject("payload")["admissionSecrets"].asObject("admissionSecrets"))
            }.onSuccess { admissionSecrets = it }
        }
        runCatching { wireListener.onMessage(message) }
    }

    private fun onTransportLost() {
        if (closed.get() || !migrating.compareAndSet(false, true)) return
        updateConnectionState(ConnectionState.RECONNECTING)
        try {
            worker.execute {
                try {
                    migrateAfterHostLoss()
                } finally {
                    migrating.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            migrating.set(false)
            if (!closed.get()) updateConnectionState(ConnectionState.FAILED)
        }
    }

    private fun migrateAfterHostLoss() {
        var state = lastSnapshot ?: run {
            updateConnectionState(ConnectionState.FAILED)
            return
        }
        val excluded = linkedSetOf(currentHostInstallationId)
        while (!closed.get()) {
            when (val decision = LanHostMigration.decide(state, identity.installationId, excluded)) {
                LanMigrationDecision.NoCandidate -> {
                    updateConnectionState(ConnectionState.FAILED)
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
                        LanRoomHost(
                            migrated, identity, newSessionId, initialAdmissionSecrets = admissionSecrets, options = hostOptions,
                            admissionListener = admissionListener,
                            stateListener = LanRoomStateListener { nextState ->
                                lastSnapshot = nextState
                                runCatching { stateListener.onState(nextState) }
                            },
                            chatListener = LanRoomChatListener { chatEnvelope ->
                                // After migration this device is the transport host but keeps its
                                // client-side wire listener: forward broadcasts there so the local
                                // UI sees both remote messages and its own local echoes.
                                runCatching { wireListener.onMessage(chatEnvelope) }
                            },
                        ).also { it.start() }
                    }
                    if (newHostResult.isFailure) {
                        excluded += decision.installationId
                        Thread.sleep(electionRoundTimeoutMs)
                        continue
                    }
                    val newHost = newHostResult.getOrThrow()
                    val adProvider = { newHost.advertisement() }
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
                    runCatching { stateListener.onState(newHost.snapshot()) }
                    updateConnectionState(ConnectionState.CONNECTED)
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
                        updateConnectionState(ConnectionState.CONNECTED)
                        return
                    }
                    excluded += decision.installationId
                }
            }
        }
    }

    fun roomCommand(command: Map<String, Any?>, expectedRevision: Long? = snapshot()?.revision) {
        if (isTransportHost) {
            val decoded = RoomCommandWireCodec.decode(command, identity.installationId, System.currentTimeMillis())
            host?.executeLocal(decoded) ?: error("LAN host is unavailable")
        } else {
            client?.roomCommand(initialRoom.advertisement.roomId, participantId, command, expectedRevision)
                ?: error("LAN client is unavailable")
        }
    }

    fun decideAdmission(requestId: String, approve: Boolean) {
        if (isTransportHost) host?.decideAdmissionLocal(requestId, approve)
            ?: error("LAN host is unavailable")
        else client?.decideAdmission(initialRoom.advertisement.roomId, requestId, approve)
            ?: error("LAN client is unavailable")
    }

    fun createInviteToken(timeoutMs: Long = 3_000): String {
        if (isTransportHost) return host?.createInviteLocal() ?: error("LAN host is unavailable")
        val active = client ?: error("LAN client is unavailable")
        active.createInvite(initialRoom.advertisement.roomId)
        val response = requireNotNull(active.awaitMessage("room_invite_created", timeoutMs)) { "LAN invite creation timed out" }
        return response["payload"].asObject("payload").string("inviteToken")
    }

    fun setRoomPassword(password: String?, timeoutMs: Long = 3_000) {
        if (isTransportHost) {
            host?.setRoomPasswordLocal(password) ?: error("LAN host is unavailable")
            return
        }
        val active = client ?: error("LAN client is unavailable")
        active.setRoomPassword(initialRoom.advertisement.roomId, password)
        requireNotNull(active.awaitMessage("room_password_set_ack", timeoutMs)) { "LAN password update timed out" }
    }

    fun requestPendingAdmissions() {
        if (isTransportHost) return
        client?.requestPendingAdmissions(initialRoom.advertisement.roomId) ?: error("LAN client is unavailable")
    }

    fun sendChatText(text: String) {
        if (isTransportHost) host?.sendChatTextLocal(text) ?: error("LAN host is unavailable")
        else client?.sendChatText(initialRoom.advertisement.roomId, text) ?: error("LAN client is unavailable")
    }

    fun sendReaction(emoji: String) {
        if (isTransportHost) host?.sendReactionLocal(emoji) ?: error("LAN host is unavailable")
        else client?.sendReaction(initialRoom.advertisement.roomId, emoji) ?: error("LAN client is unavailable")
    }

    fun sendChatImage(imageUrl: String, width: Int? = null, height: Int? = null) {
        if (isTransportHost) host?.sendChatImageLocal(imageUrl, width, height) ?: error("LAN host is unavailable")
        else client?.sendChatImage(initialRoom.advertisement.roomId, imageUrl, width, height) ?: error("LAN client is unavailable")
    }

    fun requestChatHistory() {
        if (isTransportHost) return
        client?.requestChatHistory(initialRoom.advertisement.roomId) ?: error("LAN client is unavailable")
    }

    fun startPlayback(url: String, title: String? = null, localFile: LocalFileShare? = null, render: PlaybackRender = PlaybackRender.MEDIA) {
        if (isTransportHost) host?.startPlaybackLocal(url, title, localFile, render) ?: error("LAN host is unavailable")
        else client?.playbackStart(initialRoom.advertisement.roomId, url, title, localFile, render) ?: error("LAN client is unavailable")
    }

    fun stopPlayback() {
        if (isTransportHost) host?.stopPlaybackLocal() ?: error("LAN host is unavailable")
        else client?.playbackStop(initialRoom.advertisement.roomId) ?: error("LAN client is unavailable")
    }

    fun playbackCommand(action: String, positionMs: Long? = null, rate: Double? = null) {
        if (isTransportHost) host?.playbackCommandLocal(action, positionMs, rate) ?: error("LAN host is unavailable")
        else client?.playbackCommand(initialRoom.advertisement.roomId, action, positionMs, rate) ?: error("LAN client is unavailable")
    }

    fun claimPlayback() {
        if (isTransportHost) host?.claimPlaybackLocal() ?: error("LAN host is unavailable")
        else client?.playbackClaim(initialRoom.advertisement.roomId) ?: error("LAN client is unavailable")
    }

    fun transferPlayback(target: app.pupu.watch.core.InstallationId) {
        if (isTransportHost) host?.transferPlaybackLocal(target) ?: error("LAN host is unavailable")
        else client?.playbackTransfer(initialRoom.advertisement.roomId, target.value) ?: error("LAN client is unavailable")
    }

    fun addToPlaybackQueue(url: String, title: String? = null) {
        if (isTransportHost) host?.addToPlaybackQueueLocal(url, title) ?: error("LAN host is unavailable")
        else client?.playbackQueueAdd(initialRoom.advertisement.roomId, url, title) ?: error("LAN client is unavailable")
    }

    fun removeFromPlaybackQueue(queueItemId: String) {
        if (isTransportHost) host?.removeFromPlaybackQueueLocal(queueItemId) ?: error("LAN host is unavailable")
        else client?.playbackQueueRemove(initialRoom.advertisement.roomId, queueItemId) ?: error("LAN client is unavailable")
    }

    fun moveInPlaybackQueue(queueItemId: String, toIndex: Int) {
        if (isTransportHost) host?.moveInPlaybackQueueLocal(queueItemId, toIndex) ?: error("LAN host is unavailable")
        else client?.playbackQueueMove(initialRoom.advertisement.roomId, queueItemId, toIndex) ?: error("LAN client is unavailable")
    }

    fun playbackQueueNext() {
        if (isTransportHost) host?.playbackQueueNextLocal() ?: error("LAN host is unavailable")
        else client?.playbackQueueNext(initialRoom.advertisement.roomId) ?: error("LAN client is unavailable")
    }

    fun suggestPlayback(url: String, title: String? = null) {
        if (isTransportHost) host?.suggestPlaybackLocal(url, title) ?: error("LAN host is unavailable")
        else client?.playbackSuggest(initialRoom.advertisement.roomId, url, title) ?: error("LAN client is unavailable")
    }

    fun playbackSuggestionAction(suggestionId: String, action: String) {
        if (isTransportHost) host?.playbackSuggestionActionLocal(suggestionId, action) ?: error("LAN host is unavailable")
        else client?.playbackSuggestionAction(initialRoom.advertisement.roomId, suggestionId, action) ?: error("LAN client is unavailable")
    }

    fun requestPlaybackState() {
        if (isTransportHost) return
        client?.playbackRequest(initialRoom.advertisement.roomId) ?: error("LAN client is unavailable")
    }

    fun playbackState(): app.pupu.watch.core.playback.PlaybackState? = if (isTransportHost) host?.playbackState() else null

    /**
     * «Обновить подключение» для локальной комнаты: доказывает, что сокет с хостом жив (ping/pong),
     * и перечитывает снимок комнаты, историю чата и состояние воспроизведения, не выходя из комнаты.
     * Молча умерший транспорт запускает обычное восстановление.
     *
     * @return true, когда соединение ответило и локальная копия комнаты обновлена.
     */
    fun refresh(timeoutMs: Long = 2_000): Boolean {
        if (closed.get()) return false
        if (isTransportHost) {
            host?.snapshot()?.let { runCatching { stateListener.onState(it) } }
            return true
        }
        val active = client
        if (active == null || !active.isConnected()) {
            onTransportLost()
            return false
        }
        runCatching { active.ping() }
        if (active.awaitMessage("pong", timeoutMs) == null) {
            onTransportLost()
            return false
        }
        runCatching { active.requestSnapshot(initialRoom.advertisement.roomId) }
        runCatching { active.requestChatHistory(initialRoom.advertisement.roomId) }
        runCatching { active.playbackRequest(initialRoom.advertisement.roomId) }
        return true
    }

    fun leave(timeoutMs: Long = 2_000) {
        if (closed.get()) return
        runCatching {
            if (isTransportHost) {
                host?.executeLocal(app.pupu.watch.core.room.RoomCommand.Leave(participantId, System.currentTimeMillis()))
            } else {
                client?.let { active ->
                    active.leave(initialRoom.advertisement.roomId, participantId)
                    active.awaitMessage("room_left", timeoutMs)
                }
            }
        }
        close()
    }

    fun snapshot(): RoomState? = if (isTransportHost) host?.snapshot() else lastSnapshot

    private fun updateConnectionState(next: ConnectionState) {
        connectionState = next
        runCatching { connectionListener.onStateChanged(next) }
    }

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
        updateConnectionState(ConnectionState.DISCONNECTED)
    }
}
