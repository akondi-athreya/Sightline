package app.sightline.edit.recipe

/**
 * A minimal, dependency-free JSON model plus a hand-written reader and writer.
 *
 * WHY THIS EXISTS
 * A recipe is persisted to and re-read from disk on every launch, and unit tests for it run on the
 * plain JVM. `org.json` is only available inside the Android runtime (its stubs in the JVM unit-test
 * artifact throw), and pulling in kotlinx.serialization would add a compiler plugin, a Gradle
 * dependency and a reflection-free-but-still-generated layer to a module that should stay trivial to
 * build. A few hundred lines of explicit code that we own completely beats a dependency here: the
 * format is ours, the tolerance policy is ours, and the parser's behaviour is fully testable.
 *
 * SCOPE OF THE GRAMMAR (deliberately the whole of RFC 8259 for values)
 *   value   := object | array | string | number | true | false | null
 *   object  := '{' (string ':' value (',' string ':' value)*)? '}'   -- no trailing commas
 *   array   := '[' (value (',' value)*)? ']'                        -- no trailing commas
 *   string  := '"' (char | escape)* '"', escapes: \" \\ \/ \b \f \n \r \t \uXXXX
 *   number  := '-'? ('0' | [1-9][0-9]*) ('.' [0-9]+)? ([eE] [+-]? [0-9]+)?
 *   ws      := space | tab | newline | carriage return
 *
 * Anything outside that grammar is a hard error, reported as [RecipeFormatException] with the byte
 * offset so a corrupt file can actually be diagnosed. Note the asymmetry with the codec: the *syntax*
 * is strict, the *schema* is tolerant (see RecipeCodec).
 *
 * The model keeps numbers as their original literal text rather than as a Double. That is what lets
 * a value round-trip without picking up binary floating-point noise, and it keeps integer-valued and
 * fractional literals distinguishable at the point where the codec decides how to read them.
 */
sealed class JsonValue

/** An object. Field order is preserved (insertion order), which is what makes encoding deterministic. */
class JsonObject(initial: Map<String, JsonValue> = emptyMap()) : JsonValue() {
    val fields: Map<String, JsonValue> = LinkedHashMap(initial)

    operator fun get(key: String): JsonValue? = fields[key]
}

/** An array. Element order is preserved; curve points depend on it. */
class JsonArray(items: List<JsonValue> = emptyList()) : JsonValue() {
    val items: List<JsonValue> = ArrayList(items)
}

class JsonString(val value: String) : JsonValue()

/**
 * A number, kept as the exact source literal (or a literal we generated when encoding).
 *
 * Conversions are deliberately nullable and lenient-by-returning-null rather than throwing: the codec
 * turns a null into "use the default", so a nonsense number degrades instead of crashing a render.
 */
class JsonNumber(val literal: String) : JsonValue() {

    /** Returns null when the literal is not a finite float (e.g. "1e999" overflows to infinity). */
    fun toFloatOrNull(): Float? {
        val parsed = literal.toFloatOrNull() ?: return null
        return if (parsed.isFinite()) parsed else null
    }

    /**
     * Returns null when the literal is not integral or does not fit in an Int, so that a fractional
     * value in an Int slot falls back to the default instead of being silently truncated.
     */
    fun toIntOrNull(): Int? {
        val parsed = literal.toDoubleOrNull() ?: return null
        if (!parsed.isFinite()) return null
        if (parsed % 1.0 != 0.0) return null
        if (parsed < Int.MIN_VALUE.toDouble() || parsed > Int.MAX_VALUE.toDouble()) return null
        return parsed.toInt()
    }
}

class JsonBoolean(val value: Boolean) : JsonValue()

/** JSON null. Distinct from "key absent": both fall back to a default, but the codec can tell them apart. */
object JsonNull : JsonValue()

/**
 * The single exception type thrown by parsing and by the codec.
 *
 * One type for both syntax errors and unsupported-version errors keeps callers simple: a corrupt or
 * future-format recipe is always handled the same way (surface it, do not apply it).
 */
class RecipeFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Guards against a pathologically nested document exhausting the JVM stack. */
private const val MAX_DEPTH = 64

/**
 * Entry points for reading and writing JSON text.
 *
 * Writing is deterministic by construction: objects are built with an explicit key order and emitted
 * in that order, so the same recipe always produces byte-identical text. That matters because recipe
 * bytes are used for change detection and for hashing in later phases; a map that reorders keys would
 * make two identical edits look different.
 */
object Json {

    fun parse(text: String): JsonValue = Parser(text).parseDocument()

