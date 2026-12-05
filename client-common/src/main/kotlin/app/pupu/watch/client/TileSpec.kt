package app.pupu.watch.client

import app.pupu.watch.core.playback.PlaybackProvider
import app.pupu.watch.core.playback.PlaybackProviders
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.playback.PlaybackSource

/** §124: how a tile shows its source — platform-neutral (desktop and Android share this). */
enum class TileKind {
    /** Own player for a direct media URL (mp4/webm/YouTube). */
    PLAYER,
    /** Reassembled frames of a PAGE stream arriving on its `src:` channel. */
    FRAMES,
    /** Honest text: a page the tile cannot show, a local file, the «+N» badge. */
    PLACEHOLDER,
}

/** One source of the tile board: the main playback, a multi-view stream, or the overflow badge. */
data class TileSpec(
    /** `"main"` | the stream's sourceId | `"more"`. */
    val key: String,
    val title: String,
    val owner: String,
    val positionMs: Long,
    val kind: TileKind,
    /** Playable URL for [TileKind.PLAYER]. */
    val url: String? = null,
    /** Text for [TileKind.PLACEHOLDER]. */
    val placeholder: String? = null,
)

/** §36: the tile grid is 3×3 — more sources get an honest «+N» badge instead of silence. */
const val TILE_GRID_MAX = 9

/**
 * §124 + §37: the tile list BOTH platforms render — main playback + every stream of the room,
 * capped at [maxTiles] with an honest «+N» badge. Platform-specific bits (resolving the main
 * source's playable URL, extrapolating its position against the local clock) arrive as callbacks,
 * so the decisions about *which* tiles exist and *what kind* each one is stay in one place.
 */
fun buildTileSpecs(
    state: ClientUiState,
    resolveMainUrl: (PlaybackSource) -> String?,
    mainPositionMs: (PlaybackSource) -> Long,
    maxTiles: Int = TILE_GRID_MAX,
): List<TileSpec> {
    val specs = mutableListOf<TileSpec>()
    state.playback?.source?.let { main ->
        if (main.render == PlaybackRender.PAGE) {
            specs += TileSpec(
                key = "main",
                title = main.title ?: main.url,
                owner = main.ownerNickname,
                positionMs = 0L,
                kind = TileKind.PLACEHOLDER,
                placeholder = "страница — нажмите, чтобы открыть в фокусе",
            )
        } else {
            val url = resolveMainUrl(main)
            specs += TileSpec(
                key = "main",
                title = main.title ?: main.url,
                owner = main.ownerNickname,
                positionMs = if (main.render == PlaybackRender.MEDIA) mainPositionMs(main) else 0L,
                kind = if (url != null) TileKind.PLAYER else TileKind.PLACEHOLDER,
                url = url,
                placeholder = if (url == null) "источник недоступен" else null,
            )
        }
    }
    val room = state.room
    val participants = room?.participants?.values ?: emptyList()
    for ((sourceId, stream) in room?.playbackStreams ?: emptyMap()) {
        val owner = participants.firstOrNull { it.installationId == stream.ownerInstallationId }?.nickname
            ?: "участник"
        val url = stream.source.url
        val kind: TileKind
        val placeholder: String?
        when {
            stream.source.render == PlaybackRender.PAGE -> { kind = TileKind.FRAMES; placeholder = null }
            url.contains("/pupu-file/") -> {
                kind = TileKind.PLACEHOLDER
                placeholder = "файл участника — недоступен в плитке"
            }
            else -> { kind = TileKind.PLAYER; placeholder = null }
        }
        specs += TileSpec(
            key = sourceId,
            title = stream.source.title ?: url,
            owner = owner,
            positionMs = stream.positionMs,
            kind = kind,
            url = if (kind == TileKind.PLAYER) url else null,
            placeholder = placeholder,
        )
    }
    return if (specs.size > maxTiles) {
        val overflow = specs.size - (maxTiles - 1)
        specs.take(maxTiles - 1) + TileSpec(
            key = "more",
            title = "+$overflow",
            owner = "",
            positionMs = 0L,
            kind = TileKind.PLACEHOLDER,
            placeholder = "в плитке максимум $maxTiles источников",
        )
    } else {
        specs
    }
}

/**
 * §124: how a URL starts as a stream — video links (YouTube/прямые файлы) play in their own
 * player, everything else is pumped as a page from the owner's browser (shared by both UIs).
 */
fun streamRenderFor(url: String): PlaybackRender {
    if (PlaybackProviders.detect(url) == PlaybackProvider.YOUTUBE) return PlaybackRender.MEDIA
    val path = runCatching { java.net.URI(url).path.lowercase() }.getOrNull() ?: return PlaybackRender.PAGE
    return if (listOf(".mp4", ".webm", ".mov", ".ogv").any { path.endsWith(it) }) {
        PlaybackRender.MEDIA
    } else {
        PlaybackRender.PAGE
    }
}
