package app.pupu.watch.core.network.lan

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.chat.ChatRuleViolation
import app.pupu.watch.core.chat.ChatRules
import app.pupu.watch.core.chat.ChatStore
import app.pupu.watch.core.chat.ChatWireCodec
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.network.RoomCommandWireCodec
import app.pupu.watch.core.network.RoomWireCodec
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.long
import app.pupu.watch.core.network.optionalLong
import app.pupu.watch.core.network.optionalString
import app.pupu.watch.core.network.string
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.PlaybackRuleViolation
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.playback.PlaybackRoom
import app.pupu.watch.core.playback.PlaybackRules
import app.pupu.watch.core.playback.PlaybackState
import app.pupu.watch.core.playback.PlaybackWireCodec
import app.pupu.watch.core.rights.Permission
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
 * Receives every chat broadcast as the exact wire envelope that remote clients get.
 * The hosting device has no client connection to itself, so without this hook its own
 * UI would never see chat messages coming from other participants.
 */
fun interface LanRoomChatListener {
    fun onChat(envelope: Map<String, Any?>)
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
    private val chatListener: LanRoomChatListener = LanRoomChatListener {},
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val server = if (options.bindAddress == null) ServerSocket(options.port) else ServerSocket(options.port, 50, options.bindAddress)
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pupu-lan-reconnect-expiry").also { it.isDaemon = true }
    }
    private val lock = Any()
    private val clients = ConcurrentHashMap<ParticipantId, ClientContext>()
    private val pendingAdmissions = ConcurrentHashMap<String, PendingAdmission>()
    private val chatStore = ChatStore()
    private val playbackRoom = PlaybackRoom()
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
                "chat_send" -> chatSend(context, message, requestId)
                // §126 (разрез 2): ephemeral reactions — same wire, no store, no history.
                "reaction" -> reactionSend(context, message)
                "chat_history_request" -> chatHistoryRequest(context, message, requestId)
                "playback_start" -> playbackStart(context, message, requestId)
                "playback_stop" -> playbackStop(context, message, requestId)
                "playback_command" -> playbackCommand(context, message, requestId)
                "playback_claim" -> playbackClaim(context, message, requestId)
                "playback_transfer" -> playbackTransfer(context, message, requestId)
                "playback_queue_add" -> playbackQueueAdd(context, message, requestId)
                "playback_queue_remove" -> playbackQueueRemove(context, message, requestId)
                "playback_queue_move" -> playbackQueueMove(context, message, requestId)
                "playback_queue_next" -> playbackQueueNext(context, message, requestId)
                "playback_suggest" -> playbackSuggest(context, message, requestId)
                "playback_suggestion_action" -> playbackSuggestionAction(context, message, requestId)
                "playback_request" -> playbackRequest(context, message, requestId)
                else -> context.channel.send(error("UNSUPPORTED_MESSAGE", "Unsupported LAN message type: $type", requestId))
            }
        } catch (e: RoomRuleViolation) {
            context.channel.send(error("ROOM_RULE", e.message ?: "Room rule violation", requestId))
        } catch (e: ChatRuleViolation) {
            context.channel.send(error(e.code, e.message ?: "Chat rule violation", requestId))
        } catch (e: PlaybackRuleViolation) {
            context.channel.send(error(e.code, e.message ?: "Playback rule violation", requestId))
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
        sendChatHistory(context)
        sendPlaybackState(context)
        playbackRoom.ownerReturned(candidate.installationId)
        broadcastSnapshot()
        appendAndBroadcastSystemMessage("${candidate.nickname} вошёл(ла) в комнату")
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
        sendChatHistory(context)
        sendPlaybackState(context)
        playbackRoom.ownerReturned(context.channel.peer.installationId)
        broadcastSnapshot()
    }

    private fun leave(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val participantId = requireContextParticipant(context, payload)
        val nickname = snapshot().participants[participantId]?.nickname
        val installationId = context.channel.peer.installationId
        mutate(RoomCommand.Leave(participantId, System.currentTimeMillis()))
        clients.remove(participantId, context)
        context.removed = true
        context.participantId = null
        context.channel.send(envelope("room_left", mapOf("roomId" to roomId.value, "revision" to snapshot().revision), requestId))
        playbackRoom.ownerLeft(snapshot(), installationId)
        broadcastPlaybackState()
        broadcastSnapshot()
        nickname?.let { appendAndBroadcastSystemMessage("$it покинул(а) комнату") }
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
        val targetNickname = targetParticipantId?.let { snapshot().participants[it]?.nickname }
        val targetInstallationId = targetParticipantId?.let { snapshot().participants[it]?.installationId }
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
        if (targetInstallationId != null) {
            playbackRoom.ownerLeft(snapshot(), targetInstallationId)
            broadcastPlaybackState()
        }
        if ((command is RoomCommand.Kick || command is RoomCommand.Ban) && targetNickname != null) {
            val verb = if (command is RoomCommand.Ban) "заблокирован(а)" else "исключён(а)"
            appendAndBroadcastSystemMessage("$targetNickname $verb")
        }
    }

    private fun snapshot(context: ClientContext, requestId: String) {
        check(context.participantId != null) { "Connection is not in room" }
        context.channel.send(envelope("room_snapshot", RoomWireCodec.encodeSnapshot(snapshot()), requestId))
    }

    private fun chatSend(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val participantId = context.participantId ?: throw RoomRuleViolation("Connection is not in room")
        val room = snapshot()
        val kind = payload["kind"] as? String ?: "text"
        val permission = if (kind == "image") Permission.SEND_IMAGES else Permission.CHAT
        ChatRules.requirePermission(room, context.channel.peer.installationId, permission)
        val nickname = room.participants[participantId]?.nickname ?: "Участник"
        val chatMessage = if (kind == "image") {
            ChatRules.createImage(
                roomId.value, context.channel.peer.installationId, nickname,
                payload.optionalString("imageUrl"),
                payload.optionalLong("width")?.toInt(),
                payload.optionalLong("height")?.toInt(),
            )
        } else {
            ChatRules.createText(roomId.value, context.channel.peer.installationId, nickname, payload.optionalString("text"))
        }
        chatStore.append(roomId.value, chatMessage)
        broadcastChatMessage(chatMessage)
    }

    private fun chatHistoryRequest(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        check(context.participantId != null) { "Connection is not in room" }
        sendChatHistory(context)
    }

    /** Appends a chat message authored by the device hosting this LAN transport. */
    fun sendChatTextLocal(text: String): app.pupu.watch.core.chat.ChatMessage =
        sendChatLocal { ChatRules.createText(roomId.value, hostIdentity.installationId, snapshot().participants.values.firstOrNull { it.installationId == hostIdentity.installationId }?.nickname ?: "Хост", text) }

    fun sendChatImageLocal(imageUrl: String, width: Int? = null, height: Int? = null): app.pupu.watch.core.chat.ChatMessage =
        sendChatLocal { ChatRules.createImage(roomId.value, hostIdentity.installationId, snapshot().participants.values.firstOrNull { it.installationId == hostIdentity.installationId }?.nickname ?: "Хост", imageUrl, width, height) }

    fun chatHistory(): List<app.pupu.watch.core.chat.ChatMessage> = chatStore.history(roomId.value)

    private fun sendChatLocal(factory: () -> app.pupu.watch.core.chat.ChatMessage): app.pupu.watch.core.chat.ChatMessage {
        val message = factory()
        chatStore.append(roomId.value, message)
        broadcastChatMessage(message)
        return message
    }

    private fun sendChatHistory(context: ClientContext) {
        context.channel.send(envelope("chat_history", mapOf(
            "roomId" to roomId.value,
            "messages" to chatStore.history(roomId.value).map(ChatWireCodec::encode),
        )))
    }

    private fun broadcastChatMessage(chatMessage: app.pupu.watch.core.chat.ChatMessage) {
        val encoded = envelope("chat_message", mapOf("roomId" to roomId.value, "message" to ChatWireCodec.encode(chatMessage)))
        for (context in clients.values) runCatching { context.channel.send(encoded) }
        runCatching { chatListener.onChat(encoded) }
    }

    /**
     * §126 (разрез 2): a LAN reaction — validated (right + emoji) like a chat line, echoed to
     * every client AND to the local UI through the same envelope hook, and NEVER stored:
     * reactions are ephemeral (§77 keeps rate/permission decisions on top of this).
     */
    private fun reactionSend(context: ClientContext, message: Map<String, Any?>) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val participantId = context.participantId ?: throw RoomRuleViolation("Connection is not in room")
        val room = snapshot()
        ChatRules.requirePermission(room, context.channel.peer.installationId, Permission.REACTIONS)
        val emoji = ((payload["emoji"] as? String) ?: "").trim()
        if (emoji.isEmpty() || emoji.length > 16) {
            throw ChatRuleViolation("REACTIONS_INVALID", "Reaction emoji is invalid")
        }
        val nickname = room.participants[participantId]?.nickname ?: "Участник"
        broadcastReaction(emoji, nickname, context.channel.peer.installationId.value)
    }

    /** §126: the hosting device's own reaction — same path, no history, no local publish. */
    fun sendReactionLocal(emoji: String) {
        val normalized = emoji.trim()
        if (normalized.isEmpty() || normalized.length > 16) return
        val nickname = snapshot().participants.values
            .firstOrNull { it.installationId == hostIdentity.installationId }?.nickname ?: "Хост"
        broadcastReaction(normalized, nickname, hostIdentity.installationId.value)
    }

    private fun broadcastReaction(emoji: String, nickname: String, installationId: String) {
        val encoded = envelope("reaction", mapOf(
            "roomId" to roomId.value, "emoji" to emoji, "nickname" to nickname,
            "installationId" to installationId,
        ))
        for (context in clients.values) runCatching { context.channel.send(encoded) }
        runCatching { chatListener.onChat(encoded) }
    }

    private fun appendAndBroadcastSystemMessage(text: String) {
        runCatching {
            val message = ChatRules.createSystem(roomId.value, text)
            chatStore.append(roomId.value, message)
            broadcastChatMessage(message)
        }
    }

    private fun playbackContext(context: ClientContext): Pair<app.pupu.watch.core.room.RoomState, String> {
        val participantId = context.participantId ?: throw RoomRuleViolation("Connection is not in room")
        val room = snapshot()
        val nickname = room.participants[participantId]?.nickname ?: "Участник"
        return room to nickname
    }

    private fun playbackStart(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (room, nickname) = playbackContext(context)
        playbackRoom.start(
            room,
            context.channel.peer.installationId,
            nickname,
            payload.optionalString("url"),
            payload.optionalString("title"),
            localFile = PlaybackWireCodec.decodeLocalFile(payload["localFile"]),
            render = PlaybackRules.validateRender(payload["render"]),
        )
        broadcastPlaybackState()
    }

    private fun playbackStop(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (room, _) = playbackContext(context)
        playbackRoom.stop(room, context.channel.peer.installationId)
        broadcastPlaybackState()
    }

    private fun playbackCommand(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (room, _) = playbackContext(context)
        playbackRoom.command(
            room = room,
            installationId = context.channel.peer.installationId,
            action = payload.optionalString("action"),
            positionMs = payload.optionalLong("positionMs"),
            rate = (payload["rate"] as? Number)?.toDouble(),
        )
        broadcastPlaybackState()
    }

    private fun playbackClaim(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (_, nickname) = playbackContext(context)
        playbackRoom.claim(context.channel.peer.installationId, nickname)
        broadcastPlaybackState()
    }

    private fun playbackTransfer(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (room, _) = playbackContext(context)
        val target = InstallationId(payload.string("targetInstallationId"))
        val targetNickname = room.participants.values.firstOrNull { it.installationId == target }?.nickname
            ?: throw RoomRuleViolation("Target participant not found")
        playbackRoom.transfer(context.channel.peer.installationId, target, targetNickname)
        broadcastPlaybackState()
    }

    private fun playbackQueueAdd(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (room, _) = playbackContext(context)
        playbackRoom.queueAdd(room, context.channel.peer.installationId, payload.optionalString("url"), payload.optionalString("title"))
        broadcastPlaybackState()
    }

    private fun playbackQueueRemove(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        playbackContext(context)
        playbackRoom.queueRemove(context.channel.peer.installationId, payload.optionalString("queueItemId"))
        broadcastPlaybackState()
    }

    private fun playbackQueueMove(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        playbackContext(context)
        playbackRoom.queueMove(context.channel.peer.installationId, payload.optionalString("queueItemId"), payload.optionalLong("toIndex")?.toInt())
        broadcastPlaybackState()
    }

    private fun playbackQueueNext(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (_, nickname) = playbackContext(context)
        playbackRoom.queueNext(context.channel.peer.installationId, nickname)
        broadcastPlaybackState()
    }

    private fun playbackSuggest(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (room, nickname) = playbackContext(context)
        playbackRoom.suggest(room, context.channel.peer.installationId, nickname, payload.optionalString("url"), payload.optionalString("title"))
        broadcastPlaybackState()
    }

    private fun playbackSuggestionAction(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        val (_, nickname) = playbackContext(context)
        playbackRoom.suggestionAction(
            installationId = context.channel.peer.installationId,
            nickname = nickname,
            suggestionId = payload.optionalString("suggestionId"),
            action = payload.optionalString("action"),
        )
        broadcastPlaybackState()
    }

    private fun playbackRequest(context: ClientContext, message: Map<String, Any?>, requestId: String) {
        val payload = message["payload"].asObject("payload")
        ensureRoom(payload)
        check(context.participantId != null) { "Connection is not in room" }
        sendPlaybackState(context)
    }

    private fun sendPlaybackState(context: ClientContext) {
        runCatching { context.channel.send(envelope("playback_state", PlaybackWireCodec.encodeStatePayload(roomId.value, playbackRoom.snapshot()))) }
    }

    private fun broadcastPlaybackState() {
        val encoded = envelope("playback_state", PlaybackWireCodec.encodeStatePayload(roomId.value, playbackRoom.snapshot()))
        for (context in clients.values) runCatching { context.channel.send(encoded) }
        runCatching { stateListener.onState(snapshot()) }
    }

    fun playbackState(): PlaybackState = playbackRoom.snapshot()

    fun startPlaybackLocal(
        url: String,
        title: String? = null,
        localFile: LocalFileShare? = null,
        render: PlaybackRender = PlaybackRender.MEDIA,
    ): PlaybackState {
        val room = snapshot()
        val nickname = room.participants.values.firstOrNull { it.installationId == hostIdentity.installationId }?.nickname ?: "Хост"
        val state = playbackRoom.start(
            room, hostIdentity.installationId, nickname, url, title, localFile = localFile, render = render,
        )
        broadcastPlaybackState()
        return state
    }

    fun stopPlaybackLocal(): PlaybackState {
        val state = playbackRoom.stop(snapshot(), hostIdentity.installationId)
        broadcastPlaybackState()
        return state
    }

    fun playbackCommandLocal(action: String, positionMs: Long? = null, rate: Double? = null): PlaybackState {
        val state = playbackRoom.command(snapshot(), hostIdentity.installationId, action, positionMs, rate)
        broadcastPlaybackState()
        return state
    }

    fun claimPlaybackLocal(): PlaybackState {
        val nickname = snapshot().participants.values.firstOrNull { it.installationId == hostIdentity.installationId }?.nickname ?: "Хост"
        val state = playbackRoom.claim(hostIdentity.installationId, nickname)
        broadcastPlaybackState()
        return state
    }

    fun transferPlaybackLocal(target: InstallationId): PlaybackState {
        val room = snapshot()
        val targetNickname = room.participants.values.firstOrNull { it.installationId == target }?.nickname
            ?: throw RoomRuleViolation("Target participant not found")
        val state = playbackRoom.transfer(hostIdentity.installationId, target, targetNickname)
        broadcastPlaybackState()
        return state
    }

    fun addToPlaybackQueueLocal(url: String, title: String? = null): PlaybackState {
        val state = playbackRoom.queueAdd(snapshot(), hostIdentity.installationId, url, title)
        broadcastPlaybackState()
        return state
    }

    fun removeFromPlaybackQueueLocal(queueItemId: String): PlaybackState {
        val state = playbackRoom.queueRemove(hostIdentity.installationId, queueItemId)
        broadcastPlaybackState()
        return state
    }

    fun moveInPlaybackQueueLocal(queueItemId: String, toIndex: Int): PlaybackState {
        val state = playbackRoom.queueMove(hostIdentity.installationId, queueItemId, toIndex)
        broadcastPlaybackState()
        return state
    }

    fun playbackQueueNextLocal(): PlaybackState {
        val nickname = snapshot().participants.values.firstOrNull { it.installationId == hostIdentity.installationId }?.nickname ?: "Хост"
        val state = playbackRoom.queueNext(hostIdentity.installationId, nickname)
        broadcastPlaybackState()
        return state
    }

    fun suggestPlaybackLocal(url: String, title: String? = null): PlaybackState {
        val room = snapshot()
        val nickname = room.participants.values.firstOrNull { it.installationId == hostIdentity.installationId }?.nickname ?: "Хост"
        val state = playbackRoom.suggest(room, hostIdentity.installationId, nickname, url, title)
        broadcastPlaybackState()
        return state
    }

    fun playbackSuggestionActionLocal(suggestionId: String, action: String): PlaybackState {
        val nickname = snapshot().participants.values.firstOrNull { it.installationId == hostIdentity.installationId }?.nickname ?: "Хост"
        val state = playbackRoom.suggestionAction(hostIdentity.installationId, nickname, suggestionId, action)
        broadcastPlaybackState()
        return state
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
            playbackRoom.ownerLeft(snapshot(), context.channel.peer.installationId)
            broadcastPlaybackState()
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
