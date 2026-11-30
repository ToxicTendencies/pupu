package app.pupu.watch.desktop

import app.pupu.watch.core.playback.HlsRelay
import app.pupu.watch.core.playback.RelayOutcome
import com.sun.net.httpserver.HttpExchange

/**
 * Loopback HTTP face of [HlsRelay]: the desktop page is served from this server, so manifests,
 * segments, the transcoded WebM stream and the hls.js script all stay on the page origin.
 */
object HlsProxy {
    const val PATH = HlsRelay.PATH
    const val SCRIPT_PATH = HlsRelay.SCRIPT_PATH

    fun prefix(port: Int): String = HlsRelay.prefix("http://127.0.0.1:$port")

    fun serveScript(exchange: HttpExchange) {
        val bytes = HlsRelay.script()
        if (bytes.isEmpty()) {
            exchange.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(404, -1)
            return
        }
        exchange.responseHeaders.set("Content-Type", HlsRelay.MIMETYPE_JS)
        exchange.responseHeaders.set("Cache-Control", "max-age=86400")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    fun serve(exchange: HttpExchange) {
        val sender = Sender(exchange)
        try {
            val outcome = HlsRelay.serve(
                query = exchange.requestURI.rawQuery,
                range = exchange.requestHeaders.getFirst("Range"),
                prefix = prefix(exchange.localAddress.port),
            )
            write(exchange, sender, outcome)
        } catch (t: Throwable) {
            runCatching { sender.text(502, "relay failed") }
        } finally {
            runCatching { exchange.close() }
        }
    }

    private fun write(exchange: HttpExchange, sender: Sender, outcome: RelayOutcome) {
        try {
            outcome.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val body = outcome.body
            if (body != null) {
                sender.bytes(outcome.status, outcome.contentType, body)
                return
            }
            if (!sender.begin(outcome.status, outcome.contentType, outcome.contentLength)) return
            outcome.openStream().use { input ->
                exchange.responseBody.use { output -> input.copyTo(output) }
            }
        } finally {
            runCatching { outcome.close() }
        }
    }

    private class Sender(private val exchange: HttpExchange) {
        private var sent = false

        fun text(status: Int, message: String) = bytes(status, "text/plain; charset=utf-8", message.toByteArray())

        fun bytes(status: Int, contentType: String?, body: ByteArray) {
            if (sent) return
            sent = true
            if (contentType != null) exchange.responseHeaders.set("Content-Type", contentType)
            if (body.isEmpty()) {
                exchange.sendResponseHeaders(status, -1)
                return
            }
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        fun begin(status: Int, contentType: String?, length: Long): Boolean {
            if (sent) return false
            sent = true
            if (contentType != null) exchange.responseHeaders.set("Content-Type", contentType)
            exchange.sendResponseHeaders(status, length)
            return true
        }
    }
}
