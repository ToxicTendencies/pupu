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
    /** §80 (Windows floating window): last bounds as `x,y,w,h` — restored on the next entry. */
    val floatingBounds: String? = null,
    /** §80: opacity of the floating window in percent (40..100). */
    val floatingOpacity: Int = 100,
    /** §77: local reaction settings — включение · плотность (одновременно) · размер ·
     *  прозрачность · скорость. Nothing here is ever synced (§38-style viewer-local). */
    val reactionsEnabled: Boolean = true,
    val reactionsDensity: Int = 8,
    val reactionsSize: Int = 40,
    val reactionsOpacity: Int = 100,
    val reactionsSpeed: Int = 3,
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
                floatingBounds = p.getProperty("player.floatingBounds"),
                floatingOpacity = p.getProperty("player.floatingOpacity")?.toIntOrNull()
                    ?.coerceIn(40, 100) ?: defaults.floatingOpacity,
                reactionsEnabled = p.getProperty("player.reactionsEnabled")?.toBooleanStrictOrNull()
                    ?: defaults.reactionsEnabled,
                reactionsDensity = p.getProperty("player.reactionsDensity")?.toIntOrNull()
                    ?.coerceIn(2, 20) ?: defaults.reactionsDensity,
                reactionsSize = p.getProperty("player.reactionsSize")?.toIntOrNull()
                    ?.coerceIn(24, 72) ?: defaults.reactionsSize,
                reactionsOpacity = p.getProperty("player.reactionsOpacity")?.toIntOrNull()
                    ?.coerceIn(30, 100) ?: defaults.reactionsOpacity,
                reactionsSpeed = p.getProperty("player.reactionsSpeed")?.toIntOrNull()
                    ?.coerceIn(1, 5) ?: defaults.reactionsSpeed,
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
            preferences.floatingBounds?.let { setProperty("player.floatingBounds", it) }
            setProperty("player.floatingOpacity", preferences.floatingOpacity.toString())
            setProperty("player.reactionsEnabled", preferences.reactionsEnabled.toString())
            setProperty("player.reactionsDensity", preferences.reactionsDensity.toString())
            setProperty("player.reactionsSize", preferences.reactionsSize.toString())
            setProperty("player.reactionsOpacity", preferences.reactionsOpacity.toString())
            setProperty("player.reactionsSpeed", preferences.reactionsSpeed.toString())
        }
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile ?: File("."), "${file.name}.tmp")
        FileOutputStream(temp).use { stream -> p.store(stream, null); stream.fd.sync() }
        if (file.exists() && !file.delete()) error("Cannot replace ${file.absolutePath}")
        if (!temp.renameTo(file)) error("Cannot commit ${file.absolutePath}")
    }

    companion object { private const val FORMAT = "pupu-player-preferences-v1" }
}
