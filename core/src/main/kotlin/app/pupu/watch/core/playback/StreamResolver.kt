package app.pupu.watch.core.playback

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset

data class ResolvedStream(
    val kind: Kind,
    val url: String,
    /** Captions the provider itself serves (§69 «субтитры берутся из источника»). */
    val captions: List<ResolvedCaption> = emptyList(),
) {
    enum class Kind { HLS }

    fun proxied(prefix: String): String = prefix + URLEncoder.encode(url, "UTF-8")
}

/** One subtitle file published by the video's own service (e.g. RuTube's `captions` payload). */
data class ResolvedCaption(
    val title: String,
    val code: String,
    val url: String,
    val format: String,
)

/**
 * Resolves a room video reference into a direct media stream the local player can open.
 *
 * Providers are reached through their public HTTP endpoints instead of an embed iframe, which is
 * how the browser-embedded players get around "embedding disabled" and regional refusals. Every
 * call performs network I/O and therefore must run off the UI thread.
 */
object StreamResolver {
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    private val ALLOWED_MEDIA_HOST_SUFFIXES = listOf(
        "rutube.ru",
        "rtbcdn.ru",
        "vk.com",
        "vkvideo.ru",
        "mycdn.me",
        "okcdn.ru",
        // YouTube's own CDN: HLS manifests and segments of the native YouTube path.
        // googlevideo URLs are signed and bound to the viewer's IP, so they need no Referer.
        "googlevideo.com",
    )

    fun resolve(ref: PlaybackVideoRef): ResolvedStream? = when (ref.provider) {
        PlaybackProvider.RUTUBE -> resolveRutube(ref.id)
        PlaybackProvider.VK -> resolveVk(ref.ownerId, ref.id)
        else -> null
    }

    fun isAllowedMediaHost(host: String?): Boolean {
        val normalized = host?.lowercase()?.trimEnd('.') ?: return false
        if (normalized.isEmpty()) return false
        return ALLOWED_MEDIA_HOST_SUFFIXES.any { normalized == it || normalized.endsWith(".$it") }
    }

    /** Origin a provider CDN expects to see in `Referer`; null when the host is unknown. */
    fun refererFor(url: String): String? {
        val host = runCatching { URL(url).host?.lowercase() }.getOrNull() ?: return null
        val family = ALLOWED_MEDIA_HOST_SUFFIXES.firstOrNull {
            host == it || host.endsWith(".$it")
        } ?: return null
        return when (family) {
            "vk.com", "vkvideo.ru", "mycdn.me", "okcdn.ru" -> "https://vk.com/"
            "rutube.ru", "rtbcdn.ru" -> "https://rutube.ru/"
            // googlevideo.com: signed IP-bound URLs must be requested without a foreign Referer.
            else -> null
        }
    }

    private fun resolveRutube(id: String): ResolvedStream? {
        if (id.isBlank()) return null
        val body = httpGet(
            "https://rutube.ru/api/play/options/$id/",
            mapOf("Referer" to "https://rutube.ru/", "Accept" to "application/json"),
        ) ?: return null
        val root = runCatching { MiniJson.parse(body) }.getOrNull() ?: return null
        val stream = MiniJson.str(root, "video_balancer", "default")?.takeIf { it.startsWith("http") }
            ?: MiniJson.str(root, "video_balancer", "auto")?.takeIf { it.startsWith("http") }
            ?: return null
        return ResolvedStream(ResolvedStream.Kind.HLS, stream, captions = parseCaptions(root))
    }

    /** `captions: [{file, code, langTitle, format}]` — RuTube's own subtitle files (often auto). */
    private fun parseCaptions(root: Any?): List<ResolvedCaption> {
        val items = (root as? Map<*, *>)?.get("captions") as? List<*> ?: return emptyList()
        return items.mapNotNull { item ->
            val entry = item as? Map<*, *> ?: return@mapNotNull null
            val url = entry["file"] as? String ?: return@mapNotNull null
            if (!url.startsWith("http")) return@mapNotNull null
            ResolvedCaption(
                title = entry["langTitle"] as? String ?: "",
                code = entry["code"] as? String ?: "",
                url = url,
                format = (entry["format"] as? String ?: "srt").lowercase(),
            )
        }
    }

