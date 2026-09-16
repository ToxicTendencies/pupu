package app.pupu.watch.core.network.ws

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

interface WebSocketListener {
    fun onOpen() {}
    fun onText(text: String) {}
    fun onPong() {}
    fun onClosed(code: Int, reason: String) {}
    fun onFailure(error: Throwable) {}
}

/**
 * Small RFC 6455 client for the app's own backend. Uses only APIs available on JVM/Android.
 * TLS certificate verification remains enabled; this class never installs a permissive trust manager.
 */
class SimpleWebSocketClient(
    private val uri: URI,
    private val listener: WebSocketListener,
    private val connectTimeoutMs: Int = 10_000,
    private val maxMessageBytes: Int = 512 * 1024,
) : AutoCloseable {
    private val random = SecureRandom()
    private val writeLock = Any()
    @Volatile private var socket: Socket? = null
    @Volatile private var output: BufferedOutputStream? = null
    @Volatile private var closed = false

    init {
        require(uri.scheme == "ws" || uri.scheme == "wss") { "Only ws:// and wss:// are supported" }
        require(!uri.host.isNullOrBlank()) { "WebSocket URI must contain a host" }
    }

    fun connect() {
        check(socket == null) { "Already connected" }
        try {
            val connectedSocket = createSocket()
            val input = BufferedInputStream(connectedSocket.getInputStream())
            val out = BufferedOutputStream(connectedSocket.getOutputStream())
            performHandshake(input, out)
            socket = connectedSocket
            output = out
            listener.onOpen()
            thread(name = "pupu-websocket-reader", isDaemon = true) { readLoop(input) }
        } catch (t: Throwable) {
            closeSilently()
            listener.onFailure(t)
            throw t
        }
    }

    fun sendText(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
    fun ping(payload: ByteArray = ByteArray(0)) {
        require(payload.size <= 125)
        sendFrame(0x9, payload)
    }

    override fun close() { close(1000, "") }

    /** Closes the underlying socket without a WebSocket close frame, modelling a real network loss. */
    fun abort() {
        if (closed) return
        closeSilently()
    }

    fun close(code: Int, reason: String) {
        if (closed) return
        runCatching {
            val reasonBytes = reason.toByteArray(Charsets.UTF_8).let { if (it.size <= 123) it else it.copyOf(123) }
            val payload = ByteBuffer.allocate(2 + reasonBytes.size).putShort(code.toShort()).put(reasonBytes).array()
            sendFrame(0x8, payload)
        }
        closed = true
        closeSilently()
    }

    private fun createSocket(): Socket {
        val host = uri.host
        val port = if (uri.port >= 0) uri.port else if (uri.scheme == "wss") 443 else 80
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), connectTimeoutMs)
        plain.tcpNoDelay = true
        if (uri.scheme == "ws") return plain
        val ssl = SSLSocketFactory.getDefault().let { it as SSLSocketFactory }
            .createSocket(plain, host, port, true) as SSLSocket
        ssl.useClientMode = true
        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        ssl.startHandshake()
        return ssl
    }

    private fun performHandshake(input: BufferedInputStream, out: BufferedOutputStream) {
        val key = ByteArray(16).also(random::nextBytes).let { Base64.getEncoder().encodeToString(it) }
        val path = buildString {
            append(if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath)
            if (!uri.rawQuery.isNullOrEmpty()) append('?').append(uri.rawQuery)
        }
        val defaultPort = if (uri.scheme == "wss") 443 else 80
        val port = if (uri.port >= 0) uri.port else defaultPort
        val hostHeader = if (port == defaultPort) uri.host else "${uri.host}:$port"
        val request = buildString {
            append("GET $path HTTP/1.1\r\n")
            append("Host: $hostHeader\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: $key\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("User-Agent: PupuWatch/0.1\r\n")
            append("\r\n")
        }
        out.write(request.toByteArray(Charsets.US_ASCII))
        out.flush()

        val headerBytes = readHttpHeader(input)
        val lines = headerBytes.toString(Charsets.ISO_8859_1).split("\r\n")
        val status = lines.firstOrNull() ?: throw WebSocketException("Missing HTTP response")
        if (!status.startsWith("HTTP/1.1 101") && !status.startsWith("HTTP/1.0 101")) {
            throw WebSocketException("WebSocket upgrade failed: $status")
        }
        val headers = lines.drop(1).mapNotNull { line ->
            val split = line.indexOf(':')
            if (split <= 0) null else line.substring(0, split).trim().lowercase() to line.substring(split + 1).trim()
        }.toMap()
        if (!headers["upgrade"].orEmpty().equals("websocket", ignoreCase = true)) throw WebSocketException("Missing Upgrade: websocket")
        val expected = MessageDigest.getInstance("SHA-1")
            .digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
            .let { Base64.getEncoder().encodeToString(it) }
        if (headers["sec-websocket-accept"] != expected) throw WebSocketException("Invalid Sec-WebSocket-Accept")
    }

    private fun readHttpHeader(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        var matched = 0
        val ending = byteArrayOf(13, 10, 13, 10)
        while (out.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) throw WebSocketException("Connection closed during upgrade")
            out.write(b)
            if (b.toByte() == ending[matched]) {
                matched++
                if (matched == ending.size) return out.toByteArray()
            } else matched = if (b.toByte() == ending[0]) 1 else 0
        }
        throw WebSocketException("HTTP upgrade headers too large")
    }

    private fun readLoop(input: BufferedInputStream) {
        var fragmentedOpcode: Int? = null
        var fragmented = ByteArrayOutputStream()
        try {
            while (!closed) {
                val first = input.read()
                if (first < 0) break
                val second = input.read()
                if (second < 0) break
                val fin = (first and 0x80) != 0
                val opcode = first and 0x0f
                val masked = (second and 0x80) != 0
                if (masked) throw WebSocketException("Server frames must not be masked")
                var length = second and 0x7f
                if (length == 126) length = readUnsignedShort(input)
                else if (length == 127) {
                    val longLength = readLong(input)
                    if (longLength < 0 || longLength > maxMessageBytes) throw WebSocketException("WebSocket frame too large")
                    length = longLength.toInt()
                }
                if (length > maxMessageBytes) throw WebSocketException("WebSocket frame too large")
                val payload = readExactly(input, length)
                when (opcode) {
                    0x0 -> {
                        if (fragmentedOpcode == null) throw WebSocketException("Unexpected continuation frame")
                        if (fragmented.size() + payload.size > maxMessageBytes) throw WebSocketException("WebSocket message too large")
                        fragmented.write(payload)
                        if (fin) {
                            deliverData(fragmentedOpcode, fragmented.toByteArray())
                            fragmentedOpcode = null
                            fragmented = ByteArrayOutputStream()
                        }
                    }
                    0x1, 0x2 -> {
                        if (fragmentedOpcode != null) throw WebSocketException("Interleaved fragmented message")
                        if (fin) deliverData(opcode, payload)
                        else {
                            fragmentedOpcode = opcode
                            fragmented.write(payload)
                        }
                    }
                    0x8 -> {
                        val code = if (payload.size >= 2) ByteBuffer.wrap(payload, 0, 2).short.toInt() and 0xffff else 1000
                        val reason = if (payload.size > 2) payload.copyOfRange(2, payload.size).toString(Charsets.UTF_8) else ""
                        if (!closed) runCatching { sendFrame(0x8, payload) }
                        closed = true
                        closeSilently()
                        listener.onClosed(code, reason)
                        return
                    }
                    0x9 -> sendFrame(0xA, payload)
                    0xA -> listener.onPong()
                    else -> throw WebSocketException("Unsupported frame opcode $opcode")
                }
            }
            if (!closed) {
                closed = true
                closeSilently()
                listener.onClosed(1006, "Connection closed")
            }
        } catch (t: Throwable) {
            if (!closed) {
                closed = true
                closeSilently()
                listener.onFailure(t)
            }
        }
    }

    private fun deliverData(opcode: Int, payload: ByteArray) {
        if (opcode == 0x1) listener.onText(payload.toString(Charsets.UTF_8))
        else throw WebSocketException("Binary messages are not supported by Pupu Watch protocol")
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        if (closed && opcode != 0x8) throw WebSocketException("WebSocket is closed")
        if (opcode >= 0x8 && payload.size > 125) throw WebSocketException("Control frame too large")
        val out = output ?: throw WebSocketException("WebSocket is not connected")
        val mask = ByteArray(4).also(random::nextBytes)
        val header = ByteArrayOutputStream().apply {
            write(0x80 or opcode)
            when {
                payload.size < 126 -> write(0x80 or payload.size)
                payload.size <= 0xffff -> {
                    write(0x80 or 126)
                    write((payload.size ushr 8) and 0xff)
                    write(payload.size and 0xff)
                }
                else -> {
                    write(0x80 or 127)
                    for (shift in 56 downTo 0 step 8) write((payload.size.toLong() ushr shift).toInt() and 0xff)
                }
            }
            write(mask)
        }.toByteArray()
        val masked = ByteArray(payload.size) { index -> (payload[index].toInt() xor mask[index % 4].toInt()).toByte() }
        synchronized(writeLock) {
            out.write(header)
            out.write(masked)
            out.flush()
        }
    }

    private fun readExactly(input: BufferedInputStream, length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(result, offset, length - offset)
            if (n < 0) throw WebSocketException("Unexpected end of stream")
            offset += n
        }
        return result
    }

    private fun readUnsignedShort(input: BufferedInputStream): Int {
        val a = input.read(); val b = input.read()
        if (a < 0 || b < 0) throw WebSocketException("Unexpected end of stream")
        return (a shl 8) or b
    }

    private fun readLong(input: BufferedInputStream): Long {
        var value = 0L
        repeat(8) {
            val b = input.read()
            if (b < 0) throw WebSocketException("Unexpected end of stream")
            value = (value shl 8) or b.toLong()
        }
        return value
    }

    private fun closeSilently() {
        runCatching { socket?.close() }
        socket = null
        output = null
    }

    companion object { private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11" }
}

class WebSocketException(message: String) : IllegalStateException(message)
