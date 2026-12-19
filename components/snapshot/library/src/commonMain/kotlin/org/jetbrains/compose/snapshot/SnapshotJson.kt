package org.jetbrains.compose.snapshot

/**
 * Zero-dependency RFC 8259 JSON representation for snapshot manifests, plans, scripts,
 * semantics trees, accessibility audits, and inspect IPC payloads.
 */
sealed class JsonValue {
    /** JSON `null`. */
    data object JsonNull : JsonValue()

    /** JSON boolean (`true` or `false`). */
    data class JsonBool(val value: Boolean) : JsonValue()

    /**
     * JSON number preserving exact [Long] precision for integer tokens when [isInt] is `true`.
     */
    data class JsonNumber(
        val value: Double,
        val isInt: Boolean = false,
        val longValue: Long = if (isInt) value.toLong() else 0L,
    ) : JsonValue() {
        companion object {
            fun of(value: Int): JsonNumber = JsonNumber(value.toDouble(), isInt = true, longValue = value.toLong())
            fun of(value: Long): JsonNumber = JsonNumber(value.toDouble(), isInt = true, longValue = value)
            fun of(value: Float): JsonNumber = JsonNumber(value.toDouble(), isInt = false, longValue = 0L)
            fun of(value: Double): JsonNumber = JsonNumber(value, isInt = false, longValue = 0L)
        }
    }

    /** JSON string value. */
    data class JsonString(val value: String) : JsonValue()

    /** Ordered JSON array. */
    data class JsonArray(val items: List<JsonValue>) : JsonValue()

    /** Ordered JSON object (insertion order preserved when backed by [LinkedHashMap]). */
    data class JsonObject(val entries: Map<String, JsonValue>) : JsonValue()

    /** Returns this value as a [JsonObject], or `null` if it has another type. */
    fun asObjectOrNull(): JsonObject? = this as? JsonObject

    /** Returns this value as a [JsonArray], or `null` if it has another type. */
    fun asArrayOrNull(): JsonArray? = this as? JsonArray

    /** Returns the string payload if this is a [JsonString], or `null`. */
    fun asStringOrNull(): String? = (this as? JsonString)?.value

    /** Returns the numeric value as a finite [Double] if this is a [JsonNumber], or `null`. */
    fun asDoubleOrNull(): Double? {
        val n = this as? JsonNumber ?: return null
        val d = if (n.isInt) n.longValue.toDouble() else n.value
        return if (d.isFinite()) d else null
    }

    /** Returns the exact [Int] value if this is an integral [JsonNumber] within `Int` range. */
    fun asIntOrNull(): Int? {
        val l = asLongOrNull() ?: return null
        return if (l in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) l.toInt() else null
    }

    /** Returns the exact [Long] value if this is an integral [JsonNumber] within `Long` range. */
    fun asLongOrNull(): Long? {
        val n = this as? JsonNumber ?: return null
        if (n.isInt) return n.longValue
        val d = n.value
        if (!d.isFinite() || d % 1.0 != 0.0) return null
        // 2^63 is exact in Double; Long.MAX_VALUE rounds up to 2^63.
        if (d < Long.MIN_VALUE.toDouble() || d >= 9223372036854775808.0) return null
        return d.toLong()
    }

    /** Returns the boolean payload if this is a [JsonBool], or `null`. */
    fun asBoolOrNull(): Boolean? = (this as? JsonBool)?.value

    /** Looks up [key] if this value is a [JsonObject], or returns `null`. */
    operator fun get(key: String): JsonValue? = (this as? JsonObject)?.entries?.get(key)

    /** Serializes this JSON value to text, sanitizing non-finite floats to `null`. */
    fun toJsonString(pretty: Boolean = true): String {
        val sb = StringBuilder()
        writeJsonTo(this, sb, pretty = pretty, depth = 0)
        return sb.toString()
    }
}

/** DSL builder for [JsonValue.JsonObject] preserving insertion order. */
class JsonObjectBuilder internal constructor() {
    private val map = LinkedHashMap<String, JsonValue>()

    fun put(key: String, value: JsonValue?) {
        map[key] = value ?: JsonValue.JsonNull
    }

