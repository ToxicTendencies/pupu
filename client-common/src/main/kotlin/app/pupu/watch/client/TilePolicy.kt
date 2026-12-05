package app.pupu.watch.client

/** §41: what a source deserves, in processing order. A class belongs to ONE viewer's tile. */
enum class TileClass(val priority: Int) {
    /** §41.1 — the focused tile (or the only visible one). */
    FOCUS(1),

    /** §41.2 — a big visible tile (cell ≥ 1/6 of the board: android 1×2/2×2). */
    LARGE(2),

    /** §41.3 — a small visible tile (desktop 3×3 cells). */
    SMALL(3),

    /** §41.4 — visible but past the weak-device cap: rare updates, first to freeze (§43). */
    LAZY(4),

    /** §41.5 — not shown at all: no channel, no bytes; the room keeps its state. */
    BACKGROUND(5);

    /** The class a wire `page_priority` reports: §41 groups 1..3, lazy reports as small —
     *  its laziness is a matter for the viewer's own decoder, not for the owner. */
    fun wirePriority(): Int = priority.coerceIn(1, 3)

    companion object {
        /** Wire priority → class (owner side). Unknown/legacy values fall back to SMALL. */
        fun fromWire(priority: Int): TileClass = when (priority) {
            1 -> FOCUS
            2 -> LARGE
            else -> SMALL
        }
    }
}

/**
 * §42/§43: what a source should receive right now.
 *
 * @param subscribed keep the stream's channel open (false = the viewer keeps the last frame
 *   — «замороженное превью», §43 — while the room keeps the source itself)
 * @param fps frames per second for this class (owner: capture/pump rate; viewer: how often
 *   a lazy tile may refresh)
 * @param scale capture resolution relative to the tile's natural size (§42 «качество»)
 * @param decode whether the viewer decodes arriving frames at all (false = frozen on purpose)
 */
data class TileBudget(
    val subscribed: Boolean,
    val fps: Int,
    val scale: Float,
    val decode: Boolean,
)

/**
 * §41–§43 (разрез 7): the priority ladder and the degradation ladder as ONE pure decision,
 * shared by both boards, the viewer's subscription and the owner's capture loop — so
 * §141-scenarios (2/4/9/>9, resize, weak device, weak network) are tests, not folklore.
 *
 * At rest the class already right-sizes the capture (§41 «приоритет обработки» + §135
 * «адаптивная нагрузка»): a stream every viewer sees SMALL need not cross the wire at full
 * size — the focus keeps the pixels. [budget] then works from the stream's CONFIGURED
 * [baseFps] (whatever `configureStream` was told) and the §42 rungs only ever reduce it:
 *
 *  1. quality of the over-cap/hidden tiles (LAZY scale down);
 *  2. fps of the over-cap/hidden tiles (LAZY rate down);
 *  3. quality of the second tier (SMALL/LARGE scale down — «маленькие» read as the whole
 *     second tier: the focus must be the last to suffer, §42.6);
 *  4. fps of the second tier;
 *  5. pause the hidden sources, keeping their state (= unsubscribe, the room keeps state);
 *  6. only then the focus's quality.
 *
 * In our subscription model rungs 1/2/5 act on LAZY tiles (visible, past the cap) and on a
 * subscribed-but-hidden tile if one exists; fully hidden sources are unsubscribed outright
 * already at load 0 — stronger than §42 asks, and returning is just a new `page_on` (§43).
 */
object TilePolicy {

    /** §36: the board's base is 3×3 — beyond that, tiles get demoted to LAZY. */
    const val BASE_ACTIVE_TILES = 9

    /** Capture fps at rest for every class — `PageFrameWire.DEFAULT_FPS` in effect. */
    const val DEFAULT_FPS = 5

    /** §41: a small tile cannot show more than half of the capture — right-size the wire. */
    const val SMALL_SCALE = 0.5f
    const val REDUCED_SCALE = 0.25f

    /** §41 group 4: a lazy tile gets a quarter of the pixels and a couple of frames. */
    const val LAZY_FPS = 2
    const val LAZY_SCALE = 0.5f

    /** §42.6: the focus loses a quarter of its pixels — last of all (§45 keeps its fps). */
    const val FOCUS_REDUCED_SCALE = 0.75f