    fun write(value: JsonValue): String {
        val out = StringBuilder(256)
        writeValue(value, out)
        return out.toString()
    }

    // ---- construction helpers (explicit key order, no reflection) ----------------------------------

    fun obj(vararg fields: Pair<String, JsonValue>): JsonObject {
        val map = LinkedHashMap<String, JsonValue>(fields.size * 2)
        for ((key, value) in fields) {
            map[key] = value
        }
        return JsonObject(map)
    }

    fun arr(items: List<JsonValue>): JsonArray = JsonArray(items)

    fun str(value: String): JsonString = JsonString(value)

    fun bool(value: Boolean): JsonBoolean = JsonBoolean(value)

    fun num(value: Int): JsonNumber = JsonNumber(value.toString())

    fun num(value: Float): JsonNumber = JsonNumber(floatLiteral(value))

    /**
     * Formats a Float so that reading it back yields the identical Float.
     *
     * `Float.toString()` already produces the shortest decimal that uniquely identifies the value, and
     * parsing that decimal into a Double and narrowing back to Float recovers the original bit pattern.
     * Integral values are emitted without a trailing ".0" purely for readability and smaller files;
     * that is still loss-free because the reader narrows through Double.
     */
    private fun floatLiteral(value: Float): String {
        // Non-finite values have no JSON representation. Substituting 0 is the same choice the tolerant
        // reader makes for an unreadable number: the adjustment drops out instead of the file failing.
        if (!value.isFinite()) return "0"
        if (value == 0f) {
            // Keep the sign of zero. -0.0f and 0.0f are different bit patterns and a data class
            // distinguishes them, so normalising both to "0" would break exact round-trip equality.
            return if (1f / value < 0f) "-0" else "0"
        }
        val asLong = value.toLong()
        if (asLong.toFloat() == value && asLong > -10_000_000L && asLong < 10_000_000L) {
            return asLong.toString()
        }
        return value.toString()
    }

    // ---- writer ------------------------------------------------------------------------------------

    private fun writeValue(value: JsonValue, out: StringBuilder) {
        when (value) {
            is JsonObject -> {
                out.append('{')
                var first = true
                for ((key, child) in value.fields) {
                    if (!first) out.append(',')
                    first = false
                    writeString(key, out)
                    out.append(':')
                    writeValue(child, out)
                }
                out.append('}')
            }

            is JsonArray -> {
                out.append('[')
                var first = true
                for (item in value.items) {
                    if (!first) out.append(',')
                    first = false
                    writeValue(item, out)
                }
                out.append(']')
            }

            is JsonString -> writeString(value.value, out)
            is JsonNumber -> out.append(value.literal)
            is JsonBoolean -> out.append(if (value.value) "true" else "false")
            JsonNull -> out.append("null")
        }
    }

    /**
     * Escapes only what JSON requires: quote, backslash and the control characters below 0x20.
     * Non-ASCII is emitted literally; the whole document is written as UTF-8 by the caller, so
     * escaping it would only bloat the file.
     */
    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> {
                    if (ch.code < 0x20) {
                        out.append("\\u")
                        out.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    // ---- reader ------------------------------------------------------------------------------------

    /**
     * Recursive-descent reader over the raw string. No allocation beyond the values themselves and no
     * regexes; every failure path names the offset so a bad file is diagnosable from the message alone.
     */
    private class Parser(private val src: String) {

        private var pos = 0

        fun parseDocument(): JsonValue {
            skipWhitespace()
            if (pos >= src.length) fail("Document is empty")
            val value = parseValue(0)
            skipWhitespace()
            if (pos < src.length) {
                fail("Unexpected trailing content")
            }
            return value
        }

        private fun parseValue(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) fail("Nesting deeper than $MAX_DEPTH levels")
            if (pos >= src.length) fail("Unexpected end of input")
            val ch = src[pos]
            return when (ch) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> JsonString(parseString())
                't' -> {
                    expectKeyword("true")
                    JsonBoolean(true)
                }

                'f' -> {
                    expectKeyword("false")
                    JsonBoolean(false)
                }

                'n' -> {
                    expectKeyword("null")
                    JsonNull
                }

                else -> {
                    if (ch == '-' || (ch >= '0' && ch <= '9')) {
                        parseNumber()
                    } else {
                        fail("Unexpected character '$ch'")
                    }
                }
            }
        }

        private fun parseObject(depth: Int): JsonObject {
            pos++ // consume '{'
            val fields = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return JsonObject(fields)
            }
            var closed = false
            while (!closed) {
                skipWhitespace()
                if (pos >= src.length) fail("Unterminated object")
                if (src[pos] != '"') fail("Expected a quoted object key")
                val key = parseString()
                skipWhitespace()
                if (pos >= src.length) fail("Unterminated object")
                if (src[pos] != ':') fail("Expected ':' after object key \"$key\"")
                pos++
                skipWhitespace()
                fields[key] = parseValue(depth + 1)
                skipWhitespace()
                if (pos >= src.length) fail("Unterminated object")
                when (src[pos]) {
                    // Consume the comma and loop: the next iteration insists on a quoted key, which is
                    // what rejects trailing commas in an object.
                    ',' -> pos++
                    '}' -> {
                        pos++
                        closed = true
                    }

                    else -> fail("Expected ',' or '}' in object")
                }
            }
            return JsonObject(fields)
        }