    fun put(key: String, value: String?) {
        map[key] = if (value == null) JsonValue.JsonNull else JsonValue.JsonString(value)
    }

    fun put(key: String, value: Boolean?) {
        map[key] = if (value == null) JsonValue.JsonNull else JsonValue.JsonBool(value)
    }

    fun put(key: String, value: Int?) {
        map[key] = if (value == null) JsonValue.JsonNull else JsonValue.JsonNumber.of(value)
    }

    fun put(key: String, value: Long?) {
        map[key] = if (value == null) JsonValue.JsonNull else JsonValue.JsonNumber.of(value)
    }

    fun put(key: String, value: Float?) {
        map[key] = if (value == null) JsonValue.JsonNull else JsonValue.JsonNumber.of(value)
    }

    fun put(key: String, value: Double?) {
        map[key] = if (value == null) JsonValue.JsonNull else JsonValue.JsonNumber.of(value)
    }

    fun putNull(key: String) {
        map[key] = JsonValue.JsonNull
    }

    fun putObject(key: String, block: JsonObjectBuilder.() -> Unit) {
        map[key] = jsonObject(block)
    }

    fun putArray(key: String, block: JsonArrayBuilder.() -> Unit) {
        map[key] = jsonArray(block)
    }

    internal fun build(): JsonValue.JsonObject = JsonValue.JsonObject(map)
}

/** DSL builder for [JsonValue.JsonArray]. */
class JsonArrayBuilder internal constructor() {
    private val list = ArrayList<JsonValue>()

    fun add(value: JsonValue?) {
        list.add(value ?: JsonValue.JsonNull)
    }

    fun add(value: String?) {
        list.add(if (value == null) JsonValue.JsonNull else JsonValue.JsonString(value))
    }

    fun add(value: Boolean?) {
        list.add(if (value == null) JsonValue.JsonNull else JsonValue.JsonBool(value))
    }

    fun add(value: Int?) {
        list.add(if (value == null) JsonValue.JsonNull else JsonValue.JsonNumber.of(value))
    }

    fun add(value: Long?) {
        list.add(if (value == null) JsonValue.JsonNull else JsonValue.JsonNumber.of(value))
    }

    fun add(value: Float?) {
        list.add(if (value == null) JsonValue.JsonNull else JsonValue.JsonNumber.of(value))
    }

    fun add(value: Double?) {
        list.add(if (value == null) JsonValue.JsonNull else JsonValue.JsonNumber.of(value))
    }

    fun addNull() {
        list.add(JsonValue.JsonNull)
    }

    fun addObject(block: JsonObjectBuilder.() -> Unit) {
        list.add(jsonObject(block))
    }

    fun addArray(block: JsonArrayBuilder.() -> Unit) {
        list.add(jsonArray(block))
    }

    internal fun build(): JsonValue.JsonArray = JsonValue.JsonArray(list)
}

/** Builds a [JsonValue.JsonObject] using [JsonObjectBuilder]. */
fun jsonObject(block: JsonObjectBuilder.() -> Unit): JsonValue.JsonObject =
    JsonObjectBuilder().apply(block).build()

/** Builds a [JsonValue.JsonArray] using [JsonArrayBuilder]. */
fun jsonArray(block: JsonArrayBuilder.() -> Unit): JsonValue.JsonArray =
    JsonArrayBuilder().apply(block).build()

/**
 * Strict, zero-dependency RFC 8259 JSON parser with depth and byte-size bounds.
 */
object JsonParser {
    const val DEFAULT_MAX_DEPTH: Int = 64
    const val DEFAULT_MAX_BYTES: Int = 8 * 1024 * 1024

