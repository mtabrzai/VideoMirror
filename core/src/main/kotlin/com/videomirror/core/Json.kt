package com.videomirror.core

class JsonException(message: String) : Exception(message)

/** Just enough JSON for the control messages, so that the core needs no libraries. */
object Json {
    private const val MAX_DEPTH = 8

    fun write(value: Any?): String = StringBuilder().also { append(it, value) }.toString()

    private fun append(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(value)
            is Int, is Long -> out.append(value)
            is Number -> {
                val d = value.toDouble()
                require(!d.isNaN() && !d.isInfinite()) { "not a JSON number" }
                out.append(d)
            }
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) out.append(',')
                    first = false
                    quote(out, k as String)
                    out.append(':')
                    append(out, v)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) out.append(',')
                    append(out, v)
                }
                out.append(']')
            }
            else -> quote(out, value.toString())
        }
    }

    private fun quote(out: StringBuilder, s: String) {
        out.append('"')
        for (c in s) when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c < ' ' || c == '\u2028' || c == '\u2029' -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> out.append(c)
        }
        out.append('"')
    }

    fun parse(text: String): Any? {
        val p = Parser(text)
        val value = p.value(0)
        p.space()
        if (!p.done) throw JsonException("extra text at ${p.at}")
        return value
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Msg = parse(text) as? Msg ?: throw JsonException("not an object")

    private class Parser(private val s: String) {
        var at = 0
        val done get() = at >= s.length

        fun space() {
            while (at < s.length && (s[at] == ' ' || s[at] == '\n' || s[at] == '\r' || s[at] == '\t')) at++
        }

        private fun peek(): Char = if (at < s.length) s[at] else throw JsonException("unexpected end")

        private fun expect(c: Char) {
            if (peek() != c) throw JsonException("expected '$c' at $at")
            at++
        }

        private fun <T> word(w: String, value: T): T {
            if (!s.startsWith(w, at)) throw JsonException("unexpected text at $at")
            at += w.length
            return value
        }

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw JsonException("nested too deeply")
            space()
            return when (peek()) {
                '{' -> obj(depth)
                '[' -> list(depth)
                '"' -> string()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> number()
            }
        }

        private fun obj(depth: Int): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            expect('{')
            space()
            if (peek() == '}') { at++; return map }
            while (true) {
                space()
                val key = string()
                space()
                expect(':')
                map[key] = value(depth + 1)
                space()
                if (peek() == ',') { at++; continue }
                expect('}')
                return map
            }
        }

        private fun list(depth: Int): List<Any?> {
            val list = ArrayList<Any?>()
            expect('[')
            space()
            if (peek() == ']') { at++; return list }
            while (true) {
                list.add(value(depth + 1))
                space()
                if (peek() == ',') { at++; continue }
                expect(']')
                return list
            }
        }

        private fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                val c = peek()
                at++
                when {
                    c == '"' -> return out.toString()
                    c < ' ' -> throw JsonException("control character in text")
                    c != '\\' -> out.append(c)
                    else -> {
                        val e = peek()
                        at++
                        when (e) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (at + 4 > s.length) throw JsonException("cut off escape")
                                val hex = s.substring(at, at + 4)
                                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) throw JsonException("bad escape")
                                out.append(hex.toInt(16).toChar())
                                at += 4
                            }
                            else -> throw JsonException("bad escape")
                        }
                    }
                }
            }
        }

        private fun number(): Any {
            val m = NUMBER.matchAt(s, at) ?: throw JsonException("unexpected text at $at")
            at = m.range.last + 1
            return m.value.toLongOrNull() ?: m.value.toDouble()
        }
    }

    private val NUMBER = Regex("-?(0|[1-9][0-9]{0,18})(\\.[0-9]{1,20})?([eE][+-]?[0-9]{1,3})?")
}