        private fun parseArray(depth: Int): JsonArray {
            pos++ // consume '['
            val items = ArrayList<JsonValue>()
            skipWhitespace()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return JsonArray(items)
            }
            var closed = false
            while (!closed) {
                skipWhitespace()
                items.add(parseValue(depth + 1))
                skipWhitespace()
                if (pos >= src.length) fail("Unterminated array")
                when (src[pos]) {
                    // Same trick as objects: a comma must be followed by a value, never by ']'.
                    ',' -> pos++
                    ']' -> {
                        pos++
                        closed = true
                    }

                    else -> fail("Expected ',' or ']' in array")
                }
            }
            return JsonArray(items)
        }

        private fun parseString(): String {
            if (pos >= src.length || src[pos] != '"') fail("Expected '\"'")
            pos++
            val out = StringBuilder(16)
            var closed = false
            while (!closed) {
                if (pos >= src.length) fail("Unterminated string")
                val ch = src[pos]
                when {
                    ch == '"' -> {
                        pos++
                        closed = true
                    }

                    ch == '\\' -> {
                        pos++
                        out.append(parseEscape())
                    }

                    // Raw control characters are invalid in JSON strings; rejecting them keeps the
                    // writer/reader pair symmetric and catches corrupted bytes early.
                    ch.code < 0x20 -> fail("Unescaped control character in string")

                    else -> {
                        out.append(ch)
                        pos++
                    }
                }
            }
            return out.toString()
        }

        private fun parseEscape(): Char {
            if (pos >= src.length) fail("Unterminated escape sequence")
            val esc = src[pos]
            pos++
            return when (esc) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> parseUnicodeEscape()
                else -> fail("Invalid escape sequence '\\$esc'")
            }
        }

        private fun parseUnicodeEscape(): Char {
            if (pos + 4 > src.length) fail("Truncated \\u escape")
            var code = 0
            for (offset in 0 until 4) {
                code = code * 16 + hexDigit(src[pos + offset])
            }
            pos += 4
            return code.toChar()
        }

        private fun hexDigit(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> fail("Invalid hex digit '$ch' in \\u escape")
        }

        private fun parseNumber(): JsonNumber {
            val start = pos
            if (pos < src.length && src[pos] == '-') pos++
            if (pos >= src.length) fail("Truncated number")
            val firstDigit = src[pos]
            if (firstDigit == '0') {
                // A leading zero may not be followed by another digit ("01" is not JSON).
                pos++
            } else if (firstDigit >= '1' && firstDigit <= '9') {
                while (pos < src.length && src[pos] >= '0' && src[pos] <= '9') pos++
            } else {
                fail("Invalid number")
            }
            if (pos < src.length && src[pos] == '.') {
                pos++
                if (pos >= src.length || src[pos] < '0' || src[pos] > '9') {
                    fail("Invalid fractional part in number")
                }
                while (pos < src.length && src[pos] >= '0' && src[pos] <= '9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                if (pos >= src.length || src[pos] < '0' || src[pos] > '9') {
                    fail("Invalid exponent in number")
                }
                while (pos < src.length && src[pos] >= '0' && src[pos] <= '9') pos++
            }
            return JsonNumber(src.substring(start, pos))
        }

        private fun expectKeyword(keyword: String) {
            if (pos + keyword.length > src.length) fail("Truncated literal, expected '$keyword'")
            if (src.regionMatches(pos, keyword, 0, keyword.length).not()) {
                fail("Expected literal '$keyword'")
            }
            pos += keyword.length
        }

        private fun skipWhitespace() {
            while (pos < src.length) {
                val ch = src[pos]
                if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') {
                    pos++
                } else {
                    return
                }
            }
        }

        /** Always throws; declared as Nothing so it can stand in for any expression type. */
        private fun fail(message: String): Nothing {
            throw RecipeFormatException("$message at index $pos")
        }
    }
}
