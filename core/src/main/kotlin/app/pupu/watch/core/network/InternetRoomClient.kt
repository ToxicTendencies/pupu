package app.pupu.watch.core.network

import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.network.ws.SimpleWebSocketClient
import app.pupu.watch.core.network.ws.WebSocketListener
import app.pupu.watch.core.protocol.Protocol
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.RoomSettings
import java.net.URI
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

fun interface RoomWireListener {
    fun onMessage(message: WireMessage)
}

fun interface ConnectionStateListener {
    fun onStateChanged(state: ConnectionState)
}

data class WireMessage(
    val type: String,
    val messageId: String,
    val payload: Map<String, Any?>,
    val sentAtMs: Long,
)

/** Client transport for the internet backend. It authenticates the installation key before room operations. */
class InternetRoomClient(
    endpoint: String,
    private val identity: LocalIdentity,
    private val sessionId: SessionId,
    private val identityService: IdentityService = IdentityService(),
    private val listener: RoomWireListener = RoomWireListener {},
    private val stateListener: ConnectionStateListener = ConnectionStateListener {},
) : AutoCloseable {
    private val endpointUri = URI(endpoint)
    private val authenticated = CountDownLatch(1)
    private val failure = AtomicReference<Throwable?>(null)
    private val inbox = LinkedBlockingQueue<WireMessage>()
    private lateinit var webSocket: SimpleWebSocketClient

    @Volatile var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set

    private fun setConnectionState(value: ConnectionState) {
        if (connectionState == value) return
        connectionState = value
        stateListener.onStateChanged(value)
    }

    fun connectAndAuthenticate(timeoutMs: Long = 15_000) {
        check(connectionState == ConnectionState.DISCONNECTED || connectionState == ConnectionState.FAILED)
        setConnectionState(ConnectionState.CONNECTING)
        webSocket = SimpleWebSocketClient(endpointUri, object : WebSocketListener {
            override fun onOpen() {
                sendEnvelope("hello", mapOf(
                    "installationId" to identity.installationId.value,
                    "sessionId" to sessionId.value,
                    "publicKey" to identity.publicKeyBase64Url,
                ))
            }

            override fun onText(text: String) {
                runCatching { handleIncoming(text) }.onFailure {
                    failure.compareAndSet(null, it)
                    setConnectionState(if (connectionState == ConnectionState.CONNECTED) ConnectionState.RECONNECTING else ConnectionState.FAILED)
                    authenticated.countDown()
                }
            }

            override fun onClosed(code: Int, reason: String) {
                if (connectionState == ConnectionState.CONNECTED) setConnectionState(ConnectionState.RECONNECTING)
                else if (connectionState != ConnectionState.DISCONNECTED) setConnectionState(ConnectionState.FAILED)
                if (connectionState == ConnectionState.FAILED) {
                    failure.compareAndSet(null, IllegalStateException("WebSocket closed: $code $reason"))
                    authenticated.countDown()
                }
            }

            override fun onFailure(error: Throwable) {
                failure.compareAndSet(null, error)
                setConnectionState(if (connectionState == ConnectionState.CONNECTED) ConnectionState.RECONNECTING else ConnectionState.FAILED)
                authenticated.countDown()
            }
        })
        try {
            webSocket.connect()
        } catch (t: Throwable) {
            setConnectionState(ConnectionState.FAILED)
            throw t
        }
        if (!authenticated.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            setConnectionState(ConnectionState.FAILED)
            close()
            throw IllegalStateException("Backend authentication timed out")
        }
        failure.get()?.let { throw it }
        check(connectionState == ConnectionState.CONNECTED) { "Authentication did not reach CONNECTED state" }
    }

    fun createRoom(
        roomId: RoomId,
        participantId: String,
        nickname: String,
        settings: RoomSettings = RoomSettings(),
        password: String? = null,
        permissions: app.pupu.watch.core.rights.PermissionPolicy = app.pupu.watch.core.rights.PermissionPolicy(),
    ): String = sendEnvelope("room_create", buildMap {
        put("roomId", roomId.value)
        put("participantId", participantId)
        put("nickname", nickname)
        put("settings", encodeSettings(settings))
        put("permissions", permissions.defaults.mapKeys { it.key.name })
        if (password != null) put("password", password)
    })

    fun joinRoom(
        roomId: RoomId,
        participantId: String,
        nickname: String,
        password: String? = null,
        inviteToken: String? = null,
    ): String = sendEnvelope("room_join", buildMap {
        put("roomId", roomId.value)
        put("participantId", participantId)
        put("nickname", nickname)
        if (password != null) put("password", password)
        if (inviteToken != null) put("inviteToken", inviteToken)
    })

    fun decideAdmission(roomId: RoomId, requestId: String, approve: Boolean): String =
        sendEnvelope("room_admission_decision", mapOf("roomId" to roomId.value, "requestId" to requestId, "approve" to approve))

    fun requestPendingAdmissions(roomId: RoomId): String =
        sendEnvelope("room_pending_requests", mapOf("roomId" to roomId.value))

    fun createInvite(roomId: RoomId): String = sendEnvelope("room_invite_create", mapOf("roomId" to roomId.value))

    fun setRoomPassword(roomId: RoomId, password: String?): String =
        sendEnvelope("room_password_set", mapOf("roomId" to roomId.value, "password" to password))

    fun resumeRoom(roomId: RoomId, participantId: String): String =
        sendEnvelope("room_resume", mapOf("roomId" to roomId.value, "participantId" to participantId))

    fun leaveRoom(roomId: RoomId, participantId: String): String =
        sendEnvelope("room_leave", mapOf("roomId" to roomId.value, "participantId" to participantId))

    fun roomCommand(roomId: RoomId, command: Map<String, Any?>, expectedRevision: Long? = null): String {
        val payload = linkedMapOf<String, Any?>("roomId" to roomId.value, "command" to command)
        expectedRevision?.let { payload["expectedRevision"] = it }
        return sendEnvelope("room_command", payload)
    }

    fun requestSnapshot(roomId: RoomId): String = sendEnvelope("room_snapshot_request", mapOf("roomId" to roomId.value))
    fun ping(): String = sendEnvelope("ping", emptyMap<String, Any?>())

    fun awaitMessage(type: String, timeoutMs: Long = 5_000): WireMessage? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val skipped = mutableListOf<WireMessage>()
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return null
                val message = inbox.poll(remaining, TimeUnit.NANOSECONDS) ?: return null
                if (message.type == type) return message
                skipped += message
            }
        } finally {
            skipped.forEach(inbox::offer)
        }
    }

    fun decodeRoomSnapshot(message: WireMessage): RoomState {
        require(message.type == "room_snapshot")
        return RoomWireCodec.decodeSnapshot(message.payload)
    }

    /** Abruptly drops only the transport; used by reconnect orchestration and integration tests. */
    internal fun abortTransport() {
        if (::webSocket.isInitialized) webSocket.abort()
    }

    override fun close() {
        setConnectionState(ConnectionState.DISCONNECTED)
        if (::webSocket.isInitialized) webSocket.close()
    }

    private fun handleIncoming(text: String) {
        val objectValue = Json.parseObject(text)
        val protocol = objectValue.obj("protocol")
        val major = protocol.long("major").toInt()
        if (major != Protocol.CURRENT.major) throw WireFormatException("Incompatible protocol major: $major")
        val type = objectValue.string("type")
        val messageId = objectValue.string("messageId")
        val sentAtMs = objectValue.long("sentAtMs")
        val payload = objectValue.obj("payload")

        when (type) {
            "hello_challenge" -> {
                val signature = identityService.signAuthenticationChallenge(
                    identity,
                    sessionId,
                    payload.string("nonce"),
                )
                sendEnvelope("hello_proof", mapOf("signature" to signature))
            }
            "hello_ack" -> {
                setConnectionState(ConnectionState.CONNECTED)
                authenticated.countDown()
                publish(WireMessage(type, messageId, payload, sentAtMs))
            }
            "error" -> {
                val message = WireMessage(type, messageId, payload, sentAtMs)
                publish(message)
                if (connectionState != ConnectionState.CONNECTED) {
                    val code = payload.optionalString("code") ?: "AUTH_ERROR"
                    val detail = payload.optionalString("message") ?: "Authentication failed"
                    failure.compareAndSet(null, IllegalStateException("$code: $detail"))
                    setConnectionState(if (connectionState == ConnectionState.CONNECTED) ConnectionState.RECONNECTING else ConnectionState.FAILED)
                    authenticated.countDown()
                }
            }
            else -> publish(WireMessage(type, messageId, payload, sentAtMs))
        }
    }

    private fun publish(message: WireMessage) {
        inbox.offer(message)
        listener.onMessage(message)
    }

    private fun encodeSettings(settings: RoomSettings): Map<String, Any?> = linkedMapOf(
        "name" to settings.name,
        "visibility" to settings.visibility.name,
        "accessMode" to settings.accessMode.name,
        "passwordRequired" to settings.passwordRequired,
        "manualApproval" to settings.manualApproval,
    )

    private fun sendEnvelope(type: String, payload: Map<String, Any?>): String {
        if (::webSocket.isInitialized.not() && type != "hello") throw IllegalStateException("WebSocket is not initialized")
        val messageId = UUID.randomUUID().toString()
        val envelope = linkedMapOf<String, Any?>(
            "protocol" to mapOf("major" to Protocol.CURRENT.major, "minor" to Protocol.CURRENT.minor),
            "messageId" to messageId,
            "sentAtMs" to System.currentTimeMillis(),
            "type" to type,
            "payload" to payload,
        )
        webSocket.sendText(Json.stringify(envelope))
        return messageId
    }
}
