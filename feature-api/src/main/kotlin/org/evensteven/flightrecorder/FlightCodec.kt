package org.evensteven.flightrecorder

/**
 * Hand-rolled RFC 8259 JSON line codec for flight-recorder events
 * (issue #744 slice 1, spec B.2/B.3): one JSON object per line, UTF-8,
 * append-only. No third-party JSON at runtime.
 *
 * [encode] emits the canonical line: fixed key order
 * `v,seq,wall,mono,boot,pid,src,code[,sub][,slot][,id],f`, optional keys
 * omitted when null, strings escaped per RFC 8259 (quotes, backslashes, every
 * control character U+0000..U+001F, lone surrogates as `\uXXXX` lowercase hex)
 * following the `escapeJsonString` pattern of the remote-control audit ring
 * buffer's canonical-JSON writer (lab builds; the Play variant stubs it out).
 *
 * [parse] is the strict inverse for tests and for `flight.read` (slice 3):
 * same key set, types checked, unknown keys rejected.
 */
object FlightCodec {

    class FlightCodecException(message: String) : RuntimeException(message)

    // ------------------------------------------------------------------
    // encode
    // ------------------------------------------------------------------

    /** Canonical JSON object text for one event (no trailing newline). */
    fun encode(event: FlightEvent): String {
        val sb = StringBuilder(256)
        sb.append("{\"v\":").append(event.v)
        sb.append(",\"seq\":").append(event.seq)
        sb.append(",\"wall\":").append(escapeJsonString(event.wall))
        sb.append(",\"mono\":").append(event.mono)
        sb.append(",\"boot\":").append(event.boot)
        sb.append(",\"pid\":").append(event.pid)
        sb.append(",\"src\":\"").append(event.src.wire).append('"')
        sb.append(",\"code\":\"").append(codeName(event.code)).append('"')
        if (event.sub != null) sb.append(",\"sub\":").append(event.sub)
        if (event.slot != null) sb.append(",\"slot\":").append(event.slot)
        if (event.id != null) sb.append(",\"id\":").append(escapeJsonString(event.id))
        sb.append(",\"f\":")
        encodeValue(sb, event.f)
        sb.append('}')
        return sb.toString()
    }

    /** Canonical JSON line: [encode] plus the trailing newline. */
    fun encodeLine(event: FlightEvent): String = encode(event) + "\n"

    private fun codeName(code: FlightCode): String =
        (code as? Enum<*>)?.name ?: throw FlightCodecException("code has no wire name")

