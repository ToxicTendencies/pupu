package app.pupu.watch.core.playback

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

const val LOCAL_FILE_PATH_PREFIX = "/pupu-file/"

private const val MAX_HEADER_BYTES = 16 * 1024
private const val HEADER_READ_TIMEOUT_MS = 15_000
private const val IDLE_WRITE_TIMEOUT_MS = 30_000
private const val COPY_BUFFER_BYTES = 64 * 1024

fun isLocalFileUrl(url: String?): Boolean = localFileToken(url) != null

/**
 * Accepts both forms: a published `http://host:port/pupu-file/<token>` URL (client side) and the
 * bare `/pupu-file/<token>` request target (server side, `LocalMediaServer.dispatch`).
 */
fun localFileToken(url: String?): String? {
    val trimmed = url?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val path = if (trimmed.startsWith("http://", ignoreCase = true)) {
        val pathStart = trimmed.indexOf('/', 7)
        if (pathStart < 0) return null
        trimmed.substring(pathStart)
    } else {
        trimmed
    }
    if (!path.startsWith(LOCAL_FILE_PATH_PREFIX)) return null
    val token = path.substring(LOCAL_FILE_PATH_PREFIX.length)
        .substringBefore('?')
        .substringBefore('#')
    return token.ifBlank { null }
}

interface MediaSource : Closeable {
    val length: Long
    val contentType: String
    fun openStream(offset: Long): InputStream
}

class FileMediaSource(private val file: File) : MediaSource {
    override val length: Long get() = file.length()
    override val contentType: String = contentTypeFor(file.extension)

    override fun openStream(offset: Long): InputStream {
        val stream = FileInputStream(file)
        try {
            if (offset > 0) stream.channel.position(offset)
        } catch (failure: Throwable) {
            stream.close()
            throw failure
        }
        return stream
    }

    override fun close() = Unit
}

