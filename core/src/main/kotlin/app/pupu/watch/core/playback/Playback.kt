package app.pupu.watch.core.playback

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.network.WireFormatException
import app.pupu.watch.core.network.array
import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.long
import app.pupu.watch.core.network.obj
import app.pupu.watch.core.network.optionalLong
import app.pupu.watch.core.network.optionalString
import app.pupu.watch.core.network.string
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.source.SourceState
import java.util.UUID

data class PlaybackQueueItem(
    val id: String,
    val url: String,
    val title: String?,
    val addedByInstallationId: InstallationId,
    val addedAtMs: Long,
)

data class PlaybackSuggestion(
    val id: String,
    val url: String,
    val title: String?,
    val authorInstallationId: InstallationId,
    val authorNickname: String,
    val atMs: Long,
)

/**
 * Marker for a source that is a video file shared by its owner's device (master-spec §121).
 * The room never receives file bytes: `url` points at the owner's own `LocalMediaServer`
 * (`http://…/pupu-file/<token>`) in a LAN room, and viewers read it straight from the owner.
 */
data class LocalFileShare(
    val fileId: String,
    val name: String,
    val sizeBytes: Long,
    val mime: String,
)

/**
 * How a source is shown to viewers (master-spec §122): played as media, or rendered as a page
 * whose frames the owner streams over the direct channel. Absent on the wire means [MEDIA], so
 * clients built before `web-source-v1` keep playing everything as media.
 */
enum class PlaybackRender { MEDIA, PAGE }

data class PlaybackSource(
    val id: SourceId,
    val url: String,
    val title: String?,
    val ownerInstallationId: InstallationId,
    val ownerNickname: String,
    val state: SourceState,
    val playing: Boolean,
    val positionMs: Long,
    val anchorAtMs: Long,
    val rate: Double,
    val startedAtMs: Long,
    val localFile: LocalFileShare? = null,
    val render: PlaybackRender = PlaybackRender.MEDIA,
)

data class PlaybackState(
    val source: PlaybackSource?,
    val queue: List<PlaybackQueueItem>,
    val suggestions: List<PlaybackSuggestion>,
    val serverTimeMs: Long,
)

class PlaybackRuleViolation(val code: String, message: String) : IllegalArgumentException(message)

object PlaybackLimits {
    const val MAX_URL_LENGTH = 2_048
    const val MAX_TITLE_LENGTH = 200
    const val MAX_QUEUE_ITEMS = 100
    const val MAX_SUGGESTIONS = 50
    const val MIN_RATE = 0.25
    const val MAX_RATE = 4.0
    const val MAX_LOCAL_FILE_ID = 200
    const val MAX_LOCAL_FILE_MIME = 100
    /** §124 multi-view: concurrent secondary streams one room may hold (backend mirrors). */
    const val MAX_PLAYBACK_STREAMS = 16
}

enum class PlaybackProvider { DIRECT, YOUTUBE, RUTUBE, VK }

data class PlaybackVideoRef(
    val provider: PlaybackProvider,
    val id: String,
    val ownerId: String? = null,
)

object PlaybackProviders {
    fun detect(url: String?): PlaybackProvider {
        val host = hostOf(url) ?: return PlaybackProvider.DIRECT
        return when {
            host == "youtu.be" || host.endsWith(".youtu.be") -> PlaybackProvider.YOUTUBE
            host == "youtube.com" || host.endsWith(".youtube.com") -> PlaybackProvider.YOUTUBE
            host == "rutube.ru" || host.endsWith(".rutube.ru") -> PlaybackProvider.RUTUBE
            host == "vk.com" || host.endsWith(".vk.com") -> PlaybackProvider.VK
            host == "vkvideo.ru" || host.endsWith(".vkvideo.ru") -> PlaybackProvider.VK
            else -> PlaybackProvider.DIRECT
        }
    }

