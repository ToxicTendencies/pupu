package app.pupu.watch.core.network.lan

import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.network.RoomWireCodec
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.string
import app.pupu.watch.core.room.RoomState
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

fun interface LanRoomWireListener {
    fun onMessage(message: Map<String, Any?>)
}

fun interface LanDisconnectListener {
    fun onDisconnected()
}

class LanRoomClient(
    private val address: InetAddress,
    private val advertisement: LanRoomAdvertisement,
    private val identity: LocalIdentity,
    private val sessionId: SessionId,
    listener: LanRoomWireListener = LanRoomWireListener {},
    disconnectListener: LanDisconnectListener = LanDisconnectListener {},
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val inbox = LinkedBlockingQueue<Map<String, Any?>>()
    @Volatile private var listener: LanRoomWireListener = listener
    @Volatile private var disconnectListener: LanDisconnectListener = disconnectListener
    private var channel: LanSecureChannel? = null
    private var readerThread: Thread? = null
    @Volatile private var latestSnapshot: RoomState? = null
    @Volatile private var latestAdmissionSecrets: app.pupu.watch.core.room.RoomAdmissionSecrets? = null

    fun replaceListeners(
        listener: LanRoomWireListener,
        disconnectListener: LanDisconnectListener,
    ) {
        this.listener = listener
        this.disconnectListener = disconnectListener
    }

    fun isConnected(): Boolean = running.get() && !closing.get()

    fun latestSnapshot(): RoomState? = latestSnapshot

    fun latestAdmissionSecrets(): app.pupu.watch.core.room.RoomAdmissionSecrets? = latestAdmissionSecrets

    fun connect(timeoutMs: Int = 5_000) {
        check(running.compareAndSet(false, true)) { "LAN client already connected" }
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(address, advertisement.tcpPort), timeoutMs)
            channel = LanSecureChannel.connect(
                socket,
                identity,
                sessionId,
                advertisement.hostInstallationId,
                IdentityService(),
            )
            readerThread = thread(name = "pupu-lan-room-client", isDaemon = true) {
                try {
                    while (running.get()) {
                        val message = channel?.receive() ?: break
                        when (message["type"]) {
                            "room_snapshot" -> runCatching {
                                RoomWireCodec.decodeSnapshot(message["payload"].asObject("payload"))
                            }.onSuccess { latestSnapshot = it }
                            "room_host_material" -> runCatching {
                                decodeHostMaterial(message)
                            }.onSuccess { latestAdmissionSecrets = it }
                        }
                        inbox.offer(message)
                        listener.onMessage(message)
                    }
                } catch (_: java.io.EOFException) {
                } catch (_: java.net.SocketException) {
                } finally {
                    val wasRunning = running.getAndSet(false)
                    if (wasRunning && !closing.get()) disconnectListener.onDisconnected()
                }
            }
        } catch (e: Throwable) {
            running.set(false)
            runCatching { socket.close() }
            throw e
        }
    }

    fun join(
        roomId: RoomId,
        participantId: ParticipantId,
        nickname: String,
        password: String? = null,
        inviteToken: String? = null,
    ) = send("room_join", buildMap {
        put("roomId", roomId.value)
        put("participantId", participantId.value)
        put("nickname", nickname)
        if (password != null) put("password", password)
        if (inviteToken != null) put("inviteToken", inviteToken)
    })

    fun resume(roomId: RoomId, participantId: ParticipantId) = send("room_resume", mapOf(
        "roomId" to roomId.value,
        "participantId" to participantId.value,
    ))

    fun leave(roomId: RoomId, participantId: ParticipantId) = send("room_leave", mapOf(
        "roomId" to roomId.value,
        "participantId" to participantId.value,
    ))

    fun roomCommand(
        roomId: RoomId,
        participantId: ParticipantId,
        command: Map<String, Any?>,
        expectedRevision: Long? = null,
    ) = send("room_command", buildMap {
        put("roomId", roomId.value)
        put("participantId", participantId.value)
        put("command", command)
        if (expectedRevision != null) put("expectedRevision", expectedRevision)
    })

    fun requestSnapshot(roomId: RoomId) = send("room_snapshot_request", mapOf("roomId" to roomId.value))

    fun decideAdmission(roomId: RoomId, requestId: String, approve: Boolean) = send(
        "room_admission_decision", mapOf("roomId" to roomId.value, "requestId" to requestId, "approve" to approve)
    )

    fun requestPendingAdmissions(roomId: RoomId) = send("room_pending_requests", mapOf("roomId" to roomId.value))

    fun createInvite(roomId: RoomId) = send("room_invite_create", mapOf("roomId" to roomId.value))

    fun setRoomPassword(roomId: RoomId, password: String?) = send(
        "room_password_set", mapOf("roomId" to roomId.value, "password" to password)
    )

    fun decodeHostMaterial(message: Map<String, Any?>): app.pupu.watch.core.room.RoomAdmissionSecrets {
        require(message.string("type") == "room_host_material")
        val payload = message["payload"].asObject("payload")
        return LanAdmissionWireCodec.decode(payload["admissionSecrets"].asObject("admissionSecrets"))
    }

    fun ping() = send("ping", emptyMap())

    fun awaitMessage(type: String, timeoutMs: Long = 5_000): Map<String, Any?>? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val skipped = mutableListOf<Map<String, Any?>>()
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return null
                val message = inbox.poll(remaining, TimeUnit.NANOSECONDS) ?: return null
                if (message["type"] == type) return message
                skipped += message
            }
        } finally {
            skipped.forEach(inbox::offer)
        }
    }

    fun decodeSnapshot(message: Map<String, Any?>): RoomState {
        require(message.string("type") == "room_snapshot")
        return RoomWireCodec.decodeSnapshot(message["payload"].asObject("payload"))
    }

    private fun send(type: String, payload: Map<String, Any?>) {
        check(running.get()) { "LAN client is not connected" }
        channel?.send(linkedMapOf(
            "messageId" to UUID.randomUUID().toString(),
            "sentAtMs" to System.currentTimeMillis(),
            "type" to type,
            "payload" to payload,
        )) ?: error("LAN secure channel is not ready")
    }

    override fun close() {
        closing.set(true)
        running.set(false)
        runCatching { channel?.close() }
        readerThread?.interrupt()
        readerThread = null
        channel = null
    }
}

object LanHostElection {
    /** Candidate used when a LAN transport host must be re-established from an existing room snapshot. */
    fun preferredHost(
        state: RoomState,
        excludedInstallations: Set<app.pupu.watch.core.InstallationId> = emptySet(),
    ): app.pupu.watch.core.InstallationId? {
        val connected = state.connectedParticipants().filter { it.installationId !in excludedInstallations }
        if (connected.isEmpty()) return null
        connected.firstOrNull { it.installationId == state.primaryOwnerInstallationId }?.let { return it.installationId }
        state.temporaryOwnerInstallationId?.let { temporary ->
            connected.firstOrNull { it.installationId == temporary }?.let { return temporary }
        }
        return connected.sortedWith(compareBy({ it.joinedAtMs }, { it.installationId.value })).first().installationId
    }
}