    /**
     * Parses [text] into a [JsonValue].
     *
     * @throws IllegalArgumentException on malformed JSON or when [maxDepth] or [maxBytes] is exceeded.
     */
    fun parse(
        text: String,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): JsonValue {
        require(maxDepth >= 1) { "maxDepth must be >= 1, got $maxDepth" }
        require(maxBytes >= 0) { "maxBytes must be >= 0, got $maxBytes" }
        val byteLen = estimateUtf8ByteLength(text, maxBytes)
        if (byteLen > maxBytes.toLong()) {
            throw IllegalArgumentException("JSON input exceeds maximum size of $maxBytes bytes")
        }
        val input = if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text
        val reader = Reader(input, maxDepth)
        reader.skipWhitespace()
        if (reader.isEof) {
            throw reader.error("Unexpected end of JSON input")
        }
        val value = reader.parseValue(depth = 0)
        reader.skipWhitespace()
        if (!reader.isEof) {
            throw reader.error("Unexpected trailing character '${reader.peek()}'")
        }
        return value
    }

    private fun estimateUtf8ByteLength(text: String, maxBytes: Int): Long {
        var bytes = 0L
        val maxLong = maxBytes.toLong()
        var i = 0
        val len = text.length
        while (i < len) {
            val c = text[i]
            val add = when {
                c.code <= 0x7F -> 1L
                c.code <= 0x7FF -> 2L
                c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate() -> {
                    i++
                    4L
                }
                else -> 3L
            }
            bytes += add
            if (bytes > maxLong) return bytes
            i++
        }
        return bytes
    }

    private class Reader(
        private val src: String,
        private val maxDepth: Int,
    ) {
        private var pos = 0
        private var line = 1
        private var col = 1
        private val len = src.length

        val isEof: Boolean get() = pos >= len

        fun peek(): Char = src[pos]

        private fun advance(): Char {
            val c = src[pos++]
            if (c == '\n') {
                line++
                col = 1
            } else if (c == '\r') {
                if (pos < len && src[pos] == '\n') {
                    pos++
                }
                line++
                col = 1
            } else {
                col++
            }
            return c
        }

        private fun advanceRaw(): Char {
            val c = src[pos++]
            col++
            return c
        }

        fun error(message: String): IllegalArgumentException =
            IllegalArgumentException("JSON parse error at line $line, column $col: $message")

        fun skipWhitespace() {
            while (pos < len) {
                when (src[pos]) {
                    ' ', '\t' -> advanceRaw()
                    '\n', '\r' -> advance()
                    else -> return
                }
            }
        }

        fun parseValue(depth: Int): JsonValue {
            if (depth > maxDepth) {
                throw error("Maximum nesting depth ($maxDepth) exceeded")
            }
            if (isEof) {
                throw error("Expected JSON value")
            }
            return when (val c = peek()) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> JsonValue.JsonString(parseString())
                't' -> parseLiteral("true", JsonValue.JsonBool(true))
                'f' -> parseLiteral("false", JsonValue.JsonBool(false))
                'n' -> parseLiteral("null", JsonValue.JsonNull)
                '-', in '0'..'9' -> parseNumber()
                else -> throw error("Unexpected character '$c'")
            }
        }

        private fun parseLiteral(expected: String, result: JsonValue): JsonValue {
            if (pos + expected.length > len) {
                throw error("Expected '$expected'")
            }
            for (i in expected.indices) {
                if (src[pos + i] != expected[i]) {
                    throw error("Expected '$expected'")
                }
            }
            pos += expected.length
            col += expected.length
            return result
        }

        private fun parseObject(depth: Int): JsonValue.JsonObject {
            if (depth > maxDepth) {
                throw error("Maximum nesting depth ($maxDepth) exceeded")
            }
            advanceRaw() // '{'
            skipWhitespace()
            val map = LinkedHashMap<String, JsonValue>()
            if (isEof) throw error("Unterminated JSON object")
            if (peek() == '}') {
                advanceRaw()
                return JsonValue.JsonObject(map)
            }
            while (true) {
                skipWhitespace()
                if (isEof || peek() != '"') {
                    throw error("Expected object key string")
                }
                val key = parseString()
                skipWhitespace()
                if (isEof || peek() != ':') {
                    throw error("Expected ':' after object key")
                }
                advanceRaw()
                skipWhitespace()
                map[key] = parseValue(depth)
                skipWhitespace()
                if (isEof) throw error("Unterminated JSON object")
                when (val sep = peek()) {
                    ',' -> advanceRaw()
                    '}' -> {
                        advanceRaw()
                        return JsonValue.JsonObject(map)
                    }
                    else -> throw error("Expected ',' or '}' in object, found '$sep'")
                }
            }
        }