    fun videoRef(url: String?): PlaybackVideoRef? {
        val provider = detect(url)
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
        val path = uri.path.orEmpty()
        return when (provider) {
            PlaybackProvider.YOUTUBE -> {
                val host = uri.host?.lowercase().orEmpty()
                val id = when {
                    host == "youtu.be" || host.endsWith(".youtu.be") -> path.trim('/').substringBefore('/').ifEmpty { null }
                    uri.path == "/watch" -> queryParam(uri, "v")
                    path.startsWith("/shorts/") -> path.removePrefix("/shorts/").substringBefore('/').ifEmpty { null }
                    path.startsWith("/embed/") -> path.removePrefix("/embed/").substringBefore('/').ifEmpty { null }
                    path.startsWith("/live/") -> path.removePrefix("/live/").substringBefore('/').ifEmpty { null }
                    else -> null
                } ?: return null
                PlaybackVideoRef(provider, id)
            }
            PlaybackProvider.RUTUBE -> {
                val id = when {
                    // /video/private/{id}/ — приватные ролики; иначе из URL вырезалось слово "private"
                    path.startsWith("/video/private/") -> path.removePrefix("/video/private/").substringBefore('/').ifEmpty { null }
                    path.startsWith("/video/embed/") -> path.removePrefix("/video/embed/").substringBefore('/').ifEmpty { null }
                    path.startsWith("/video/") -> path.removePrefix("/video/").substringBefore('/').ifEmpty { null }
                    path.startsWith("/embed/") -> path.removePrefix("/embed/").substringBefore('/').ifEmpty { null }
                    path.startsWith("/play/embed/") -> path.removePrefix("/play/embed/").substringBefore('/').ifEmpty { null }
                    path.startsWith("/play/") -> path.removePrefix("/play/").substringBefore('/').ifEmpty { null }
                    else -> null
                }?.takeIf { candidate -> candidate !in setOf("private", "embed") } ?: return null
                PlaybackVideoRef(provider, id)
            }
            PlaybackProvider.VK -> {
                val direct = Regex("video(-?\\d+)_(\\d+)").find(path)
                if (direct != null) {
                    return PlaybackVideoRef(provider, id = direct.groupValues[2], ownerId = direct.groupValues[1])
                }
                val oid = queryParam(uri, "oid")
                val id = queryParam(uri, "id")
                if (oid != null && id != null) PlaybackVideoRef(provider, id = id, ownerId = oid) else null
            }
            PlaybackProvider.DIRECT -> null
        }
    }

    /** Canonical embed page for providers that need a browser player; null when not applicable. */
    fun embedUrl(url: String?): String? {
        val ref = videoRef(url) ?: return null
        return when (ref.provider) {
            PlaybackProvider.RUTUBE -> "https://rutube.ru/play/embed/${ref.id}"
            PlaybackProvider.VK -> "https://vk.com/video_ext.php?oid=${ref.ownerId}&id=${ref.id}"
            else -> null
        }
    }

    /**
     * Playback URL for DIRECT (native player) sources: rewrites well-known share links into
     * streams the native players can open, and passes everything else through unchanged.
     * Google Drive: /file/d/{id}/view, /open?id={id} → drive.usercontent.google.com/download
     * with confirm=t, which skips the "can't scan for viruses" interstitial HTML for large
     * files and streams the bytes directly (drive.google.com/uc would return the HTML page).
     */
    fun directUrl(url: String?): String? {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val host = hostOf(trimmed) ?: return trimmed
        if (host == "drive.google.com" || host.endsWith(".drive.google.com") ||
            host == "drive.usercontent.google.com" || host.endsWith(".drive.usercontent.google.com")
        ) {
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return trimmed
            val path = uri.path.orEmpty()
            val id = when {
                path.startsWith("/file/d/") -> path.removePrefix("/file/d/").substringBefore('/').ifEmpty { null }
                path == "/open" || path == "/uc" || path == "/download" -> queryParam(uri, "id")
                else -> null
            }
            if (!id.isNullOrBlank()) return "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"
        }
        return trimmed
    }

    private fun queryParam(uri: java.net.URI, name: String): String? {
        val query = uri.query ?: return null
        return query.split('&')
            .mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val key = runCatching { java.net.URLDecoder.decode(part.substring(0, idx), "UTF-8") }.getOrDefault(part.substring(0, idx))
                if (key != name) return@mapNotNull null
                runCatching { java.net.URLDecoder.decode(part.substring(idx + 1), "UTF-8") }.getOrDefault(part.substring(idx + 1))
            }
            .firstOrNull()
    }

    private fun hostOf(url: String?): String? {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching { java.net.URI(trimmed).host?.lowercase() }.getOrNull()
    }
}

object PlaybackRules {
    fun requirePermission(room: RoomState, installationId: InstallationId, permission: Permission) {
        val isOwner = installationId == room.primaryOwnerInstallationId || installationId == room.temporaryOwnerInstallationId
        if (isOwner) return
        if (!room.permissions.isAllowed(installationId, permission)) {
            throw PlaybackRuleViolation("${permission.name}_REQUIRED", "${permission.name} permission required")
        }
    }