    val OFF = TileBudget(subscribed = false, fps = 0, scale = 0f, decode = false)

    /** §42: what [cls] receives after the first [load] rungs of the ladder, at [baseFps]. */
    fun budget(cls: TileClass, load: Int, baseFps: Int = DEFAULT_FPS): TileBudget {
        val base = baseFps.coerceIn(1, 60)
        return when (cls) {
            TileClass.BACKGROUND -> OFF

            TileClass.LAZY -> when {
                load >= 5 -> OFF // §42.5 pause, state kept
                load >= 2 -> TileBudget(true, 1, REDUCED_SCALE, decode = true)
                load >= 1 -> TileBudget(true, LAZY_FPS, REDUCED_SCALE, decode = true)
                else -> TileBudget(true, minOf(base, LAZY_FPS), LAZY_SCALE, decode = true)
            }

            TileClass.LARGE -> TileBudget(
                subscribed = true,
                fps = if (load >= 4) maxOf(2, base / 3) else base,
                scale = if (load >= 3) SMALL_SCALE else 1f,
                decode = true,
            )

            TileClass.SMALL -> TileBudget(
                subscribed = true,
                fps = if (load >= 4) maxOf(2, base / 3) else base,
                scale = if (load >= 3) REDUCED_SCALE else SMALL_SCALE,
                decode = true,
            )

            TileClass.FOCUS -> TileBudget(
                subscribed = true,
                fps = base, // §45/§42.6: the focus's last loss would be frames, never now
                scale = if (load >= 6) FOCUS_REDUCED_SCALE else 1f,
                decode = true,
            )
        }
    }

    /**
     * §36/§43: how many streams one viewer decodes fully at once. Beyond the cap the
     * smallest tiles become LAZY — rare updates, then frozen, never a frozen UI.
     */
    fun activeCap(load: Int): Int = when {
        load <= 1 -> BASE_ACTIVE_TILES
        load == 2 -> 6
        load == 3 -> 4
        else -> 2
    }

    /**
     * §41: the class of one visible tile from the board geometry.
     *
     * @param focused this tile is the focus
     * @param visibleCount how many tiles are on screen (a lone tile fills the board)
     * @param cellArea the tile's area in pixels
     * @param boardArea the board's area in pixels
     */
    fun classOf(focused: Boolean, visibleCount: Int, cellArea: Long, boardArea: Long): TileClass = when {
        visibleCount <= 0 -> TileClass.BACKGROUND
        focused || visibleCount == 1 -> TileClass.FOCUS
        boardArea > 0 && cellArea * 6 >= boardArea -> TileClass.LARGE
        else -> TileClass.SMALL
    }

    /**
     * §41/§43: the classes a viewer's board should report. The most valuable tiles (§41
     * order: focus, large, small) keep their class inside [activeCap]; the rest go LAZY —
     * rare updates, then frozen (§43), never a frozen UI. The focus is never demoted.
     *
     * @param orderedVisible the tiles that get classes at all (the wire domain: FRAME
     *   tiles)
     * @param visibleTileCount how many tiles occupy cells overall — a lone PLAYER tile
     *   next to one FRAME tile means the frame does NOT fill the board
     */
    fun assignClasses(
        focusedKey: String?,
        orderedVisible: List<String>,
        cellAreaOf: (String) -> Long,
        boardArea: Long,
        load: Int,
        visibleTileCount: Int = orderedVisible.size,
    ): Map<String, TileClass> {
        val cap = activeCap(load)
        val classes = orderedVisible.associateWith { key ->
            classOf(
                focused = key == focusedKey,
                visibleCount = visibleTileCount,
                cellArea = cellAreaOf(key),
                boardArea = boardArea,
            )
        }
        // §41 order decides who stays fully active; ties keep the board's own order.
        val kept = orderedVisible.sortedBy { classes.getValue(it).priority }.take(cap).toSet()
        return classes.mapValues { (key, cls) ->
            when {
                cls == TileClass.FOCUS -> cls
                key in kept -> cls
                else -> TileClass.LAZY
            }
        }
    }

    /** §41: the owner serves the most demanding viewer — the lowest priority number wins. */
    fun best(classes: Collection<TileClass>): TileClass? = classes.minByOrNull { it.priority }
}
