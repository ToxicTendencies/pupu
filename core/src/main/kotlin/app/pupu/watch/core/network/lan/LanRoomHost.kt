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
import app.pupu.watch.core.network.long
import app.pupu.watch.core.network.optionalLong
import app.pupu.watch.core.network.string
import app.pupu.watch.core.room.Presence
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomEngine
import app.pupu.watch.core.room.RoomRuleViolation
import app.pupu.watch.core.room.RoomState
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

/**
 * Authoritative host for one LAN room. It requires no central server.
 * All remote commands are evaluated using the installation identity authenticated by LanSecureChannel.
 */
class LanRoomHost(
    initialState: RoomState,
    private val hostIdentity: LocalIdentity,
    private val hostSessionId: SessionId,
    private val engine: RoomEngine = RoomEngine(),
    private val options: LanRoomHostOptions = LanRoomHostOptions(),
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val server = if (options.bindAddress == null) ServerSocket(options.port) else ServerSocket(options.port, 50, options.bindAddress)
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pupu-lan-reconnect-expiry").also { it.isDaemon = true }
    }
    private val lock = Any()
    private val clients = ConcurrentHashMap<ParticipantId, ClientContext>()
    private var state: RoomState = initialState

    val port: Int get() = server.localPort
    val roomId: RoomId get() = synchronized(lock) { state.id }

    fun snapshot(): RoomState = synchronized(lock) { state }

    /** Executes a command originating from the device that currently hosts the LAN transport. */
    fun executeLocal(command: RoomCommand): RoomState {
        mutate(command)
        broadcastSnapshot()
        return snapshot()
    }

    fun advertisement(name: String, requiresPassword: Boolean = false, requiresApproval: Boolean = false): LanRoomAdvertisement =
        LanRoomAdvertisement(roomId, name, port, hostIdentity.installationId, requiresPassword, requiresApproval)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        // A host created during LAN migration can inherit participants that were already marked
        // RECONNECTING when the previous transport vanished. They need the same expiry semantics
        // as participants whose sockets are lost while this host is running.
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
        mutate(RoomCommand.Join(
            participantId,
            context.channel.peer.installationId,
            context.channel.peer.sessionId,
            nickname,
            System.currentTimeMillis(),
        ))
        context.participantId = participantId
        clients[participantId] = context
        context.channel.send(envelope("room_joined", mapOf("roomId" to roomId.value, "revision" to snapshot().revision), requestId))
        broadcastSnapshot()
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

    private fun broadcastSnapshot() {
        val snapshot = snapshot()
        val message = envelope("room_snapshot", RoomWireCodec.encodeSnapshot(snapshot))
        for (context in clients.values) runCatching { context.channel.send(message) }
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        for (context in clients.values) runCatching { context.channel.close() }
        clients.clear()
        scheduler.shutdownNow()
    }

    private class ClientContext(val channel: LanSecureChannel) {
        @Volatile var participantId: ParticipantId? = null
        @Volatile var removed: Boolean = false
    }
}

private fun envelope(type: String, payload: Map<String, Any?>, messageId: String = UUID.randomUUID().toString()): Map<String, Any?> = linkedMapOf(
    "messageId" to messageId,
    "sentAtMs" to System.currentTimeMillis(),
    "type" to type,
    "payload" to payload,
)

private fun error(code: String, message: String, messageId: String = UUID.randomUUID().toString()): Map<String, Any?> =
    envelope("error", mapOf("code" to code, "message" to message), messageId)