    fun validateUrl(url: String?): String {
        val normalized = url?.trim().orEmpty()
        if (normalized.isEmpty() || normalized.length > PlaybackLimits.MAX_URL_LENGTH) {
            throw PlaybackRuleViolation("PLAYBACK_URL_INVALID", "Playback URL must be 1..${PlaybackLimits.MAX_URL_LENGTH} characters")
        }
        if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(normalized)) {
            throw PlaybackRuleViolation("PLAYBACK_URL_INVALID", "Playback URL must be http(s)")
        }
        return normalized
    }

    fun validateTitle(title: String?): String? {
        val normalized = title?.trim().orEmpty()
        if (normalized.isEmpty()) return null
        if (normalized.length > PlaybackLimits.MAX_TITLE_LENGTH) {
            throw PlaybackRuleViolation("PLAYBACK_TITLE_INVALID", "Title must be at most ${PlaybackLimits.MAX_TITLE_LENGTH} characters")
        }
        return normalized
    }

    /**
     * A `/pupu-file/` URL only exists because some participant is serving their own file (§121).
     * Publishing it without its descriptor would hide the real owner from §57, which closes the
     * source exactly when that owner leaves the room.
     */
    fun requireLocalFileDescriptor(url: String, localFile: LocalFileShare?) {
        if (isLocalFileUrl(url) && localFile == null) {
            throw PlaybackRuleViolation("PLAYBACK_LOCAL_FILE_REQUIRED", "Local file URL must carry its descriptor")
        }
    }

    /** Queue items and suggestions cannot carry a descriptor, so they cannot carry such a URL. */
    fun rejectLocalFileUrl(url: String) {
        if (isLocalFileUrl(url)) {
            throw PlaybackRuleViolation("PLAYBACK_LOCAL_FILE_QUEUE", "A shared local file cannot be queued or suggested")
        }
    }

    fun validateLocalFile(share: LocalFileShare?): LocalFileShare? {
        if (share == null) return null
        val fileId = share.fileId.trim()
        val name = share.name.trim()
        val mime = share.mime.trim().lowercase()
        if (fileId.isEmpty() || fileId.length > PlaybackLimits.MAX_LOCAL_FILE_ID) {
            throw PlaybackRuleViolation("PLAYBACK_LOCAL_FILE_INVALID", "Local file id must be 1..${PlaybackLimits.MAX_LOCAL_FILE_ID} characters")
        }
        if (name.isEmpty() || name.length > PlaybackLimits.MAX_TITLE_LENGTH) {
            throw PlaybackRuleViolation("PLAYBACK_LOCAL_FILE_INVALID", "Local file name must be 1..${PlaybackLimits.MAX_TITLE_LENGTH} characters")
        }
        if (share.sizeBytes < 0) {
            throw PlaybackRuleViolation("PLAYBACK_LOCAL_FILE_INVALID", "Local file size must be >= 0")
        }
        if (mime.isEmpty() || mime.length > PlaybackLimits.MAX_LOCAL_FILE_MIME || !Regex("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$").matches(mime)) {
            throw PlaybackRuleViolation("PLAYBACK_LOCAL_FILE_INVALID", "Local file mime must be a type/subtype pair")
        }
        return share.copy(fileId = fileId, name = name, mime = mime)
    }

    fun validateRender(value: Any?): PlaybackRender {
        if (value == null) return PlaybackRender.MEDIA
        val text = (value as? String)?.trim()?.uppercase()
        if (text == null || text.isEmpty()) {
            throw PlaybackRuleViolation("PLAYBACK_RENDER_INVALID", "Render mode must be MEDIA or PAGE")
        }
        return try {
            PlaybackRender.valueOf(text)
        } catch (_: IllegalArgumentException) {
            throw PlaybackRuleViolation("PLAYBACK_RENDER_INVALID", "Render mode must be MEDIA or PAGE")
        }
    }

    fun validateRate(rate: Double?): Double {
        if (rate == null || !rate.isFinite() || rate < PlaybackLimits.MIN_RATE || rate > PlaybackLimits.MAX_RATE) {
            throw PlaybackRuleViolation("PLAYBACK_RATE_INVALID", "Rate must be ${PlaybackLimits.MIN_RATE}..${PlaybackLimits.MAX_RATE}")
        }
        return rate
    }

    fun validatePosition(positionMs: Long?): Long {
        if (positionMs == null || positionMs < 0) {
            throw PlaybackRuleViolation("PLAYBACK_POSITION_INVALID", "Position must be >= 0")
        }
        return positionMs
    }

    fun currentPositionMs(source: PlaybackSource, serverNowMs: Long): Long {
        if (!source.playing) return source.positionMs
        val elapsed = ((serverNowMs - source.anchorAtMs) * source.rate).toLong()
        return (source.positionMs + elapsed).coerceAtLeast(0L)
    }
}

