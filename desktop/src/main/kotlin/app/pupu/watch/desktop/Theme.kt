package app.pupu.watch.desktop

import java.awt.Color

/**
 * Central palette — one place for the visual constants every screen shares (master-spec §82),
 * so the dark theme (§83, default since b22.10.7) and any future light variant flip this object
 * instead of dozens of scattered literals.
 *
 * The widget chrome (panels, dialogs, fields, lists, scrollbars) is themed by FlatLaf Dark —
 * see `applySystemLookAndFeel()` in Main.kt. What lives here is what the app styles by hand:
 * the media well around the picture, secondary text on dark surfaces and the status accents.
 */
object Ui {
    /** Video card, CEF container and empty card — the media well behind the picture. */
    val videoBg = Color(0x20, 0x20, 0x24)

    /** Transport strip under the video. */
    val videoBar = Color(0x28, 0x28, 0x2E)

    /** Subtitle strip background. */
    val subtitleStrip = Color(0x18, 0x18, 0x1C)

    /** Secondary text drawn on the media well. */
    val onVideo = Color(0xC0, 0xC0, 0xC8)

    /** Accent: links, room code. */
    val accent = Color(0x4A, 0x9E, 0xFF)

    /** Subtle/secondary text on dark surfaces. */
    val hint = Color(0x9E, 0x9E, 0x9E)

    /** Connection status colors — chosen for contrast on the dark FlatLaf background. */
    val connected = Color(0x66, 0xBB, 0x6A)
    val busy = Color(0xFF, 0xA7, 0x26)
    val connectionError = Color(0xEF, 0x53, 0x50)
}
