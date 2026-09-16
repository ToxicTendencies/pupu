package app.pupu.watch.core.network.json

/** Minimal dependency-free JSON codec used by the transport layer. */
object Json {
    fun parse(text: String): Any? = Parser(text).parse()

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> =
        parse(text) as? Map<String, Any?> ?: throw JsonException("Expected JSON object")

    fun stringify(value: Any?): String = buildString { writeJson(this, value) }

    private fun writeJson(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Byte, is Short, is Int, is Long -> out.append(value.toString())
            is Float -> {
                require(value.isFinite()) { "Non-finite JSON number" }
                out.append(value.toString())
            }
            is Double -> {
                require(value.isFinite()) { "Non-finite JSON number" }
                out.append(value.toString())
            }
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    require(key is String) { "JSON object keys must be strings" }
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key)
                    out.append(':')
                    writeJson(out, item)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    writeJson(out, item)
                }
                out.append(']')
            }
            is Array<*> -> writeJson(out, value.asIterable())
            else -> throw IllegalArgumentException("Unsupported JSON type: ${value::class.qualifiedName}")
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c.code < 0x20) out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        private var i = 0

        fun parse(): Any? {
            skipWhitespace()
            val value = readValue()
            skipWhitespace()
            if (i != text.length) error("Trailing data")
            return value
        }

        private fun readValue(): Any? {
            if (i >= text.length) error("Unexpected end")
            return when (text[i]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> error("Unexpected character '${text[i]}'")
            }
        }

        private fun readObject(): Map<String, Any?> {
            i++
            skipWhitespace()
            val result = linkedMapOf<String, Any?>()
            if (consume('}')) return result
            while (true) {
                skipWhitespace()
                if (i >= text.length || text[i] != '"') error("Expected object key")
                val key = readString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                result[key] = readValue()
                skipWhitespace()
                if (consume('}')) return result
                expect(',')
            }
        }

        private fun readArray(): List<Any?> {
            i++
            skipWhitespace()
            val result = mutableListOf<Any?>()
            if (consume(']')) return result
            while (true) {
                skipWhitespace()
                result += readValue()
                skipWhitespace()
                if (consume(']')) return result
                expect(',')
            }
        }

        private fun readString(): String {
            expect('"')
            val out = StringBuilder()
            while (i < text.length) {
                val c = text[i++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (i >= text.length) error("Bad escape")
                        when (val e = text[i++]) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (i + 4 > text.length) error("Bad unicode escape")
                                val code = text.substring(i, i + 4).toIntOrNull(16) ?: error("Bad unicode escape")
                                out.append(code.toChar())
                                i += 4
                            }
                            else -> error("Bad escape \\$e")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) error("Control character in string")
                        out.append(c)
                    }
                }
            }
            error("Unterminated string")
        }

        private fun readNumber(): Number {
            val start = i
            if (text[i] == '-') i++
            if (i >= text.length) error("Bad number")
            if (text[i] == '0') i++ else {
                if (text[i] !in '1'..'9') error("Bad number")
                while (i < text.length && text[i].isDigit()) i++
            }
            var floating = false
            if (i < text.length && text[i] == '.') {
                floating = true
                i++
                if (i >= text.length || !text[i].isDigit()) error("Bad number fraction")
                while (i < text.length && text[i].isDigit()) i++
            }
            if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
                floating = true
                i++
                if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
                if (i >= text.length || !text[i].isDigit()) error("Bad number exponent")
                while (i < text.length && text[i].isDigit()) i++
            }
            val raw = text.substring(start, i)
            return if (floating) raw.toDoubleOrNull() ?: error("Bad number")
            else raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: error("Bad number")
        }

        private fun <T> readLiteral(token: String, value: T): T {
            if (!text.regionMatches(i, token, 0, token.length)) error("Expected $token")
            i += token.length
            return value
        }

        private fun skipWhitespace() {
            while (i < text.length && text[i] in charArrayOf(' ', '\t', '\r', '\n')) i++
        }

        private fun consume(c: Char): Boolean {
            if (i < text.length && text[i] == c) { i++; return true }
            return false
        }

        private fun expect(c: Char) {
            if (!consume(c)) error("Expected '$c'")
        }

        private fun error(message: String): Nothing = throw JsonException("$message at index $i")
    }
}

class JsonException(message: String) : IllegalArgumentException(message)