/** Authoritative per-room playback state machine. Mirrors backend/src/playback.mjs. */
class PlaybackRoom(private val now: () -> Long = System::currentTimeMillis) {
    private var source: PlaybackSource? = null
    private val queue = mutableListOf<PlaybackQueueItem>()
    private val suggestions = mutableListOf<PlaybackSuggestion>()

    @Synchronized
    fun snapshot(): PlaybackState = PlaybackState(
        source = source,
        queue = queue.toList(),
        suggestions = suggestions.toList(),
        serverTimeMs = now(),
    )

    @Synchronized
    fun clear() {
        source = null
        queue.clear()
        suggestions.clear()
    }

    @Synchronized
    fun start(
        room: RoomState,
        installationId: InstallationId,
        nickname: String,
        url: String?,
        title: String?,
        atMs: Long = now(),
        localFile: LocalFileShare? = null,
        render: PlaybackRender = PlaybackRender.MEDIA,
    ): PlaybackState {
        PlaybackRules.requirePermission(room, installationId, Permission.SERVICE_VIDEO)
        val normalizedUrl = PlaybackRules.validateUrl(url)
        PlaybackRules.requireLocalFileDescriptor(normalizedUrl, localFile)
        source = PlaybackSource(
            id = SourceId(UUID.randomUUID().toString()),
            url = normalizedUrl,
            title = PlaybackRules.validateTitle(title),
            ownerInstallationId = installationId,
            ownerNickname = nickname,
            state = SourceState.ACTIVE,
            playing = true,
            positionMs = 0L,
            anchorAtMs = atMs,
            rate = 1.0,
            startedAtMs = atMs,
            localFile = PlaybackRules.validateLocalFile(localFile),
            render = render,
        )
        return snapshot()
    }

    @Synchronized
    fun command(
        room: RoomState,
        installationId: InstallationId,
        action: String?,
        positionMs: Long? = null,
        rate: Double? = null,
        atMs: Long = now(),
    ): PlaybackState {
        val current = requireSource()
        // play/pause/seek/rate are open to every room participant: watch-together means any
        // viewer can pause or seek and everyone follows (stop/queue/transfer stay owner-gated).
        source = when (action) {
            // play/pause carry the owner's real player position when provided: the owner's
            // player is the ground truth at the moment of the press, while server-side
            // extrapolation can be off by buffering/drift and used to make every pause seek
            // other viewers backwards. Absent positionMs keeps the old extrapolation.
            "play" -> current.copy(
                playing = true,
                positionMs = positionMs?.let { PlaybackRules.validatePosition(it) }
                    ?: PlaybackRules.currentPositionMs(current, atMs),
                anchorAtMs = atMs,
                state = if (current.state == SourceState.ORPHANED) SourceState.ACTIVE else current.state,
            )
            "pause" -> current.copy(
                playing = false,
                positionMs = positionMs?.let { PlaybackRules.validatePosition(it) }
                    ?: PlaybackRules.currentPositionMs(current, atMs),
            )
            "seek" -> current.copy(
                positionMs = PlaybackRules.validatePosition(positionMs),
                anchorAtMs = atMs,
            )
            "rate" -> current.copy(
                rate = PlaybackRules.validateRate(rate),
                positionMs = PlaybackRules.currentPositionMs(current, atMs),
                anchorAtMs = atMs,
            )
            else -> throw PlaybackRuleViolation("PLAYBACK_ACTION_INVALID", "Unknown playback action: $action")
        }
        return snapshot()
    }

    @Synchronized
    fun stop(
        room: RoomState,
        installationId: InstallationId,
        atMs: Long = now(),
    ): PlaybackState {
        val current = requireSource()
        val isSourceOwner = installationId == current.ownerInstallationId
        val isRoomOwner = installationId == room.primaryOwnerInstallationId || installationId == room.temporaryOwnerInstallationId
        if (!isSourceOwner && !isRoomOwner) {
            throw PlaybackRuleViolation("SOURCE_OWNER_REQUIRED", "Only the source owner or room owner can stop the source")
        }
        source = null
        return snapshot()
    }

