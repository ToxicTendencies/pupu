package app.pupu.watch.core.network

import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.network.ws.SimpleWebSocketClient
import app.pupu.watch.core.network.ws.WebSocketListener
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.PlaybackRender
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

    /**
     * Last sign of life from the backend: any protocol message *or* WebSocket pong. The server
     * pings every 15 s, so a healthy-but-idle room keeps this fresh; a device that slept (or a
     * network that silently changed) stops producing both, which is how the session notices a
     * socket that still claims to be CONNECTED.
     */
    @Volatile var lastInboundAtMs: Long = System.currentTimeMillis()
        private set

    /** Counts every inbound frame (protocol message or pong); used for exact liveness checks. */
    @Volatile var receivedCount: Int = 0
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

            override fun onPong() {
                receivedCount++
                lastInboundAtMs = System.currentTimeMillis()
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
        recoveryCapsule: String? = null,
    ): String = sendEnvelope("room_join", buildMap {
        put("roomId", roomId.value)
        put("participantId", participantId)
        put("nickname", nickname)
        if (password != null) put("password", password)
        if (inviteToken != null) put("inviteToken", inviteToken)
        if (recoveryCapsule != null) put("recoveryCapsule", recoveryCapsule)
    })

    fun decideAdmission(roomId: RoomId, requestId: String, approve: Boolean): String =
        sendEnvelope("room_admission_decision", mapOf("roomId" to roomId.value, "requestId" to requestId, "approve" to approve))

    fun requestPendingAdmissions(roomId: RoomId): String =
        sendEnvelope("room_pending_requests", mapOf("roomId" to roomId.value))

    fun createInvite(roomId: RoomId): String = sendEnvelope("room_invite_create", mapOf("roomId" to roomId.value))

    fun setRoomPassword(roomId: RoomId, password: String?): String =
        sendEnvelope("room_password_set", mapOf("roomId" to roomId.value, "password" to password))

    fun resumeRoom(roomId: RoomId, participantId: String, recoveryCapsule: String? = null): String =
        sendEnvelope("room_resume", buildMap {
            put("roomId", roomId.value)
            put("participantId", participantId)
            if (recoveryCapsule != null) put("recoveryCapsule", recoveryCapsule)
        })

    fun leaveRoom(roomId: RoomId, participantId: String): String =
        sendEnvelope("room_leave", mapOf("roomId" to roomId.value, "participantId" to participantId))

    fun roomCommand(roomId: RoomId, command: Map<String, Any?>, expectedRevision: Long? = null): String {
        val payload = linkedMapOf<String, Any?>("roomId" to roomId.value, "command" to command)
        expectedRevision?.let { payload["expectedRevision"] = it }
        return sendEnvelope("room_command", payload)
    }

    fun requestSnapshot(roomId: RoomId): String = sendEnvelope("room_snapshot_request", mapOf("roomId" to roomId.value))
    fun ping(): String = sendEnvelope("ping", emptyMap<String, Any?>())

    fun sendChatText(roomId: RoomId, text: String): String =
        sendEnvelope("chat_send", mapOf("roomId" to roomId.value, "kind" to "text", "text" to text))

    /** §126 (разрез 2): ephemeral reaction — the backend validates and echoes it, never stores. */
    fun sendReaction(roomId: RoomId, emoji: String): String =
        sendEnvelope("reaction", mapOf("roomId" to roomId.value, "emoji" to emoji))

    fun sendChatImage(roomId: RoomId, imageUrl: String, width: Int? = null, height: Int? = null): String =
        sendEnvelope("chat_send", buildMap {
            put("roomId", roomId.value)
            put("kind", "image")
            put("imageUrl", imageUrl)
            width?.let { put("width", it) }
            height?.let { put("height", it) }
        })

    fun requestChatHistory(roomId: RoomId): String =
        sendEnvelope("chat_history_request", mapOf("roomId" to roomId.value))

    fun playbackStart(
        roomId: RoomId,
        url: String,
        title: String? = null,
        localFile: LocalFileShare? = null,
        render: PlaybackRender = PlaybackRender.MEDIA,
    ): String =
        sendEnvelope("playback_start", buildMap {
            put("roomId", roomId.value)
            put("url", url)
            title?.let { put("title", it) }
            put("render", render.name)
            localFile?.let {
                put("localFile", linkedMapOf(
                    "fileId" to it.fileId,
                    "name" to it.name,
                    "sizeBytes" to it.sizeBytes,
                    "mime" to it.mime,
                ))
            }
        })

    fun playbackStop(roomId: RoomId): String = sendEnvelope("playback_stop", mapOf("roomId" to roomId.value))

    fun playbackCommand(roomId: RoomId, action: String, positionMs: Long? = null, rate: Double? = null): String =
        sendEnvelope("playback_command", buildMap {
            put("roomId", roomId.value)
            put("action", action)
            positionMs?.let { put("positionMs", it) }
            rate?.let { put("rate", it) }
        })

    fun playbackClaim(roomId: RoomId): String = sendEnvelope("playback_claim", mapOf("roomId" to roomId.value))

    fun playbackTransfer(roomId: RoomId, targetInstallationId: String): String =
        sendEnvelope("playback_transfer", mapOf("roomId" to roomId.value, "targetInstallationId" to targetInstallationId))

    fun playbackQueueAdd(roomId: RoomId, url: String, title: String? = null): String =
        sendEnvelope("playback_queue_add", buildMap {
            put("roomId", roomId.value)
            put("url", url)
            title?.let { put("title", it) }
        })

    fun playbackQueueRemove(roomId: RoomId, queueItemId: String): String =
        sendEnvelope("playback_queue_remove", mapOf("roomId" to roomId.value, "queueItemId" to queueItemId))

    fun playbackQueueMove(roomId: RoomId, queueItemId: String, toIndex: Int): String =
        sendEnvelope("playback_queue_move", mapOf("roomId" to roomId.value, "queueItemId" to queueItemId, "toIndex" to toIndex))

    fun playbackQueueNext(roomId: RoomId): String = sendEnvelope("playback_queue_next", mapOf("roomId" to roomId.value))

    fun playbackSuggest(roomId: RoomId, url: String, title: String? = null): String =
        sendEnvelope("playback_suggest", buildMap {
            put("roomId", roomId.value)
            put("url", url)
            title?.let { put("title", it) }
        })

    fun playbackSuggestionAction(roomId: RoomId, suggestionId: String, action: String): String =
        sendEnvelope("playback_suggestion_action", mapOf(
            "roomId" to roomId.value, "suggestionId" to suggestionId, "action" to action,
        ))

    fun playbackRequest(roomId: RoomId): String =
        sendEnvelope("playback_request", mapOf("roomId" to roomId.value))

    // --- P2P signalling (protocol 1.7): the room socket addresses SDP/ICE between peers, ---

    fun p2pWant(roomId: RoomId, fileId: String): String =
        sendEnvelope("p2p_want", mapOf("roomId" to roomId.value, "fileId" to fileId))

    fun p2pOffer(roomId: RoomId, toInstallationId: String, sdp: String, channel: String = Protocol.P2P_CHANNEL_MEDIA): String =
        sendEnvelope("p2p_offer", p2pTarget(roomId, toInstallationId) + mapOf("sdp" to sdp, "ch" to channel))

    fun p2pAnswer(roomId: RoomId, toInstallationId: String, sdp: String, channel: String = Protocol.P2P_CHANNEL_MEDIA): String =
        sendEnvelope("p2p_answer", p2pTarget(roomId, toInstallationId) + mapOf("sdp" to sdp, "ch" to channel))

    fun p2pCandidate(roomId: RoomId, toInstallationId: String, candidate: Map<String, Any?>, channel: String = Protocol.P2P_CHANNEL_MEDIA): String =
        sendEnvelope("p2p_candidate", p2pTarget(roomId, toInstallationId) + mapOf("candidate" to candidate, "ch" to channel))

    fun p2pClosed(roomId: RoomId, toInstallationId: String, reason: String?): String =
        sendEnvelope("p2p_closed", p2pTarget(roomId, toInstallationId) +
            (if (reason == null) emptyMap() else mapOf("reason" to reason)))

    private fun p2pTarget(roomId: RoomId, toInstallationId: String): Map<String, Any?> =
        mapOf("roomId" to roomId.value, "toInstallationId" to toInstallationId)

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
        receivedCount++
        lastInboundAtMs = System.currentTimeMillis()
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
        // Deliver to the session listener first so side effects (e.g. recovery capsule
        // persistence) complete before awaitMessage consumers can proceed and close().
        listener.onMessage(message)
        inbox.offer(message)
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
