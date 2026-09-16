package app.pupu.watch.core.network.lan

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.network.RoomCommandWireCodec
import app.pupu.watch.core.network.RoomWireCodec
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.optionalLong
import app.pupu.watch.core.network.optionalString
import app.pupu.watch.core.network.string
import app.pupu.watch.core.room.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class LanRoomHostOptions(
    val bindAddress: InetAddress? = null,
    val port: Int = 0,
    val reconnectTimeoutMs: Long = 15_000,
)

fun interface LanAdmissionRequestListener {
    fun onRequest(request: AdmissionCandidate)
}

fun interface LanRoomStateListener {
    fun onState(state: RoomState)
}

/**
 * Authoritative host for one LAN room. It requires no central server.
 * All remote commands are evaluated using the installation identity authenticated by LanSecureChannel.
 */
class LanRoomHost(
    initialState: RoomState,
    private val hostIdentity: LocalIdentity,
    private val hostSessionId: SessionId,
    initialAdmissionSecrets: RoomAdmissionSecrets = RoomAdmissionSecrets(),
    private val engine: RoomEngine = RoomEngine(),
    private val options: LanRoomHostOptions = LanRoomHostOptions(),
    private val admissionListener: LanAdmissionRequestListener = LanAdmissionRequestListener {},
    private val stateListener: LanRoomStateListener = LanRoomStateListener {},
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val server = if (options.bindAddress == null) ServerSocket(options.port) else ServerSocket(options.port, 50, options.bindAddress)
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pupu-lan-reconnect-expiry").also { it.isDaemon = true }
    }
    private val lock = Any()
    private val clients = ConcurrentHashMap<ParticipantId, ClientContext>()
    private val pendingAdmissions = ConcurrentHashMap<String, PendingAdmission>()
    private var state: RoomState = initialState
    private var admissionSecrets: RoomAdmissionSecrets = initialAdmissionSecrets

    val port: Int get() = server.localPort
    val roomId: RoomId get() = synchronized(lock) { state.id }

    init {
        if (initialState.settings.passwordRequired && initialAdmissionSecrets.passwordVerifier == null) {
            throw IllegalArgumentException("Password-protected LAN room requires password verifier material")
        }
    }

    fun snapshot(): RoomState = synchronized(lock) { state }
    fun admissionSecretsSnapshot(): RoomAdmissionSecrets = synchronized(lock) { admissionSecrets }
    fun pendingAdmissionRequests(): List<AdmissionCandidate> = pendingAdmissions.values.map { it.candidate }.sortedBy { it.requestedAtMs }

    /** Executes a command originating from the device that currently hosts the LAN transport. */
    fun executeLocal(command: RoomCommand): RoomState {
        require(command !is RoomCommand.SetPasswordRequired) { "Use setRoomPasswordLocal so verifier and room state stay consistent" }
        mutate(command)
        broadcastSnapshot()
        return snapshot()
    }

    fun setRoomPasswordLocal(password: String?): RoomState {
        val nextVerifier = password?.takeIf { it.isNotEmpty() }?.let(RoomPassword::create)
        mutate(RoomCommand.SetPasswordRequired(hostIdentity.installationId, nextVerifier != null))
        synchronized(lock) { admissionSecrets = admissionSecrets.copy(passwordVerifier = nextVerifier) }
        broadcastSnapshot()
        broadcastHostMaterial()
        return snapshot()
    }

    fun createInviteLocal(): String {
        requireAdmin(hostIdentity.installationId)
        val token = RoomInvite.createToken()
        synchronized(lock) {
            admissionSecrets = admissionSecrets.copy(
                inviteTokenHashes = admissionSecrets.inviteTokenHashes + RoomInvite.hashToken(token)
            )
        }
        broadcastHostMaterial()
        return token
    }

    fun decideAdmissionLocal(requestId: String, approve: Boolean): RoomState {
        requireAdmin(hostIdentity.installationId)
        decideAdmission(requestId, approve)
        return snapshot()
    }

    fun advertisement(): LanRoomAdvertisement = synchronized(lock) {
        LanRoomAdvertisement(
            roomId = state.id,
            name = state.settings.name,
            tcpPort = port,
            hostInstallationId = hostIdentity.installationId,
            requiresPassword = state.settings.passwordRequired,
            requiresApproval = state.settings.manualApproval,
            visibility = state.settings.visibility,
            accessMode = state.settings.accessMode,
        )
    }

    /** Compatibility overload retained for stage-0 callers; privacy flags come from state. */
    fun advertisement(name: String, requiresPassword: Boolean = false, requiresApproval: Boolean = false): LanRoomAdvertisement = synchronized(lock) {
        LanRoomAdvertisement(
            roomId = state.id,
            name = name,
            tcpPort = port,
            hostInstallationId = hostIdentity.installationId,
            requiresPassword = requiresPassword,
            requiresApproval = requiresApproval,
            visibility = state.settings.visibility,
            accessMode = state.settings.accessMode,
        )
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val initialReconnecting = snapshot().participants.values.filter { it.presence == Presence.RECONNECTING }
        for (participant in initialReconnecting) scheduleReconnectExpiry(participant.id, participant.sessionId)
        thread(name = "pupu-lan-room-host", isDaemon = true) {
            while (running.get()) {
                try {
                    val socket = server.accept()
                    thread(name = "pupu-lan-peer-${socket.inetAddress.hostAddress}", isDaemon = true) { handleSocket(socket) }
                } catch (e: SocketException) {
                    if (running.get()) throw e
                }
            }
        }
    }

    private fun handleSocket(socket: Socket) {
        var channel: LanSecureChannel? = null
        var context: ClientContext? = null
        try {
            channel = LanSecureChannel.accept(socket, hostIdentity, hostSessionId, IdentityService())
            context = ClientContext(channel)
            while (running.get()) {
                val message = channel.receive()
                handleMessage(context, message)
            }
        } catch (_: java.io.EOFException) {
        } catch (_: SocketException) {
        } catch (e: Throwable) {
            if (running.get()) runCatching { context?.channel?.send(error("TRANSPORT_ERROR", e.message ?: "LAN transport error")) }
        } finally {
            context?.let(::removePendingForContext)
            if (context?.participantId != null && !context.removed) markConnectionLost(context)
            runCatching { channel?.close() }
        }
    }

    private fun handleMessage(context: ClientContext, message: Map<String, Any?>) {
        val type = message.string("type")
        val requestId = message["messageId"] as? String ?: UUID.randomUUID().toString()
        try {
            when (type) {
                "ping" -> context.channel.send(envelope("pong", mapOf("serverTimeMs" to System.currentTimeMillis()), requestId))
                "room_join" -> join(context, message, requestId)
                "room_admission_decision" -> admissionDecision(context, message, requestId)
                "room_pending_requests" -> pendingRequests(context, message, requestId)
                "room_invite_create" -> createInvite(context, message, requestId)
                "room_password_set" -> setPassword(context, message, requestId)
                "room_resume" -> resume(context, message, requestId)
                "room_leave" -> leave(context, message, requestId)
                "room_command" -> command(context, message, requestId)
                "room_snapshot_request" -> snapshot(context, requestId)
                else -> context.channel.send(error("UNSUPPORTED_MESSAGE", "Unsupported LAN message type: $type", requestId))
            }
        } catch (e: RoomRuleViolation) {
            context.channel.send(error("ROOM_RULE", e.message ?: "Room rule violation", requestId))
        } catch (e: Throwable) {
            context.channel.send(error("BAD_REQUEST", e.message ?: "Invalid request", requestId))
        }
    }

    private fun join(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        check(context.participantId == null) { "Connection already joined" }
        val participantId = ParticipantId(payload.string("participantId"))
        val nickname = payload.string("nickname").trim()
        require(nickname.isNotEmpty() && nickname.length <= 80) { "Invalid nickname" }
        val candidate = AdmissionCandidate(
            requestId = UUID.randomUUID().toString(),
            participantId = participantId,
            installationId = context.channel.peer.installationId,
            sessionId = context.channel.peer.sessionId,
            nickname = nickname,
            requestedAtMs = System.currentTimeMillis(),
        )
        val decision = synchronized(lock) {
            RoomAdmission.evaluate(
                state,
                admissionSecrets,
                candidate,
                payload.optionalString("password"),
                payload.optionalString("inviteToken"),
            )
        }
        when (decision) {
            AdmissionDecision.Admit -> commitJoin(context, candidate, requestId)
            is AdmissionDecision.Pending -> {
                if (pendingAdmissions.values.any { it.candidate.installationId == candidate.installationId }) {
                    throw RoomRuleViolation("Join request is already pending")
                }
                pendingAdmissions[candidate.requestId] = PendingAdmission(candidate, context)
                context.channel.send(envelope("room_join_pending", mapOf("roomId" to roomId.value, "requestId" to candidate.requestId), requestId))
                notifyAdmins(candidate)
                admissionListener.onRequest(candidate)
            }
            is AdmissionDecision.Reject -> context.channel.send(envelope(
                "room_join_rejected",
                mapOf("roomId" to roomId.value, "reason" to decision.reason.name),
                requestId,
            ))
        }
    }

    private fun commitJoin(context: ClientContext, candidate: AdmissionCandidate, requestId: String? = null) {
        mutate(RoomCommand.Join(
            candidate.participantId,
            candidate.installationId,
            candidate.sessionId,
            candidate.nickname,
            System.currentTimeMillis(),
        ))
        context.participantId = candidate.participantId
        clients[candidate.participantId] = context
        context.channel.send(envelope(
            "room_joined",
            mapOf("roomId" to roomId.value, "revision" to snapshot().revision, "requestId" to candidate.requestId),
            requestId ?: UUID.randomUUID().toString(),
        ))
        sendHostMaterial(context)
        broadcastSnapshot()
    }

    private fun admissionDecision(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        requireAdminContext(context)
        val admissionRequestId = payload.string("requestId")
        val approve = payload["approve"] as? Boolean ?: error("approve must be boolean")
        decideAdmission(admissionRequestId, approve)
        context.channel.send(envelope(
            "room_admission_decision_ack",
            mapOf("roomId" to roomId.value, "requestId" to admissionRequestId, "approved" to approve, "revision" to snapshot().revision),
            requestId,
        ))
    }

    private fun decideAdmission(requestId: String, approve: Boolean) {
        val pending = pendingAdmissions.remove(requestId) ?: throw RoomRuleViolation("Join request not found")
        if (approve) {
            commitJoin(pending.context, pending.candidate)
        } else {
            pending.context.channel.send(envelope(
                "room_join_rejected",
                mapOf("roomId" to roomId.value, "requestId" to requestId, "reason" to "REJECTED_BY_OWNER"),
            ))
        }
    }

    private fun pendingRequests(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        requireAdminContext(context)
        context.channel.send(envelope("room_pending_requests", mapOf(
            "roomId" to roomId.value,
            "requests" to pendingAdmissionRequests().map(::encodeAdmissionCandidate),
        ), requestId))
    }

    private fun createInvite(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        ensureRoom(message["payload"].asObject("payload"))
        requireAdminContext(context)
        val token = RoomInvite.createToken()
        synchronized(lock) {
            admissionSecrets = admissionSecrets.copy(inviteTokenHashes = admissionSecrets.inviteTokenHashes + RoomInvite.hashToken(token))
        }
        context.channel.send(envelope("room_invite_created", mapOf("roomId" to roomId.value, "inviteToken" to token), requestId))
        broadcastHostMaterial()
    }

    private fun setPassword(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        requireContextParticipant(context, payload)
        val password = payload.optionalString("password")
        val nextVerifier = password?.takeIf { it.isNotEmpty() }?.let(RoomPassword::create)
        mutate(RoomCommand.SetPasswordRequired(context.channel.peer.installationId, nextVerifier != null))
        synchronized(lock) { admissionSecrets = admissionSecrets.copy(passwordVerifier = nextVerifier) }
        context.channel.send(envelope("room_password_set_ack", mapOf(
            "roomId" to roomId.value,
            "passwordRequired" to (nextVerifier != null),
            "revision" to snapshot().revision,
        ), requestId))
        broadcastSnapshot()
        broadcastHostMaterial()
    }

    private fun resume(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val participantId = ParticipantId(payload.string("participantId"))
        synchronized(lock) {
            val participant = state.participants[participantId] ?: throw RoomRuleViolation("Participant not found")
            if (participant.installationId != context.channel.peer.installationId) throw RoomRuleViolation("Installation does not own participant")
            state = engine.handle(state, RoomCommand.Reconnect(participantId, context.channel.peer.sessionId, System.currentTimeMillis()))
        }
        clients.put(participantId, context)?.let { previous ->
            if (previous !== context) {
                previous.removed = true
                runCatching { previous.channel.close() }
            }
        }
        context.participantId = participantId
        context.channel.send(envelope("room_resumed", mapOf("roomId" to roomId.value, "revision" to snapshot().revision), requestId))
        sendHostMaterial(context)
        broadcastSnapshot()
    }

    private fun leave(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val participantId = requireContextParticipant(context, payload)
        mutate(RoomCommand.Leave(participantId, System.currentTimeMillis()))
        clients.remove(participantId, context)
        context.removed = true
        context.participantId = null
        context.channel.send(envelope("room_left", mapOf("roomId" to roomId.value, "revision" to snapshot().revision), requestId))
        broadcastSnapshot()
    }

    private fun command(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        requireContextParticipant(context, payload)
        val expectedRevision = payload.optionalLong("expectedRevision")
        synchronized(lock) {
            if (expectedRevision != null && expectedRevision != state.revision) {
                throw RoomRuleViolation("Revision conflict: expected $expectedRevision, actual ${state.revision}")
            }
        }
        val rawCommand = payload["command"].asObject("command")
        if (rawCommand["type"] == "set_password_required") throw RoomRuleViolation("Use room_password_set")
        val targetParticipantId = (rawCommand["targetParticipantId"] as? String)?.let(::ParticipantId)
        val command = RoomCommandWireCodec.decode(rawCommand, context.channel.peer.installationId, System.currentTimeMillis())
        mutate(command)
        context.channel.send(envelope("room_command_ack", mapOf("roomId" to roomId.value, "revision" to snapshot().revision), requestId))
        if (command is RoomCommand.Kick || command is RoomCommand.Ban) {
            targetParticipantId?.let { target ->
                clients.remove(target)?.let { removed ->
                    removed.removed = true
                    runCatching { removed.channel.send(envelope("room_removed", mapOf("roomId" to roomId.value, "reason" to if (command is RoomCommand.Ban) "BANNED" else "KICKED"))) }
                    runCatching { removed.channel.close() }
                }
            }
        }
        broadcastSnapshot()
    }

    private fun snapshot(context: ClientContext, requestId: String) {
        check(context.participantId != null) { "Connection is not in room" }
        context.channel.send(envelope("room_snapshot", RoomWireCodec.encodeSnapshot(snapshot()), requestId))
    }

    private fun ensureRoom(payload: Map<String, Any?>) {
        require(payload.string("roomId") == roomId.value) { "Wrong room" }
    }

    private fun requireContextParticipant(context: ClientContext, payload: Map<String, Any?>): ParticipantId {
        val id = context.participantId ?: throw RoomRuleViolation("Connection is not in room")
        val supplied = payload["participantId"] as? String
        if (supplied != null && supplied != id.value) throw RoomRuleViolation("Participant mismatch")
        return id
    }

    private fun requireAdminContext(context: ClientContext) {
        val participantId = context.participantId ?: throw RoomRuleViolation("Connection is not in room")
        val participant = snapshot().participants[participantId] ?: throw RoomRuleViolation("Participant not found")
        requireAdmin(participant.installationId)
    }

    private fun requireAdmin(installationId: InstallationId) {
        val room = snapshot()
        if (installationId != room.primaryOwnerInstallationId && installationId != room.temporaryOwnerInstallationId) {
            throw RoomRuleViolation("Administrative permission required")
        }
    }

    private fun mutate(command: RoomCommand) {
        synchronized(lock) { state = engine.handle(state, command) }
    }

    private fun markConnectionLost(context: ClientContext) {
        val participantId = context.participantId ?: return
        clients.remove(participantId, context)
        val lostSession = context.channel.peer.sessionId
        runCatching {
            synchronized(lock) {
                val participant = state.participants[participantId] ?: return
                if (participant.sessionId != lostSession || participant.presence != Presence.CONNECTED) return
                state = engine.handle(state, RoomCommand.ConnectionLost(participantId, System.currentTimeMillis()))
            }
            broadcastSnapshot()
            scheduleReconnectExpiry(participantId, lostSession)
        }
    }

    private fun scheduleReconnectExpiry(participantId: ParticipantId, expectedSession: SessionId) {
        scheduler.schedule({
            runCatching {
                synchronized(lock) {
                    val participant = state.participants[participantId] ?: return@synchronized
                    if (participant.presence != Presence.RECONNECTING || participant.sessionId != expectedSession) return@synchronized
                    state = engine.handle(state, RoomCommand.ReconnectExpired(participantId, System.currentTimeMillis()))
                }
                broadcastSnapshot()
            }
        }, options.reconnectTimeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun notifyAdmins(candidate: AdmissionCandidate) {
        val room = snapshot()
        val message = envelope("room_join_request", mapOf("roomId" to room.id.value, "request" to encodeAdmissionCandidate(candidate)))
        for ((participantId, context) in clients) {
            val participant = room.participants[participantId] ?: continue
            if (participant.installationId == room.primaryOwnerInstallationId || participant.installationId == room.temporaryOwnerInstallationId) {
                runCatching { context.channel.send(message) }
            }
        }
    }

    private fun sendHostMaterial(context: ClientContext) {
        context.channel.send(envelope("room_host_material", mapOf(
            "roomId" to roomId.value,
            "admissionSecrets" to LanAdmissionWireCodec.encode(admissionSecretsSnapshot()),
        )))
    }

    private fun broadcastHostMaterial() {
        for (context in clients.values) runCatching { sendHostMaterial(context) }
    }

    private fun broadcastSnapshot() {
        val current = snapshot()
        runCatching { stateListener.onState(current) }
        val message = envelope("room_snapshot", RoomWireCodec.encodeSnapshot(current))
        for (context in clients.values) runCatching { context.channel.send(message) }
    }

    private fun removePendingForContext(context: ClientContext) {
        pendingAdmissions.entries.removeIf { it.value.context === context }
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        for (context in clients.values) runCatching { context.channel.close() }
        for (pending in pendingAdmissions.values) runCatching { pending.context.channel.close() }
        clients.clear()
        pendingAdmissions.clear()
        scheduler.shutdownNow()
    }

    private class ClientContext(val channel: LanSecureChannel) {
        @Volatile var participantId: ParticipantId? = null
        @Volatile var removed: Boolean = false
    }

    private data class PendingAdmission(val candidate: AdmissionCandidate, val context: ClientContext)
}

private fun encodeAdmissionCandidate(value: AdmissionCandidate): Map<String, Any?> = linkedMapOf(
    "requestId" to value.requestId,
    "participantId" to value.participantId.value,
    "installationId" to value.installationId.value,
    "nickname" to value.nickname,
    "requestedAtMs" to value.requestedAtMs,
)

private fun envelope(type: String, payload: Map<String, Any?>, messageId: String = UUID.randomUUID().toString()): Map<String, Any?> = linkedMapOf(
    "messageId" to messageId,
    "sentAtMs" to System.currentTimeMillis(),
    "type" to type,
    "payload" to payload,
)

private fun error(code: String, message: String, messageId: String = UUID.randomUUID().toString()): Map<String, Any?> =
    envelope("error", mapOf("code" to code, "message" to message), messageId)