    @Synchronized
    fun claim(
        installationId: InstallationId,
        nickname: String,
        atMs: Long = now(),
    ): PlaybackState {
        val current = requireSource()
        if (installationId == current.ownerInstallationId && current.state != SourceState.ORPHANED) return snapshot()
        if (current.state != SourceState.ORPHANED) {
            throw PlaybackRuleViolation("SOURCE_BUSY", "The source already has an owner")
        }
        source = current.copy(
            ownerInstallationId = installationId,
            ownerNickname = nickname,
            state = SourceState.ACTIVE,
            anchorAtMs = atMs,
        )
        return snapshot()
    }

    @Synchronized
    fun transfer(
        installationId: InstallationId,
        target: InstallationId,
        targetNickname: String,
    ): PlaybackState {
        val current = requireSource()
        if (installationId != current.ownerInstallationId) {
            throw PlaybackRuleViolation("SOURCE_OWNER_REQUIRED", "Only the source owner can transfer control")
        }
        if (target == current.ownerInstallationId) return snapshot()
        source = current.copy(ownerInstallationId = target, ownerNickname = targetNickname)
        return snapshot()
    }

    @Synchronized
    fun queueAdd(
        room: RoomState,
        installationId: InstallationId,
        url: String?,
        title: String?,
        atMs: Long = now(),
    ): PlaybackState {
        val current = requireSource()
        val isSourceOwner = installationId == current.ownerInstallationId
        if (!isSourceOwner) PlaybackRules.requirePermission(room, installationId, Permission.ADD_TO_QUEUE)
        if (queue.size >= PlaybackLimits.MAX_QUEUE_ITEMS) {
            throw PlaybackRuleViolation("PLAYBACK_QUEUE_FULL", "Queue is full")
        }
        queue += PlaybackQueueItem(
            id = UUID.randomUUID().toString(),
            url = PlaybackRules.validateUrl(url).also { PlaybackRules.rejectLocalFileUrl(it) },
            title = PlaybackRules.validateTitle(title),
            addedByInstallationId = installationId,
            addedAtMs = atMs,
        )
        return snapshot()
    }

    @Synchronized
    fun queueRemove(installationId: InstallationId, queueItemId: String?): PlaybackState {
        requireSource()
        requireControl(installationId)
        val removed = queue.removeAll { it.id == queueItemId }
        if (!removed) throw PlaybackRuleViolation("QUEUE_ITEM_REQUIRED", "Queue item not found")
        return snapshot()
    }

    @Synchronized
    fun queueMove(installationId: InstallationId, queueItemId: String?, toIndex: Int?): PlaybackState {
        requireSource()
        requireControl(installationId)
        if (toIndex == null || toIndex < 0 || toIndex >= queue.size) {
            throw PlaybackRuleViolation("QUEUE_ITEM_REQUIRED", "Queue index is out of range")
        }
        val index = queue.indexOfFirst { it.id == queueItemId }
        if (index < 0) throw PlaybackRuleViolation("QUEUE_ITEM_REQUIRED", "Queue item not found")
        val item = queue.removeAt(index)
        queue.add(toIndex.coerceAtMost(queue.size), item)
        return snapshot()
    }

    @Synchronized
    fun queueNext(
        installationId: InstallationId,
        nickname: String,
        atMs: Long = now(),
    ): PlaybackState {
        val current = requireSource()
        requireControl(installationId)
        if (queue.isEmpty()) throw PlaybackRuleViolation("PLAYBACK_QUEUE_EMPTY", "Queue is empty")
        val next = queue.removeAt(0)
        source = PlaybackSource(
            id = SourceId(UUID.randomUUID().toString()),
            url = next.url,
            title = next.title,
            ownerInstallationId = current.ownerInstallationId,
            ownerNickname = nickname,
            state = SourceState.ACTIVE,
            playing = true,
            positionMs = 0L,
            anchorAtMs = atMs,
            rate = 1.0,
            startedAtMs = atMs,
        )
        return snapshot()
    }

