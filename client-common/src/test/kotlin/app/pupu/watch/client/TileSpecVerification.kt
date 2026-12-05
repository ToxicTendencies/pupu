package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.playback.PlaybackQueueItem
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.playback.PlaybackSource
import app.pupu.watch.core.playback.PlaybackState
import app.pupu.watch.core.playback.PlaybackSuggestion
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.PlaybackStreamInfo
import app.pupu.watch.core.room.PlaybackStreamSource
import app.pupu.watch.core.room.Presence
import app.pupu.watch.core.room.RoomLifecycle
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.source.SourceState

/**
 * §124 + §37 (разрезы 4/5): the tile LIST is shared logic — desktop and Android render the
 * same tiles from the same decisions, so it gets the same treatment as any other shared
 * decision: a pure test. Checks the kind rules (PAGE → frames, local file → honest
 * placeholder, media → own player), the «main» source handling, the «+N» overflow badge
 * and `streamRenderFor`'s MEDIA/PAGE split.
 */
fun main() {
    val me = InstallationId("i-owner")
    val friend = InstallationId("i-friend")

    fun source(
        url: String,
        render: PlaybackRender = PlaybackRender.MEDIA,
        title: String? = null,
        positionMs: Long = 0L,
    ) = PlaybackSource(
        id = app.pupu.watch.core.SourceId("s1"),
        url = url,
        title = title,
        ownerInstallationId = me,
        ownerNickname = "Владелец",
        state = SourceState.ACTIVE,
        playing = true,
        positionMs = positionMs,
        anchorAtMs = 0L,
        rate = 1.0,
        startedAtMs = 0L,
        render = render,
    )

    fun roomWith(vararg streams: Pair<String, PlaybackStreamSource>) = RoomState(
        id = RoomId("r1"),
        lifecycle = RoomLifecycle.ACTIVE,
        primaryOwnerInstallationId = me,
        createdAtMs = 0L,
        participants = mapOf(
            ParticipantId("p1") to Participant(
                id = ParticipantId("p1"),
                installationId = friend,
                sessionId = SessionId("sess-1"),
                nickname = "Друг",
                presence = Presence.CONNECTED,
                joinedAtMs = 0L,
            ),
        ),
        playbackStreams = streams.associate { (id, src) ->
            id to PlaybackStreamInfo(
                source = src,
                playing = true,
                positionMs = 1_500L,
                ownerInstallationId = friend,
            )
        },
    )

    fun state(room: RoomState?, playback: PlaybackSource?) = ClientUiState(
        room = room,
        playback = playback?.let {
            PlaybackState(
                source = it,
                queue = emptyList<PlaybackQueueItem>(),
                suggestions = emptyList<PlaybackSuggestion>(),
                serverTimeMs = 0L,
            )
        },
    )

    // resolveMainUrl: the test resolver always resolves
    val resolver: (PlaybackSource) -> String? = { "https://cdn.example/main.mp4" }

    fun specs(room: RoomState?, playback: PlaybackSource?, positionMs: () -> Long) = buildTileSpecs(
        state = state(room, playback),
        resolveMainUrl = resolver,
        mainPositionMs = { positionMs() },
    )

    // 1. Main MEDIA source → a PLAYER tile with the resolved url.
    val mainOnly = specs(null, source("https://ex/1.mp4", positionMs = 9_000)) { 9_000L }
    check(mainOnly.size == 1) { "main only → one tile, was ${mainOnly.size}" }
    check(mainOnly[0].key == "main" && mainOnly[0].kind == TileKind.PLAYER) {
        "main must be a player tile, was ${mainOnly[0].kind}"
    }
    check(mainOnly[0].url == "https://cdn.example/main.mp4") { "the tile must carry the resolved url" }
    check(mainOnly[0].positionMs == 9_000L) { "the tile must carry the extrapolated position" }
    check(mainOnly[0].title == "https://ex/1.mp4") { "untitled main falls back to its url" }

    // 2. Main PAGE source → an honest placeholder (a tile cannot show a browser page).
    val pageMain = specs(null, source("https://site.example", render = PlaybackRender.PAGE)) { 0L }
    check(pageMain.single().kind == TileKind.PLACEHOLDER) { "PAGE main must be a placeholder" }
    check(pageMain.single().placeholder!!.contains("страница")) { "the placeholder must say what to do" }

    // 3. Streams: PAGE → frames, local file → honest placeholder, media → own player;
    //    the owner's nickname is resolved from the participant list, unknown → «участник».
    val streams = roomWith(
        "mv-page" to PlaybackStreamSource("https://site.example/x", render = PlaybackRender.PAGE),
        "mv-file" to PlaybackStreamSource("/pupu-file/abc"),
        "mv-media" to PlaybackStreamSource("https://cdn.example/v.mp4", title = "Клип"),
    )
    val withStreams = specs(streams, null) { 0L }
    check(withStreams.size == 3) { "three streams, was ${withStreams.size}" }
    val byKey = withStreams.associateBy { it.key }
    check(byKey.getValue("mv-page").kind == TileKind.FRAMES) { "PAGE stream → frames tile" }
    check(byKey.getValue("mv-page").owner == "Друг") { "owner resolved from participants" }
    check(byKey.getValue("mv-file").kind == TileKind.PLACEHOLDER) { "local file → placeholder" }
    check(byKey.getValue("mv-file").placeholder!!.contains("плитке")) { "honest local-file text" }
    check(byKey.getValue("mv-media").kind == TileKind.PLAYER) { "media stream → player tile" }
    check(byKey.getValue("mv-media").title == "Клип") { "stream title wins over the url" }
    check(byKey.getValue("mv-media").positionMs == 1_500L) { "stream position is the room's" }

    // 4. Overflow: more than TILE_GRID_MAX sources → an honest «+N» badge, not silence.
    val many = (1..TILE_GRID_MAX + 3).associate { i ->
        "s$i" to PlaybackStreamSource("https://cdn.example/$i.mp4")
    }
    val overflowRoom = RoomState(
        id = RoomId("r2"),
        lifecycle = RoomLifecycle.ACTIVE,
        primaryOwnerInstallationId = me,
        createdAtMs = 0L,
        playbackStreams = many.mapValues { (_, src) ->
            PlaybackStreamInfo(
                source = src,
                playing = true,
                positionMs = 0L,
                ownerInstallationId = friend,
            )
        },
    )
    val capped = specs(overflowRoom, null) { 0L }
    check(capped.size == TILE_GRID_MAX) { "capped at $TILE_GRID_MAX, was ${capped.size}" }
    val badge = capped.last()
    check(badge.key == "more" && badge.title == "+4") { "the overflow badge must count the hidden tiles, was ${badge.key}/${badge.title}" }
    check(badge.kind == TileKind.PLACEHOLDER) { "the badge is a placeholder" }

    // 5. streamRenderFor: video links stream as MEDIA, everything else is pumped as a page.
    check(streamRenderFor("https://youtu.be/abc") == PlaybackRender.MEDIA) { "YouTube → MEDIA" }
    check(streamRenderFor("https://ex/v.mp4") == PlaybackRender.MEDIA) { "mp4 → MEDIA" }
    check(streamRenderFor("https://ex/v.webm?x=1") == PlaybackRender.MEDIA) { "webm → MEDIA" }
    check(streamRenderFor("https://rutube.ru/video/abc") == PlaybackRender.PAGE) { "a site page → PAGE" }
    check(streamRenderFor("not a url at all") == PlaybackRender.PAGE) { "garbage → PAGE" }

    println("TILE_SPEC_OK")
}
