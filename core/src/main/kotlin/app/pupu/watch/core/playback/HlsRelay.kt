package app.pupu.watch.core.playback

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder

/**
 * One proxied HLS response. Either the whole payload is ready in [body] (manifests, errors,
 * scripts) or it is streamed lazily through [openStream] (segments, transcoded WebM).
 *
 * Closing releases the upstream connection / transcoding process. Both hosts call [serve] and
 * then translate the outcome into their own transport: the desktop writes it to a loopback
 * HttpExchange, Android hands the stream to WebViewClient.shouldInterceptRequest.
 */
class RelayOutcome(
    val status: Int,
    val reason: String,
    val contentType: String,
    val headers: Map<String, String>,
    val body: ByteArray?,
    /** 0 when the length is unknown (chunked / streamed). */
    val contentLength: Long,
    private val streamFactory: (() -> InputStream)? = null,
    private val onClose: () -> Unit = {},
) : Closeable {
    private var opened: InputStream? = null
    private var closed = false

    fun openStream(): InputStream {
        body?.let { return ByteArrayInputStream(it) }
        opened?.let { return it }
        val factory = requireNotNull(streamFactory) { "relay outcome has neither body nor stream" }
        opened = factory()
        return requireNotNull(opened)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { opened?.close() }
        runCatching { onClose() }
    }
}

/**
 * Same-origin relay for direct HLS streams.
 *
 * The player page lives on the app origin while the provider CDN answers CORS only for its own
 * origins — routing manifests and segments through this endpoint keeps every hls.js request on the
 * page origin, so no preflight is ever made. Reused verbatim by desktop (loopback HTTP server)
 * and Android (WebView request interception), where no local port can be opened.
 */
object HlsRelay {
    const val PATH = "/hls"
    const val SCRIPT_PATH = "/hls.js"
    const val PARAM = "u"
    const val PARAM_FMT = "fmt"
    const val PARAM_POS = "pos"
    /** `levels=1` → the master playlist's variant list as JSON (quality selector in the page). */
    const val PARAM_LEVELS = "levels"
    /** `q=<index>` → transcode that variant; absent/-1 → the highest bitrate. */
    const val PARAM_QUALITY = "q"
    const val TRANSCODE_FMT = "webm"
    const val HEADER_DURATION = "X-Pupu-Duration"
    const val HEADER_CODECS = "X-Pupu-Codecs"
    const val MIMETYPE_M3U8 = "application/vnd.apple.mpegurl; charset=utf-8"
    const val MIMETYPE_JS = "application/javascript; charset=utf-8"

    private const val MAX_DURATION_HOPS = 2
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 20_000

    private val FORWARDED_HEADERS = setOf(
        "content-range",
        "accept-ranges",
        "cache-control",
        "etag",
        "last-modified",
    )

    /** Proxy prefix a page hands to hls.js / the transcode loader, e.g. `http://127.0.0.1:8080/hls?u=`. */
    fun prefix(origin: String): String = "${origin.trimEnd('/')}$PATH?$PARAM="

    fun script(): ByteArray = HlsRelay::class.java.getResourceAsStream("/hls.min.js")
        ?.use { it.readBytes() }
        ?: ByteArray(0)

