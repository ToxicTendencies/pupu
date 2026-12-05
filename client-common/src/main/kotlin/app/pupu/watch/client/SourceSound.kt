package app.pupu.watch.client

/**
 * §38: one source's sound as THIS viewer hears it. Never crosses the wire — «настройки не
 * синхронизируются с другими участниками» — and lives for the run only: a stream's id is
 * minted per session, so keeping it past the run would store meaningless keys.
 */
data class SourceSound(
    /** The viewer's own level for this source, 0..100. */
    val volume: Int = DEFAULT_VOLUME,
    /** Is the source making noise right now? §39 default: no. */
    val audible: Boolean = false,
    /**
     * True once the viewer decided for themselves (§38). From that moment the focus rules
     * never overturn the choice: §39 lets a manual selection survive a focus change
     * («пользователь может вручную оставить звук другого источника») and a manual mute of
     * the focused source stays a mute.
     */
    val manual: Boolean = false,
) {
    /** What an engine should be told: the level for audible sources, 0 for silent ones. */
    fun volume01(): Float = if (audible) volume.coerceIn(0, 100) / 100f else 0f

    companion object {
        const val DEFAULT_VOLUME = 70
    }
}

/**
 * §38–§40: sound per source for one viewer — the single decision both tile boards project.
 *
 * - §39: by default only the source in focus sounds — focusing raises it (unless the viewer
 *   muted it by hand), leaving focus lowers whatever the rule had raised;
 * - the viewer's own choices (§38) win over the rule and survive every focus move, so in the
 *   grid several sources may sound at once, each at its own level (§40);
 * - tiles come and go with the room's streams: [prune] keeps the state of what is still on
 *   screen and drops the rest.
 *
 * The boards own one instance for the session; tiles are recreated freely around it.
 */
class SourceSoundBoard {
    private val sounds = LinkedHashMap<String, SourceSound>()

    /** The tile currently in focus, or null for the grid. */
    var focusKey: String? = null
        private set

    fun soundOf(key: String): SourceSound = sounds[key] ?: SourceSound()

    fun volume(key: String): Int = soundOf(key).volume

    fun isAudible(key: String): Boolean = soundOf(key).audible

    /** Engine level for [key]: 0 when the source must be silent. */
    fun volume01(key: String): Float = soundOf(key).volume01()

    /** The viewer turned the source on/off — from here on focus rules respect it (§39). */
    fun setAudible(key: String, audible: Boolean) {
        sounds[key] = soundOf(key).copy(audible = audible, manual = true)
    }

    fun setVolume(key: String, volume: Int) {
        sounds[key] = soundOf(key).copy(volume = volume.coerceIn(0, 100))
    }

    /**
     * Focus moved (§39): the new focus sounds by default, the old one falls silent unless
     * the viewer chose it themselves. Re-focusing the same source changes nothing.
     */
    fun focus(key: String?) {
        if (key == focusKey) return
        val previous = focusKey
        focusKey = key
        if (previous != null && previous != key) autoSound(previous, false)
        if (key != null) autoSound(key, true)
    }

    /** Sources no longer on screen lose their state; everything else is left alone. */
    fun prune(liveKeys: Set<String>) {
        sounds.keys.retainAll(liveKeys)
    }

    /** Applies the §39 default — never on a source the viewer has already spoken for. */
    private fun autoSound(key: String, audible: Boolean) {
        val state = soundOf(key)
        if (state.manual) return
        sounds[key] = state.copy(audible = audible)
    }
}