    /**
     * Downloads the provider's caption files and parses them into regular subtitle tracks, so
     * source captions land in the same «Дорожка» list as local files (§69/§70 UI, styling,
     * delay — all reused as-is). Network I/O: call off the UI thread.
     */
    fun captionTracks(captions: List<ResolvedCaption>): List<SubtitleTrack> =
        captions.mapNotNull { caption ->
            val referer = refererFor(caption.url)?.let { mapOf("Referer" to it) } ?: emptyMap()
            val body = httpGet(caption.url, referer) ?: return@mapNotNull null
            val name = (caption.title.ifBlank { caption.code }.ifBlank { "Субтитры" }) +
                "." + caption.format
            val parsed = Subtitles.parse(name, body) ?: return@mapNotNull null
            parsed.copy(
                id = "source::" + caption.url,
                language = parsed.language ?: caption.code.ifBlank { null },
            )
        }

    /**
     * VK's public API requires an access token for every method, but the anonymous embed page
     * `video_ext.php` embeds the ready-made CDN manifest (TS-preferred, `hls_fmp4` as a fallback).
     * The manifest URL is bound to the requesting IP, so resolution and playback must share a host.
     */
    private fun resolveVk(ownerId: String?, id: String): ResolvedStream? {
        if (ownerId.isNullOrBlank() || id.isBlank()) return null
        val body = httpGet(
            "https://vk.com/video_ext.php?oid=$ownerId&id=$id",
            mapOf(
                "Referer" to "https://vk.com/",
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "ru-RU,ru;q=0.9,en;q=0.8",
            ),
        ) ?: return null
        val stream = jsonStringValue(body, "\"hls\":\"")?.takeIf { it.startsWith("http") }
            ?: jsonStringValue(body, "\"hls_fmp4\":\"")?.takeIf { it.startsWith("http") }
            ?: return null
        return ResolvedStream(ResolvedStream.Kind.HLS, stream)
    }

    /** Reads a JSON string value that directly follows `key`, unescaping `\/`, `\\` and `\uXXXX`. */
    internal fun jsonStringValue(text: String, key: String): String? {
        if (key.isEmpty()) return null
        var from = 0
        while (true) {
            val at = text.indexOf(key, from, false)
            if (at < 0) return null
            val out = StringBuilder()
            var i = at + key.length
            var closed = false
            while (i < text.length) {
                val ch = text[i]
                if (ch == '"') {
                    closed = true
                    i++
                    break
                }
                if (ch == '\\' && i + 1 < text.length) {
                    val esc = text[i + 1]
                    when (esc) {
                        'u' -> {
                            val hex = text.substring(i + 2, minOf(i + 6, text.length))
                            hex.toIntOrNull(16)?.let { out.append(it.toChar()) }
                            i += 2 + hex.length
                        }
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        else -> out.append(esc)
                    }
                    if (esc != 'u') i += 2
                    continue
                }
                out.append(ch)
                i++
            }
            if (closed) return out.toString()
            from = at + key.length
        }
    }

