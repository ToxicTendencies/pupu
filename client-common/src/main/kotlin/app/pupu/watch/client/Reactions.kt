package app.pupu.watch.client

/**
 * §126 (разрезы 3–5): the quick-reaction panel and the §77 local knobs — shared by both
 * boards so the two platforms never drift on defaults or on what a speed value means.
 *
 * Everything here is viewer-local (§77 «локальные»): nothing in this object ever reaches
 * the wire — only the emoji itself does, through `RoomClientController.sendReaction`.
 */
object Reactions {
    /** The panel of §2.21 — «быстрые эмодзи поверх контента». */
    val QUICK = listOf("👍", "❤", "😂", "😮", "😢", "🔥")

    /** §77 «скорость» 1 (медленно) .. 5 (быстро) → время подъёма в мс. */
    fun durationMs(speed: Int): Long = 3_500L - ((speed.coerceIn(1, 5) - 1) * 600L)

    /** §77 «плотность»: сколько реакций одновременно живёт на экране. */
    fun densityMax(density: Int): Int = density.coerceIn(2, 20)

    /** §77 «прозрачность» → 0..1. */
    fun opacity01(opacityPercent: Int): Float = (opacityPercent.coerceIn(30, 100)) / 100f
}