    private fun encodeValue(sb: StringBuilder, value: Any?) {
        when {
            value == null -> sb.append("null")
            value is String -> sb.append(escapeJsonString(value))
            value is Boolean -> sb.append(if (value) "true" else "false")
            value is Number -> appendNumber(sb, value)
            value is List<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    encodeValue(sb, item)
                }
                sb.append(']')
            }
            value is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    val key = k?.toString() ?: ""
                    refuseCredentialKey(key)
                    sb.append(escapeJsonString(key))
                    sb.append(':')
                    encodeValue(sb, v)
                }
                sb.append('}')
            }
            else -> throw FlightCodecException("unsupported f value of type ${value::class.java.name}")
        }
    }

    /**
     * Credential field names are refused BY CONSTRUCTION (spec B.2: the event API
     * has no field type that takes a credential): an `f` key that names a
     * credential makes the whole event unencodable, so a credential can never
     * reach a record through a field that says what it is. The refusal is
     * structural and case-insensitive: exact credential names in any casing,
     * plus any key whose name matches a credential-ish pattern (`pass`, `secret`,
     * `token`, `auth`, `credential`, `pin`, `response`, `authorization`, ... or a
     * `key` compound). Production field names (grep of every `f` key this slice
     * emits) match none of them; a safe-named key carrying a credential VALUE is
     * not refused - the API cannot know values, only names.
     */
    private fun refuseCredentialKey(key: String) {
        if (credentialRefused(key)) {
            throw FlightCodecException("credential field refused by construction: '$key'")
        }
    }

    /**
     * True when [key] names a credential by the structural refusal above - the same
     * test [refuseCredentialKey] throws on, exposed so collectors that map arbitrary
     * platform extras by name can skip credential-named extras BY CONSTRUCTION
     * (spec B.2: credentials are never collected; their values must not ride along
     * under a name that says what they are, and an extras map keyed by such a name
     * would make the whole record unencodable).
     */
    fun credentialRefused(key: String): Boolean {
        val lower = key.lowercase()
        return lower in CREDENTIAL_KEYS || credentialPattern(lower)
    }

    private fun credentialPattern(lower: String): Boolean {
        for (word in CREDENTIAL_WORDS) {
            if (word in lower) return true
        }
        // `key` compounds: bare `key`/`keys`/`x-key`, but `row_key`-style production
        // names (credential word glued after an underscore) stay untouched unless the
        // prefix itself is credential-ish (`api_key`, `push_key`, ...).
        if ("key" in lower && "_key" !in lower) return true
        if (CREDENTIAL_KEY_PREFIX.any { it in lower && "_${it}_key" in lower.replace('-', '_') }) return true
        return false
    }

    private val CREDENTIAL_WORDS = listOf(
        "pass", "secret", "token", "auth", "credential", "pin", "response",
        "authorization", "www_authenticate", "proxy_authenticate", "apikey",
    )

    private val CREDENTIAL_KEY_PREFIX = listOf("api", "webpush", "push", "access", "refresh", "signaling", "turn", "sip", "auth", "pass", "secret", "token", "credential", "pin")

    private val CREDENTIAL_KEYS = setOf(
        "password", "passwd", "secret", "token", "pin", "credential", "authorization",
        "proxy_authorization", "www_authenticate", "proxy_authenticate", "auth",
        "access_token", "refresh_token", "api_key", "webpush_key", "push_token",
        "turn_password", "signaling_proxy_password", "sip_password", "auth_password",
    )

    private fun appendNumber(sb: StringBuilder, value: Number) {
        when (value) {
            is Double -> {
                val s = value.toString()
                if (s == "NaN" || s == "Infinity" || s == "-Infinity") {
                    throw FlightCodecException("non-finite double in f")
                }
                sb.append(s)
            }
            is Float -> {
                val s = value.toString()
                if (s == "NaN" || s == "Infinity" || s == "-Infinity") {
                    throw FlightCodecException("non-finite float in f")
                }
                sb.append(s)
            }
            else -> sb.append(value.toLong())
        }
    }

    // ------------------------------------------------------------------
    // parse
    // ------------------------------------------------------------------

    /**
     * Strict parse of one canonical line back into a [FlightEvent].
     * Throws [FlightCodecException] on any malformed input.
     */
    fun parse(line: String): FlightEvent {
        val p = Parser(line)
        val root = p.parseValue()
        p.expectEnd()
        if (root !is Map<*, *>) throw FlightCodecException("line root must be a JSON object")
        @Suppress("UNCHECKED_CAST")
        val obj = root as Map<String, Any?>
        return eventFromMap(obj)
    }

    private fun eventFromMap(obj: Map<String, Any?>): FlightEvent {
        val v = intField(obj, "v")
        if (v != FlightEvent.SCHEMA_VERSION) throw FlightCodecException("unsupported schema version $v")
        val seq = longField(obj, "seq")
        val wall = stringField(obj, "wall")
        val mono = longField(obj, "mono")
        val boot = longField(obj, "boot")
        val pid = intField(obj, "pid")
        val srcWire = stringField(obj, "src")
        val src = try {
            FlightSource.fromWire(srcWire)
        } catch (e: IllegalArgumentException) {
            throw FlightCodecException("unknown src '$srcWire'")
        }
        val codeName = stringField(obj, "code")
        val code = resolveCode(src, codeName)
            ?: throw FlightCodecException("unknown code '$codeName' for src '${src.wire}'")
        val sub = obj["sub"]?.let { intField(obj, "sub") }
        val slot = obj["slot"]?.let { intField(obj, "slot") }
        val id = obj["id"]?.let { stringField(obj, "id") }
        val fRaw = obj["f"] ?: throw FlightCodecException("missing f")
        if (fRaw !is Map<*, *>) throw FlightCodecException("f must be a JSON object")
        @Suppress("UNCHECKED_CAST")
        val f = fRaw as Map<String, Any?>
        for (key in obj.keys) {
            if (key !in EVENT_KEYS) throw FlightCodecException("unknown field '$key'")
        }
        return FlightEvent(
            v = v,
            seq = seq,
            wall = wall,
            mono = mono,
            boot = boot,
            pid = pid,
            src = src,
            code = code,
            sub = sub,
            slot = slot,
            id = id,
            f = f,
        )
    }

    private fun intField(obj: Map<String, Any?>, key: String): Int {
        val v = obj[key] ?: throw FlightCodecException("missing $key")
        return when (v) {
            is Int -> v
            is Long -> {
                if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) throw FlightCodecException("$key out of int range")
                v.toInt()
            }
            else -> throw FlightCodecException("$key must be an integer")
        }
    }

    private fun longField(obj: Map<String, Any?>, key: String): Long {
        val v = obj[key] ?: throw FlightCodecException("missing $key")
        return when (v) {
            is Long -> v
            is Int -> v.toLong()
            else -> throw FlightCodecException("$key must be an integer")
        }
    }

    private fun stringField(obj: Map<String, Any?>, key: String): String {
        val v = obj[key] ?: throw FlightCodecException("missing $key")
        return v as? String ?: throw FlightCodecException("$key must be a string")
    }

    // ------------------------------------------------------------------
    // code registry
    // ------------------------------------------------------------------

    private val EVENT_KEYS = setOf("v", "seq", "wall", "mono", "boot", "pid", "src", "code", "sub", "slot", "id", "f")

    private fun resolveCode(src: FlightSource, name: String): FlightCode? =
        CODE_REGISTRY[src]?.get(name)

    private val CODE_REGISTRY: Map<FlightSource, Map<String, FlightCode>> = run {
        val all: List<FlightCode> =
            SmsRxCode.entries + MmsRxCode.entries + RadioServiceCode.entries +
                RadioDisplayCode.entries + ImsNetCode.entries + SubCode.entries +
                RoleCode.entries + ProcCode.entries + HeartbeatCode.entries +
                RecorderCode.entries + SmsTxCode.entries + MmsTxCode.entries +
                RadioSignalCode.entries + RadioDataCode.entries + CarrierConfigCode.entries +
                CallCellCode.entries + CallSipCode.entries + ScreeningCode.entries +
                PowerCode.entries + NetCode.entries
        all.groupBy({ it.source }, { it })
            .mapValues { (_, codes) -> codes.associateBy { codeName(it) } }
    }

    // ------------------------------------------------------------------
    // RFC 8259 string escaping (pattern: RemoteControlAuditRingBuffer.escapeJsonString)
    // ------------------------------------------------------------------

    internal fun escapeJsonString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        var i = 0
        val n = value.length
        while (i < n) {
            val c = value[i]
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\b' -> sb.append("\\b")
                c == '\t' -> sb.append("\\t")
                c == '\n' -> sb.append("\\n")
                c == '\u000C' -> sb.append("\\f")
                c == '\r' -> sb.append("\\r")
                c < ' ' -> {
                    sb.append("\\u")
                    appendLowercaseHex4(sb, c.code)
                }
                c.isHighSurrogate() && (i + 1 >= n || !value[i + 1].isLowSurrogate()) -> {
                    sb.append("\\u")
                    appendLowercaseHex4(sb, c.code)
                }
                c.isLowSurrogate() && (i == 0 || !value[i - 1].isHighSurrogate()) -> {
                    sb.append("\\u")
                    appendLowercaseHex4(sb, c.code)
                }
                else -> sb.append(c)
            }
            i++
        }
        sb.append('"')
        return sb.toString()
    }

    private fun appendLowercaseHex4(sb: StringBuilder, code: Int) {
        sb.append(HEX_DIGITS[(code shr 12) and 0xF])
        sb.append(HEX_DIGITS[(code shr 8) and 0xF])
        sb.append(HEX_DIGITS[(code shr 4) and 0xF])
        sb.append(HEX_DIGITS[code and 0xF])
    }

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    // ------------------------------------------------------------------
    // strict parser
    // ------------------------------------------------------------------

    private class Parser(private val line: String) {
        private var i = 0

        fun expectEnd() {
            skipWs()
            if (i != line.length) throw FlightCodecException("trailing content at ${i}")
        }

        fun parseValue(): Any? {
            skipWs()
            if (i >= line.length) throw FlightCodecException("unexpected end of line")
            val c = line[i]
            return when {
                c == '{' -> parseObject()
                c == '[' -> parseArray()
                c == '"' -> parseString()
                c == 't' -> parseKeyword("true", true)
                c == 'f' -> parseKeyword("false", false)
                c == 'n' -> parseKeyword("null", null)
                c == '-' || (c in '0'..'9') -> parseNumber()
                else -> throw FlightCodecException("unexpected character '$c' at $i")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') {
                i++
                return map
            }
            while (true) {
                skipWs()
                if (peek() != '"') throw FlightCodecException("expected string key at $i")
                val key = parseString()
                skipWs()
                expect(':')
                skipWs()
                val value = parseValue()
                if (map.containsKey(key)) throw FlightCodecException("duplicate key '$key'")
                map[key] = value
                skipWs()
                when (peek()) {
                    ',' -> {
                        i++
                    }
                    '}' -> {
                        i++
                        return map
                    }
                    else -> throw FlightCodecException("expected ',' or '}' at $i")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            skipWs()
            val list = ArrayList<Any?>()
            if (peek() == ']') {
                i++
                return list
            }
            while (true) {
                skipWs()
                list.add(parseValue())
                skipWs()
                when (peek()) {
                    ',' -> {
                        i++
                    }
                    ']' -> {
                        i++
                        return list
                    }
                    else -> throw FlightCodecException("expected ',' or ']' at $i")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (i >= line.length) throw FlightCodecException("unterminated string")
                val c = line[i]
                i++
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (i >= line.length) throw FlightCodecException("unterminated escape")
                        val e = line[i]
                        i++
                        when (e) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = line.substring(i, (i + 4).coerceAtMost(line.length))
                                if (hex.length < 4) throw FlightCodecException("short \\u escape at $i")
                                i += 4
                                val cp = hexToInt(hex)
                                sb.append(cp.toChar())
                            }
                            else -> throw FlightCodecException("bad escape '\\$e' at $i")
                        }
                    }
                    c < ' ' -> throw FlightCodecException("raw control character in string at $i")
                    else -> sb.append(c)
                }
            }
        }

        private fun parseNumber(): Any? {
            skipWs()
            val start = i
            if (i < line.length && line[i] == '-') i++
            if (i >= line.length || line[i] !in '0'..'9') throw FlightCodecException("bad number at $i")
            if (line[i] == '0') {
                i++
                if (i < line.length && line[i] in '0'..'9') throw FlightCodecException("leading zero at $i")
            } else {
                while (i < line.length && line[i] in '0'..'9') i++
            }
            var isIntegral = true
            if (i < line.length && line[i] == '.') {
                isIntegral = false
                i++
                if (i >= line.length || line[i] !in '0'..'9') throw FlightCodecException("bad fraction at $i")
                while (i < line.length && line[i] in '0'..'9') i++
            }
            if (i < line.length && (line[i] == 'e' || line[i] == 'E')) {
                isIntegral = false
                i++
                if (i < line.length && (line[i] == '+' || line[i] == '-')) i++
                if (i >= line.length || line[i] !in '0'..'9') throw FlightCodecException("bad exponent at $i")
                while (i < line.length && line[i] in '0'..'9') i++
            }
            val raw = line.substring(start, i)
            return if (isIntegral) {
                try {
                    raw.toLong()
                } catch (e: NumberFormatException) {
                    raw.toDouble()
                }
            } else {
                raw.toDouble()
            }
        }

        private fun parseKeyword(word: String, value: Any?): Any? {
            if (!line.startsWith(word, i)) throw FlightCodecException("bad literal at $i")
            i += word.length
            return value
        }

        private fun hexToInt(hex: String): Int {
            var v = 0
            for (ch in hex) {
                val d = when (ch) {
                    in '0'..'9' -> ch - '0'
                    in 'a'..'f' -> ch - 'a' + 10
                    in 'A'..'F' -> ch - 'A' + 10
                    else -> throw FlightCodecException("bad hex digit '$ch'")
                }
                v = v * 16 + d
            }
            return v
        }

        private fun expect(c: Char) {
            skipWs()
            if (i >= line.length || line[i] != c) throw FlightCodecException("expected '$c' at $i")
            i++
        }

        private fun peek(): Char = if (i < line.length) line[i] else '\u0000'

        private fun skipWs() {
            while (i < line.length && line[i].isWhitespace()) i++
        }
    }
}
