package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.network.*
import app.pupu.watch.core.network.lan.*
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.rights.PermissionPolicy
import app.pupu.watch.core.room.*
import app.pupu.watch.core.storage.FileIdentityStore
import java.io.File
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

fun interface ClientStateListener { fun onState(state: ClientUiState) }

enum class ActiveTransport { NONE, INTERNET, LAN_HOST, LAN_CLIENT }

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
    val error: String? = null,
)

/** Platform-neutral stage-1 application controller used by Windows and later Android UI. */
class RoomClientController(
    dataDirectory: File,
    private val endpoints: BackendEndpoints,
    private val identityService: IdentityService = IdentityService(),
) : AutoCloseable {
    private val identityStore = FileIdentityStore(File(dataDirectory, "identity.properties"))
    private val preferencesStore = FileClientPreferencesStore(File(dataDirectory, "preferences.properties"))
    @Volatile var identity: LocalIdentity = identityStore.load() ?: identityService.createInstallation(GuestProfile("Гость")).also(identityStore::save)
        private set
    @Volatile private var newRoomTemplate: NewRoomTemplate = preferencesStore.load()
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
            val session = newInternetSession(roomId, participantId)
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
            val session = newInternetSession(parsed.roomId, participantId)
            internet = session
            when (val outcome = session.beginEntry(
                InternetRoomEntry.JOIN,
                joinOptions = InternetRoomJoinOptions(password, inviteTokenOverride ?: parsed.inviteToken),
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
                            }
                            .onFailure { error -> publishError(error.message ?: "Вход отклонён") }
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
            Thread.sleep(50)
            refreshActiveRoom()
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

    private fun newInternetSession(roomId: RoomId, participantId: String): InternetRoomSession = InternetRoomSession(
        endpoints = endpoints,
        identity = identity,
        roomId = roomId,
        participantId = participantId,
        nickname = identity.profile.nickname,
        listener = RoomWireListener(::handleInternetMessage),
        stateListener = ConnectionStateListener { connection ->
            val text = when (connection) {
                ConnectionState.CONNECTING -> "Подключаемся…"
                ConnectionState.STARTING_BACKEND -> "Запускаем сервер комнаты…"
                ConnectionState.CONNECTED -> state().statusText
                ConnectionState.RECONNECTING -> "Переподключение…"
                ConnectionState.FAILED -> "Не удалось подключиться"
                ConnectionState.DISCONNECTED -> "Отключено"
            }
            publish { it.copy(connectionState = connection, statusText = text) }
        },
    )

    private fun handleInternetMessage(message: WireMessage) {
        when (message.type) {
            "room_snapshot" -> runCatching { RoomWireCodec.decodeSnapshot(message.payload) }.onSuccess(::publishRoom)
            "room_pending_requests" -> publishPendingRequests(message.payload["requests"])
            "room_join_request" -> message.payload["request"].asObject("request").toPendingUi()?.let { request ->
                publish { state -> if (state.pendingRequests.any { it.requestId == request.requestId }) state else state.copy(pendingRequests = state.pendingRequests + request) }
            }
            "room_removed" -> publishError("Вы были удалены из комнаты")
            "error" -> {
                val detail = message.payload["message"] as? String
                if (!detail.isNullOrBlank()) publishError(detail)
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
            }.onFailure { publishError(it.message ?: "Не удалось войти") }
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
        publish { current -> current.copy(room = room, pendingRequests = if (isAdmin) current.pendingRequests else emptyList()) }
        refreshPendingIfAdmin(room)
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
    }

    private fun runAsync(status: String, keepRoom: Boolean = false, action: () -> Unit) {
        publish { current -> current.copy(statusText = status, error = null, room = if (keepRoom) current.room else current.room) }
        worker.execute { runCatching(action).onFailure { publishError(it.message ?: it::class.simpleName ?: "Ошибка") } }
    }

    private fun publishError(message: String) = publish { it.copy(error = message, statusText = message, awaitingApproval = false) }

    private fun publish(transform: (ClientUiState) -> ClientUiState) {
        val next = stateRef.updateAndGet(transform)
        listeners.forEach { runCatching { it.onState(next) } }
    }

    override fun close() {
        leaveCurrentInternal()
        browser?.close()
        browser = null
        worker.shutdownNow()
        worker.awaitTermination(1, TimeUnit.SECONDS)
    }
}

private fun AdmissionCandidate.toUi() = PendingJoinRequestUi(requestId, participantId.value, installationId.value, nickname, requestedAtMs)

private fun Map<String, Any?>.toPendingUi(): PendingJoinRequestUi? = runCatching {
    PendingJoinRequestUi(
        requestId = this["requestId"] as String,
        participantId = this["participantId"] as String,
        installationId = this["installationId"] as String,
        nickname = this["nickname"] as String,
        requestedAtMs = (this["requestedAtMs"] as Number).toLong(),
    )
}.getOrNull()