    fun httpGet(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 4_000_000,
    ): String? {
        if (!isAllowedMediaHost(runCatching { URL(url).host }.getOrNull())) return null
        return runCatching {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 8_000
            connection.readTimeout = 12_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                val reader = connection.inputStream.bufferedReader(charsetOf(connection.contentType))
                reader.use {
                    val buffer = CharArray(8_192)
                    val out = StringBuilder()
                    while (out.length < maxBytes) {
                        val read = it.read(buffer, 0, minOf(buffer.size, maxBytes - out.length))
                        if (read < 0) break
                        out.append(buffer, 0, read)
                    }
                    out.toString()
                }
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

    private fun charsetOf(contentType: String?): Charset {
        val name = contentType
            ?.substringAfter("charset=", "")
            ?.substringBefore(';')
            ?.trim()
            ?.uppercase()
            .orEmpty()
        if (name.isEmpty()) return Charsets.UTF_8
        return runCatching { charset(name) }.getOrDefault(Charsets.UTF_8)
    }
}

/**
 * Rewrites an HLS playlist so every referenced resource points at the local same-origin proxy.
 * Relative references are resolved against the manifest URL first, which is what lets the browser
 * page (a different origin from the provider CDN) fetch segments without a CORS preflight.
 *
 * Also reads a master playlist's variant list: the desktop transcoder (no H.264 in the bundled
 * CEF) used to hand the whole master to ffmpeg, which picked an arbitrary — often the lowest —
 * rendition; every transcode now starts from a concrete variant chosen here.
 */
object HlsPlaylist {
    private val URI_ATTRIBUTE = Regex("""URI="([^"]+)""")
    private val BANDWIDTH_ATTRIBUTE = Regex("""BANDWIDTH=(\d+)""")
    private val RESOLUTION_ATTRIBUTE = Regex("""RESOLUTION=(\d+)x(\d+)""")
    private val AUDIO_GROUP_ATTRIBUTE = Regex("""AUDIO="([^"]+)"""")
    private val GROUP_ID_ATTRIBUTE = Regex("""GROUP-ID="([^"]+)"""")
    private val TYPE_ATTRIBUTE = Regex("""TYPE="?([A-Za-z-]+)"?""")

    /**
     * One `#EXT-X-STREAM-INF` entry of a master playlist. [audioUrl] is the media playlist of the
     * variant's `#EXT-X-MEDIA` audio group when the provider demuxes audio from video (YouTube's
     * master publishes video-only variants); null for muxed variants, where both tracks travel in
     * the same playlist and a single ffmpeg input already carries them.
     */
    data class Variant(
        val bandwidth: Int,
        val width: Int,
        val height: Int,
        val url: String,
        val audioUrl: String? = null,
    )

    fun rewrite(text: String, baseUrl: String, prefix: String): String {
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return text
        val out = StringBuilder(text.length + 512)
        var cursor = 0
        while (cursor <= text.length) {
            val eol = text.indexOf('\n', cursor).let { if (it < 0) text.length else it }
            val line = text.substring(cursor, eol).removeSuffix("\r")
            out.append(rewriteLine(line, base, prefix))
            if (eol >= text.length) break
            out.append('\n')
            cursor = eol + 1
        }
        return out.toString()
    }

    /** Variant list of a master playlist (empty for media playlists and garbage). */
    fun parseVariants(text: String, baseUrl: String): List<Variant> {
        if (!text.startsWith("#EXTM3U")) return emptyList()
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return emptyList()
        // Pass 1: audio groups. #EXT-X-MEDIA lines may sit above or below the variant lines, so
        // every group is collected before the first Variant is built.
        val audioGroups = LinkedHashMap<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val type = TYPE_ATTRIBUTE.find(line)?.groupValues?.get(1) ?: continue
            if (!type.equals("AUDIO", ignoreCase = true)) continue
            val group = GROUP_ID_ATTRIBUTE.find(line)?.groupValues?.get(1) ?: continue
            val uri = URI_ATTRIBUTE.find(line)?.groupValues?.get(1) ?: continue
            resolve(base, uri)?.let { audioGroups[group] = it }
        }
        val out = mutableListOf<Variant>()
        var bandwidth = -1
        var width = -1
        var height = -1
        var audioGroup: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                bandwidth = BANDWIDTH_ATTRIBUTE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                val resolution = RESOLUTION_ATTRIBUTE.find(line)
                width = resolution?.groupValues?.get(1)?.toIntOrNull() ?: -1
                height = resolution?.groupValues?.get(2)?.toIntOrNull() ?: -1
                audioGroup = AUDIO_GROUP_ATTRIBUTE.find(line)?.groupValues?.get(1)
            } else if (line.isNotEmpty() && !line.startsWith("#") && bandwidth >= 0) {
                val url = resolve(base, line)
                if (url != null) {
                    out += Variant(bandwidth, width, height, url, audioGroup?.let { audioGroups[it] })
                }
                bandwidth = -1
                audioGroup = null
            }
        }
        return out
    }

    /**
     * The transcode quality pick: `q = -1` → the highest bitrate (ffmpeg itself used to choose,
     * often the worst rendition), an in-range index → that variant, out of range (stale index
     * after the master changed) → the best variant too, so the transcode keeps playing instead
     * of falling back to the unplayable original URL.
     */
    fun pickVariant(variants: List<Variant>, q: Int): Variant? {
        if (variants.isEmpty()) return null
        if (q in variants.indices) return variants[q]
        return variants.maxByOrNull { it.bandwidth }
    }

    private fun rewriteLine(line: String, base: URI, prefix: String): String {
        if (line.isEmpty()) return line
        if (!line.startsWith("#")) return proxied(resolve(base, line), prefix)
        val attribute = URI_ATTRIBUTE.find(line) ?: return line
        val rewritten = proxied(resolve(base, attribute.groupValues[1]), prefix)
        if (rewritten.isEmpty()) return line
        return line.replace(attribute.value, """URI="$rewritten"""")
    }

    private fun resolve(base: URI, reference: String): String? {
        val trimmed = reference.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { base.resolve(trimmed).toString() }.getOrNull()
    }

    private fun proxied(absolute: String?, prefix: String): String {
        if (absolute == null) return ""
        return prefix + URLEncoder.encode(absolute, "UTF-8")
    }
}

/**
 * Minimal JSON reader: the core module has no third-party dependencies, and the provider payloads
 * only need objects, arrays, strings and numbers.
 */
internal object MiniJson {
    fun parse(text: String): Any? = Parser(text).parseValue()

    fun str(root: Any?, vararg path: String): String? {
        var current: Any? = root
        for (key in path) {
            current = (current as? Map<*, *>)?.get(key) ?: return null
        }
        return current as? String
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun parseValue(): Any? {
            skipWhitespace()
            if (index >= text.length) return null
            return when (text[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseKeyword("true", true)
                'f' -> parseKeyword("false", false)
                'n' -> parseKeyword("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                index++
                return result
            }
            while (index < text.length) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                result[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return result
                    }
                    else -> return result
                }
            }
            return result
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                index++
                return result
            }
            while (index < text.length) {
                result.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return result
                    }
                    else -> return result
                }
            }
            return result
        }