class LocalMediaServer(
    private val bindPort: Int = 0,
    private val bindAddress: InetAddress? = null,
    private val advertisedAddress: InetAddress? = null,
) : Closeable {
    private val shares = ConcurrentHashMap<String, MediaSource>()
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor = Executors.newCachedThreadPool { task ->
        Thread(task, "pupu-local-media").apply { isDaemon = true }
    }
    private var resolvedHost: String? = null

    val port: Int get() = serverSocket?.localPort ?: 0
    val host: String get() = resolvedHost ?: ""
    val isRunning: Boolean get() = running.get()
    val sharedCount: Int get() = shares.size

    fun start(): LocalMediaServer {
        if (!running.compareAndSet(false, true)) return this
        if (serverSocket == null && resolvedHost == null) {
            resolvedHost = advertisedAddress?.hostAddress ?: pickLanAddress()?.hostAddress
                ?: InetAddress.getLoopbackAddress().hostAddress
        }
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, bindPort))
        }
        serverSocket = socket
        acceptThread = Thread({ acceptLoop(socket) }, "pupu-local-media-accept").apply {
            isDaemon = true
            start()
        }
        return this
    }

    fun share(source: MediaSource, token: String = newToken()): String {
        check(!token.contains("/")) { "token must not contain '/'" }
        start()
        val previous = shares.put(token, source)
        if (previous != null && previous !== source) previous.close()
        return url(token)
    }

    fun shareUrl(token: String): String = url(token)

    fun revoke(token: String) {
        shares.remove(token)?.close()
    }

    fun revokeUrl(url: String) {
        localFileToken(url)?.let { revoke(it) }
    }

    fun containsToken(token: String): Boolean = shares.containsKey(token)

    fun revokeAll() {
        val sources = shares.keys.toList()
        for (token in sources) revoke(token)
        shares.clear()
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        revokeAll()
        val pool = executor
        pool.shutdownNow()
        runCatching { pool.awaitTermination(2, TimeUnit.SECONDS) }
        executor = Executors.newCachedThreadPool { task ->
            Thread(task, "pupu-local-media").apply { isDaemon = true }
        }
        resolvedHost = null
    }

    private fun url(token: String): String {
        start()
        val resolvedHostValue = requireNotNull(resolvedHost) { "local media server is not started" }
        return "http://$resolvedHostValue:$port$LOCAL_FILE_PATH_PREFIX$token"
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val connection = try {
                socket.accept()
            } catch (failure: Throwable) {
                if (running.get()) Unit
                return
            }
            executor.execute { serve(connection) }
        }
    }

    private fun serve(connection: Socket) {
        try {
            connection.use { socket ->
                // Streaming video: Nagle would otherwise hold small header writes back waiting for
                // an ACK, which shows up as the first frames stuttering.
                socket.tcpNoDelay = true
                socket.soTimeout = HEADER_READ_TIMEOUT_MS
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val request = readRequest(input) ?: return
                dispatch(request, output)
                output.flush()
            }
        } catch (failure: Throwable) {
            return
        }
    }

    private fun dispatch(request: HttpRequest, output: OutputStream) {
        val token = localFileToken(request.target)
        val source = token?.let { shares[it] }
        when {
            request.method != "GET" && request.method != "HEAD" ->
                sendError(output, 405, "Method Not Allowed", mapOf("Allow" to "GET, HEAD"))
            source == null -> sendError(output, 404, "Not Found", emptyMap())
            else -> sendMedia(request, source, output)
        }
    }

    private fun sendMedia(request: HttpRequest, source: MediaSource, output: OutputStream) {
        val total = source.length
        val header = request.headers["range"]
        val range = parseRange(header, total)
        if (range == null) {
            sendError(output, 416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */$total"))
            return
        }
        val partial = header != null
        val status = if (partial) 206 to "Partial Content" else 200 to "OK"
        val bodyLength = range.last - range.first + 1
        val headers = linkedMapOf(
            "Content-Type" to source.contentType,
            "Content-Length" to bodyLength.toString(),
            "Accept-Ranges" to "bytes",
            "Cache-Control" to "no-store",
        )
        if (partial) headers["Content-Range"] = "bytes ${range.first}-${range.last}/$total"
        writeHead(output, status.first, status.second, headers)
        if (request.method == "HEAD") return
        copyBody(source, range.first, bodyLength, output)
    }

    private fun copyBody(source: MediaSource, offset: Long, length: Long, output: OutputStream) {
        if (length <= 0) return
        val stream = source.openStream(offset)
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var remaining = length
        var lastProgress = System.currentTimeMillis()
        try {
            while (remaining > 0) {
                if (System.currentTimeMillis() - lastProgress > IDLE_WRITE_TIMEOUT_MS) return
                val chunk = minOf(buffer.size.toLong(), remaining).toInt()
                val read = stream.read(buffer, 0, chunk)
                if (read < 0) return
                if (read == 0) continue
                output.write(buffer, 0, read)
                remaining -= read
                lastProgress = System.currentTimeMillis()
            }
        } catch (failure: Throwable) {
            return
        } finally {
            runCatching { stream.close() }
        }
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        val head = readHead(input) ?: return null
        val lines = head.split("\r\n").ifEmpty { return null }
        val parts = lines.first().split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val target = parts[1]
        val headers = linkedMapOf<String, String>()
        for (line in lines.drop(1)) {
            val separator = line.indexOf(':')
            if (separator <= 0) continue
            headers[line.substring(0, separator).trim().lowercase()] = line.substring(separator + 1).trim()
        }
        return HttpRequest(method, target, headers)
    }

    private fun readHead(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(1024)
        var previous = -1
        while (buffer.size() < MAX_HEADER_BYTES) {
            val byte = input.read()
            if (byte < 0) return null
            buffer.write(byte)
            if (byte == '\n'.code) {
                if (previous == '\n'.code) return buffer.toString(Charsets.ISO_8859_1.name())
                if (previous == '\r'.code && buffer.size() >= 4 && endsWithBlankLine(buffer)) {
                    return buffer.toString(Charsets.ISO_8859_1.name())
                }
            }
            previous = byte
        }
        return null
    }

    private fun endsWithBlankLine(buffer: ByteArrayOutputStream): Boolean {
        val bytes = buffer.toByteArray()
        return bytes.size >= 4 &&
            bytes[bytes.size - 4] == '\r'.code.toByte() &&
            bytes[bytes.size - 3] == '\n'.code.toByte() &&
            bytes[bytes.size - 2] == '\r'.code.toByte() &&
            bytes[bytes.size - 1] == '\n'.code.toByte()
    }

    private fun sendError(output: OutputStream, status: Int, reason: String, headers: Map<String, String>) {
        val body = "$status $reason\n".toByteArray(Charsets.ISO_8859_1)
        val allHeaders = headers.toMutableMap()
        allHeaders["Content-Type"] = "text/plain; charset=iso-8859-1"
        allHeaders["Content-Length"] = body.size.toString()
        writeHead(output, status, reason, allHeaders)
        output.write(body)
    }

    private fun writeHead(output: OutputStream, status: Int, reason: String, headers: Map<String, String>) {
        val builder = StringBuilder()
        builder.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        for ((name, value) in headers) {
            builder.append(name).append(": ").append(value).append("\r\n")
        }
        builder.append("Connection: close\r\n\r\n")
        output.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private data class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
    )

    private data class ByteRange(val first: Long, val last: Long)

    companion object {
        private val SECURE_RANDOM = SecureRandom()

        fun newToken(): String {
            val bytes = ByteArray(16)
            SECURE_RANDOM.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        private fun parseRange(header: String?, total: Long): ByteRange? {
            if (header.isNullOrBlank()) return ByteRange(0, total - 1)
            val value = header.trim()
            if (!value.startsWith("bytes=", ignoreCase = true)) return ByteRange(0, total - 1)
            val spec = value.substring(6).trim()
            if (spec.contains(',')) return ByteRange(0, total - 1)
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val startText = spec.substring(0, dash).trim()
            val endText = spec.substring(dash + 1).trim()
            if (total <= 0) return null
            if (startText.isEmpty() && endText.isEmpty()) return null
            if (startText.isEmpty()) {
                val suffix = endText.toLongOrNull() ?: return null
                if (suffix <= 0) return null
                val first = (total - suffix).coerceAtLeast(0)
                return ByteRange(first, total - 1)
            }
            val first = startText.toLongOrNull() ?: return null
            if (first < 0 || first >= total) return null
            val last = if (endText.isEmpty()) {
                total - 1
            } else {
                val requested = endText.toLongOrNull() ?: return null
                if (requested < first) return null
                minOf(requested, total - 1)
            }
            return ByteRange(first, last)
        }
    }
}

fun pickLanAddress(): Inet4Address? {
    val candidates = mutableListOf<Inet4Address>()
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (network in interfaces) {
            if (!network.isUp || network.isLoopback) continue
            val name = network.name.orEmpty().lowercase()
            if (VIRTUAL_INTERFACE_PREFIXES.any { name.startsWith(it) }) continue
            for (address in network.inetAddresses) {
                if (address !is Inet4Address) continue
                if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                candidates += address
            }
        }
    } catch (failure: Throwable) {
        return null
    }
    return candidates.firstOrNull { it.isSiteLocalAddress } ?: candidates.firstOrNull()
}

private val VIRTUAL_INTERFACE_PREFIXES = listOf(
    "veth", "docker", "br-", "virbr", "vmnet", "vnet", "vboxnet",
    "tun", "tap", "wg", "zt", "tailscale", "wsl",
)

private fun contentTypeFor(extension: String): String {
    return when (extension.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mov", "qt" -> "video/quicktime"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "wmv" -> "video/x-ms-wmv"
        "mpg", "mpeg" -> "video/mpeg"
        "3gp" -> "video/3gpp"
        "ogv" -> "video/ogg"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "ogg", "oga" -> "audio/ogg"
        "wav" -> "audio/wav"
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        else -> "application/octet-stream"
    }
}
