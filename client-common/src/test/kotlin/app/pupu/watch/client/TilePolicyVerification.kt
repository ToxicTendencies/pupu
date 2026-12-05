package app.pupu.watch.client

/**
 * §41–§43 (разрез 7): the priority and degradation ladders as pure decisions, plus the
 * §43 [LoadMeter] that feeds them. §141 asks for scenarios «2 / 4 / 9 / >9 sources»,
 * resize, focus, weak device and weak network — the geometry/cardinality/load parts of
 * those are assertions here; the live parts stay device tests.
 */
fun main() {
    // --- §41 classes from board geometry ------------------------------------------------
    val board = 1200L * 700L

    // One visible tile fills the board → focus, whatever its size.
    check(TilePolicy.classOf(focused = false, visibleCount = 1, cellArea = board, boardArea = board) == TileClass.FOCUS) {
        "A lone tile is the focus"
    }
    // Focus flag always wins.
    check(TilePolicy.classOf(focused = true, visibleCount = 4, cellArea = 1, boardArea = board) == TileClass.FOCUS) {
        "The focused tile is FOCUS"
    }
    // Android 2×2 (cell ≈ quarter of the board) → LARGE; desktop 3×3 (cell = 1/9) → SMALL.
    val quarter = board / 4
    check(TilePolicy.classOf(false, 4, quarter, board) == TileClass.LARGE) { "2×2 cells are large (§37)" }
    val ninth = board / 9
    check(TilePolicy.classOf(false, 9, ninth, board) == TileClass.SMALL) { "3×3 cells are small" }
    check(TilePolicy.classOf(false, 0, 0, board) == TileClass.BACKGROUND) { "Nothing visible → background" }

    // §141 resize: the same tile gets a bigger class when the board narrows around it
    // (android 1×2) — geometry alone decides, no other input.
    val half = board / 2
    check(TilePolicy.classOf(false, 2, ninth, board) == TileClass.SMALL)
    check(TilePolicy.classOf(false, 2, half, board) == TileClass.LARGE) { "Resize can raise a tile's class" }

    // --- §41 at rest: right-sizing by class, §42 ladder on top ---------------------------
    val tier = TilePolicy.budget(TileClass.SMALL, load = 0, baseFps = 10)
    check(tier.subscribed && tier.fps == 10) { "The configured rate is kept at rest" }
    check(tier.scale == TilePolicy.SMALL_SCALE) {
        "§41: a small tile right-sizes the wire — nobody needs full pixels for it"
    }
    check(TilePolicy.budget(TileClass.LARGE, 0).scale == 1f) { "A big tile keeps the pixels" }
    check(TilePolicy.budget(TileClass.FOCUS, 0, 10).scale == 1f) { "§35: the focus keeps everything" }

    check(TilePolicy.budget(TileClass.SMALL, 3).scale == TilePolicy.REDUCED_SCALE) { "§42.3 quality first" }
    check(TilePolicy.budget(TileClass.SMALL, 3, 10).fps == tier.fps) { "§42.3 must not touch fps yet" }
    check(TilePolicy.budget(TileClass.SMALL, 4, 10).fps < tier.fps) { "§42.4 then fps" }
    check(TilePolicy.budget(TileClass.SMALL, 4, 10).fps == 3) { "Rung 4 is relative to the base" }
    check(TilePolicy.budget(TileClass.LARGE, 4, 10).fps == TilePolicy.budget(TileClass.SMALL, 4, 10).fps) {
        "«Маленькие» in §42 covers the whole second tier — focus must be the last to suffer"
    }

    val focusFull = TilePolicy.budget(TileClass.FOCUS, 0, 10)
    check(focusFull.fps == 10) { "§42.6 aside, the focus runs at the configured rate" }
    for (load in 1..5) {
        val b = TilePolicy.budget(TileClass.FOCUS, load, 10)
        check(b.scale == focusFull.scale && b.fps == focusFull.fps && b.subscribed) {
            "§42.6: the focus is untouched until rung 6 (load=$load)"
        }
    }
    check(TilePolicy.budget(TileClass.FOCUS, 6, 10).scale < focusFull.scale) { "§42.6 quality of the focus, last" }
    check(TilePolicy.budget(TileClass.FOCUS, 6, 10).fps == focusFull.fps) { "§45 frames matter more than pixels" }

    val lazy = TilePolicy.budget(TileClass.LAZY, 0)
    check(lazy.subscribed && lazy.fps == TilePolicy.LAZY_FPS && lazy.scale == TilePolicy.LAZY_SCALE)
    check(TilePolicy.budget(TileClass.LAZY, 1).scale < lazy.scale) { "§42.1 lazy quality" }
    check(TilePolicy.budget(TileClass.LAZY, 2).fps < lazy.fps) { "§42.2 lazy fps" }
    val paused = TilePolicy.budget(TileClass.LAZY, 5)
    check(!paused.subscribed && !paused.decode) { "§42.5 hidden pauses, state is kept elsewhere" }
    check(!TilePolicy.budget(TileClass.BACKGROUND, 0).subscribed) { "§41.5 no channel, no bytes" }

    // --- §43 weak device: the cap shrinks what one viewer decodes -----------------------
    check(TilePolicy.activeCap(0) == TilePolicy.BASE_ACTIVE_TILES) { "§36: 3×3 at rest" }
    check(TilePolicy.activeCap(1) == 9) { "One rung of load does not yet cut tiles" }
    check(TilePolicy.activeCap(2) == 6 && TilePolicy.activeCap(3) == 4 && TilePolicy.activeCap(9) == 2) {
        "Weaker device → fewer active streams, never zero"
    }

    // §141 ">9 active with a limited number visible": 12 tiles, a small board — the ninth
    // and further tiles drop to LAZY while the first eight keep their real class.
    val visible = (1..12).map { "s$it" }
    val smallCells = { _: String -> board / 16 }
    val classes = TilePolicy.assignClasses(
        focusedKey = null,
        orderedVisible = visible,
        cellAreaOf = smallCells,
        boardArea = board,
        load = 0,
    )
    check(classes.size == 12) { "Every visible tile gets a class" }
    check(classes.values.count { it == TileClass.LAZY } == 12 - 9) { "Past the cap → LAZY (§43)" }
    check(classes["s1"] == TileClass.SMALL && classes["s9"] == TileClass.SMALL) { "Inside the cap unchanged" }
    check(classes["s10"] == TileClass.LAZY) { "Tenth tile demoted" }

    // §141 focus + switch: the focused tile is never demoted, no matter the cap, and the
    // cap keeps the most valuable tiles (§41 order) active — 2 of 12 at load 9.
    val focused = TilePolicy.assignClasses(
        focusedKey = "s12",
        orderedVisible = visible,
        cellAreaOf = smallCells,
        boardArea = board,
        load = 9,
    )
    check(focused["s12"] == TileClass.FOCUS) { "Focus survives any load" }
    check(focused.values.count { it == TileClass.LAZY } == 10) { "Only the cap's two stay active" }
    check(focused["s1"] == TileClass.SMALL) { "Ties keep the board's own order" }
    check(focused["s2"] == TileClass.LAZY) { "Everything past the cap goes lazy" }

    // Weak network on the owner side: the best viewer class wins, others never degrade it.
    check(TilePolicy.best(listOf(TileClass.SMALL, TileClass.FOCUS, TileClass.LAZY)) == TileClass.FOCUS) {
        "§41: the most demanding viewer wins"
    }
    check(TilePolicy.best(emptyList()) == null) { "No viewers → no class" }

    // Wire mapping: §41 groups 1..3, LAZY reports as small (its laziness is local).
    check(TileClass.FOCUS.wirePriority() == 1 && TileClass.LARGE.wirePriority() == 2) { "Wire priorities" }
    check(TileClass.SMALL.wirePriority() == 3 && TileClass.LAZY.wirePriority() == 3) { "LAZY rides as small" }
    check(TileClass.fromWire(1) == TileClass.FOCUS && TileClass.fromWire(2) == TileClass.LARGE)
    check(TileClass.fromWire(7) == TileClass.SMALL) { "Legacy/unknown priority falls back safely" }

    // --- §43: measured work → load level (one-second window, hysteresis both ways) -------
    val meter = LoadMeter(
        budgetPerWindowMs = 100,
        windowMs = 1_000,
        goodWindowsToDecay = 2,
        badWindowsToRise = 2,
    )
    var at = 0L
    /** One closed window of [workMs] — the closing call evaluates it and opens the next. */
    fun window(workMs: Long) {
        meter.record(workMs, at)
        at += 1_000
        meter.record(1, at)
    }

    window(50); window(50)
    check(meter.level == 0) { "Comfortable windows never raise the level" }
    window(99) // 100 ms total: AT the budget, still comfortable
    check(meter.level == 0) { "Exactly at budget is not over budget" }
    window(100) // 101 ms total → first strike
    check(meter.level == 0) { "One overloaded window must not start a degradation" }
    window(100) // second strike → up
    check(meter.level == 1) { "Two overloaded windows raise the level, was ${meter.level}" }
    window(50); window(50) // two good windows → one level back
    check(meter.level == 0) { "Good windows bring the level back down, was ${meter.level}" }

    // The level clamps: a hopeless device degrades to the floor, never further.
    val hopeless = LoadMeter(budgetPerWindowMs = 0, windowMs = 1_000, badWindowsToRise = 1)
    var busyAt = 0L
    repeat(30) {
        hopeless.record(5, busyAt)
        busyAt += 1_000
    }
    check(hopeless.level == LoadMeter.MAX_LEVEL) { "The level clamps at the top, was ${hopeless.level}" }

    println("TILE_POLICY_OK")
}