        private fun parseString(): String {
            expect('"')
            val out = StringBuilder()
            while (index < text.length) {
                val ch = text[index++]
                when {
                    ch == '"' -> return out.toString()
                    ch != '\\' -> out.append(ch)
                    else -> {
                        if (index >= text.length) break
                        when (val esc = text[index++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append(0x08.toChar())
                            'f' -> out.append(0x0C.toChar())
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                val hex = text.substring(index, minOf(index + 4, text.length))
                                index += hex.length
                                hex.toIntOrNull(16)?.let { out.append(it.toChar()) }
                            }
                            else -> out.append(esc)
                        }
                    }
                }
            }
            return out.toString()
        }

        private fun parseKeyword(keyword: String, value: Any?): Any? {
            if (text.startsWith(keyword, index)) {
                index += keyword.length
                return value
            }
            index = text.length
            return null
        }

        private fun parseNumber(): Any? {
            val start = index
            while (index < text.length && text[index] !in ",}] \t\r\n") index++
            val raw = text.substring(start, index)
            if (raw.isEmpty()) return null
            return raw.toLongOrNull() ?: raw.toDoubleOrNull()
        }

        private fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        private fun peek(): Char = if (index < text.length) text[index] else ' '

        private fun expect(char: Char) {
            skipWhitespace()
            if (index < text.length && text[index] == char) index++ else index = text.length
        }
    }
}
