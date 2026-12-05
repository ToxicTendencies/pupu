package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.chat.ChatMessage
import app.pupu.watch.core.chat.ChatWireCodec
import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.network.*
import app.pupu.watch.core.network.lan.*
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.playback.AudioDecoder
import app.pupu.watch.core.playback.AudioEncoder
import app.pupu.watch.core.playback.AudioFrameWire
import app.pupu.watch.core.playback.AudioJitter
import app.pupu.watch.core.playback.AudioStreamGate
import app.pupu.watch.core.playback.AudioStreamSpec
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.LOCAL_FILE_PATH_PREFIX
import app.pupu.watch.core.playback.LocalMediaServer
import app.pupu.watch.core.playback.MediaCache
import app.pupu.watch.core.playback.MediaSource
import app.pupu.watch.core.playback.PageFrameInbox
import app.pupu.watch.core.playback.PageFramePump
import app.pupu.watch.core.playback.PageFrameResult
import app.pupu.watch.core.playback.PageFrameWire
import app.pupu.watch.core.playback.PageStreamMeta
import app.pupu.watch.core.playback.PlaybackSource
import app.pupu.watch.core.playback.RemoteMediaSource
import app.pupu.watch.core.playback.localFileToken
import app.pupu.watch.core.playback.PlaybackRuleViolation
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.playback.PlaybackState
import app.pupu.watch.core.playback.PlaybackWireCodec
import app.pupu.watch.core.protocol.Protocol
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.rights.PermissionPolicy
import app.pupu.watch.core.room.*
import app.pupu.watch.core.storage.FileIdentityStore
import app.pupu.watch.core.storage.FileRecoveryCapsuleStore
import java.io.File
import java.net.InetAddress
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

fun interface ClientStateListener { fun onState(state: ClientUiState) }

enum class ActiveTransport { NONE, INTERNET, LAN_HOST, LAN_CLIENT }

/** Inbound P2P signalling (protocol 1.7) relayed by the server from another room participant. */
fun interface P2pSignalHandler {
    fun onSignal(type: String, fromInstallationId: String, payload: Map<String, Any?>)
}

/**
 * Host → page pipe for the direct channels. The player page never learns about transports: it
 * reports what happened as one `P:` message and receives JSON/strings back through here.
 * [channel] names which of the page's two peers a call targets (`media` = §121/§122,
 * `screen` = §123); the default keeps every existing call on the media channel.
 */
interface P2pPageSink {
    /** A room-relayed frame (`offer`/`answer`/`candidate`) for the page to apply. */
    fun signal(type: String, payloadJson: String)

    /** Bytes just read out of this device's shared file, base64-encoded. [peer] names the
     *  viewer that asked for this window (§123 multi-peer); null addresses the single
     *  attached peer, which is all a one-viewer room ever needs. */
    fun put(off: Long, b64: String, peer: String? = null)

    /** Ask the owner (through the page) for a window of the file being watched. */
    fun want(off: Long, len: Int)

    /** Start the peer as the viewer: create the offer towards the source's owner. */
    fun connect(toInstallationId: String, fileId: String, channel: String = P2P_CHANNEL_MEDIA)

    /** Drop one channel; the page keeps running and the other channel stays alive. */
    fun closeChannel(channel: String = P2P_CHANNEL_MEDIA)

    /** One already-framed binary message of a frame stream (§122/§123), base64-encoded. */
    fun frame(messageB64: String, channel: String = P2P_CHANNEL_MEDIA)

    /** An arbitrary control string for the peer (`page_on`/`page_off`/`page_ack`/`page_meta`/`page_state`). */
    fun pageSend(json: String, channel: String = P2P_CHANNEL_MEDIA)

    /** Tells the page which binary format incoming messages use: frame stream or file window. */
    fun pageMode(on: Boolean, channel: String = P2P_CHANNEL_MEDIA)
}

data class PendingJoinRequestUi(
    val requestId: String,
    val participantId: String,
    val installationId: String,
    val nickname: String,
    val requestedAtMs: Long,
)

data class ClientUiState(
    val profile: GuestProfile = GuestProfile("Гость"),
    val newRoomTemplate: NewRoomTemplate = NewRoomTemplate(),
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val statusText: String = "Готово",
    val activeTransport: ActiveTransport = ActiveTransport.NONE,
    val room: RoomState? = null,
    val localRooms: List<DiscoveredLanRoom> = emptyList(),
    val pendingRequests: List<PendingJoinRequestUi> = emptyList(),
    val awaitingApproval: Boolean = false,
    val chatMessages: List<ChatMessage> = emptyList(),
    val playback: PlaybackState? = null,
    val screenShareActive: Boolean = false,
    val audioShareActive: Boolean = false,
    val remoteControllerId: String? = null,
    val remoteControlsLocal: Boolean = false,
    val error: String? = null,
)