    fun param(query: String?, name: String): String? = query
        ?.split('&')
        ?.firstOrNull { it.startsWith("$name=") }
        ?.substring(name.length + 1)
        ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }

    /**
     * Shared request entry point. Validates the target against the media host allowlist, honours
     * `fmt=webm` (local transcode for engines without H.264), `levels=1` (master variant list for
     * the quality selector) and otherwise relays upstream.
     */
    fun serve(query: String?, range: String?, prefix: String): RelayOutcome {
        val target = param(query, PARAM)
        if (target.isNullOrBlank() || !target.startsWith("http")) return text(400, "missing stream")
        if (!StreamResolver.isAllowedMediaHost(runCatching { URL(target).host }.getOrNull())) {
            return text(403, "host not allowed")
        }
        if (param(query, PARAM_LEVELS) != null) {
            val bytes = levelsJson(variantsOf(target)).toByteArray(Charsets.UTF_8)
            return RelayOutcome(200, "OK", "application/json; charset=utf-8", emptyMap(), bytes, bytes.size.toLong())
        }
        if (param(query, PARAM_FMT) == TRANSCODE_FMT) {
            val position = param(query, PARAM_POS)?.toDoubleOrNull() ?: 0.0
            val quality = param(query, PARAM_QUALITY)?.toIntOrNull() ?: -1
            // ffmpeg handed a master playlist picks an arbitrary (often the lowest) rendition —
            // resolve the requested quality (or the highest bitrate) to a concrete media URL.
            // A demuxed master (YouTube) keeps audio in #EXT-X-MEDIA: passing the video-only
            // variant alone yields WebM without opus, which Chromium refuses to append.
            val variant = HlsPlaylist.pickVariant(variantsOf(target), quality)
            WebmTranscoder.start(variant?.url ?: target, position, variant?.audioUrl)?.let { return it }
            return text(
                501,
                "транскодер недоступен: ffmpeg не нашёлся — он лежит рядом с программой " +
                    "(папка app) либо в ~/.pupu-watch/bin или PATH; можно задать -Dpupu.ffmpeg",
            )
        }
        return relay(target, range, prefix)
    }

    /** `{"i":…,"h":…,"bw":…}` entries — the exact key order the page's parsers expect. */
    fun levelsJson(variants: List<HlsPlaylist.Variant>): String = buildString {
        append('[')
        variants.forEachIndexed { index, variant ->
            if (index > 0) append(',')
            append("{\"i\":").append(index)
            append(",\"h\":").append(variant.height)
            append(",\"bw\":").append(variant.bandwidth)
            append('}')
        }
        append(']')
    }

    /** Master playlists are immutable per URL; fetch once, parse for every quality/transcode request. */
    private val variantCache = java.util.concurrent.ConcurrentHashMap<String, List<HlsPlaylist.Variant>>()

    private fun variantsOf(target: String): List<HlsPlaylist.Variant> {
        variantCache[target]?.let { return it }
        val text = fetchText(target) ?: return emptyList()
        val variants = HlsPlaylist.parseVariants(text, target)
        if (variants.isNotEmpty()) variantCache[target] = variants
        return variants
    }

    private fun relay(target: String, range: String?, prefix: String): RelayOutcome {
        val connection = openUpstream(target, range)
        val status = try {
            connection.responseCode
        } catch (failure: Throwable) {
            runCatching { connection.disconnect() }
            return text(502, "upstream unreachable")
        }
        if (status !in 200..299) {
            val detail = runCatching { connection.errorStream?.use { it.readBytes() }?.size ?: 0 }.getOrDefault(0)
            runCatching { connection.disconnect() }
            return text(if (status == 404) 404 else 502, "upstream $status ($detail bytes)")
        }

        val contentType = connection.contentType.orEmpty()
        if (isManifest(target, contentType)) {
            val manifest = runCatching { connection.inputStream.use { it.readBytes() } }.getOrNull()
            runCatching { connection.disconnect() }
            if (manifest == null) return text(502, "manifest read failed")
            val rewritten = HlsPlaylist.rewrite(
                manifest.toString(Charsets.UTF_8),
                target,
                prefix,
            )
            val bytes = rewritten.toByteArray(Charsets.UTF_8)
            return RelayOutcome(200, "OK", MIMETYPE_M3U8, emptyMap(), bytes, bytes.size.toLong())
        }

        val length = connection.contentLengthLong
        return RelayOutcome(
            status = 200,
            reason = "OK",
            contentType = contentType,
            headers = forwardHeaders(connection),
            body = null,
            contentLength = if (length > 0) length else 0L,
            streamFactory = { connection.inputStream },
            onClose = { connection.disconnect() },
        )
    }

    /**
     * HLS duration in seconds: sum of `#EXTINF` entries, following one master → variant hop.
     * Unknown (live playlists, blocked upstream) yields 0.0 — the page then keeps its own clock.
     */
    fun durationSeconds(target: String, hop: Int = 0): Double {
        val text = fetchText(target) ?: return 0.0
        if (!text.startsWith("#EXTM3U")) return 0.0
        if (hop < MAX_DURATION_HOPS && text.contains("#EXT-X-STREAM-INF")) {
            val variant = text.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return 0.0
            val child = runCatching { URI(target).resolve(variant).toString() }.getOrDefault(variant)
            return durationSeconds(child, hop + 1)
        }
        return playlistDurationSeconds(text)
    }

    /** Sum of `#EXTINF` entries of a media playlist; 0.0 for anything else (live, garbage). */
    fun playlistDurationSeconds(text: String): Double {
        if (!text.startsWith("#EXTM3U")) return 0.0
        return text.lineSequence()
            .filter { it.startsWith("#EXTINF:") }
            .mapNotNull { it.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() }
            .sum()
    }

    private fun fetchText(target: String): String? {
        if (!StreamResolver.isAllowedMediaHost(runCatching { URL(target).host }.getOrNull())) return null
        val connection = openUpstream(target, range = null)
        return try {
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        } catch (failure: Throwable) {
            null
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun openUpstream(target: String, range: String?): HttpURLConnection {
        val connection = URL(target).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", StreamResolver.USER_AGENT)
        StreamResolver.refererFor(target)?.let { connection.setRequestProperty("Referer", it) }
        connection.setRequestProperty("Accept-Encoding", "identity")
        if (!range.isNullOrBlank()) connection.setRequestProperty("Range", range)
        return connection
    }

    private fun forwardHeaders(connection: HttpURLConnection): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        connection.headerFields?.forEach { (key, values) ->
            if (key.isNullOrBlank()) return@forEach
            if (key.lowercase() !in FORWARDED_HEADERS) return@forEach
            values.forEach { value -> headers[key] = value }
        }
        return headers
    }

    private fun isManifest(target: String, contentType: String): Boolean {
        if (contentType.contains("mpegurl", ignoreCase = true)) return true
        val path = runCatching { URL(target).path.lowercase() }.getOrDefault("")
        return path.endsWith(".m3u8")
    }

    private fun text(status: Int, message: String): RelayOutcome {
        val reason = when (status) {
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            501 -> "Not Implemented"
            else -> "Bad Gateway"
        }
        val bytes = "$status $message\n".toByteArray(Charsets.UTF_8)
        return RelayOutcome(status, reason, "text/plain; charset=utf-8", emptyMap(), bytes, bytes.size.toLong())
    }
}
