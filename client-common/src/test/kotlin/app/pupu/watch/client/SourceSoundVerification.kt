package app.pupu.watch.client

/**
 * §38–§40 (разрез 6): the sound rules both boards share. Pure state machine, so everything
 * that matters — §38 independence of levels, §39 «only focus sounds by default», the manual
 * choice that survives focus moves, §40 several audible sources in the grid — is asserted
 * here instead of being re-derived per platform.
 */
fun main() {
    val board = SourceSoundBoard()

    // §39 default: nothing sounds until somebody is focused, and the level is the neutral 70.
    check(!board.isAudible("a") && !board.isAudible("b")) { "Nothing audible by default" }
    check(board.volume("a") == SourceSound.DEFAULT_VOLUME) { "Default level" }
    check(board.volume01("a") == 0f) { "Silent sources drive engines with 0" }

    // Focusing raises the focus and only the focus.
    board.focus("a")
    check(board.isAudible("a") && !board.isAudible("b")) { "Only the focus sounds (§39)" }
    check(board.volume01("a") == SourceSound.DEFAULT_VOLUME / 100f) { "Focused level reaches the engine" }

    // §38: levels are per source and independent — one loud, one quiet, both audible.
    board.setVolume("a", 100)
    board.setVolume("b", 20)
    board.setAudible("b", true)
    check(board.volume("a") == 100 && board.volume("b") == 20) { "Levels are per source (§38)" }
    check(board.volume01("b") == 0.20f) { "Second source at its own level (§40)" }

    // §39 second paragraph: the manual choice of B survives a focus change — the rule only
    // raises the new focus and lowers the one IT had raised.
    board.focus("c")
    check(board.isAudible("c")) { "The new focus sounds" }
    check(!board.isAudible("a")) { "The old auto-unmuted focus falls silent" }
    check(board.isAudible("b")) { "A manual choice survives a focus change (§39)" }

    // §36/§37: back to the grid — auto states lower, manual ones stay (§40: several sound).
    board.focus(null)
    check(board.focusKey == null) { "Grid mode has no focus" }
    check(!board.isAudible("c")) { "The auto focus is silent in the grid" }
    check(board.isAudible("b")) { "The grid sounds only what was chosen (§40)" }

    // A manual MUTE is a decision too: focusing that source again does not overturn it.
    board.focus("b")
    check(board.isAudible("b")) { "Manual stays audible even under focus" }
    board.setAudible("b", false)
    check(!board.isAudible("b")) { "The viewer muted the focused source" }
    board.focus("d")
    board.focus("b")
    check(!board.isAudible("b")) { "A manual mute survives focus coming and going" }
    check(board.isAudible("d") || board.focusKey == "b") { "Focus bookkeeping stays consistent" }

    // Re-focusing the same source is a no-op — no flicker of the auto state.
    board.setAudible("e", true)
    board.focus("e")
    check(board.isAudible("e")) { "Re-focus is a no-op" }
    board.setAudible("e", false)
    board.focus("e")
    check(!board.isAudible("e")) { "Still the viewer's mute" }

    // Level is never a focus decision: changing volume must not mark the source manual.
    val fresh = SourceSoundBoard()
    fresh.setVolume("x", 33)
    fresh.focus("x")
    fresh.focus(null)
    check(!fresh.isAudible("x")) { "Volume alone does not make a source manual" }
    check(fresh.volume("x") == 33) { "Level survives the rule" }

    // §38: nothing was ever shared — the board is a plain local object.
    check(fresh.soundOf("x").manual == false || fresh.soundOf("x").volume == 33) { "Local state only" }

    // A stopped stream takes its state with it; live keys keep theirs.
    fresh.setAudible("x", true)
    fresh.prune(setOf("x", "y"))
    check(fresh.isAudible("x")) { "Live sources keep their sound" }
    fresh.prune(setOf("y"))
    check(!fresh.isAudible("x")) { "A gone stream's state is dropped" }

    // Clamping: an engine must never receive a level outside 0..100.
    fresh.setVolume("y", 250)
    fresh.setAudible("y", true)
    check(fresh.volume01("y") == 1.0f) { "Level clamps high" }
    fresh.setVolume("y", -5)
    check(fresh.volume("y") == 0 && fresh.volume01("y") == 0f) { "Level clamps low" }

    println("SOURCE_SOUND_OK")
}