        private fun parseArray(depth: Int): JsonValue.JsonArray {
            if (depth > maxDepth) {
                throw error("Maximum nesting depth ($maxDepth) exceeded")
            }
            advanceRaw() // '['
            skipWhitespace()
            val list = ArrayList<JsonValue>()
            if (isEof) throw error("Unterminated JSON array")
            if (peek() == ']') {
                advanceRaw()
                return JsonValue.JsonArray(list)
            }
            while (true) {
                skipWhitespace()
                list.add(parseValue(depth))
                skipWhitespace()
                if (isEof) throw error("Unterminated JSON array")
                when (val sep = peek()) {
                    ',' -> advanceRaw()
                    ']' -> {
                        advanceRaw()
                        return JsonValue.JsonArray(list)
                    }
                    else -> throw error("Expected ',' or ']' in array, found '$sep'")
                }
            }
        }

        private fun parseString(): String {
            advanceRaw() // opening '"'
            val sb = StringBuilder()
            while (!isEof) {
                val c = src[pos]
                when {
                    c == '"' -> {
                        advanceRaw()
                        return sb.toString()
                    }
                    c == '\\' -> {
                        advanceRaw()
                        if (isEof) throw error("Unterminated escape sequence")
                        when (val esc = advanceRaw()) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> appendUnicodeEscape(sb)
                            else -> throw error("Invalid escape sequence '\\$esc'")
                        }
                    }
                    c.code < 0x20 -> {
                        throw error("Unescaped control character (0x${c.code.toString(16)}) in string")
                    }
                    else -> {
                        advanceRaw()
                        sb.append(c)
                    }
                }
            }
            throw error("Unterminated JSON string")
        }

        private fun appendUnicodeEscape(sb: StringBuilder) {
            if (pos + 4 > len) {
                throw error("Incomplete \\uXXXX escape sequence")
            }
            val first = parseHex4().toChar()
            sb.append(first)
            if (first.isHighSurrogate()) {
                if (pos + 6 <= len && src[pos] == '\\' && src[pos + 1] == 'u') {
                    pos += 2
                    col += 2
                    val second = parseHex4().toChar()
                    if (!second.isLowSurrogate()) {
                        throw error("Invalid low surrogate '\\u${second.code.toString(16).padStart(4, '0')}'")
                    }
                    sb.append(second)
                }
            }
        }

        private fun parseHex4(): Int {
            var value = 0
            for (i in 0 until 4) {
                val c = advanceRaw()
                val digit = when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> throw error("Invalid hex digit '$c' in \\u escape")
                }
                value = (value shl 4) or digit
            }
            return value
        }

        private fun parseNumber(): JsonValue.JsonNumber {
            val start = pos
            var isFloat = false
            val negative = if (!isEof && peek() == '-') {
                advanceRaw()
                true
            } else {
                false
            }
            if (isEof) throw error("Invalid number")
            when (peek()) {
                '0' -> {
                    advanceRaw()
                    if (!isEof && peek() in '0'..'9') {
                        throw error("Leading zeros are not allowed in JSON numbers")
                    }
                }
                in '1'..'9' -> {
                    while (!isEof && peek() in '0'..'9') {
                        advanceRaw()
                    }
                }
                else -> throw error("Invalid number starting at '${peek()}'")
            }
            if (!isEof && peek() == '.') {
                isFloat = true
                advanceRaw()
                if (isEof || peek() !in '0'..'9') {
                    throw error("Expected digit after decimal point in number")
                }
                while (!isEof && peek() in '0'..'9') {
                    advanceRaw()
                }
            }
            if (!isEof && (peek() == 'e' || peek() == 'E')) {
                isFloat = true
                advanceRaw()
                if (!isEof && (peek() == '+' || peek() == '-')) {
                    advanceRaw()
                }
                if (isEof || peek() !in '0'..'9') {
                    throw error("Expected digit in number exponent")
                }
                while (!isEof && peek() in '0'..'9') {
                    advanceRaw()
                }
            }
            val token = src.substring(start, pos)
            if (!isFloat) {
                val parsedLong = token.toLongOrNull()
                if (parsedLong != null) {
                    return JsonValue.JsonNumber(parsedLong.toDouble(), isInt = true, longValue = parsedLong)
                }
            }
            val parsedDouble = token.toDoubleOrNull()
                ?: throw error("Invalid numeric literal '$token'")
            if (!parsedDouble.isFinite()) {
                throw error("Numeric literal '$token' is out of finite IEEE-754 range")
            }
            val normalized = if (parsedDouble == 0.0 && negative) -0.0 else parsedDouble
            return JsonValue.JsonNumber(normalized, isInt = false, longValue = 0L)
        }
    }
}

