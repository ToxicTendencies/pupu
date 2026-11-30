package app.pupu.watch.android

import android.graphics.Color

/**
 * Central palette — the visual constants of the fully programmatic UI (master-spec §82).
 *
 * Dark is the default theme (§83): the manifest theme (`Theme.Material.NoActionBar`) supplies
 * the window background, default text color and all widget styling (fields, dialogs, spinners,
 * seekbars), while this object holds what the app paints itself — surfaces, accents and text.
 */
object Ui {
    /** App background behind the scrollable body (matches the video letterbox). */
    const val BG = "#101014"

    /** Rounded room card surface. */
    const val CARD = "#1B2838"

    /** Accent: links, room code. */
    const val ACCENT = "#4A9EFF"

    /** Primary text. */
    const val TEXT = "#FFFFFF"

    /** Secondary text on the card. */
    const val TEXT_SECONDARY = "#9AB0C4"

    /** Subtle/hint text (empty states, hints). */
    const val HINT = "#8E8E93"

    /** Selected row background (queue, suggestions) — dark so light text stays readable. */
    const val SELECTION = "#2A3E5C"

    val bg: Int = Color.parseColor(BG)
    val card: Int = Color.parseColor(CARD)
    val accent: Int = Color.parseColor(ACCENT)
    val text: Int = Color.parseColor(TEXT)
    val textSecondary: Int = Color.parseColor(TEXT_SECONDARY)
    val hint: Int = Color.parseColor(HINT)
    val selection: Int = Color.parseColor(SELECTION)
}