    @Synchronized
    fun suggest(
        room: RoomState,
        installationId: InstallationId,
        nickname: String,
        url: String?,
        title: String?,
        atMs: Long = now(),
    ): PlaybackState {
        PlaybackRules.requirePermission(room, installationId, Permission.SUGGEST_CONTENT)
        if (suggestions.size >= PlaybackLimits.MAX_SUGGESTIONS) {
            throw PlaybackRuleViolation("PLAYBACK_SUGGESTIONS_FULL", "Too many pending suggestions")
        }
        suggestions += PlaybackSuggestion(
            id = UUID.randomUUID().toString(),
            url = PlaybackRules.validateUrl(url).also { PlaybackRules.rejectLocalFileUrl(it) },
            title = PlaybackRules.validateTitle(title),
            authorInstallationId = installationId,
            authorNickname = nickname,
            atMs = atMs,
        )
        return snapshot()
    }

    @Synchronized
    fun suggestionAction(
        installationId: InstallationId,
        nickname: String,
        suggestionId: String?,
        action: String?,
        atMs: Long = now(),
    ): PlaybackState {
        val current = requireSource()
        requireControl(installationId)
        val index = suggestions.indexOfFirst { it.id == suggestionId }
        if (index < 0) throw PlaybackRuleViolation("SUGGESTION_REQUIRED", "Suggestion not found")
        val suggestion = suggestions.removeAt(index)
        when (action) {
            "play_now" -> source = current.copy(
                id = SourceId(UUID.randomUUID().toString()),
                url = suggestion.url,
                title = suggestion.title,
                ownerNickname = nickname,
                state = SourceState.ACTIVE,
                playing = true,
                positionMs = 0L,
                anchorAtMs = atMs,
                rate = 1.0,
                startedAtMs = atMs,
            )
            "play_next" -> queue.add(0, PlaybackQueueItem(
                id = UUID.randomUUID().toString(),
                url = suggestion.url,
                title = suggestion.title,
                addedByInstallationId = installationId,
                addedAtMs = atMs,
            ))
            "enqueue" -> queue += PlaybackQueueItem(
                id = UUID.randomUUID().toString(),
                url = suggestion.url,
                title = suggestion.title,
                addedByInstallationId = installationId,
                addedAtMs = atMs,
            )
            "reject" -> Unit
            else -> throw PlaybackRuleViolation("SUGGESTION_ACTION_INVALID", "Unknown suggestion action: $action")
        }
        return snapshot()
    }

    @Synchronized
    fun ownerLeft(room: RoomState, installationId: InstallationId, atMs: Long = now()): PlaybackState {
        val current = source ?: return snapshot()
        if (current.ownerInstallationId != installationId) return snapshot()
        // §57: a shared local file lives on the owner's device — once the owner is gone the
        // bytes are unreachable, so the source closes instead of lingering as ORPHANED.
        if (current.localFile != null) {
            source = null
            return snapshot()
        }
        source = current.copy(state = SourceState.ORPHANED, positionMs = PlaybackRules.currentPositionMs(current, atMs), anchorAtMs = atMs)
        return snapshot()
    }

    @Synchronized
    fun ownerReturned(installationId: InstallationId, atMs: Long = now()): PlaybackState {
        val current = source ?: return snapshot()
        if (current.localFile != null) return snapshot()
        if (current.ownerInstallationId != installationId || current.state != SourceState.ORPHANED) return snapshot()
        source = current.copy(state = SourceState.ACTIVE, positionMs = PlaybackRules.currentPositionMs(current, atMs), anchorAtMs = atMs)
        return snapshot()
    }

    private fun requireSource(): PlaybackSource = source ?: throw PlaybackRuleViolation("SOURCE_REQUIRED", "No active source in this room")

    private fun requireControl(installationId: InstallationId) {
        val current = requireSource()
        if (installationId != current.ownerInstallationId) {
            throw PlaybackRuleViolation("SOURCE_OWNER_REQUIRED", "Only the source owner can do this")
        }
    }
}

object PlaybackWireCodec {
    fun encode(state: PlaybackState): Map<String, Any?> = linkedMapOf(
        "source" to state.source?.let(::encodeSource),
        "queue" to state.queue.map(::encodeQueueItem),
        "suggestions" to state.suggestions.map(::encodeSuggestion),
        "serverTimeMs" to state.serverTimeMs,
    )

    fun encodeStatePayload(roomId: String, state: PlaybackState): Map<String, Any?> = mapOf(
        "roomId" to roomId,
        "playback" to encode(state),
    )