private const val MAX_SERIALIZE_DEPTH: Int = 256

private fun writeJsonTo(value: JsonValue, sb: StringBuilder, pretty: Boolean, depth: Int) {
    if (depth > MAX_SERIALIZE_DEPTH) {
        throw IllegalArgumentException("JSON serialization depth exceeds maximum ($MAX_SERIALIZE_DEPTH)")
    }
    when (value) {
        JsonValue.JsonNull -> sb.append("null")
        is JsonValue.JsonBool -> sb.append(if (value.value) "true" else "false")
        is JsonValue.JsonNumber -> writeNumberTo(value, sb)
        is JsonValue.JsonString -> writeEscapedString(value.value, sb)
        is JsonValue.JsonArray -> {
            if (value.items.isEmpty()) {
                sb.append("[]")
                return
            }
            sb.append('[')
            for (i in value.items.indices) {
                if (i > 0) sb.append(',')
                if (pretty) {
                    sb.append('\n')
                    appendIndent(sb, depth + 1)
                }
                writeJsonTo(value.items[i], sb, pretty, depth + 1)
            }
            if (pretty) {
                sb.append('\n')
                appendIndent(sb, depth)
            }
            sb.append(']')
        }
        is JsonValue.JsonObject -> {
            if (value.entries.isEmpty()) {
                sb.append("{}")
                return
            }
            sb.append('{')
            var first = true
            for ((k, v) in value.entries) {
                if (!first) sb.append(',')
                first = false
                if (pretty) {
                    sb.append('\n')
                    appendIndent(sb, depth + 1)
                }
                writeEscapedString(k, sb)
                sb.append(if (pretty) ": " else ":")
                writeJsonTo(v, sb, pretty, depth + 1)
            }
            if (pretty) {
                sb.append('\n')
                appendIndent(sb, depth)
            }
            sb.append('}')
        }
    }
}

private fun writeNumberTo(number: JsonValue.JsonNumber, sb: StringBuilder) {
    if (number.isInt) {
        sb.append(number.longValue)
        return
    }
    val d = number.value
    if (!d.isFinite()) {
        // Match Rune's sanitize_non_finite: NaN / Infinity serialize as null.
        sb.append("null")
        return
    }
    if (d == 0.0) {
        sb.append("0")
        return
    }
    val raw = d.toString()
    if (raw.endsWith(".0")) {
        sb.append(raw, 0, raw.length - 2)
    } else {
        sb.append(raw)
    }
}

private fun writeEscapedString(value: String, sb: StringBuilder) {
    sb.append('"')
    var i = 0
    val len = value.length
    while (i < len) {
        val c = value[i]
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> {
                if (c.isHighSurrogate()) {
                    if (i + 1 < len && value[i + 1].isLowSurrogate()) {
                        sb.append(c)
                        sb.append(value[i + 1])
                        i++
                    } else {
                        appendUnicodeEscape(c, sb)
                    }
                } else if (c.isLowSurrogate() || c.code < 0x20) {
                    appendUnicodeEscape(c, sb)
                } else {
                    sb.append(c)
                }
            }
        }
        i++
    }
    sb.append('"')
}

private fun appendUnicodeEscape(c: Char, sb: StringBuilder) {
    sb.append("\\u")
    sb.append(c.code.toString(16).padStart(4, '0'))
}

private fun appendIndent(sb: StringBuilder, depth: Int) {
    repeat(depth * 2) { sb.append(' ') }
}
