package org.evensteven.phone.devfixture

/**
 * Minimal strict JSON reader for the debug-only developer SIP fixture import.
 *
 * Deliberately dependency-free and isolated from org.json so the whole fixture path is
 * exercised by plain JVM unit tests (org.json stub methods throw in local unit tests).
 * Rejections describe a reason and a character offset only; fixture content is never
 * echoed, so a credential cannot leak through a rejection message.
 */
internal object DevFixtureJson {

    private const val MAX_DEPTH = 32

    sealed interface Value {
        data class Obj(val members: LinkedHashMap<String, Value>) : Value
        data class Arr(val items: List<Value>) : Value
        data class Str(val value: String) : Value
        data class Bool(val value: Boolean) : Value
        data class IntNum(val value: Long) : Value
        data class OtherNum(val raw: String) : Value
        data object Null : Value
    }

    fun parse(text: String): Value {
        val parser = Parser(text)
        val value = parser.parseValue(depth = 0)
        parser.skipWhitespace()
        if (!parser.atEnd()) throw parser.fail("unexpected trailing content")
        return value
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (!atEnd() && text[pos] in " \t\n\r") pos++
        }

        fun fail(message: String): SipFixtureFormatException =
            SipFixtureFormatException("$message at offset $pos")

        private fun current(): Char {
            if (atEnd()) throw fail("unexpected end of input")
            return text[pos]
        }

        fun parseValue(depth: Int): Value {
            if (depth > MAX_DEPTH) throw fail("nesting deeper than $MAX_DEPTH levels is not allowed")
            skipWhitespace()
            return when (val c = current()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> Value.Str(parseString())
                't' -> parseLiteral("true", Value.Bool(true))
                'f' -> parseLiteral("false", Value.Bool(false))
                'n' -> parseLiteral("null", Value.Null)
                else -> if (c == '-' || c in '0'..'9') parseNumber() else throw fail("unexpected character")
            }
        }

        private fun parseLiteral(literal: String, value: Value): Value {
            for (i in literal.indices) {
                if (pos + i >= text.length || text[pos + i] != literal[i]) throw fail("invalid literal")
            }
            pos += literal.length
            return value
        }

        private fun parseObject(depth: Int): Value.Obj {
            pos++
            val members = LinkedHashMap<String, Value>()
            skipWhitespace()
            if (atEnd()) throw fail("unterminated object")
            if (current() == '}') {
                pos++
                return Value.Obj(members)
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || current() != '"') throw fail("expected an object key")
                val key = parseString()
                skipWhitespace()
                if (atEnd() || current() != ':') throw fail("expected ':' after an object key")
                pos++
                val value = parseValue(depth + 1)
                if (members.containsKey(key)) throw fail("duplicate object key")
                members[key] = value
                skipWhitespace()
                if (atEnd()) throw fail("unterminated object")
                when (current()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return Value.Obj(members)
                    }
                    else -> throw fail("expected ',' or '}' after an object member")
                }
            }
        }

        private fun parseArray(depth: Int): Value.Arr {
            pos++
            val items = ArrayList<Value>()
            skipWhitespace()
            if (atEnd()) throw fail("unterminated array")
            if (current() == ']') {
                pos++
                return Value.Arr(items)
            }
            while (true) {
                items.add(parseValue(depth + 1))
                skipWhitespace()
                if (atEnd()) throw fail("unterminated array")
                when (current()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return Value.Arr(items)
                    }
                    else -> throw fail("expected ',' or ']' after an array element")
                }
            }
        }

        private fun parseString(): String {
            pos++
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw fail("unterminated string")
                when (val c = text[pos]) {
                    '"' -> {
                        pos++
                        return out.toString()
                    }
                    '\\' -> parseEscape(out)
                    else -> {
                        if (c < ' ') throw fail("unescaped control character in a string")
                        out.append(c)
                        pos++
                    }
                }
            }
        }

        private fun parseEscape(out: StringBuilder) {
            pos++
            if (atEnd()) throw fail("unterminated escape sequence")
            when (text[pos]) {
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                '/' -> out.append('/')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> {
                    if (pos + 4 >= text.length) throw fail("truncated unicode escape")
                    val code = text.substring(pos + 1, pos + 5).toIntOrNull(16)
                        ?: throw fail("invalid unicode escape")
                    out.append(code.toChar())
                    pos += 5
                    return
                }
                else -> throw fail("invalid escape sequence")
            }
            pos++
        }

        private fun parseNumber(): Value {
            val start = pos
            if (current() == '-') pos++
            if (atEnd()) throw fail("unterminated number")
            when (current()) {
                '0' -> pos++
                in '1'..'9' -> while (!atEnd() && text[pos] in '0'..'9') pos++
                else -> throw fail("invalid number")
            }
            var integral = true
            if (!atEnd() && text[pos] == '.') {
                integral = false
                pos++
                if (atEnd() || text[pos] !in '0'..'9') throw fail("invalid number fraction")
                while (!atEnd() && text[pos] in '0'..'9') pos++
            }
            if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                integral = false
                pos++
                if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                if (atEnd() || text[pos] !in '0'..'9') throw fail("invalid number exponent")
                while (!atEnd() && text[pos] in '0'..'9') pos++
            }
            val raw = text.substring(start, pos)
            if (!integral) return Value.OtherNum(raw)
            return raw.toLongOrNull()?.let { Value.IntNum(it) } ?: Value.OtherNum(raw)
        }
    }
}
