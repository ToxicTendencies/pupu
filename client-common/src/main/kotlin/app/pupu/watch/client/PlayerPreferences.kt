package app.pupu.watch.client

import app.pupu.watch.core.playback.SubtitleAppearance
import app.pupu.watch.core.playback.SubtitlePosition
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

/**
 * Viewer-local player settings (master-spec §38 «громкость источника регулируется зрителем
 * отдельно», §67 «сохранение позиции»-смежные настройки, §70 локальное оформление субтитров).
 *
 * Ничего из этого не попадает в wire-протокол: настройки принадлежат установке.
 */
data class PlayerPreferences(
    val volume: Int = 80,
    val muted: Boolean = false,
    val subtitlesEnabled: Boolean = true,
    val subtitleAppearance: SubtitleAppearance = SubtitleAppearance(),
    val youtubeCaptions: Boolean = false,
    /** §62: mask passwords/payment inputs in the frames sent from this device's site (on by default). */
    val pageMaskInputs: Boolean = true,
) {
    /** Volume is stored 0..100 and always clamped before it reaches a player engine. */
    fun normalizedVolume(): Int = volume.coerceIn(0, 100)
}

class FilePlayerPreferencesStore(private val file: File) {
    fun load(): PlayerPreferences {
        if (!file.isFile) return PlayerPreferences()
        return runCatching {
            val p = Properties().also { FileInputStream(file).use(it::load) }
            if (p.getProperty("format") != FORMAT) return PlayerPreferences()
            val defaults = PlayerPreferences()
            PlayerPreferences(
                volume = p.getProperty("player.volume")?.toIntOrNull()?.coerceIn(0, 100) ?: defaults.volume,
                muted = p.getProperty("player.muted")?.toBooleanStrictOrNull() ?: defaults.muted,
                subtitlesEnabled = p.getProperty("player.subtitlesEnabled")?.toBooleanStrictOrNull() ?: defaults.subtitlesEnabled,
                subtitleAppearance = SubtitleAppearance(
                    scale = p.getProperty("player.sub.scale")?.toDoubleOrNull()?.coerceIn(0.6, 2.5)
                        ?: defaults.subtitleAppearance.scale,
                    textColor = p.getProperty("player.sub.text") ?: defaults.subtitleAppearance.textColor,
                    backgroundColor = p.getProperty("player.sub.bg") ?: defaults.subtitleAppearance.backgroundColor,
                    backgroundOpacity = p.getProperty("player.sub.bgOpacity")?.toDoubleOrNull()?.coerceIn(0.0, 1.0)
                        ?: defaults.subtitleAppearance.backgroundOpacity,
                    outline = p.getProperty("player.sub.outline")?.toBooleanStrictOrNull()
                        ?: defaults.subtitleAppearance.outline,
                    position = p.getProperty("player.sub.position")?.let {
                        runCatching { SubtitlePosition.valueOf(it) }.getOrNull()
                    } ?: defaults.subtitleAppearance.position,
                    offsetMs = p.getProperty("player.sub.offsetMs")?.toLongOrNull()?.coerceIn(-30_000L, 30_000L)
                        ?: defaults.subtitleAppearance.offsetMs,
                    offsetYdp = p.getProperty("player.sub.offsetYdp")?.toIntOrNull()?.coerceIn(-200, 200)
                        ?: defaults.subtitleAppearance.offsetYdp,
                ),
                youtubeCaptions = p.getProperty("player.youtubeCaptions")?.toBooleanStrictOrNull()
                    ?: defaults.youtubeCaptions,
                pageMaskInputs = p.getProperty("player.pageMaskInputs")?.toBooleanStrictOrNull()
                    ?: defaults.pageMaskInputs,
            )
        }.getOrDefault(PlayerPreferences())
    }

    fun save(preferences: PlayerPreferences) {
        val appearance = preferences.subtitleAppearance
        val p = Properties().apply {
            setProperty("format", FORMAT)
            setProperty("player.volume", preferences.normalizedVolume().toString())
            setProperty("player.muted", preferences.muted.toString())
            setProperty("player.subtitlesEnabled", preferences.subtitlesEnabled.toString())
            setProperty("player.sub.scale", appearance.scale.toString())
            setProperty("player.sub.text", appearance.textColor)
            setProperty("player.sub.bg", appearance.backgroundColor)
            setProperty("player.sub.bgOpacity", appearance.backgroundOpacity.toString())
            setProperty("player.sub.outline", appearance.outline.toString())
            setProperty("player.sub.position", appearance.position.name)
            setProperty("player.sub.offsetMs", appearance.offsetMs.toString())
            setProperty("player.sub.offsetYdp", appearance.offsetYdp.toString())
            setProperty("player.youtubeCaptions", preferences.youtubeCaptions.toString())
            setProperty("player.pageMaskInputs", preferences.pageMaskInputs.toString())
        }
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile ?: File("."), "${file.name}.tmp")
        FileOutputStream(temp).use { stream -> p.store(stream, null); stream.fd.sync() }
        if (file.exists() && !file.delete()) error("Cannot replace ${file.absolutePath}")
        if (!temp.renameTo(file)) error("Cannot commit ${file.absolutePath}")
    }

    companion object { private const val FORMAT = "pupu-player-preferences-v1" }
}
