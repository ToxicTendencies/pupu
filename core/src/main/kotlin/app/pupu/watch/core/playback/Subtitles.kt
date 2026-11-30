package app.pupu.watch.core.playback

/**
 * Local subtitle support for the in-app player (master-spec §69 "внешние файлы" and §70
 * "локальное оформление").
 *
 * The player loads subtitle files (.srt / .vtt) chosen by the viewer, keeps them as tracks and
 * renders the active cue locally. Nothing here travels over the wire: subtitle tracks and their
 * appearance are viewer-local by design (§70 — "Это не меняет отображение у других").
 */
data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)

/** One loaded subtitle file: its display label plus parsed cues ordered by start time. */
data class SubtitleTrack(
    val id: String,
    val label: String,
    val language: String?,
    val cues: List<SubtitleCue>,
) {
    /**
     * Cue shown at [positionMs], honouring the viewer's time shift (§70 "временной сдвиг").
     * A cue owns the half-open interval [start, end).
     */
    fun cueAt(positionMs: Long, delayMs: Long = 0): SubtitleCue? {
        val probe = positionMs - delayMs
        if (cues.isEmpty() || probe < 0) return null
        var low = 0
        var high = cues.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (cues[mid].startMs <= probe) low = mid + 1 else high = mid
        }
        // `low` is the first cue starting after the probe; the answer is at or before it.
        // Walk back far enough to also cover overlapping cues, with a sanity bound.
        var index = low - 1
        var steps = 0
        while (index >= 0 && steps < 64) {
            val cue = cues[index]
            if (cue.startMs <= probe && probe < cue.endMs) return cue
            index--
            steps++
        }
        return null
    }
}

/** Viewer-local subtitle appearance (§70): never leaves the device. */
data class SubtitleAppearance(
    val scale: Double = 1.0,
    val textColor: String = "#FFFFFF",
    val backgroundColor: String = "#000000",
    val backgroundOpacity: Double = 0.65,
    val outline: Boolean = true,
    val position: SubtitlePosition = SubtitlePosition.BOTTOM,
    val offsetMs: Long = 0L,
    val offsetYdp: Int = 0,
) {
    fun withScale(value: Double) = copy(scale = value.coerceIn(0.6, 2.5))
    fun withBackgroundOpacity(value: Double) = copy(backgroundOpacity = value.coerceIn(0.0, 1.0))
    fun withOffsetMs(value: Long) = copy(offsetMs = value.coerceIn(-30_000L, 30_000L))
    fun withOffsetYdp(value: Int) = copy(offsetYdp = value.coerceIn(-200, 200))
    fun withPosition(value: SubtitlePosition) = copy(position = value)
    fun withColors(text: String?, background: String?) = copy(
        textColor = normalizeHex(text, textColor),
        backgroundColor = normalizeHex(background, backgroundColor),
    )

    /** `#RRGGBB` with opacity folded in, e.g. `rgba(0,0,0,0.65)` — used by web-style renderers. */
    fun backgroundRgba(): String {
        val (r, g, b) = hexToRgb(backgroundColor)
        val a = backgroundOpacity.coerceIn(0.0, 1.0)
        return "rgba($r,$g,$b,${String.format(java.util.Locale.ROOT, "%.2f", a)})"
    }

    /** `#AARRGGBB` — Android's `Color.parseColor` format with opacity folded in. */
    fun backgroundArgb(): String {
        val (r, g, b) = hexToRgb(backgroundColor)
        val alpha = (backgroundOpacity.coerceIn(0.0, 1.0) * 255).toInt()
        return "#%02X%02X%02X%02X".format(alpha, r, g, b)
    }

    private fun normalizeHex(value: String?, fallback: String): String {
        val raw = value?.trim()?.removePrefix("#") ?: return fallback
        if (raw.length != 6 || raw.any { it !in "0123456789abcdefABCDEF" }) return fallback
        return "#${raw.uppercase()}"
    }

    private fun hexToRgb(hex: String): Triple<Int, Int, Int> {
        val raw = hex.removePrefix("#")
        if (raw.length != 6) return Triple(0, 0, 0)
        return runCatching {
            Triple(raw.substring(0, 2).toInt(16), raw.substring(2, 4).toInt(16), raw.substring(4, 6).toInt(16))
        }.getOrDefault(Triple(0, 0, 0))
    }
}

enum class SubtitlePosition { TOP, MIDDLE, BOTTOM }

object Subtitles {

    private val timeToken = Regex("""(?:(\d{1,2}):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})""")

    /** Parses `.srt` or `.vtt` content; returns `null` when no cue could be extracted. */
    fun parse(fileName: String, content: String): SubtitleTrack? {
        val normalized = content.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val cues = ArrayList<SubtitleCue>()
        for (block in normalized.split("\n\n")) {
            val lines = block.trim().lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) continue
            val timingIndex = lines.indexOfFirst { it.contains("-->") }
            if (timingIndex < 0) continue
            val timing = lines[timingIndex]
            val arrow = timing.indexOf("-->")
            val start = parseTimestamp(timing.substring(0, arrow)) ?: continue
            val rest = timing.substring(arrow + 3)
            val endToken = timeToken.find(rest)?.value ?: continue
            val end = parseTimestamp(endToken) ?: continue
            if (end <= start) continue
            val text = lines.drop(timingIndex + 1)
                .joinToString("\n") { stripMarkup(it) }
                .trim()
            if (text.isEmpty()) continue
            cues += SubtitleCue(start, end, text)
        }
        if (cues.isEmpty()) return null
        cues.sortBy { it.startMs }
        val label = fileName.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
            .ifBlank { fileName }
        return SubtitleTrack(
            id = "sub-${fileName}-${cues.size}-${cues.first().startMs}",
            label = label,
            language = languageFromName(label),
            cues = cues,
        )
    }

    /** Parses `hh:mm:ss,mmm`, `mm:ss.mmm` and friends; `null` when the token is not a timestamp. */
    fun parseTimestamp(token: String): Long? {
        val match = timeToken.find(token.trim()) ?: return null
        val hours = match.groupValues[1].ifBlank { "0" }
        val minutes = match.groupValues[2]
        val seconds = match.groupValues[3]
        val millis = match.groupValues[4]
        val fraction = when (millis.length) {
            1 -> millis.toLong() * 100
            2 -> millis.toLong() * 10
            else -> millis.toLong()
        }
        val hourValue = hours.toLongOrNull() ?: return null
        val minuteValue = minutes.toLongOrNull() ?: return null
        val secondValue = seconds.toLongOrNull() ?: return null
        if (minuteValue > 59 || secondValue > 59) return null
        return hourValue * 3_600_000 + minuteValue * 60_000 + secondValue * 1_000 + fraction
    }

    private fun stripMarkup(line: String): String = line
        .replace(Regex("""<[^>]+>"""), "")
        .replace(Regex("""\{[^}]+}"""), "")
        .trim()

    /**
     * `Movie.en` → `en`, `movie_ru` → `ru`, plain names stay language-less.
     * Only short ASCII codes are treated as a language.
     */
    private fun languageFromName(label: String): String? {
        val tail = label.substringAfterLast('.', "").ifEmpty { label.substringAfterLast('_', "") }
        val suffix = tail.lowercase()
        if (suffix.length in 2..3 && suffix.all { it in "abcdefghijklmnopqrstuvwxyz" }) return suffix
        return null
    }
}