/** Platform-neutral stage-1 application controller used by Windows and later Android UI. */
class RoomClientController(
    private val dataDirectory: File,
    private val endpoints: BackendEndpoints,
    private val identityService: IdentityService = IdentityService(),
) : AutoCloseable {
    private val identityStore = FileIdentityStore(File(dataDirectory, "identity.properties"))
    private val recoveryCapsuleStore = FileRecoveryCapsuleStore(File(dataDirectory, "room-recovery"))
    private val preferencesStore = FileClientPreferencesStore(File(dataDirectory, "preferences.properties"))
    private val playerPreferencesStore = FilePlayerPreferencesStore(File(dataDirectory, "player.properties"))
    @Volatile var identity: LocalIdentity = identityStore.load() ?: identityService.createInstallation(GuestProfile("Гость")).also(identityStore::save)
        private set
    @Volatile private var newRoomTemplate: NewRoomTemplate = preferencesStore.load()
    @Volatile private var playerPreferences: PlayerPreferences = playerPreferencesStore.load()
    private val listeners = CopyOnWriteArrayList<ClientStateListener>()
    private val stateRef = AtomicReference(ClientUiState(profile = identity.profile, newRoomTemplate = newRoomTemplate))
    private val worker = Executors.newCachedThreadPool { r -> Thread(r, "pupu-client-worker").also { it.isDaemon = true } }
    private val localRooms = linkedMapOf<String, DiscoveredLanRoom>()
    private val localLock = Any()

    @Volatile private var browser: LanRoomBrowser? = null
    @Volatile private var internet: InternetRoomSession? = null
    @Volatile private var lanHost: LanRoomHost? = null
    @Volatile private var lanAdvertiser: AutoCloseable? = null
    @Volatile private var lanClient: LanRoomClient? = null
    @Volatile private var lanSession: LanRoomSession? = null
    @Volatile private var lanClientParticipantId: ParticipantId? = null
    @Volatile private var lanAdmissionSecrets: RoomAdmissionSecrets = RoomAdmissionSecrets()
    @Volatile private var lastPendingRefreshRevision: Long = -1L

    // Owner-side sharing of a local file (§121): one HTTP server per app, one live share at a time.
    private val localMediaLock = Any()
    @Volatile private var localMedia: LocalMediaServer? = null
    @Volatile private var sharedFileToken: String? = null

    /** Set by the player engine that owns the WebRTC peer; null while no direct channel is open. */
    @Volatile var p2pSignalHandler: P2pSignalHandler? = P2pSignalHandler { type, _, payload ->
        forwardP2pToPage(type, payload)
    }

    /** Host → page pipe (see [P2pPageSink]); the engine installs it once the page is up. */
    @Volatile var p2pPageSink: P2pPageSink? = null

    /** Viewer side: windows from the owner land here and become the loopback server's content. */
    @Volatile internal var p2pViewer: RemoteMediaSource? = null

    /** Owner side: the very object shared through [LocalMediaServer], read on demand. */
    @Volatile private var p2pOwner: MediaSource? = null

    // --- Web source frames (master-spec §122, plan slice 2) ----------------------------
    // The owner pumps JPEG snapshots through the same direct channel that carries file
    // windows; the viewer reassembles them. The page stays a dumb pipe — this is where the
    // fps/ack policy and the fragmenting live, so both are testable without a browser.
    private val pagePump = PageFramePump()

    /** Viewers of the media channel by installationId (§123 multi-peer) — see attachViewer. */
    private val pageAttachedPeers = ConcurrentHashMap.newKeySet<String>()
    private val pageInbox = PageFrameInbox()

    /** Viewer side: the render hook for a complete frame (slice 4 wires the surface here). */
    @Volatile var onPageFrame: ((ByteArray) -> Unit)? = null

    /** Viewer side: what the owner announced in `page_meta` (size and fps of the stream). */
    @Volatile var pageStreamMeta: PageStreamMeta? = null
        private set

    /** Viewer side: the URL the owner is currently showing (`page_state`), with its nav counter. */
    @Volatile var pageViewerUrl: String? = null
        private set

    @Volatile private var pageViewerSource: PlaybackSource? = null
    @Volatile private var pageViewerOn = false
    @Volatile private var pageViewerAttempt = 0
    @Volatile private var pageStreamWidth = DEFAULT_PAGE_STREAM_WIDTH
    @Volatile private var pageStreamHeight = DEFAULT_PAGE_STREAM_HEIGHT
    @Volatile private var pageStateUrl: String? = null
    private var pageNav = 0
    private val pageScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pupu-page-stream").also { it.isDaemon = true }
    }

    fun state(): ClientUiState = stateRef.get()

    fun addListener(listener: ClientStateListener) {
        listeners += listener
        listener.onState(state())
    }

    fun removeListener(listener: ClientStateListener) { listeners -= listener }

    fun updateProfile(nickname: String, description: String? = null) {
        val normalizedNickname = nickname.trim()
        require(normalizedNickname.isNotEmpty() && normalizedNickname.length <= 80) { "Некорректный ник" }
        val normalizedDescription = description?.trim()?.takeIf { it.isNotEmpty() }?.also { require(it.length <= 500) { "Описание слишком длинное" } }
        val next = identity.copy(profile = identity.profile.copy(nickname = normalizedNickname, description = normalizedDescription))
        identityStore.save(next)
        identity = next
        publish { it.copy(profile = next.profile, statusText = "Профиль сохранён", error = null) }
    }

    fun updateNewRoomTemplate(template: NewRoomTemplate) {
        val normalized = template.copy(permissions = Permission.entries.associateWith { permission ->
            template.permissions[permission] ?: PermissionPolicy().defaults.getValue(permission)
        })
        preferencesStore.save(normalized)
        newRoomTemplate = normalized
        publish { it.copy(newRoomTemplate = normalized, statusText = "Шаблон новых комнат сохранён", error = null) }
    }

    /** Viewer-local player settings (volume, subtitles, their appearance). Never published. */
    fun playerPreferences(): PlayerPreferences = playerPreferences

    fun updatePlayerPreferences(transform: (PlayerPreferences) -> PlayerPreferences) {
        val next = transform(playerPreferences).let { it.copy(volume = it.normalizedVolume()) }
        playerPreferences = next
        runCatching { playerPreferencesStore.save(next) }
    }

    fun startLanDiscovery() {
        if (browser != null) return
        browser = LanRoomBrowser { discovered ->
            synchronized(localLock) {
                localRooms[discovered.advertisement.roomId.value] = discovered
                purgeExpiredLanRooms()
            }
            publish { it.copy(localRooms = visibleLanRooms()) }
        }.also { it.start() }
    }

    fun createInternetRoom(settings: RoomSettings, password: String? = null) {
        runAsync("Создаём комнату…") {
            leaveCurrentInternal()
            val roomId = RoomLocator.newRoomId()
            val participantId = "p_${UUID.randomUUID()}"
            val session = newInternetSession(roomId, participantId, rejoinPassword = password)
            internet = session
            val outcome = session.beginEntry(
                InternetRoomEntry.CREATE,
                createOptions = InternetRoomCreateOptions(settings, password, newRoomTemplate.permissionPolicy()),
            )
            val room = (outcome as InternetRoomEntryOutcome.Joined).room
            publish { it.copy(
                connectionState = ConnectionState.CONNECTED,
                statusText = "Комната создана · ${RoomLocator.displayCode(roomId)}",
                activeTransport = ActiveTransport.INTERNET,
                room = room,
                awaitingApproval = false,
                error = null,
            ) }
            refreshPendingIfAdmin(room)
        }
    }

    /** Join by one user-facing locator. A matching LAN advertisement (including hidden rooms) wins; otherwise use internet. */
    fun joinRoom(codeOrLink: String, password: String? = null, inviteTokenOverride: String? = null) {
        val parsed = RoomLocator.parse(codeOrLink)
        val local = synchronized(localLock) {
            purgeExpiredLanRooms()
            localRooms[parsed.roomId.value]
        }
        if (local != null) joinLanRoom(local, password, inviteTokenOverride ?: parsed.inviteToken)
        else joinInternetRoom(codeOrLink, password, inviteTokenOverride)
    }

    fun joinInternetRoom(codeOrLink: String, password: String? = null, inviteTokenOverride: String? = null) {
        runAsync("Подключаемся…") {
            leaveCurrentInternal()
            val parsed = RoomLocator.parse(codeOrLink)
            val participantId = "p_${UUID.randomUUID()}"
            val invite = inviteTokenOverride ?: parsed.inviteToken
            val session = newInternetSession(parsed.roomId, participantId, rejoinPassword = password, rejoinInviteToken = invite)
            internet = session
            when (val outcome = session.beginEntry(
                InternetRoomEntry.JOIN,
                joinOptions = InternetRoomJoinOptions(password, invite),
            )) {
                is InternetRoomEntryOutcome.Joined -> {
                    publish { it.copy(
                        connectionState = ConnectionState.CONNECTED,
                        statusText = "Подключено",
                        activeTransport = ActiveTransport.INTERNET,
                        room = outcome.room,
                        awaitingApproval = false,
                        error = null,
                    ) }
                    refreshPendingIfAdmin(outcome.room)
                    // The join-time playback_state lands while the transport is still NONE, so a
                    // local file already playing in the room would be skipped. Re-run the viewer
                    // decision now that this is known to be an internet room.
                    state().playback?.let(::onPlaybackState)
                }
                is InternetRoomEntryOutcome.PendingApproval -> {
                    publish { it.copy(
                        connectionState = ConnectionState.CONNECTED,
                        statusText = "Ожидаем подтверждение владельца…",
                        activeTransport = ActiveTransport.INTERNET,
                        room = null,
                        awaitingApproval = true,
                        error = null,
                    ) }
                    worker.execute {
                        runCatching { session.awaitAdmission(10 * 60 * 1000L) }
                            .onSuccess { joined ->
                                publish { it.copy(room = joined.room, awaitingApproval = false, statusText = "Подключено") }
                                refreshPendingIfAdmin(joined.room)
                                state().playback?.let(::onPlaybackState)
                            }
                            .onFailure { error -> publishError(userFacingError(error)) }
                    }
                }
            }
        }
    }

    fun createLanRoom(settings: RoomSettings, password: String? = null) {
        runAsync("Создаём локальную комнату…") {
            leaveCurrentInternal()
            val participant = Participant(
                id = ParticipantId("p_${UUID.randomUUID()}"),
                installationId = identity.installationId,
                sessionId = identityService.createSessionId(),
                nickname = identity.profile.nickname,
                joinedAtMs = System.currentTimeMillis(),
            )
            val roomId = RoomLocator.newRoomId()
            val normalizedSettings = settings.copy(passwordRequired = !password.isNullOrEmpty())
            val state = RoomEngine().create(
                roomId, participant, System.currentTimeMillis(), normalizedSettings, newRoomTemplate.permissionPolicy(),
            )
            val secrets = RoomAdmissionSecrets(passwordVerifier = password?.takeIf { it.isNotEmpty() }?.let(RoomPassword::create))
            val host = LanRoomHost(
                state,
                identity,
                participant.sessionId,
                initialAdmissionSecrets = secrets,
                admissionListener = LanAdmissionRequestListener { request ->
                    publish { current -> current.copy(pendingRequests = current.pendingRequests + request.toUi()) }
                },
                stateListener = LanRoomStateListener(::publishRoom),
                // The host device has no client socket to itself: route every chat
                // broadcast through the normal LAN message path so the local UI sees
                // messages from other participants (dedup by id covers local echoes).
                chatListener = LanRoomChatListener(::handleLanMessage),
            )
            host.start()
            val advertiser = LanRoomAdvertiser({ host.advertisement() }).also { it.start() }
            lanHost = host
            lanAdvertiser = advertiser
            publish { it.copy(
                connectionState = ConnectionState.CONNECTED,
                statusText = "Локальная комната создана · ${RoomLocator.displayCode(roomId)}",
                activeTransport = ActiveTransport.LAN_HOST,
                room = host.snapshot(),
                pendingRequests = emptyList(),
                error = null,
            ) }
            refreshPendingIfAdmin(host.snapshot())
        }
    }

    fun joinLanRoom(discovered: DiscoveredLanRoom, password: String? = null, inviteToken: String? = null) {
        runAsync("Подключаемся к локальной комнате…") {
            leaveCurrentInternal()
            val participantId = ParticipantId("p_${UUID.randomUUID()}")
            lanAdmissionSecrets = RoomAdmissionSecrets()
            lateinit var client: LanRoomClient
            client = LanRoomClient(
                discovered.hostAddress,
                discovered.advertisement,
                identity,
                identityService.createSessionId(),
                listener = LanRoomWireListener(::handleLanMessage),
                disconnectListener = LanDisconnectListener {
                    if (lanClient === client && lanSession == null) {
                        publish { it.copy(connectionState = ConnectionState.RECONNECTING, statusText = "Переподключение…") }
                    }
                },
            )
            client.connect()
            lanClient = client
            lanClientParticipantId = participantId
            client.join(discovered.advertisement.roomId, participantId, identity.profile.nickname, password, inviteToken)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                client.awaitMessage("room_join_rejected", 100)?.let { msg ->
                    val reason = msg["payload"].asObject("payload")["reason"] as? String ?: "REJECTED"
                    error("Вход отклонён: $reason")
                }
                client.awaitMessage("room_join_pending", 100)?.let {
                    publish { state -> state.copy(
                        activeTransport = ActiveTransport.LAN_CLIENT,
                        connectionState = ConnectionState.CONNECTED,
                        awaitingApproval = true,
                        statusText = "Ожидаем подтверждение владельца…",
                    ) }
                    waitForLanApproval(discovered, participantId, client)
                    return@runAsync
                }
                client.awaitMessage("room_joined", 100)?.let {
                    val snapshot = client.decodeSnapshot(requireNotNull(client.awaitMessage("room_snapshot", 5_000)))
                    adoptLanSession(discovered, participantId, client, snapshot)
                    return@runAsync
                }
            }
            error("Локальная комната не ответила")
        }
    }

    fun approveJoin(requestId: String, approve: Boolean) {
        runAsync(if (approve) "Подтверждаем вход…" else "Отклоняем вход…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.decideAdmission(requestId, approve) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> lanHost?.decideAdmissionLocal(requestId, approve) ?: error("Нет локальной комнаты")
                ActiveTransport.LAN_CLIENT -> {
                    if (lanSession != null) lanSession?.decideAdmission(requestId, approve)
                    else {
                        val room = requireNotNull(state().room)
                        lanClient?.decideAdmission(room.id, requestId, approve) ?: error("Нет LAN-соединения")
                    }
                }
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
            publish { it.copy(pendingRequests = it.pendingRequests.filterNot { r -> r.requestId == requestId }, statusText = "Готово") }
        }
    }

    fun kick(participantId: ParticipantId) = sendRoomCommand(mapOf("type" to "kick", "targetParticipantId" to participantId.value))
    fun ban(participantId: ParticipantId) = sendRoomCommand(mapOf("type" to "ban", "targetParticipantId" to participantId.value))
    fun unban(installationId: InstallationId) = sendRoomCommand(mapOf("type" to "unban", "targetInstallationId" to installationId.value))
    fun transferOwnership(participantId: ParticipantId) = sendRoomCommand(mapOf("type" to "transfer_ownership", "targetParticipantId" to participantId.value))
    fun setDefaultPermission(permission: Permission, allowed: Boolean) = sendRoomCommand(mapOf("type" to "set_default_permission", "permission" to permission.name, "allowed" to allowed))
    fun setIndividualPermission(installationId: InstallationId, permission: Permission, allowed: Boolean) = sendRoomCommand(mapOf(
        "type" to "set_individual_permission", "targetInstallationId" to installationId.value, "permission" to permission.name, "allowed" to allowed,
    ))
    fun setRoomName(name: String) = sendRoomCommand(mapOf("type" to "set_room_name", "name" to name))
    fun setVisibility(value: RoomVisibility) = sendRoomCommand(mapOf("type" to "set_visibility", "visibility" to value.name))
    fun setAccessMode(value: RoomAccessMode) = sendRoomCommand(mapOf("type" to "set_access_mode", "accessMode" to value.name))
    fun setManualApproval(required: Boolean) = sendRoomCommand(mapOf("type" to "set_manual_approval", "required" to required))

    fun sendChatText(text: String) {
        val normalized = text.trim()
        if (normalized.isEmpty()) return
        runAsync("Отправляем…", keepRoom = true) {
            val room = requireNotNull(state().room) { "Нет активной комнаты" }
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.sendChatText(normalized) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> {
                    val host = lanHost ?: error("Нет LAN-хоста")
                    val message = host.sendChatTextLocal(normalized)
                    publish { it.copy(chatMessages = appendChatMessage(it.chatMessages, message)) }
                }
                ActiveTransport.LAN_CLIENT -> lanSession?.sendChatText(normalized) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    /**
     * §126 (разрез 2): fire-and-forget — the transport echoes the reaction back (or the
     * backend refuses it with REACTIONS_*), the overlay draws it; NOTHING is kept in state
     * (§77: ephemeral, local picture, rate decisions live server/host-side).
     */
    fun sendReaction(emoji: String) {
        val normalized = emoji.trim()
        if (normalized.isEmpty() || normalized.length > 16) return
        when (state().activeTransport) {
            ActiveTransport.INTERNET -> runCatching { internet?.sendReaction(normalized) }
            ActiveTransport.LAN_HOST -> runCatching { lanHost?.sendReactionLocal(normalized) }
            ActiveTransport.LAN_CLIENT -> runCatching { lanSession?.sendReaction(normalized) }
            ActiveTransport.NONE -> Unit
        }
    }

    fun sendChatImage(imageUrl: String, width: Int? = null, height: Int? = null) {
        if (imageUrl.isBlank()) return
        runAsync("Отправляем изображение…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.sendChatImage(imageUrl, width, height) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> {
                    val host = lanHost ?: error("Нет LAN-хоста")
                    val message = host.sendChatImageLocal(imageUrl, width, height)
                    publish { it.copy(chatMessages = appendChatMessage(it.chatMessages, message)) }
                }
                ActiveTransport.LAN_CLIENT -> lanSession?.sendChatImage(imageUrl, width, height) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun requestChatHistory() {
        runAsync("Загружаем историю…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.requestChatHistory() ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publish { it.copy(chatMessages = lanHost?.chatHistory() ?: it.chatMessages) }
                ActiveTransport.LAN_CLIENT -> lanSession?.requestChatHistory() ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    /**
     * «Обновить подключение»: доказывает, что комната действительно держится на сервере, и заново
     * читает всё, что видит интерфейс, — снимок комнаты, историю чата, воспроизведение и заявки на
     * вход. Молча умерший сокет переподключается автоматически. Из комнаты выходить не нужно:
     * именно это раньше заставляло пересоздавать комнату после сна устройства.
     */
    fun refreshConnection() {
        runAsync("Обновляем подключение…", keepRoom = true) {
            val transport = state().activeTransport
            val refreshed = when (transport) {
                ActiveTransport.INTERNET -> internet?.refresh() ?: false
                ActiveTransport.LAN_HOST -> {
                    lanHost?.snapshot()?.let { room -> publish { it.copy(room = room) } }
                    lanHost?.chatHistory()?.let { history -> publish { it.copy(chatMessages = history) } }
                    publishPlayback(lanHost?.playbackState())
                    true
                }
                ActiveTransport.LAN_CLIENT -> lanSession?.refresh() ?: false
                ActiveTransport.NONE -> false
            }
            when {
                transport == ActiveTransport.NONE -> publish { it.copy(statusText = "Нет активной комнаты") }
                refreshed -> {
                    val room = state().room
                    if (room != null) {
                        // Admins also re-pull the join requests; guests would get ADMIN_REQUIRED.
                        refreshPendingIfAdmin(room)
                        publish { it.copy(statusText = "Соединение проверено · состояние обновлено", error = null) }
                    } else {
                        publish { it.copy(statusText = "Соединение проверено", error = null) }
                    }
                }
                // The transport is being rebuilt; its state listener reports the progress.
                else -> publish { it.copy(statusText = "Переподключение…") }
            }
        }
    }

    fun startPlayback(
        url: String,
        title: String? = null,
        localFile: LocalFileShare? = null,
        render: PlaybackRender = PlaybackRender.MEDIA,
    ) {
        runAsync("Запускаем источник…", keepRoom = true) { startPlaybackNow(url, title, localFile, render) }
    }

    /**
     * Publishes [source] from **this device** as the room's playback source (master-spec §121).
     * The room only receives a descriptor and an address pointing back at this machine — the bytes
     * are never relayed through the backend, viewers read them straight from the owner.
     */
    fun startLocalFilePlayback(source: MediaSource, name: String, mime: String = source.contentType) {
        runAsync("Запускаем файл…", keepRoom = true) {
            if (state().activeTransport == ActiveTransport.NONE) error("Нет активной комнаты")
            revokeLocalFileShare()
            val url = localMediaServer().share(source)
            val token = localFileToken(url) ?: run {
                revokeLocalFileShare()
                error("Не удалось опубликовать файл")
            }
            sharedFileToken = token
            // The direct channel serves windows out of this very object on demand (§121).
            p2pOwner = source
            startPlaybackNow(
                url = url,
                title = name,
                localFile = LocalFileShare(fileId = token, name = name, sizeBytes = source.length, mime = mime),
                render = PlaybackRender.MEDIA,
            )
        }
    }

    private fun startPlaybackNow(url: String, title: String?, localFile: LocalFileShare?, render: PlaybackRender) {
        when (state().activeTransport) {
            ActiveTransport.INTERNET -> internet?.startPlayback(url, title, localFile, render) ?: error("Нет интернет-комнаты")
            ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.startPlaybackLocal(url, title, localFile, render))
            ActiveTransport.LAN_CLIENT -> lanSession?.startPlayback(url, title, localFile, render) ?: error("Нет LAN-соединения")
            ActiveTransport.NONE -> error("Нет активной комнаты")
        }
    }

    private fun localMediaServer(): LocalMediaServer = synchronized(localMediaLock) {
        localMedia ?: LocalMediaServer().start().also { localMedia = it }
    }

    /** Stops serving this device's file (§57): viewers lose the bytes as soon as we stop. */
    private fun revokeLocalFileShare() {
        val server: LocalMediaServer?
        val token: String?
        synchronized(localMediaLock) {
            server = localMedia
            token = sharedFileToken
            sharedFileToken = null
        }
        if (server != null && token != null) runCatching { server.revoke(token) }
    }

    private fun shutdownLocalMedia() {
        p2pOwner = null
        teardownP2pViewer()
        teardownPageViewer()
        teardownScreenViewer()
        teardownAudioViewer()
        teardownStreamWatches()
        runCatching { p2pViewerCache?.clear() }
        p2pViewerCache = null
        synchronized(localMediaLock) {
            sharedFileToken = null
            localMedia?.let { runCatching { it.close() } }
            localMedia = null
        }
    }

    fun stopPlayback() {
        runAsync("Останавливаем…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.stopPlayback() ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.stopPlaybackLocal())
                ActiveTransport.LAN_CLIENT -> lanSession?.stopPlayback() ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
            revokeLocalFileShare()
        }
    }

    // --- P2P signalling (protocol 1.7) -----------------------------------------

    /**
     * Sends one signalling message over the room socket. Fire-and-forget and silent: ICE
     * candidates arrive in bursts, so unlike a user-visible playback action this must not touch
     * the status line. [quiet] failures are expected (peer already gone) and stay unnoticed.
     */
    private fun sendP2p(quiet: Boolean, action: (InternetRoomSession) -> String) {
        worker.execute {
            runCatching {
                if (state().activeTransport != ActiveTransport.INTERNET) {
                    error("Прямой канал доступен только в интернет-комнате")
                }
                action(internet ?: error("Нет интернет-комнаты"))
            }.onFailure { if (!quiet) publishError(userFacingError(it)) }
        }
    }

    /** Asks the room's current local-file owner to open a direct channel to this device. */
    fun sendP2pWant(fileId: String) = sendP2p(quiet = false) { it.p2pWant(fileId) }

    fun sendP2pOffer(toInstallationId: String, sdp: String, channel: String = P2P_CHANNEL_MEDIA) =
        sendP2p(quiet = false) { it.p2pOffer(toInstallationId, sdp, channel) }

    fun sendP2pAnswer(toInstallationId: String, sdp: String, channel: String = P2P_CHANNEL_MEDIA) =
        sendP2p(quiet = false) { it.p2pAnswer(toInstallationId, sdp, channel) }

    fun sendP2pCandidate(toInstallationId: String, candidate: Map<String, Any?>, channel: String = P2P_CHANNEL_MEDIA) =
        sendP2p(quiet = true) { it.p2pCandidate(toInstallationId, candidate, channel) }

    fun sendP2pClosed(toInstallationId: String, reason: String? = null) =
        sendP2p(quiet = true) { it.p2pClosed(toInstallationId, reason) }

    /**
     * One `P:` message from the player page. The page reports only what happened — room
     * signalling, bytes for the viewer's cache, a read request from the owner, frame-stream
     * control — and this decides where it actually goes. Everything carries the channel it
     * happened on (`media` = §121/§122, `screen` = §123); an absent channel means media,
     * which keeps an older page build working.
     */
    fun onP2pPageMessage(json: String) {
        val message = runCatching { Json.parseObject(json) }.getOrNull() ?: return
        val channel = message["ch"] as? String ?: P2P_CHANNEL_MEDIA
        val type = message["t"] as? String
        // §124: a stream's dynamic channel is a boundary of its own — its control and
        // frames must never reach the main page's pump/inbox (and vice versa). The
        // streaming decisions live in handleStreamChannelMessage.
        if (channel.startsWith(P2P_CHANNEL_STREAM_PREFIX)) {
            handleStreamChannelMessage(type, channel, message)
            return
        }
        when (type) {
            "offer" -> {
                val to = message["toInstallationId"] as? String ?: return
                val sdp = message["sdp"] as? String ?: return
                sendP2pOffer(to, sdp, channel)
            }
            "answer" -> {
                val to = message["toInstallationId"] as? String ?: return
                val sdp = message["sdp"] as? String ?: return
                sendP2pAnswer(to, sdp, channel)
            }
            "candidate" -> {
                val to = message["toInstallationId"] as? String ?: return
                @Suppress("UNCHECKED_CAST")
                val candidate = message["candidate"] as? Map<String, Any?> ?: return
                sendP2pCandidate(to, candidate, channel)
            }
            // Viewer: a framed window straight from the owner, into the local cache.
            "deliver" -> {
                val off = (message["off"] as? Number)?.toLong() ?: return
                val b64 = message["b64"] as? String ?: return
                val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return
                p2pViewer?.deliver(off, bytes)
            }
            // Owner: the viewer asked for a window of this device's own file. `peer` rides
            // along so the answer reaches THAT viewer when several are attached (§123).
            "need" -> {
                val off = (message["off"] as? Number)?.toLong() ?: return
                val len = (message["len"] as? Number)?.toInt() ?: return
                serveOwnerWindow(off, len, message["peer"] as? String)
            }
            // Frame stream control (§122/§123): each channel keeps its own pump, each viewer
            // is counted once per its installationId (§123 multi-peer) — a repeated page_on
            // or a late closed after page_off must not move the other viewers' pump.
            "page_on" -> when (channel) {
                P2P_CHANNEL_SCREEN -> attachViewer(screenAttachedPeers, screenPump, message["peer"] as? String) // no page_meta for a screen
                P2P_CHANNEL_AUDIO -> attachViewer(audioAttachedPeers, audioGate, message["peer"] as? String) // no page_meta for audio
                else -> if (attachViewer(pageAttachedPeers, pagePump, message["peer"] as? String)) sendPageMeta()
            }
            "page_off" -> when (channel) {
                P2P_CHANNEL_SCREEN -> detachViewer(screenAttachedPeers, screenPump, message["peer"] as? String)
                P2P_CHANNEL_AUDIO -> detachViewer(audioAttachedPeers, audioGate, message["peer"] as? String)
                else -> detachViewer(pageAttachedPeers, pagePump, message["peer"] as? String)
            }
            "page_ack" -> {
                val seq = (message["seq"] as? Number)?.toInt() ?: return
                when (channel) {
                    P2P_CHANNEL_SCREEN -> screenPump.ack(seq)
                    else -> pagePump.ack(seq)
                }
            }
            // Viewer: one framed snapshot (or fragment) from the owner.
            "page_frame" -> handleFrame(channel, message["b64"] as? String ?: return)
            "page_meta" -> {
                val w = (message["w"] as? Number)?.toInt() ?: return
                val h = (message["h"] as? Number)?.toInt() ?: return
                val fps = (message["fps"] as? Number)?.toInt() ?: return
                pageStreamMeta = PageStreamMeta(w, h, fps)
            }
            "page_state" -> {
                pageViewerUrl = (message["url"] as? String) ?: return
            }
            // Channel lifecycle: a dead channel stops that peer's attachment and makes an
            // active viewer reconnect (bounded backoff, reset once the channel is open again).
            "open" -> when (channel) {
                P2P_CHANNEL_SCREEN -> screenViewerAttempt = 0
                P2P_CHANNEL_AUDIO -> audioViewerAttempt = 0
                else -> pageViewerAttempt = 0
            }
            "closed" -> handleChannelClosed(channel, message["peer"] as? String)
            // Page-side lifecycle is informational; a failure is already visible to the viewer.
            else -> Unit
        }
    }

    /**
     * §124 multi-view (разрезы 2–3): a message on a stream's dynamic `src:<sourceId>` channel.
     * Two sides share the boundary and never cross it:
     *  - the VIEWER side owns the subscription (rejoin ladder on `closed`/`failed`);
     *  - the OWNER side owns the per-stream pump — `page_on/off/ack` move THAT stream's
     *    viewer set and ack timeline only, so one stream's slow viewer can never hold or
     *    silence another (разрез 3 «мульти-памп»);
     *  - `page_frame`/`page_meta`/`page_state` flowing back to a viewer land in the tile
     *    renderer (разрезы 4–5) — dropped here, never mixed into the main page.
     */
    private fun handleStreamChannelMessage(type: String?, channel: String, message: Map<String, Any?>) {
        val sourceId = channel.removePrefix(P2P_CHANNEL_STREAM_PREFIX)
        when (type) {
            // Owner: a viewer joined THIS stream — its own pump, its own gate. A page_on
            // for a stream we do not own creates nothing lasting: the next snapshot's
            // reconcile drops it (and covers the page_on-before-our-snapshot race).
            "page_on" -> {
                val entry = streamPumps.getOrPut(sourceId) { StreamPump() }
                if (attachViewer(entry.peers, entry.pump, message["peer"] as? String)) {
                    sendStreamMeta(sourceId, entry)
                }
            }
            "page_off" -> streamPumps[sourceId]?.let {
                (message["peer"] as? String)?.let { peer -> it.priorities.remove(peer) }
                detachViewer(it.peers, it.pump, message["peer"] as? String)
                // §41: a gone viewer may lower the best class — and the meta with it.
                if (applyStreamBudget(it) && it.pump.viewers > 0) sendStreamMeta(sourceId, it)
            }
            // §41 (разрез 7): a viewer tells what THIS source is on ITS board. One number
            // per viewer, the most demanding one wins — focus/large/small become the
            // pump's fps and the capture's resolution scale through the §42 ladder.
            "page_priority" -> {
                val peer = message["peer"] as? String ?: return
                val p = (message["p"] as? Number)?.toInt() ?: return
                val entry = streamPumps[sourceId] ?: return
                entry.priorities[peer] = p.coerceIn(1, 3)
                if (applyStreamBudget(entry) && entry.pump.viewers > 0) sendStreamMeta(sourceId, entry)
            }
            "page_ack" -> {
                val seq = (message["seq"] as? Number)?.toInt() ?: return
                streamPumps[sourceId]?.pump?.ack(seq)
            }
            // Our subscription died under us: rejoin with backoff unless we already left
            // (unwatchStream removes the entry first, so a self-provoked close is quiet).
            // Owner side of the same event: that viewer's connection is gone — detach it
            // (page_off already did that on a clean teardown; the set makes it a no-op).
            "closed" -> {
                watchedStreams[sourceId]?.let { watch ->
                    watch.on = false
                    scheduleStreamReconnect(watch)
                }
                streamPumps[sourceId]?.let {
                    (message["peer"] as? String)?.let { peer -> it.priorities.remove(peer) }
                    detachViewer(it.peers, it.pump, message["peer"] as? String)
                    if (applyStreamBudget(it) && it.pump.viewers > 0) sendStreamMeta(sourceId, it)
                }
            }
            // A connect that never got off the ground deserves the same retry.
            "failed" -> {
                val watch = watchedStreams[sourceId] ?: return
                watch.on = false
                scheduleStreamReconnect(watch)
            }
            // The channel is up: the rejoin ladder starts over from its first step.
            "open" -> watchedStreams[sourceId]?.attempt = 0
            // Viewer: one frame of a PAGE stream (разрез 4 tiles) — reassemble on ITS inbox,
            // confirm on ITS channel, hand the bytes to the tile. No inbox means we are not
            // watching any more: drop it without an ack.
            "page_frame" -> {
                val inbox = streamInboxes[sourceId] ?: return
                val b64 = message["b64"] as? String ?: return
                val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return
                val chunk = PageFrameWire.decode(bytes) ?: return
                val result = inbox.accept(chunk)
                val ackSeq = when (result) {
                    is PageFrameResult.Partial -> return
                    is PageFrameResult.Delivered -> result.ackSeq
                    is PageFrameResult.Stale -> result.ackSeq
                }
                runCatching {
                    p2pPageSink?.pageSend(Json.stringify(mapOf("t" to "page_ack", "seq" to ackSeq)), channel)
                }
                if (result is PageFrameResult.Delivered) onStreamFrame?.invoke(sourceId, result.bytes)
            }
            else -> Unit
        }
    }

    /** Viewer: decode one wire message, reassemble it and confirm receipt on the same channel. */
    private fun handleFrame(channel: String, b64: String) {
        val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return
        // §66: audio packets share the channel plumbing but carry their own type byte —
        // they go to the jitter buffer, never through the frame-stream reassembly.
        if (bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF) == AudioFrameWire.TYPE_AUDIO) {
            AudioFrameWire.decode(bytes)?.let { audioJitter.accept(it.seq, it.packet) }
            return
        }
        val chunk = PageFrameWire.decode(bytes) ?: return
        val inbox = if (channel == P2P_CHANNEL_SCREEN) screenInbox else pageInbox
        val result = inbox.accept(chunk)
        if (result is PageFrameResult.Partial) return
        // A late frame is acknowledged too: the owner waits for page_ack and must not stall
        // the stream because this viewer dropped the snapshot.
        val ackSeq = when (result) {
            is PageFrameResult.Delivered -> result.ackSeq
            is PageFrameResult.Stale -> result.ackSeq
            PageFrameResult.Partial -> return
        }
        runCatching {
            p2pPageSink?.pageSend(Json.stringify(mapOf("t" to "page_ack", "seq" to ackSeq)), channel)
        }
        if (result is PageFrameResult.Delivered) {
            if (channel == P2P_CHANNEL_SCREEN) onScreenFrame?.invoke(result.bytes) else onPageFrame?.invoke(result.bytes)
        }
    }

    /**
     * §123 multi-peer: one dead peer must not silence the others. On the owner side the
     * closed connection only detaches ITS installationId (page_off already did that when
     * the viewer tore down cleanly — the set makes the second move a no-op); on the viewer
     * side this is the channel death that triggers the reconnect.
     */
    private fun handleChannelClosed(channel: String, peer: String?) {
        if (channel == P2P_CHANNEL_AUDIO) {
            detachViewer(audioAttachedPeers, audioGate, peer)
            if (audioViewerShare != null && audioViewerOn) {
                audioViewerOn = false
                scheduleAudioReconnect()
            }
            return
        }
        if (channel == P2P_CHANNEL_SCREEN) {
            detachViewer(screenAttachedPeers, screenPump, peer)
            if (screenViewerShare != null && screenViewerOn) {
                screenViewerOn = false
                scheduleScreenReconnect()
            }
            return
        }
        detachViewer(pageAttachedPeers, pagePump, peer)
        if (pageViewerSource != null && pageViewerOn) {
            pageViewerOn = false
            schedulePageReconnect()
        }
    }

    /**
     * A viewer counts once per its installationId: the pump still owns the number, the set
     * makes repeated `page_on`s (and a `page_off` later followed by the channel's `closed`)
     * move it exactly once. No peer id — defensive — falls back to the plain counter.
     *
     * @return true when this was the first viewer (the owner must announce page_meta).
     */
    private fun attachViewer(peers: MutableSet<String>, pump: PageFramePump, peer: String?): Boolean {
        if (peer != null && !peers.add(peer)) return false
        return pump.viewerAttached()
    }

    /** @return true when this moved the pump (the peer was actually attached). */
    private fun detachViewer(peers: MutableSet<String>, pump: PageFramePump, peer: String?): Boolean {
        if (peer != null && !peers.remove(peer)) return false
        return pump.viewerDetached()
    }

    /** §66: the audio gate counts exactly like the pumps — same idempotency rules. */
    private fun attachViewer(peers: MutableSet<String>, gate: AudioStreamGate, peer: String?): Boolean {
        if (peer != null && !peers.add(peer)) return false
        return gate.viewerAttached()
    }

    private fun detachViewer(peers: MutableSet<String>, gate: AudioStreamGate, peer: String?): Boolean {
        if (peer != null && !peers.remove(peer)) return false
        return gate.viewerDetached()
    }

    /**
     * The viewer side of §122: a PAGE source owned by someone else is watched as frames over
     * the same direct channel that carries file windows. The page is told which binary format
     * to expect, the peer opens towards the owner, and `page_on` (queued until the channel is
     * up) asks the owner to start capturing.
     */
    internal fun startPageViewer(source: PlaybackSource) {
        val id = source.id.value
        if (pageViewerSource?.id == source.id && pageViewerOn) return
        if (pageViewerSource?.id != source.id) {
            teardownPageViewer()
            pageViewerSource = source
            pageViewerAttempt = 0
            pageInbox.reset()
            pageStreamMeta = null
            pageViewerUrl = null
        }
        val sink = p2pPageSink
        sink?.pageMode(true)
        sink?.connect(source.ownerInstallationId.value, id)
        // The relay validates the id against the room's current source (source.id for a page).
        if (state().activeTransport == ActiveTransport.INTERNET) runCatching { sendP2pWant(id) }
        sink?.pageSend(PAGE_ON_JSON)
        pageViewerOn = true
    }

    /** Drops the page viewer: tell the owner to stop, parse file windows again, close the peer. */
    internal fun teardownPageViewer() {
        if (pageViewerSource == null) return
        pageViewerSource = null
        pageViewerOn = false
        pageViewerAttempt = 0
        pageStreamMeta = null
        pageViewerUrl = null
        val sink = p2pPageSink ?: return
        runCatching { sink.pageSend(PAGE_OFF_JSON) }
        runCatching { sink.pageMode(false) }
        runCatching { sink.closeChannel() }
    }

    /** Re-open a page channel that died under us; backoff grows until `open` resets it. */
    private fun schedulePageReconnect() {
        val source = pageViewerSource ?: return
        val attempt = pageViewerAttempt++
        val delayMs = when (attempt) {
            0 -> 1_000L
            1 -> 2_000L
            2 -> 4_000L
            3 -> 8_000L
            else -> 15_000L
        }
        pageScheduler.schedule({
            if (pageViewerSource?.id == source.id && !pageViewerOn) startPageViewer(source)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    // --- screen share (§123) ------------------------------------------------------------
    // The screen stream runs on its own channel ('screen') next to the playback channel
    // ('media'), with its own pump and inbox: showing a screen never disturbs an ongoing
    // viewing and the other way round. State lives in the room snapshot, so joining,
    // resuming or refreshing re-attaches the viewer by itself (§123 «восстановление»).

    private val screenPump = PageFramePump()
    private val screenInbox = PageFrameInbox()

    /** Viewers of the screen channel by installationId (§123 multi-peer) — see attachViewer. */
    private val screenAttachedPeers = ConcurrentHashMap.newKeySet<String>()

    /** When `stopScreenShare` last went out — dedupes the several callers of one stop (§123). */
    private val lastStopShareAtMs = AtomicLong(0)

    /** Screen-share frames arrive here for the UI to draw (§123). */
    @Volatile var onScreenFrame: ((ByteArray) -> Unit)? = null

    /**
     * The local capture hands its own frames here — the sharer's preview (Discord-style:
     * you see what you are showing even when nobody has attached yet). The pump still sends
     * to viewers on its own rules; this callback is local-only.
     */
    @Volatile var onScreenPreview: ((ByteArray) -> Unit)? = null

    @Volatile private var screenViewerShare: ScreenShareInfo? = null
    @Volatile private var screenViewerOn = false
    @Volatile private var screenViewerAttempt = 0

    /**
     * Called for every room snapshot: opens the screen channel when someone else shares and
     * closes it when the share ends (stop, the sharer left, the room went away). Only
     * internet rooms get a channel — the `p2p_*` signalling exists only there.
     */
    internal fun onRoomScreenShareChanged(room: RoomState) {
        val share = room.screenShare
        publish { it.copy(screenShareActive = share != null) }
        val weAreSharer = share?.sharedByInstallationId == identity.installationId
        if (share != null && !weAreSharer && state().activeTransport == ActiveTransport.INTERNET) {
            startScreenViewer(share)
        } else if (screenViewerShare != null) {
            teardownScreenViewer()
        }
    }

    internal fun startScreenViewer(share: ScreenShareInfo) {
        if (screenViewerShare?.id == share.id && screenViewerOn) return
        if (screenViewerShare?.id != share.id) {
            teardownScreenViewer()
            screenViewerShare = share
            screenViewerAttempt = 0
            screenInbox.reset()
        }
        val sink = p2pPageSink
        sink?.pageMode(true, P2P_CHANNEL_SCREEN)
        sink?.connect(share.sharedByInstallationId.value, share.id, P2P_CHANNEL_SCREEN)
        // The relay resolves the id against the room's active screen share (§123).
        if (state().activeTransport == ActiveTransport.INTERNET) runCatching { sendP2pWant(share.id) }
        sink?.pageSend(PAGE_ON_JSON, P2P_CHANNEL_SCREEN)
        screenViewerOn = true
    }

    internal fun teardownScreenViewer() {
        if (screenViewerShare == null) return
        screenViewerShare = null
        screenViewerOn = false
        screenViewerAttempt = 0
        val sink = p2pPageSink ?: return
        runCatching { sink.pageSend(PAGE_OFF_JSON, P2P_CHANNEL_SCREEN) }
        runCatching { sink.pageMode(false, P2P_CHANNEL_SCREEN) }
        runCatching { sink.closeChannel(P2P_CHANNEL_SCREEN) }
    }

    private fun scheduleScreenReconnect() {
        val share = screenViewerShare ?: return
        val attempt = screenViewerAttempt++
        val delayMs = when (attempt) {
            0 -> 1_000L
            1 -> 2_000L
            2 -> 4_000L
            3 -> 8_000L
            else -> 15_000L
        }
        pageScheduler.schedule({
            if (screenViewerShare?.id == share.id && !screenViewerOn) startScreenViewer(share)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    // --- audio share (§66) --------------------------------------------------------------
    // Same snapshot-driven attach as the screen stream, on its own 'audio' channel, but a
    // clock-paced stream instead of an acked one: packets are tiny, ordered and late audio
    // is worthless — a lost acknowledgement must never stall playback (see AudioFrameWire).

    private val audioGate = AudioStreamGate()
    private val audioJitter = AudioJitter()
    private val audioEncoder = AudioEncoder()
    private val audioDecoder = AudioDecoder()
    private val audioAttachedPeers = ConcurrentHashMap.newKeySet<String>()
    private val audioPullLock = Any()
    private var audioPullRunning = false

    /** Decoded PCM (20 ms, mono48 kHz) for the platform to play — viewer side. */
    @Volatile var onAudioPcm: ((ShortArray) -> Unit)? = null

    @Volatile private var audioViewerShare: AudioShareInfo? = null
    @Volatile private var audioViewerOn = false
    @Volatile private var audioViewerAttempt = 0
    @Volatile private var audioSeq = 0

    /** When `stopAudioShare` last went out — dedupes the several callers of one stop. */
    private val lastStopAudioShareAtMs = AtomicLong(0)

    /**
     * Called for every room snapshot: opens the audio channel when someone else speaks and
     * closes it when the share ends (stop, the speaker left, the room went away). Only
     * internet rooms get a channel — the `p2p_*` signalling exists only there.
     */
    internal fun onRoomAudioShareChanged(room: RoomState) {
        val share = room.audioShare
        publish { it.copy(audioShareActive = share != null) }
        val weAreSpeaker = share?.sharedByInstallationId == identity.installationId
        if (share != null && !weAreSpeaker && state().activeTransport == ActiveTransport.INTERNET) {
            startAudioViewer(share)
        } else if (audioViewerShare != null) {
            teardownAudioViewer()
        }
    }

    internal fun startAudioViewer(share: AudioShareInfo) {
        if (audioViewerShare?.id == share.id && audioViewerOn) return
        if (audioViewerShare?.id != share.id) {
            teardownAudioViewer()
            audioViewerShare = share
            audioViewerAttempt = 0
            audioJitter.reset()
        }
        val sink = p2pPageSink
        sink?.pageMode(true, P2P_CHANNEL_AUDIO)
        sink?.connect(share.sharedByInstallationId.value, share.id, P2P_CHANNEL_AUDIO)
        // The relay resolves the id against the room's active audio share (§66).
        if (state().activeTransport == ActiveTransport.INTERNET) runCatching { sendP2pWant(share.id) }
        sink?.pageSend(PAGE_ON_JSON, P2P_CHANNEL_AUDIO)
        audioViewerOn = true
        startAudioPullChain()
    }

    internal fun teardownAudioViewer() {
        if (audioViewerShare == null) return
        audioViewerShare = null
        audioViewerOn = false
        audioViewerAttempt = 0
        audioJitter.reset()
        val sink = p2pPageSink ?: return
        runCatching { sink.pageSend(PAGE_OFF_JSON, P2P_CHANNEL_AUDIO) }
        runCatching { sink.pageMode(false, P2P_CHANNEL_AUDIO) }
        runCatching { sink.closeChannel(P2P_CHANNEL_AUDIO) }
    }

    /** Re-open an audio channel that died under us; backoff grows until `open` resets it. */
    private fun scheduleAudioReconnect() {
        val share = audioViewerShare ?: return
        val attempt = audioViewerAttempt++
        val delayMs = when (attempt) {
            0 -> 1_000L
            1 -> 2_000L
            2 -> 4_000L
            3 -> 8_000L
            else -> 15_000L
        }
        pageScheduler.schedule({
            if (audioViewerShare?.id == share.id && !audioViewerOn) startAudioViewer(share)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    /** The20 ms playback timeline: one chain per attachment, started by [startAudioViewer]. */
    private fun startAudioPullChain() {
        synchronized(audioPullLock) {
            if (audioPullRunning) return
            audioPullRunning = true
        }
        scheduleAudioPull()
    }

    private fun scheduleAudioPull(delayMs: Long = AudioStreamSpec.INTERVAL_MS) {
        pageScheduler.schedule({
            runCatching { pullAudioFrame() }
            if (audioViewerShare != null && audioViewerOn) {
                scheduleAudioPull()
            } else {
                synchronized(audioPullLock) { audioPullRunning = false }
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    /** One slot of the timeline: the next packet, or concealment when it never arrived. */
    private fun pullAudioFrame() {
        if (audioViewerShare == null) return
        val packet = audioJitter.pull()
        // Before the buffer starts there is nothing to say — no silence-padding either.
        if (packet == null && !audioJitter.isStarted) return
        onAudioPcm?.invoke(audioDecoder.decode(packet))
    }

    /** Owner: true while at least one viewer wants audio. */
    fun audioStreamActive(): Boolean = audioGate.viewers > 0

    /** Owner: true when the next captured frame may go out right now. */
    fun audioFrameDue(): Boolean = audioGate.isDue(System.currentTimeMillis())

    /**
     * Owner: one captured frame (960 mono samples) → Opus → every attached audio peer
     * (§66). Returns false when nobody listens or the20 ms slot is not ripe.
     */
    fun audioFrameReady(pcm: ShortArray): Boolean {
        val sink = p2pPageSink ?: return false
        if (!audioGate.claim(System.currentTimeMillis())) return false
        val packet = audioEncoder.encode(pcm) ?: return false
        val seq = audioSeq
        audioSeq = (audioSeq + 1) % AudioFrameWire.SEQ_MODULO
        val message = AudioFrameWire.encode(seq, packet)
        runCatching { sink.frame(Base64.getEncoder().encodeToString(message), P2P_CHANNEL_AUDIO) }
        return true
    }

    /** Publishes this device's microphone/sources to the room (§66). */
    fun startAudioShare() {
        lastStopAudioShareAtMs.set(0)
        val audioShareId = "as_${UUID.randomUUID()}"
        sendRoomCommand(mapOf(
            "type" to "share_audio",
            "installationId" to identity.installationId.value,
            "audioShareId" to audioShareId,
        ))
    }

    /** Stops this device's audio share — idempotent like [stopScreenShare] (§66). */
    fun stopAudioShare() {
        if (state().room?.audioShare?.sharedByInstallationId != identity.installationId) return
        val now = System.currentTimeMillis()
        val previous = lastStopAudioShareAtMs.get()
        if (now - previous < STOP_SHARE_DEDUPE_MS || !lastStopAudioShareAtMs.compareAndSet(previous, now)) return
        sendRoomCommand(mapOf("type" to "stop_share_audio", "installationId" to identity.installationId.value))
    }

    // --- §124 multi-view: viewer subscriptions to other participants' streams (разрез 2) --
    // Each stream owns a DYNAMIC page channel `src:<sourceId>`: the page creates the entry
    // on connect (viewer) or on the offer that opens it (owner) and drops it on close. A
    // viewer joins the streams it shows and leaves them ONE BY ONE — the fixed channels
    // (media/screen/audio) never notice. Which streams to join is a viewer-local tile
    // decision (разрезы 4–5): nothing here watches on its own — the snapshot only DROPS
    // watches for streams that left the room. Like screen/audio, channels exist in internet
    // rooms only (the `p2p_*` signalling is not on LAN).

    /** One watched stream: the channel it rides, the owner it connects to, the rejoin ladder. */
    private class StreamWatch(val sourceId: String, val ownerInstallationId: String) {
        @Volatile var attempt = 0
        @Volatile var on = false
        @Volatile var reconnect: ScheduledFuture<*>? = null

        /** §41 (разрез 7): what this source is on OUR board (1 focus / 2 large / 3 small). */
        @Volatile var priority: Int? = null
    }

    private val watchedStreams = ConcurrentHashMap<String, StreamWatch>()

    /**
     * §124 (разрез 4): one reassembly inbox per watched PAGE stream — created by [watchStream],
     * dropped by [unwatchStream]; a frame with no inbox is a leftover of an already-left
     * stream and is dropped without an ack (the owner only pumps after our `page_on`).
     */
    private val streamInboxes = ConcurrentHashMap<String, PageFrameInbox>()

    /** One reassembled stream frame (JPEG), ready for the tile to draw — the panel decodes it. */
    @Volatile var onStreamFrame: ((sourceId: String, jpeg: ByteArray) -> Unit)? = null

    /** §126 (разрез 2): one ephemeral reaction from the room — the overlay draws it and
     *  forgets; arrives by echo (own reactions included), never enters [ClientUiState]. */
    @Volatile var onReaction: ((nickname: String, emoji: String) -> Unit)? = null

    /** §124: join one stream's channel — idempotent; our own stream is never a "view". */
    internal fun watchStream(sourceId: String, ownerInstallationId: String) {
        if (ownerInstallationId == identity.installationId.value) return
        // sourceId is minted by the server per stream instance, so the owner never changes
        // under a live watch — an existing entry is the same watch.
        val watch = watchedStreams.getOrPut(sourceId) { StreamWatch(sourceId, ownerInstallationId) }
        if (watch.on) return
        val sink = p2pPageSink ?: return // the page is not up yet; a later watch retries
        // Fresh channel → fresh sequence: a rejoin must not inherit a half-built frame.
        streamInboxes[sourceId] = PageFrameInbox()
        val channel = P2P_CHANNEL_STREAM_PREFIX + sourceId
        sink.pageMode(true, channel)
        sink.connect(ownerInstallationId, sourceId, channel)
        // The relay resolves the id against the room's stream map (§124).
        if (state().activeTransport == ActiveTransport.INTERNET) runCatching { sendP2pWant(sourceId) }
        sink.pageSend(PAGE_ON_JSON, channel)
        // §41: a (re)join announces our class too — otherwise the owner would only learn it
        // on the next class change and pump this stream at someone else's priority.
        watch.priority?.let { p -> sink.pageSend(pagePriorityJson(p), channel) }
        watch.on = true
    }

    /**
     * §124: leave one stream's channel — idempotent. The entry leaves the map FIRST, so the
     * `closed` this very teardown provokes finds no watch to rejoin; the page then drops
     * the whole `src:` entry with its peers.
     */
    internal fun unwatchStream(sourceId: String) {
        val watch = watchedStreams.remove(sourceId) ?: return
        streamInboxes.remove(sourceId)
        watch.on = false
        watch.reconnect?.cancel(false)
        watch.reconnect = null
        val sink = p2pPageSink ?: return
        val channel = P2P_CHANNEL_STREAM_PREFIX + sourceId
        runCatching { sink.pageSend(PAGE_OFF_JSON, channel) }
        runCatching { sink.pageMode(false, channel) }
        runCatching { sink.closeChannel(channel) }
    }

    /**
     * §124 (разрез 4): which streams this viewer currently RENDERS (their tiles are on screen).
     * The controller watches exactly the rendered PAGE-stream ones — frames are only worth
     * opening for tiles that exist — and unwatches everything else. MEDIA streams play their
     * URL directly and need no channel; LAN has no `p2p_*` at all, so nothing is watched there.
     */
    fun setRenderedStreams(rendered: Collection<String>) {
        val streams = state().room?.playbackStreams ?: emptyMap()
        val wantWatch = if (state().activeTransport == ActiveTransport.INTERNET) {
            rendered.filter { id ->
                streams[id]?.let { it.source.render == PlaybackRender.PAGE } == true &&
                    streams[id]?.ownerInstallationId != identity.installationId
            }.toSet()
        } else {
            emptySet()
        }
        for (sourceId in watchedStreams.keys.toList()) {
            if (sourceId !in wantWatch) unwatchStream(sourceId)
        }
        for (sourceId in wantWatch) {
            val info = streams[sourceId] ?: continue
            watchStream(sourceId, info.ownerInstallationId.value)
        }
    }

    /**
     * §41 (разрез 7): what each of THIS viewer's visible streams deserves — 1 focus,
     * 2 large tile, 3 small (see [TilePolicy]). Sent as `page_priority` on each watched
     * stream's own channel (the page queues it until the channel opens, and [watchStream]
     * re-sends it on every rejoin); a stream we do not watch carries no channel and no
     * priority. The owner serves its most demanding viewer.
     */
    fun setStreamPriorities(priorities: Map<String, Int>) {
        val sink = p2pPageSink ?: return
        for ((sourceId, raw) in priorities) {
            val watch = watchedStreams[sourceId] ?: continue
            val p = raw.coerceIn(1, 3)
            if (watch.priority == p) continue
            watch.priority = p
            if (watch.on) runCatching { sink.pageSend(pagePriorityJson(p), P2P_CHANNEL_STREAM_PREFIX + sourceId) }
        }
    }

    /** Called for every room snapshot: a stream that left the snapshot (stopped, owner
     *  left/banned) can no longer be watched — drop its subscription, keep the rest. The
     *  owner's pumps follow the same rule: a pump outlives its stream — or its ownership —
     *  only until this snapshot (a page_on that raced ahead of our own snapshot included). */
    internal fun onRoomStreamsChanged(room: RoomState) {
        for (sourceId in watchedStreams.keys.toList()) {
            if (!room.playbackStreams.containsKey(sourceId)) unwatchStream(sourceId)
        }
        for (sourceId in streamPumps.keys.toList()) {
            val info = room.playbackStreams[sourceId]
            if (info == null || info.ownerInstallationId != identity.installationId) {
                streamPumps.remove(sourceId)
            }
        }
    }

    /** Drops every stream subscription and pump (leave/shutdown) — see shutdownLocalMedia. */
    private fun teardownStreamWatches() {
        for (sourceId in watchedStreams.keys.toList()) unwatchStream(sourceId)
        streamPumps.clear()
    }

    /** Re-open a stream channel that died under us; backoff grows until `open` resets it. */
    private fun scheduleStreamReconnect(watch: StreamWatch) {
        val attempt = watch.attempt++
        val delayMs = when (attempt) {
            0 -> 1_000L
            1 -> 2_000L
            2 -> 4_000L
            3 -> 8_000L
            else -> 15_000L
        }
        watch.reconnect = pageScheduler.schedule({
            val current = watchedStreams[watch.sourceId] ?: return@schedule
            if (!current.on) watchStream(current.sourceId, current.ownerInstallationId)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    // --- §124 multi-view: the owner's multi-pump (разрез 3) ------------------------------
    // The owner can hold SEVERAL streams, so the single pagePump/screenPump pattern grows a
    // per-source sibling: each stream gets its own [PageFramePump] — its own viewer set,
    // its own fps gate, its own ack timeline — and its own `src:<sourceId>` channel to
    // frame onto. The capture loop is per source too: the platform ticks
    // [streamFrameDue] → capture → [streamFrameReady] for each of its sources, and when
    // the last viewer unsubscribes that pump goes quiet («остановка по отписке всех
    // зрителей») while the others keep flowing. Pumps live while the stream is ours and in
    // the snapshot — reconcile in [onRoomStreamsChanged] drops the rest.

    private class StreamPump {
        val pump = PageFramePump()
        val peers = ConcurrentHashMap.newKeySet<String>()

        /** §41 (разрез 7): each viewer's wire priority for THIS stream — the best one wins. */
        val priorities = ConcurrentHashMap<String, Int>()

        /** §42: capture resolution scale for the current class and load (1 = full size). */
        @Volatile var scale: Float = 1f

        /** What `configureStream` was told — the ladder only ever REDUCES this. */
        @Volatile var baseFps: Int = PageFrameWire.DEFAULT_FPS

        @Volatile var width: Int = DEFAULT_PAGE_STREAM_WIDTH
        @Volatile var height: Int = DEFAULT_PAGE_STREAM_HEIGHT
    }

    private val streamPumps = ConcurrentHashMap<String, StreamPump>()

    /**
     * §42/§43 (разрез 7): how loaded THIS device is (0 = fine), measured by the platform
     * from real capture/decode time. Owner: every pump is re-budgeted through the §42
     * ladder (fps, capture scale). Viewer: the boards shrink their active cap (§43).
     */
    @Volatile
    var streamLoad: Int = 0
        private set

    fun setStreamLoad(level: Int) {
        val next = level.coerceIn(0, 9)
        if (next == streamLoad) return
        streamLoad = next
        for ((sourceId, entry) in streamPumps) {
            if (applyStreamBudget(entry) && entry.pump.viewers > 0) sendStreamMeta(sourceId, entry)
        }
    }

    /**
     * Owner: capture resolution scale for THIS stream — the platform scales the snapshot
     * down before the JPEG encode (§42 «снизить качество»), full size at rest.
     */
    fun streamScale(sourceId: String): Float = streamPumps[sourceId]?.scale ?: 1f

    /**
     * Owner: the CONFIGURED rate of THIS stream (its `page_meta` announces the effective
     * one, which the §42 ladder may have lowered) — the platforms hand it back into
     * [configureStream], so a size change must never turn a temporary rung into the base.
     */
    fun streamFps(sourceId: String): Int = streamPumps[sourceId]?.baseFps ?: PageFrameWire.DEFAULT_FPS

    /**
     * Owner: fold the viewers' priorities into THIS pump's knobs (§41/§42): the most
     * demanding viewer wins — focus > large > small — and [TilePolicy] turns that class
     * plus this device's [streamLoad] into fps and capture scale, relative to the
     * configured base. A stream nobody has classified yet keeps the legacy full budget
     * (a viewer without `page_priority` — an old client — must never see worse than
     * today). Returns whether anything actually moved (the caller re-announces `page_meta`).
     */
    private fun applyStreamBudget(entry: StreamPump): Boolean {
        val wire = entry.priorities.values.minOrNull() ?: TileClass.FOCUS.priority
        val budget = TilePolicy.budget(TileClass.fromWire(wire), streamLoad, baseFps = entry.baseFps)
        val fps = budget.fps.coerceIn(1, 60)
        val changed = entry.scale != budget.scale || entry.pump.fps != fps
        entry.scale = budget.scale
        if (entry.pump.fps != fps) entry.pump.fps = fps
        return changed
    }

    /** Owner: true while at least one viewer wants frames of THIS stream. */
    fun streamActive(sourceId: String): Boolean = streamPumps[sourceId]?.pump?.let { it.viewers > 0 } ?: false

    /** Owner: true when the next capture tick for THIS stream should grab a frame. */
    fun streamFrameDue(sourceId: String): Boolean =
        streamPumps[sourceId]?.pump?.isDue(System.currentTimeMillis()) ?: false

    /** Owner: capture cadence of THIS stream — its own fps gate, not the main page's. */
    fun streamFrameIntervalMs(sourceId: String): Long =
        streamPumps[sourceId]?.pump?.intervalMs ?: (1_000L / PageFrameWire.DEFAULT_FPS)

    /**
     * Owner: one JPEG snapshot for THIS stream. Claimed on its pump (own viewer set, own
     * fps, own ack) and framed on its own `src:<sourceId>` channel — a tile's bytes can
     * never land in another stream's channel or in the main page stream.
     */
    fun streamFrameReady(sourceId: String, jpeg: ByteArray): Boolean {
        if (jpeg.isEmpty()) return false
        val entry = streamPumps[sourceId] ?: return false
        val sink = p2pPageSink ?: return false
        val seq = entry.pump.claim(System.currentTimeMillis()) ?: return false
        val channel = P2P_CHANNEL_STREAM_PREFIX + sourceId
        var offset = 0
        while (offset < jpeg.size) {
            val length = minOf(PageFrameWire.MAX_FRAGMENT_BYTES, jpeg.size - offset)
            val flags = if (offset + length >= jpeg.size) 0 else PageFrameWire.FLAG_CONTINUED
            val message = PageFrameWire.encode(seq, flags, jpeg, offset, length)
            runCatching { sink.frame(Base64.getEncoder().encodeToString(message), channel) }
            offset += length
        }
        return true
    }

    /**
     * Owner: real capture size + fps of THIS stream (its «гейт/fps/качество» knobs — the
     * encode quality stays with the per-source capture loop). Re-announces `page_meta`
     * immediately when viewers are already waiting for the first frame.
     */
    fun configureStream(sourceId: String, width: Int, height: Int, fps: Int) {
        val entry = streamPumps.getOrPut(sourceId) { StreamPump() }
        entry.width = width.coerceAtLeast(1)
        entry.height = height.coerceAtLeast(1)
        entry.baseFps = fps.coerceIn(1, 60)
        // §42: the effective rate is the configured one through the current ladder rungs.
        applyStreamBudget(entry)
        if (entry.pump.viewers > 0) sendStreamMeta(sourceId, entry)
    }

    /** What THIS stream announces before its first frame — same defaults as the main one. */
    private fun sendStreamMeta(sourceId: String, entry: StreamPump) {
        val sink = p2pPageSink ?: return
        val payload = Json.stringify(mapOf(
            "t" to "page_meta",
            "w" to entry.width,
            "h" to entry.height,
            "fps" to entry.pump.fps,
        ))
        runCatching { sink.pageSend(payload, P2P_CHANNEL_STREAM_PREFIX + sourceId) }
    }

    /**
     * §124: publish one more OWN source as a stream — the server mints the sourceId and it
     * comes back in the next snapshot. A MEDIA stream is opened by each viewer directly
     * (no P2P for HTTP video); a PAGE stream is pumped per sourceId by the owner's
     * capture loop against [streamFrameDue]/[streamFrameReady].
     */
    fun startPlaybackStream(
        url: String,
        title: String? = null,
        render: PlaybackRender = PlaybackRender.MEDIA,
        positionMs: Long? = null,
    ) {
        sendRoomCommand(mapOf(
            "type" to "playback_stream_start",
            "url" to url,
            "title" to title,
            "render" to render.name,
            "positionMs" to positionMs,
        ))
    }

    /** §124: stop one of our own streams (the room owner may stop any stream). */
    fun stopPlaybackStream(sourceId: String) {
        sendRoomCommand(mapOf("type" to "playback_stream_stop", "sourceId" to sourceId))
    }

    /** Owner (sharer): true while at least one viewer wants screen frames. */
    fun screenStreamActive(): Boolean = screenPump.viewers > 0

    /**
     * Owner (sharer): true when the next capture tick should grab a frame — a viewer is
     * waiting, or the local preview is on. Without a viewer the pump never claims a frame,
     * so this is what keeps the sharer's own preview alive (§123, Discord-style).
     */
    fun screenCaptureWanted(): Boolean = screenFrameDue() || onScreenPreview != null

    /** Owner (sharer): true when a frame would go out right now. */
    fun screenFrameDue(): Boolean = screenPump.isDue(System.currentTimeMillis())

    /** Owner (sharer): capture cadence for the platform loop. */
    fun screenStreamIntervalMs(): Long = screenPump.intervalMs

    /** Owner (sharer): fps of the screen stream (tunable before capture starts). */
    fun configureScreenStream(fps: Int) {
        screenPump.fps = fps.coerceIn(1, 60)
    }

    /**
     * Owner (sharer): one JPEG of the shared screen (§123). Same rules as the page stream:
     * no viewer → no frame, not faster than fps, never before the previous ack (or its
     * timeout) — the pump and the 'screen' channel do the rest.
     */
    fun screenFrameReady(jpeg: ByteArray): Boolean {
        if (jpeg.isEmpty()) return false
        val sink = p2pPageSink ?: return false
        val seq = screenPump.claim(System.currentTimeMillis()) ?: return false
        var offset = 0
        while (offset < jpeg.size) {
            val length = minOf(PageFrameWire.MAX_FRAGMENT_BYTES, jpeg.size - offset)
            val flags = if (offset + length >= jpeg.size) 0 else PageFrameWire.FLAG_CONTINUED
            val message = PageFrameWire.encode(seq, flags, jpeg, offset, length)
            runCatching { sink.frame(Base64.getEncoder().encodeToString(message), P2P_CHANNEL_SCREEN) }
            offset += length
        }
        return true
    }

    // --- owner side of the frame stream ---------------------------------------------

    /** Owner: true while at least one viewer wants frames — the capture runs only then. */
    fun pageStreamActive(): Boolean = pagePump.viewers > 0

    /** Owner: true when a frame would go out right now; the capture skips its tick otherwise. */
    fun pageFrameDue(): Boolean = pagePump.isDue(System.currentTimeMillis())

    /** Owner: current stream fps (what `page_meta` announces to the viewers). */
    fun pageStreamFps(): Int = pagePump.fps

    /** Owner: how long the platform capture loop waits between ticks. */
    fun pageStreamIntervalMs(): Long = pagePump.intervalMs

    /**
     * Owner: what `page_meta` announces (real size once the capture knows it, fps of the
     * pump). Re-sent immediately when viewers are already waiting for the first frame.
     */
    fun configurePageStream(width: Int, height: Int, fps: Int) {
        pageStreamWidth = width.coerceAtLeast(1)
        pageStreamHeight = height.coerceAtLeast(1)
        pagePump.fps = fps.coerceIn(1, 60)
        if (pagePump.viewers > 0) sendPageMeta()
    }

    /** Owner: current URL of the shown page; a change increments the nav counter (`page_state`). */
    fun publishPageState(url: String) {
        if (url == pageStateUrl) return
        pageStateUrl = url
        pageNav++
        val payload = Json.stringify(mapOf("t" to "page_state", "url" to url, "nav" to pageNav))
        runCatching { p2pPageSink?.pageSend(payload) }
    }

    /**
     * Owner: one JPEG snapshot from the capture (§122). Returns false — and the caller drops
     * the snapshot — when nobody is watching, when it is faster than `fps`, or when the
     * previous frame has not been confirmed yet.
     */
    fun pageFrameReady(jpeg: ByteArray): Boolean {
        if (jpeg.isEmpty()) return false
        val sink = p2pPageSink ?: return false
        val seq = pagePump.claim(System.currentTimeMillis()) ?: return false
        var offset = 0
        while (offset < jpeg.size) {
            val length = minOf(PageFrameWire.MAX_FRAGMENT_BYTES, jpeg.size - offset)
            val flags = if (offset + length >= jpeg.size) 0 else PageFrameWire.FLAG_CONTINUED
            val message = PageFrameWire.encode(seq, flags, jpeg, offset, length)
            runCatching { sink.frame(Base64.getEncoder().encodeToString(message)) }
            offset += length
        }
        return true
    }

    private fun sendPageMeta() {
        val sink = p2pPageSink ?: return
        val payload = Json.stringify(mapOf(
            "t" to "page_meta",
            "w" to pageStreamWidth,
            "h" to pageStreamHeight,
            "fps" to pagePump.fps,
        ))
        runCatching { sink.pageSend(payload) }
    }

    /** Room-relayed signalling is pushed into the page as-is; the page only applies it. */
    private fun forwardP2pToPage(type: String, payload: Map<String, Any?>) {
        val sink = p2pPageSink ?: return
        val json = runCatching { Json.stringify(payload) }.getOrNull() ?: return
        sink.signal(type, json)
    }

    /** Installs the viewer's on-demand source (null when this device stops being a viewer). */
    fun attachP2pViewer(source: RemoteMediaSource?) {
        p2pViewer = source
    }

    /** The file this device is sharing; its windows are served on [P2pPageSink.put]. */
    fun attachP2pOwner(source: MediaSource?) {
        p2pOwner = source
    }

    // ---- viewer loop (internet rooms) ------------------------------------------------

    @Volatile private var p2pViewerCache: MediaCache? = null
    @Volatile private var p2pViewerFileId: String? = null
    @Volatile private var p2pViewerOwner: String? = null
    @Volatile private var p2pViewerToken: String? = null
    @Volatile private var p2pConnectRequestedFor: String? = null

    /**
     * The URL this device should actually play. A local file is always played from this
     * machine's own loopback server: the owner reads its own file, the viewer reads the
     * `RemoteMediaSource` fed by the direct channel. LAN rooms keep the owner's direct URL —
     * there the peers already reach each other and no tunnel is needed.
     */
    fun playableUrl(source: PlaybackSource): String = playableUrlFor(source, state().activeTransport)

    fun playableUrlFor(source: PlaybackSource, transport: ActiveTransport): String {
        if (source.localFile == null) return source.url
        if (transport != ActiveTransport.INTERNET) return source.url
        val server = localMedia ?: return source.url
        val token = if (source.ownerInstallationId == identity.installationId) {
            sharedFileToken
        } else {
            p2pViewerToken
        } ?: return source.url
        return "http://127.0.0.1:${server.port}$LOCAL_FILE_PATH_PREFIX$token"
    }

    /** Called for every internet `playback_state`; owns the viewer side of the channel. */
    private fun onPlaybackState(playback: PlaybackState) {
        val source = playback.source
        val internet = state().activeTransport == ActiveTransport.INTERNET
        val foreign = internet && source != null && source.ownerInstallationId != identity.installationId
        // One source, one viewer role: a PAGE source is watched as frames (§122), everything
        // else with a descriptor is read as file bytes (§121) — never both at once.
        val pageSource = if (foreign && source.render == PlaybackRender.PAGE) source else null
        val fileShare = if (foreign && source.render != PlaybackRender.PAGE) source.localFile else null

        if (pageSource == null && pageViewerSource != null) teardownPageViewer()
        if (fileShare == null && p2pViewer != null) teardownP2pViewer()

        when {
            pageSource != null -> startPageViewer(pageSource)
            fileShare != null -> {
                if (p2pViewer == null || p2pViewerFileId != fileShare.fileId) {
                    startP2pViewer(fileShare, source!!.ownerInstallationId.value)
                }
            }
        }
    }

    internal fun startP2pViewer(share: LocalFileShare, ownerInstallationId: String) {
        teardownP2pViewer()
        val cache = MediaCache(File(dataDirectory, MEDIA_CACHE_DIR), mediaCacheMaxBytes())
        val remote = RemoteMediaSource(
            length = share.sizeBytes,
            contentType = share.mime,
            cache = cache,
            requestRange = { off, len -> requestP2pWindow(off, len) },
        )
        // One server per app already exists for our own share; the viewer just adds a token.
        val token = localFileToken(localMediaServer().share(remote)) ?: return
        p2pViewer = remote
        p2pViewerCache = cache
        p2pViewerFileId = share.fileId
        p2pViewerOwner = ownerInstallationId
        p2pViewerToken = token
        p2pConnectRequestedFor = null
    }

    private fun teardownP2pViewer() {
        p2pViewer = null
        p2pViewerFileId = null
        p2pViewerOwner = null
        p2pConnectRequestedFor = null
        val token = p2pViewerToken
        p2pViewerToken = null
        val server = localMedia
        if (server != null && token != null) runCatching { server.revoke(token) }
        runCatching { p2pPageSink?.closeChannel() }
    }

    /**
     * One window request from the viewer's cache. The peer is opened lazily here rather than
     * when the state arrives: the page exists exactly when something is playing, and the first
     * requests simply retry until the channel is open.
     */
    private fun requestP2pWindow(off: Long, len: Long) {
        val fileId = p2pViewerFileId ?: return
        val owner = p2pViewerOwner ?: return
        val sink = p2pPageSink ?: return
        if (p2pConnectRequestedFor != fileId) {
            p2pConnectRequestedFor = fileId
            sink.connect(owner, fileId)
            runCatching { sendP2pWant(fileId) }
        }
        sink.want(off, len.coerceAtMost(MAX_P2P_WINDOW_BYTES).toInt())
    }

    /** Spec §56: 512 MB on a desktop, 256 MB on Android (reported as Linux by the runtime). */
    private fun mediaCacheMaxBytes(): Long =
        if (System.getProperty("os.name").orEmpty().startsWith("Linux")) 256L * 1024 * 1024
        else 512L * 1024 * 1024

    private fun serveOwnerWindow(off: Long, len: Int, peer: String?) {
        val source = p2pOwner ?: return
        val sink = p2pPageSink ?: return
        if (off < 0 || len <= 0) return
        // One SCTP message stays comfortably inside what Chromium accepts on a DataChannel.
        val want = minOf(len.toLong(), MAX_P2P_WINDOW_BYTES).toInt()
        worker.execute {
            runCatching {
                val bytes = source.openStream(off).use { stream ->
                    val buffer = ByteArray(want)
                    var read = 0
                    while (read < want) {
                        val n = stream.read(buffer, read, want - read)
                        if (n <= 0) break
                        read += n
                    }
                    buffer.copyOf(read)
                }
                if (bytes.isNotEmpty()) sink.put(off, Base64.getEncoder().encodeToString(bytes), peer)
            }
        }
    }

    fun playbackCommand(action: String, positionMs: Long? = null, rate: Double? = null) {
        runAsync("Отправляем команду…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.playbackCommand(action, positionMs, rate) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.playbackCommandLocal(action, positionMs, rate))
                ActiveTransport.LAN_CLIENT -> lanSession?.playbackCommand(action, positionMs, rate) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun claimPlayback() {
        runAsync("Берём управление…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.claimPlayback() ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.claimPlaybackLocal())
                ActiveTransport.LAN_CLIENT -> lanSession?.claimPlayback() ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun transferPlayback(target: InstallationId) {
        runAsync("Передаём управление…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.transferPlayback(target) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.transferPlaybackLocal(target))
                ActiveTransport.LAN_CLIENT -> lanSession?.transferPlayback(target) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun addToPlaybackQueue(url: String, title: String? = null) {
        runAsync("Добавляем в очередь…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.addToPlaybackQueue(url, title) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.addToPlaybackQueueLocal(url, title))
                ActiveTransport.LAN_CLIENT -> lanSession?.addToPlaybackQueue(url, title) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun removeFromPlaybackQueue(queueItemId: String) {
        runAsync("Убираем из очереди…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.removeFromPlaybackQueue(queueItemId) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.removeFromPlaybackQueueLocal(queueItemId))
                ActiveTransport.LAN_CLIENT -> lanSession?.removeFromPlaybackQueue(queueItemId) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun moveInPlaybackQueue(queueItemId: String, toIndex: Int) {
        runAsync("Переставляем очередь…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.moveInPlaybackQueue(queueItemId, toIndex) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.moveInPlaybackQueueLocal(queueItemId, toIndex))
                ActiveTransport.LAN_CLIENT -> lanSession?.moveInPlaybackQueue(queueItemId, toIndex) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun playbackQueueNext() {
        runAsync("Следующий в очереди…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.playbackQueueNext() ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.playbackQueueNextLocal())
                ActiveTransport.LAN_CLIENT -> lanSession?.playbackQueueNext() ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun suggestPlayback(url: String, title: String? = null) {
        runAsync("Предлагаем…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.suggestPlayback(url, title) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.suggestPlaybackLocal(url, title))
                ActiveTransport.LAN_CLIENT -> lanSession?.suggestPlayback(url, title) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun playbackSuggestionAction(suggestionId: String, action: String) {
        runAsync("Обрабатываем предложение…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.playbackSuggestionAction(suggestionId, action) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.playbackSuggestionActionLocal(suggestionId, action))
                ActiveTransport.LAN_CLIENT -> lanSession?.playbackSuggestionAction(suggestionId, action) ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun requestPlaybackState() {
        runAsync("Запрашиваем состояние…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.requestPlaybackState() ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> publishPlayback(lanHost?.playbackState())
                ActiveTransport.LAN_CLIENT -> lanSession?.requestPlaybackState() ?: error("Нет LAN-соединения")
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
        }
    }

    fun setRoomPassword(password: String?) {
        runAsync("Сохраняем пароль…", keepRoom = true) {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.setRoomPassword(password) ?: error("Нет интернет-комнаты")
                ActiveTransport.LAN_HOST -> lanHost?.setRoomPasswordLocal(password)
                ActiveTransport.LAN_CLIENT -> {
                    if (lanSession != null) lanSession?.setRoomPassword(password)
                    else {
                        val room = requireNotNull(state().room)
                        lanClient?.setRoomPassword(room.id, password) ?: error("Нет LAN-соединения")
                    }
                }
                ActiveTransport.NONE -> error("Нет активной комнаты")
            }
            refreshActiveRoom()
        }
    }

    /**
     * Publishes this device's screen to the room (§123): the command only announces the
     * intent — the platform capture (разрез 2/3) starts pumping frames once viewers attach
     * with `page_on` on the 'screen' channel.
     */
    fun startScreenShare(sourceType: String, sourceId: String? = null) {
        lastStopShareAtMs.set(0)
        val screenShareId = "ss_${UUID.randomUUID()}"
        shareScreen(identity.installationId, screenShareId, sourceType, sourceId)
    }

    /**
     * Stops this device's screen share. Idempotent on purpose (§123 «корректное завершение»):
     * the UI, the projection callback and the leave path can all ask for the same stop, and a
     * second command once the share is gone is a rule violation — do nothing instead, and do
     * nothing when we are not the sharer at all.
     */
    fun stopScreenShare() {
        if (state().room?.screenShare?.sharedByInstallationId != identity.installationId) return
        val now = System.currentTimeMillis()
        val previous = lastStopShareAtMs.get()
        if (now - previous < STOP_SHARE_DEDUPE_MS || !lastStopShareAtMs.compareAndSet(previous, now)) return
        stopShareScreen(identity.installationId)
    }

    private fun shareScreen(installationId: InstallationId, screenShareId: String, sourceType: String, sourceId: String?) {
        sendRoomCommand(mapOf(
            "type" to "share_screen",
            "installationId" to installationId.value,
            "screenShareId" to screenShareId,
            "sourceType" to sourceType,
            "sourceId" to sourceId,
        ))
    }

    private fun stopShareScreen(installationId: InstallationId) {
        sendRoomCommand(mapOf("type" to "stop_share_screen", "installationId" to installationId.value))
    }

    fun sendCursorPosition(x: Double, y: Double) {
        sendRoomCommand(mapOf(
            "type" to "cursor_position",
            "installationId" to identity.installationId.value,
            "x" to x,
            "y" to y,
        ))
    }

    fun sendMouseClick(x: Double, y: Double, button: String, clickCount: Int) {
        sendRoomCommand(mapOf(
            "type" to "mouse_click",
            "installationId" to identity.installationId.value,
            "x" to x,
            "y" to y,
            "button" to button,
            "clickCount" to clickCount,
        ))
    }

    fun sendKeyboardInput(keys: List<String>) {
        sendRoomCommand(mapOf(
            "type" to "keyboard_input",
            "installationId" to identity.installationId.value,
            "keys" to keys,
        ))
    }

    fun createInvite(): String = when (state().activeTransport) {
        ActiveTransport.INTERNET -> internet?.createInviteToken() ?: error("Нет интернет-комнаты")
        ActiveTransport.LAN_HOST -> lanHost?.createInviteLocal() ?: error("Нет локальной комнаты")
        ActiveTransport.LAN_CLIENT -> lanSession?.createInviteToken() ?: error("Нет LAN-сессии")
        ActiveTransport.NONE -> error("Нет активной комнаты")
    }

    fun leaveCurrent() {
        runAsync("Выходим…", keepRoom = true) {
            leaveCurrentInternal()
            publish { ClientUiState(profile = identity.profile, newRoomTemplate = newRoomTemplate, localRooms = visibleLanRooms()) }
        }
    }

    private fun sendRoomCommand(command: Map<String, Any?>) {
        runAsync("Применяем изменение…", keepRoom = true) {
            sendRoomCommandNow(command)
            Thread.sleep(50)
            refreshActiveRoom()
        }
    }

    /** Synchronous command path: the leave/close sequence stops a share before it goes. */
    private fun sendRoomCommandNow(command: Map<String, Any?>) {
        when (state().activeTransport) {
            ActiveTransport.INTERNET -> internet?.roomCommand(command, state().room?.revision) ?: error("Нет интернет-комнаты")
            ActiveTransport.LAN_HOST -> {
                val decoded = RoomCommandWireCodec.decode(command, identity.installationId, System.currentTimeMillis())
                lanHost?.executeLocal(decoded) ?: error("Нет LAN-хоста")
            }
            ActiveTransport.LAN_CLIENT -> {
                val session = lanSession
                if (session != null) session.roomCommand(command, state().room?.revision)
                else {
                    val room = requireNotNull(state().room)
                    val participant = requireNotNull(lanClientParticipantId)
                    lanClient?.roomCommand(room.id, participant, command, room.revision) ?: error("Нет LAN-соединения")
                }
            }
            ActiveTransport.NONE -> error("Нет активной комнаты")
        }
    }

    private fun refreshActiveRoom() {
        when (state().activeTransport) {
            ActiveTransport.INTERNET -> internet?.lastSnapshot?.let { room -> publish { it.copy(room = room, statusText = "Готово") } }
            ActiveTransport.LAN_HOST -> lanHost?.snapshot()?.let { room -> publish { it.copy(room = room, statusText = "Готово") } }
            ActiveTransport.LAN_CLIENT -> lanSession?.snapshot()?.let { room -> publish { it.copy(room = room, statusText = "Готово") } }
            else -> Unit
        }
    }

    private fun newInternetSession(
        roomId: RoomId,
        participantId: String,
        rejoinPassword: String? = null,
        rejoinInviteToken: String? = null,
    ): InternetRoomSession {
        // The session is not reachable from its own constructor, so the status text reads the
        // failure reason through this holder once the session exists.
        val holder = arrayOfNulls<InternetRoomSession>(1)
        return InternetRoomSession(
        endpoints = endpoints,
        identity = identity,
        recoveryStore = recoveryCapsuleStore,
        roomId = roomId,
        participantId = participantId,
        nickname = identity.profile.nickname,
        rejoinPassword = rejoinPassword,
        rejoinInviteToken = rejoinInviteToken,
        listener = RoomWireListener(::handleInternetMessage),
        stateListener = ConnectionStateListener { connection ->
            val reason = holder[0]?.lastFailureReason?.takeIf { it.isNotBlank() }
            val text = when (connection) {
                ConnectionState.CONNECTING -> "Подключаемся…"
                ConnectionState.STARTING_BACKEND -> "Запускаем сервер комнаты…"
                ConnectionState.CONNECTED -> {
                    val current = state()
                    // Automatic recovery must not leave «Переподключение…» on screen forever, and
                    // an error captured while the reconnect loop was negotiating must not survive
                    // the recovery that made it irrelevant.
                    if (current.statusText in STALE_CONNECTION_TEXT ||
                        current.statusText.startsWith("Не удалось подключиться") ||
                        current.error != null
                    ) "Готово" else current.statusText
                }
                ConnectionState.RECONNECTING -> "Переподключение…"
                ConnectionState.FAILED -> if (reason == null) "Не удалось подключиться" else "Не удалось подключиться: $reason"
                ConnectionState.DISCONNECTED -> "Отключено"
            }
            publish { current ->
                current.copy(
                    connectionState = connection,
                    statusText = text,
                    error = if (connection == ConnectionState.CONNECTED) null else current.error,
                )
            }
        },
        ).also { holder[0] = it }
    }

    private fun handleInternetMessage(message: WireMessage) {
        when (message.type) {
            "room_snapshot" -> runCatching { RoomWireCodec.decodeSnapshot(message.payload) }.onSuccess(::publishRoom)
            "room_pending_requests" -> publishPendingRequests(message.payload["requests"])
            "room_join_request" -> message.payload["request"].asObject("request").toPendingUi()?.let { request ->
                publish { state -> if (state.pendingRequests.any { it.requestId == request.requestId }) state else state.copy(pendingRequests = state.pendingRequests + request) }
            }
            "chat_history" -> runCatching { ChatWireCodec.decodeHistoryPayload(message.payload) }.onSuccess { history ->
                publish { it.copy(chatMessages = history) }
            }
            "chat_message" -> runCatching { ChatWireCodec.decodeMessagePayload(message.payload) }.onSuccess { chatMessage ->
                publish { it.copy(chatMessages = appendChatMessage(it.chatMessages, chatMessage)) }
            }
            // §126 (разрез 2): ephemeral — never enters state, only the overlay draws it.
            "reaction" -> {
                val emoji = message.payload["emoji"] as? String
                if (emoji != null) {
                    onReaction?.invoke(message.payload["nickname"] as? String ?: "Участник", emoji)
                }
            }
            "playback_state" -> runCatching { PlaybackWireCodec.decode(message.payload) }.onSuccess { playback ->
                onPlaybackState(playback)
                publish { clearTransientStatus(it.copy(playback = playback)) }
            }
            // §123: screen share state arrives with the room snapshot (publishRoom), not as
            // a standalone message — there is no producer for one.
            "remote_control_local" -> publish { it.copy(remoteControlsLocal = true) }
            "remote_control_local_stopped" -> publish { it.copy(remoteControlsLocal = false) }
            "cursor_position", "mouse_click", "keyboard_input" -> Unit
            "p2p_want", "p2p_offer", "p2p_answer", "p2p_candidate", "p2p_closed" -> {
                val from = message.payload["fromInstallationId"] as? String
                if (from != null) p2pSignalHandler?.onSignal(message.type, from, message.payload)
            }
            "room_removed" -> publishError("Вы были удалены из комнаты")
            "error" -> {
                // While the reconnect loop is negotiating the session on a fresh socket the
                // backend's answers (INSTALLATION_ALREADY_JOINED, NOT_RECONNECTING, …) are
                // internal retry signals the session classifies itself. Publishing them replaced
                // «Переподключение…» with a raw English string (device test 2026-11-30).
                if (state().connectionState != ConnectionState.RECONNECTING) {
                    publishError(userFacingError(
                        message.payload["code"] as? String,
                        message.payload["message"] as? String,
                    ))
                }
            }
        }
    }

    private fun handleLanMessage(message: Map<String, Any?>) {
        when (message.string("type")) {
            "room_snapshot" -> runCatching { RoomWireCodec.decodeSnapshot(message["payload"].asObject("payload")) }.onSuccess(::publishRoom)
            "room_pending_requests" -> publishPendingRequests(message["payload"].asObject("payload")["requests"])
            "room_host_material" -> runCatching {
                LanAdmissionWireCodec.decode(message["payload"].asObject("payload")["admissionSecrets"].asObject("admissionSecrets"))
            }.onSuccess { lanAdmissionSecrets = it }
            "room_join_request" -> message["payload"].asObject("payload")["request"].asObject("request").toPendingUi()?.let { request ->
                publish { state -> if (state.pendingRequests.any { it.requestId == request.requestId }) state else state.copy(pendingRequests = state.pendingRequests + request) }
            }
            "chat_history" -> runCatching { ChatWireCodec.decodeHistoryPayload(message["payload"].asObject("payload")) }.onSuccess { history ->
                publish { it.copy(chatMessages = history) }
            }
            "chat_message" -> runCatching { ChatWireCodec.decodeMessagePayload(message["payload"].asObject("payload")) }.onSuccess { chatMessage ->
                publish { it.copy(chatMessages = appendChatMessage(it.chatMessages, chatMessage)) }
            }
            // §126 (разрез 2): same ephemeral path over the LAN wire (host echo included).
            "reaction" -> {
                val payload = message["payload"].asObject("payload")
                val emoji = payload["emoji"] as? String
                if (emoji != null) {
                    onReaction?.invoke((payload["nickname"] as? String) ?: "Участник", emoji)
                }
            }
            "playback_state" -> runCatching { PlaybackWireCodec.decode(message["payload"].asObject("payload")) }.onSuccess { playback ->
                publish { clearTransientStatus(it.copy(playback = playback)) }
            }
            // §123: LAN screen-share state also arrives with the room snapshot.
            "remote_control_local" -> publish { it.copy(remoteControlsLocal = true) }
            "remote_control_local_stopped" -> publish { it.copy(remoteControlsLocal = false) }
            "cursor_position", "mouse_click", "keyboard_input" -> Unit
            "room_removed" -> publishError("Вы были удалены из комнаты")
        }
    }

    private fun waitForLanApproval(discovered: DiscoveredLanRoom, participantId: ParticipantId, client: LanRoomClient) {
        worker.execute {
            runCatching {
                while (true) {
                    client.awaitMessage("room_join_rejected", 250)?.let { rejected ->
                        val reason = rejected["payload"].asObject("payload")["reason"] as? String ?: "REJECTED"
                        error("Вход отклонён: $reason")
                    }
                    client.awaitMessage("room_joined", 250)?.let {
                        val snapshot = client.decodeSnapshot(requireNotNull(client.awaitMessage("room_snapshot", 5_000)))
                        adoptLanSession(discovered, participantId, client, snapshot)
                        return@runCatching
                    }
                }
            }.onFailure { publishError(userFacingError(it)) }
        }
    }

    private fun adoptLanSession(discovered: DiscoveredLanRoom, participantId: ParticipantId, rawClient: LanRoomClient, snapshot: RoomState) {
        val session = LanRoomSession(
            initialRoom = discovered,
            identity = identity,
            participantId = participantId,
            nickname = identity.profile.nickname,
            initialSnapshot = snapshot,
            initialAdmissionSecrets = lanAdmissionSecrets,
            wireListener = LanRoomWireListener(::handleLanMessage),
            stateListener = LanRoomStateListener(::publishRoom),
            admissionListener = LanAdmissionRequestListener { request ->
                publish { current ->
                    val ui = request.toUi()
                    if (current.pendingRequests.any { it.requestId == ui.requestId }) current
                    else current.copy(pendingRequests = current.pendingRequests + ui)
                }
            },
            connectionListener = ConnectionStateListener { connection ->
                val text = when (connection) {
                    ConnectionState.CONNECTING -> "Подключаемся по локальной сети…"
                    ConnectionState.CONNECTED -> if (sessionOrNullTransportHost()) "Локальная комната восстановлена" else "Подключено по локальной сети"
                    ConnectionState.RECONNECTING -> "Переподключение локальной комнаты…"
                    ConnectionState.FAILED -> "Не удалось восстановить локальную комнату"
                    ConnectionState.DISCONNECTED -> "Отключено"
                    ConnectionState.STARTING_BACKEND -> "Подключаемся…"
                }
                publish { it.copy(connectionState = connection, statusText = text) }
            },
        )
        lanSession = session
        val adopted = session.adoptConnectedClient(rawClient, snapshot)
        if (lanClient === rawClient) lanClient = null
        publish { state -> state.copy(
            activeTransport = ActiveTransport.LAN_CLIENT,
            connectionState = session.connectionState,
            room = adopted,
            awaitingApproval = false,
            statusText = if (session.connectionState == ConnectionState.RECONNECTING)
                "Переподключение локальной комнаты…" else "Подключено по локальной сети",
            error = null,
        ) }
        refreshPendingIfAdmin(adopted)
    }

    private fun sessionOrNullTransportHost(): Boolean = lanSession?.isTransportHost == true

    private fun publishRoom(room: RoomState) {
        val isAdmin = room.primaryOwnerInstallationId == identity.installationId || room.temporaryOwnerInstallationId == identity.installationId
        publish { current -> current.copy(
            room = room,
            pendingRequests = if (isAdmin) current.pendingRequests else emptyList(),
        ) }
        refreshPendingIfAdmin(room)
        // The snapshot is the single source of truth for §123: every mutation and every
        // join/resume re-runs the screen-share attach/detach decision (and publishes the
        // derived screenShareActive flag). §66 rides the same rule for the audio share.
        onRoomScreenShareChanged(room)
        onRoomAudioShareChanged(room)
        // §124: a stream that left the snapshot can no longer be watched — drop exactly
        // those subscriptions (nobody is ever watched INTO the room from here).
        onRoomStreamsChanged(room)
    }

    private fun publishPlayback(playback: PlaybackState?) {
        if (playback != null) publish { clearTransientStatus(it.copy(playback = playback)) }
    }

    /**
     * Playback commands are fire-and-forget on the wire; the authoritative playback_state
     * arrives asynchronously. Once it does, drop the transient "Запускаем источник…"/
     * "Отправляем команду…" status so the UI does not look stuck.
     */
    private fun clearTransientStatus(state: ClientUiState): ClientUiState {
        val transient = state.statusText == "Запускаем источник…" ||
            state.statusText == "Отправляем команду…" ||
            state.statusText == "Останавливаем…"
        return if (transient) state.copy(statusText = "Готово") else state
    }

    private fun refreshPendingIfAdmin(room: RoomState) {
        val isAdmin = room.primaryOwnerInstallationId == identity.installationId || room.temporaryOwnerInstallationId == identity.installationId
        if (!isAdmin) {
            lastPendingRefreshRevision = -1L
            return
        }
        if (room.revision == lastPendingRefreshRevision) return
        lastPendingRefreshRevision = room.revision
        runCatching {
            when (state().activeTransport) {
                ActiveTransport.INTERNET -> internet?.requestPendingAdmissions()
                ActiveTransport.LAN_HOST -> publish { it.copy(pendingRequests = lanHost?.pendingAdmissionRequests().orEmpty().map(AdmissionCandidate::toUi)) }
                ActiveTransport.LAN_CLIENT -> lanSession?.requestPendingAdmissions()
                ActiveTransport.NONE -> Unit
            }
        }.onFailure { lastPendingRefreshRevision = -1L }
    }

    private fun publishPendingRequests(raw: Any?) {
        val requests = (raw as? List<*>)
            .orEmpty()
            .mapNotNull { (it as? Map<*, *>)?.entries?.associate { entry -> entry.key.toString() to entry.value }?.toPendingUi() }
        publish { it.copy(pendingRequests = requests) }
    }

    private fun visibleLanRooms(): List<DiscoveredLanRoom> = synchronized(localLock) {
        purgeExpiredLanRooms()
        localRooms.values
            .filter { it.advertisement.visibility == RoomVisibility.VISIBLE }
            .sortedBy { it.advertisement.name.lowercase() }
    }

    private fun purgeExpiredLanRooms() {
        val cutoff = System.currentTimeMillis() - LAN_ROOM_TTL_MS
        localRooms.entries.removeIf { it.value.lastSeenAtMs < cutoff }
    }

    private fun leaveCurrentInternal() {
        // §123: end our own screen share ourselves — the room must not keep announcing a
        // share nobody produces while the participant-left cleanup catches up (or never
        // arrives because the connection died with us).
        runCatching { stopScreenShare() }
        shutdownLocalMedia()
        runCatching { internet?.leave() }
        runCatching { lanSession?.leave() }
        runCatching { lanClient?.close() }
        runCatching {
            val host = lanHost
            if (host != null) {
                host.snapshot().participants.values.firstOrNull { it.installationId == identity.installationId }?.let { participant ->
                    host.executeLocal(RoomCommand.Leave(participant.id, System.currentTimeMillis()))
                }
            }
        }
        runCatching { lanAdvertiser?.close() }
        runCatching { lanHost?.close() }
        internet = null
        lanSession = null
        lanClient = null
        lanClientParticipantId = null
        lanAdmissionSecrets = RoomAdmissionSecrets()
        lastPendingRefreshRevision = -1L
        lanAdvertiser = null
        lanHost = null
        publish { it.copy(chatMessages = emptyList(), pendingRequests = emptyList()) }
    }

    private fun runAsync(status: String, keepRoom: Boolean = false, action: () -> Unit) {
        publish { current -> current.copy(statusText = status, error = null, room = if (keepRoom) current.room else current.room) }
        worker.execute { runCatching(action).onFailure { publishError(userFacingError(it)) } }
    }

    private fun publishError(message: String) = publish { it.copy(error = message, statusText = message, awaitingApproval = false) }

    /**
     * Rule violations carry their wire `code`, which is what maps to a human message — falling
     * back to the raw (English) exception text would leak server strings back into the status line.
     */
    private fun userFacingError(failure: Throwable): String =
        userFacingError((failure as? PlaybackRuleViolation)?.code, failure.message)

    private fun publish(transform: (ClientUiState) -> ClientUiState) {
        val next = stateRef.updateAndGet(transform)
        listeners.forEach { runCatching { it.onState(next) } }
    }

    override fun close() {
        leaveCurrentInternal()
        shutdownLocalMedia()
        browser?.close()
        browser = null
        pageScheduler.shutdownNow()
        worker.shutdownNow()
        worker.awaitTermination(1, TimeUnit.SECONDS)
    }
}

private fun AdmissionCandidate.toUi() = PendingJoinRequestUi(requestId, participantId.value, installationId.value, nickname, requestedAtMs)

/** Transient connection statuses that must not survive an automatic reconnect. */
/** One DataChannel message never carries more than this (Chromium's cap is 256 KB). */
private const val MAX_P2P_WINDOW_BYTES = 128L * 1024

/** Direct channels of the player page: playback media (§121/§122) and screen share (§123). */
const val P2P_CHANNEL_MEDIA = Protocol.P2P_CHANNEL_MEDIA
const val P2P_CHANNEL_SCREEN = Protocol.P2P_CHANNEL_SCREEN
const val P2P_CHANNEL_AUDIO = Protocol.P2P_CHANNEL_AUDIO
/** §124: prefix of a multi-view stream's DYNAMIC channel — `src:<sourceId>`. */
const val P2P_CHANNEL_STREAM_PREFIX = Protocol.P2P_CHANNEL_STREAM_PREFIX

/** §122: control strings of the frame stream, sent verbatim over the direct channel. */
private const val PAGE_ON_JSON = """{"t":"page_on"}"""
private const val PAGE_OFF_JSON = """{"t":"page_off"}"""

/** §41 (разрез 7): our class for one watched stream — wire priorities 1|2|3. */
private fun pagePriorityJson(priority: Int) = """{"t":"page_priority","p":${priority.coerceIn(1, 3)}}"""

/** One screen-share stop goes out at most this often — several callers ask for the same one. */
private const val STOP_SHARE_DEDUPE_MS = 3_000L

/** What `page_meta` announces until the capture reports its real size (plan slice 2). */
private const val DEFAULT_PAGE_STREAM_WIDTH = 1280
private const val DEFAULT_PAGE_STREAM_HEIGHT = 720

/** Spec §56: viewer media cache lives under the app data directory and dies with the room. */
private const val MEDIA_CACHE_DIR = "media-cache"

private val STALE_CONNECTION_TEXT = setOf(
    "Подключаемся…",
    "Запускаем сервер комнаты…",
    "Переподключение…",
    "Отключено",
    "Обновляем подключение…",
    "Не удалось подключиться",
)

private val SERVER_ERROR_CODE = Regex("^[A-Z][A-Z0-9_]*$")

/**
 * Backend errors travel the wire as English `code`/`message` pairs (and Kotlin core throws the
 * same English strings). The status line is user-facing, so known codes get a human Russian
 * message, a Russian detail passes through untouched, and anything else degrades to a neutral
 * sentence that still names the code for support instead of leaking an English server string.
 */
private fun userFacingError(code: String?, detail: String?): String {
    if (code != null) SERVER_ERROR_TEXTS[code]?.let { return it }
    if (!detail.isNullOrBlank() && detail.any { it in '\u0400'..'\u04FF' }) return detail
    return if (code.isNullOrBlank()) "Не удалось выполнить действие" else "Не удалось выполнить действие ($code)"
}

/** Same as [userFacingError], for a raw `"CODE: message"` exception text. */
private fun userFacingError(raw: String?): String {
    if (raw.isNullOrBlank()) return "Не удалось выполнить действие"
    val separator = raw.indexOf(':')
    val code = if (separator > 0) raw.substring(0, separator).trim().takeIf { SERVER_ERROR_CODE.matches(it) } else null
    return userFacingError(code, if (code == null) raw else raw.substring(separator + 1).trim())
}

private val SERVER_ERROR_TEXTS = mapOf(
    // Room lifecycle and admission.
    "ROOM_NOT_FOUND" to "Комната не найдена",
    "ROOM_EXPIRED" to "Комната устарела — её нужно создать заново",
    "ROOM_DESTROYED" to "Комната закрыта",
    "ROOM_EXISTS" to "Комната уже существует",
    "BANNED" to "Вы заблокированы в этой комнате",
    "PASSWORD_REQUIRED" to "Комната под паролем — введите пароль",
    "BAD_PASSWORD" to "Неверный пароль",
    "BAD_PASSWORD_VALUE" to "Некорректный пароль",
    "ROOM_CLOSED" to "Закрытая комната — нужен код приглашения",
    "INVALID_INVITE" to "Недействительное приглашение",
    "NOT_IN_ROOM" to "Вы не в этой комнате",
    "NOT_RECONNECTING" to "Соединение уже восстановлено",
    "PARTICIPANT_NOT_FOUND" to "Участник не найден",
    "PARTICIPANT_ID_USED" to "Идентификатор участника уже занят",
    "IDENTITY_MISMATCH" to "Участник принадлежит другому устройству",
    "INSTALLATION_ALREADY_JOINED" to "Комната уже открыта с этого устройства",
    "ADMISSION_ALREADY_PENDING" to "Запрос на вход уже отправлен",
    "ADMISSION_NOT_FOUND" to "Запрос на вход не найден",
    "APPLICANT_DISCONNECTED" to "Заявитель отключился",
    "ADMIN_REQUIRED" to "Нужны права администратора",
    "ROOM_SETTINGS_PERMISSION_REQUIRED" to "Нет прав менять настройки комнаты",
    "PRIMARY_OWNER_REQUIRED" to "Только владелец комнаты может это сделать",
    "CANNOT_BAN_PRIMARY_OWNER" to "Нельзя заблокировать основного владельца",
    "BAD_PERMISSION" to "Неизвестное право",
    "BAD_ROOM_NAME" to "Некорректное название комнаты",
    "BAD_ROOM_SETTING" to "Некорректная настройка комнаты",
    "BAD_COMMAND" to "Некорректная команда",
    "BAD_REQUEST" to "Некорректный запрос",
    "UNSUPPORTED_ROOM_COMMAND" to "Команда не поддерживается этой версией",
    "UNSUPPORTED_MESSAGE" to "Сообщение не поддерживается этой версией",
    "REVISION_CONFLICT" to "Комната изменилась — нажмите «Обновить»",
    "RECOVERY_CAPSULE_EXPIRED" to "Данные восстановления устарели — войдите в комнату заново",
    "RECOVERY_ROOM_MISMATCH" to "Данные восстановления относятся к другой комнате",
    "INVALID_RECOVERY_CAPSULE" to "Данные восстановления невалидны — войдите в комнату заново",
    // Chat.
    "CHAT_REQUIRED" to "В этой комнате чат отключён",
    "SEND_IMAGES_REQUIRED" to "Отправка изображений отключена",
    "CHAT_TEXT_INVALID" to "Сообщение должно быть 1–2000 символов",
    "CHAT_IMAGE_INVALID" to "Нужна ссылка на изображение: http(s) или data:image",
    "CHAT_IMAGE_TOO_LARGE" to "Изображение больше 180 КБ",
    // Playback.
    "SOURCE_REQUIRED" to "Нет активного источника",
    "SOURCE_OWNER_REQUIRED" to "Управлять источником может только его владелец",
    "SOURCE_BUSY" to "Источник уже ведёт другой участник",
    "PLAYBACK_QUEUE_FULL" to "Очередь заполнена",
    "PLAYBACK_QUEUE_EMPTY" to "Очередь пуста",
    "QUEUE_ITEM_REQUIRED" to "Элемент очереди не найден",
    "PLAYBACK_SUGGESTIONS_FULL" to "Слишком много предложений",
    "SUGGESTION_REQUIRED" to "Предложение не найдено",
    "SUGGESTION_ACTION_INVALID" to "Неизвестное действие над предложением",
    "PLAYBACK_URL_INVALID" to "Некорректная ссылка на видео",
    "PLAYBACK_TITLE_INVALID" to "Слишком длинное название видео",
    "PLAYBACK_RATE_INVALID" to "Скорость вне допустимого диапазона",
    "PLAYBACK_POSITION_INVALID" to "Некорректная позиция воспроизведения",
    "PLAYBACK_ACTION_INVALID" to "Некорректная команда плеера",
    // §124 multi-view streams (map lives in the room snapshot).
    "STREAM_REQUIRED" to "Поток не найден",
    "PLAYBACK_STREAMS_FULL" to "Слишком много потоков в комнате",
    // Permission gates are named `<PERMISSION>_REQUIRED`.
    "SERVICE_VIDEO_REQUIRED" to "Нет прав запускать видео",
    "ADD_TO_QUEUE_REQUIRED" to "Нет прав добавлять в очередь",
    "SUGGEST_CONTENT_REQUIRED" to "Нет прав предлагать видео",
    "CHANGE_ROOM_SETTINGS_REQUIRED" to "Нет прав менять настройки комнаты",
    "SCREEN_SHARE_REQUIRED" to "Нет прав показывать экран",
    "SCREEN_SHARE_ACTIVE" to "Уже кто-то показывает экран",
    "NOT_ACTIVE_SCREEN_SHARER" to "Этот экран показывает другой участник",
    "SHARE_APPLICATION_REQUIRED" to "Нет прав показывать приложение",
    "SHARE_REGION_REQUIRED" to "Нет прав показывать область экрана",
    "REACTIONS_REQUIRED" to "Реакции отключены",
    "REACTIONS_RATE" to "Слишком часто — секунду перерыв",
    "REACTIONS_INVALID" to "Недопустимая реакция",
    "SOUNDBOARD_REQUIRED" to "Звуковой набор отключён",
    "MICROPHONE_REQUIRED" to "Нет прав включать микрофон",
    // Transport / identity handshake.
    "AUTH_FAILED" to "Не удалось подтвердить устройство",
    "AUTH_PROOF_REQUIRED" to "Не удалось подтвердить устройство",
    "AUTH_CHALLENGE_EXPIRED" to "Подтверждение устройства устарело — повторите вход",
    "BAD_IDENTITY" to "Не удалось подтвердить устройство",
    "BAD_IDENTITY_KEY" to "Не удалось подтвердить устройство",
    "IDENTITY_ID_MISMATCH" to "Не удалось подтвердить устройство",
    "HELLO_REQUIRED" to "Ошибка протокола с сервером",
    "PROTOCOL_ERROR" to "Ошибка протокола с сервером",
    "BAD_JSON" to "Ошибка протокола с сервером",
)

private fun appendChatMessage(current: List<ChatMessage>, message: ChatMessage): List<ChatMessage> {
    if (current.any { it.id == message.id }) return current
    val merged = (current + message).sortedBy { it.atMs }
    return if (merged.size > 200) merged.takeLast(200) else merged
}

private fun Map<String, Any?>.toPendingUi(): PendingJoinRequestUi? = runCatching {
    PendingJoinRequestUi(
        requestId = this["requestId"] as String,
        participantId = this["participantId"] as String,
        installationId = this["installationId"] as String,
        nickname = this["nickname"] as String,
        requestedAtMs = (this["requestedAtMs"] as Number).toLong(),
    )
}.getOrNull()