    fun decode(payload: Map<String, Any?>): PlaybackState {
        val value = payload.obj("playback")
        val source = value["source"]?.asObject("playback source")?.let(::decodeSource)
        return PlaybackState(
            source = source,
            queue = value.array("queue").map { decodeQueueItem(it.asObject("queue item")) },
            suggestions = value.array("suggestions").map { decodeSuggestion(it.asObject("suggestion")) },
            serverTimeMs = value.long("serverTimeMs"),
        )
    }

    private fun encodeSource(source: PlaybackSource): Map<String, Any?> = linkedMapOf(
        "id" to source.id.value,
        "url" to source.url,
        "title" to source.title,
        "ownerInstallationId" to source.ownerInstallationId.value,
        "ownerNickname" to source.ownerNickname,
        "state" to source.state.name,
        "playing" to source.playing,
        "positionMs" to source.positionMs,
        "anchorAtMs" to source.anchorAtMs,
        "rate" to source.rate,
        "startedAtMs" to source.startedAtMs,
        "render" to source.render.name,
        "localFile" to source.localFile?.let { share ->
            linkedMapOf<String, Any?>(
                "fileId" to share.fileId,
                "name" to share.name,
                "sizeBytes" to share.sizeBytes,
                "mime" to share.mime,
            )
        },
    )

    private fun decodeSource(value: Map<String, Any?>): PlaybackSource = PlaybackSource(
        id = SourceId(value.string("id")),
        url = value.string("url"),
        title = value.optionalString("title"),
        ownerInstallationId = InstallationId(value.string("ownerInstallationId")),
        ownerNickname = value.string("ownerNickname"),
        state = SourceState.valueOf(value.string("state")),
        playing = value["playing"] as? Boolean ?: throw WireFormatException("Expected playing boolean"),
        positionMs = value.long("positionMs"),
        anchorAtMs = value.long("anchorAtMs"),
        rate = decodeDouble(value["rate"]),
        startedAtMs = value.long("startedAtMs"),
        localFile = decodeLocalFile(value["localFile"]),
        render = decodeRender(value["render"]),
    )

    private fun decodeRender(value: Any?): PlaybackRender {
        val text = (value as? String) ?: return PlaybackRender.MEDIA
        return try {
            PlaybackRender.valueOf(text.trim().uppercase())
        } catch (_: IllegalArgumentException) {
            PlaybackRender.MEDIA
        }
    }

    /** Decodes the optional `localFile` descriptor from a `playback_start` payload or a source. */
    fun decodeLocalFile(value: Any?): LocalFileShare? {
        val obj = value?.asObject("localFile") ?: return null
        return LocalFileShare(
            fileId = obj.string("fileId"),
            name = obj.string("name"),
            sizeBytes = obj.long("sizeBytes"),
            mime = obj.string("mime"),
        )
    }

    private fun encodeQueueItem(item: PlaybackQueueItem): Map<String, Any?> = linkedMapOf(
        "id" to item.id,
        "url" to item.url,
        "title" to item.title,
        "addedByInstallationId" to item.addedByInstallationId.value,
        "addedAtMs" to item.addedAtMs,
    )

    private fun decodeQueueItem(value: Map<String, Any?>): PlaybackQueueItem = PlaybackQueueItem(
        id = value.string("id"),
        url = value.string("url"),
        title = value.optionalString("title"),
        addedByInstallationId = InstallationId(value.string("addedByInstallationId")),
        addedAtMs = value.long("addedAtMs"),
    )

    private fun encodeSuggestion(suggestion: PlaybackSuggestion): Map<String, Any?> = linkedMapOf(
        "id" to suggestion.id,
        "url" to suggestion.url,
        "title" to suggestion.title,
        "authorInstallationId" to suggestion.authorInstallationId.value,
        "authorNickname" to suggestion.authorNickname,
        "atMs" to suggestion.atMs,
    )

    private fun decodeSuggestion(value: Map<String, Any?>): PlaybackSuggestion = PlaybackSuggestion(
        id = value.string("id"),
        url = value.string("url"),
        title = value.optionalString("title"),
        authorInstallationId = InstallationId(value.string("authorInstallationId")),
        authorNickname = value.string("authorNickname"),
        atMs = value.long("atMs"),
    )

    private fun decodeDouble(value: Any?): Double = when (value) {
        is Double -> value
        is Int -> value.toDouble()
        is Long -> value.toDouble()
        else -> throw WireFormatException("Expected number")
    }
}
