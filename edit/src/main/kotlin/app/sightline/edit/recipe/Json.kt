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
 *   object  := '{' (string ':' value (',' string ':' value)*)? '}'   -- keys unique, no trailing commas
 *   array   := '[' (value (',' value)*)? ']'                        -- no trailing commas
 *   string  := '"' (char | escape)* '"', escapes: \" \\ \/ \b \f \n \r \t \uXXXX
 *   number  := '-'? ('0' | [1-9][0-9]*) ('.' [0-9]+)? ([eE] [+-]? [0-9]+)?
 *   ws      := space | tab | newline | carriage return
 *
 * THREE ADDITIONS TO THAT GRAMMAR, EACH BECAUSE THE ALTERNATIVE LOSES DATA SILENTLY
 *
 *  1. A single leading U+FEFF byte-order mark is skipped before parsing. Editors and transfer tools
 *     prepend one, it carries no information, and rejecting the whole recipe over it would cost the
 *     user every edit in the file. Only a *leading* BOM is tolerated, and it is skipped in place so
 *     the offsets in error messages still index the caller's original string.
 *  2. A string may not contain an unpaired UTF-16 surrogate. A lone surrogate (0xD800..0xDFFF with no
 *     partner) is not a character: `String.toByteArray(UTF_8)` replaces it with '?' (0x3F), so such a
 *     document parses, compares equal to itself in memory, and is *destroyed* the moment it is
 *     written to disk. It is rejected while parsing, naming the offset, rather than silently repaired,
 *     so the caller can report a corrupt file instead of overwriting the user's recipe with one that
 *     no longer matches what was read.
 *  3. Object keys must be unique within one object. See [Parser.parseObject] for why a duplicate is a
 *     hard error rather than last-wins.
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

    /**
     * True when [key] was present in the document, even if its value is [JsonNull].
     *
     * [get] already separates the two cases (absent gives `null`, present-as-null gives [JsonNull]),
     * so this is not strictly needed; it exists because "absent" and "present but unreadable" must be
     * told apart at the call site - the version gate in RecipeCodec is the one place where the
     * difference is fatal - and a bare `== null` there reads like a slip rather than a deliberate
     * test. Naming the question makes the intent checkable.
     */
    fun has(key: String): Boolean = fields.containsKey(key)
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

/**
 * Guards against a pathologically nested document exhausting the JVM stack.
 *
 * Enforced on both sides of the round trip. [Json.parse] refuses to descend past it, and so does
 * [Json.write]: a tree built in code rather than read from a file (a recipe assembled by a buggy
 * caller, a test fixture) can be arbitrarily deep, and without the writer's half the failure is a
 * StackOverflowError. That is an Error, not an Exception, so it escapes every
 * `catch (RecipeFormatException)` a caller has and takes the process with it instead of degrading.
 */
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

    /**
     * Serialises [value] to compact JSON.
     *
     * @throws RecipeFormatException if the tree is nested deeper than [MAX_DEPTH], or if a string in
     * it contains an unpaired surrogate (see [writeString]) and so cannot be represented in UTF-8.
     */
    fun write(value: JsonValue): String {
        val out = StringBuilder(256)
        writeValue(value, out, 0)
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

    /**
     * A Float, written so that reading it back yields the identical Float.
     *
     * @throws RecipeFormatException for NaN and for the infinities: they have no JSON form and
     * substituting 0 for them would be silent data loss. See [floatLiteral].
     */
    fun num(value: Float): JsonNumber = JsonNumber(floatLiteral(value))

    /** Names a non-finite Float for an error message. ASCII only, so the message is always loggable. */
    private fun nonFiniteName(value: Float): String = when {
        value.isNaN() -> "NaN"
        value > 0f -> "+Infinity"
        else -> "-Infinity"
    }

    /**
     * Formats a Float so that reading it back yields the identical Float.
     *
     * `Float.toString()` already produces the shortest decimal that uniquely identifies the value, and
     * parsing that decimal into a Double and narrowing back to Float recovers the original bit pattern.
     * Integral values are emitted without a trailing ".0" purely for readability and smaller files;
     * that is still loss-free because the reader narrows through Double.
     */
    private fun floatLiteral(value: Float): String {
        // Non-finite values have no JSON representation, and writing one as "0" is silent data loss:
        // NaN is not zero, so the file would decode to a different recipe than the one encoded. We
        // reject instead, naming the value, so the bug surfaces where it is introduced (a renderer
        // that divided by zero, a slider that reached an infinity) rather than later as an adjustment
        // that mysteriously reset itself. Nothing in the model or the codec may produce these; if one
        // arrives it is a caller bug, and the caller is the only party that can fix it.
        if (!value.isFinite()) {
            throw RecipeFormatException(
                "Non-finite number ${nonFiniteName(value)} has no JSON representation"
            )
        }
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

    private fun writeValue(value: JsonValue, out: StringBuilder, depth: Int) {
        // The same bound the reader applies. Checked on entry rather than on recursion into a child
        // so that a too-deep tree fails on the first level past the limit, before the stack is spent.
        if (depth > MAX_DEPTH) {
            throw RecipeFormatException("Nesting deeper than $MAX_DEPTH levels cannot be written")
        }
        when (value) {
            is JsonObject -> {
                out.append('{')
                var first = true
                for ((key, child) in value.fields) {
                    if (!first) out.append(',')
                    first = false
                    writeString(key, out)
                    out.append(':')
                    writeValue(child, out, depth + 1)
                }
                out.append('}')
            }

            is JsonArray -> {
                out.append('[')
                var first = true
                for (item in value.items) {
                    if (!first) out.append(',')
                    first = false
                    writeValue(item, out, depth + 1)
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
     *
     * Surrogates are the exception that has to be checked rather than copied. A surrogate pair is one
     * character and is emitted as its two code units; an *unpaired* surrogate has no UTF-8 encoding,
     * and `String.toByteArray(UTF_8)` would quietly turn it into '?'. That is the same loss [Parser]
     * refuses at parse time, so it is refused here too: a tree that reached the writer with a lone
     * surrogate came from code, not from a file, and writing '?' over it would hide the bug behind a
     * plausible-looking recipe.
     *
     * @throws RecipeFormatException if [value] contains an unpaired surrogate.
     */
    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        var index = 0
        while (index < value.length) {
            val ch = value[index]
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
                    } else if (ch.isHighSurrogate()) {
                        val next = if (index + 1 < value.length) value[index + 1] else null
                        if (next == null || !next.isLowSurrogate()) {
                            throw RecipeFormatException(
                                "Unpaired high surrogate " + codeUnitName(ch) +
                                    " at string index $index cannot be written as UTF-8"
                            )
                        }
                        out.append(ch)
                        out.append(next)
                        index++
                    } else if (ch.isLowSurrogate()) {
                        throw RecipeFormatException(
                            "Unpaired low surrogate " + codeUnitName(ch) +
                                " at string index $index cannot be written as UTF-8"
                        )
                    } else {
                        out.append(ch)
                    }
                }
            }
            index++
        }
        out.append('"')
    }

    /** Renders a code unit as `U+XXXX`, ASCII only, for an error message. */
    private fun codeUnitName(unit: Char): String =
        "U+" + unit.code.toString(16).uppercase().padStart(4, '0')

    // ---- reader ------------------------------------------------------------------------------------

    /**
     * Recursive-descent reader over the raw string. No allocation beyond the values themselves and no
     * regexes; every failure path names the offset so a bad file is diagnosable from the message alone.
     */
    private class Parser(private val src: String) {

        private var pos = 0

        fun parseDocument(): JsonValue {
            // A leading BOM is a transport artefact, not content: some editors and most Windows
            // tooling prepend one. Skipped here rather than by trimming in Json.parse so that every
            // offset reported below still indexes the caller's original string.
            if (pos < src.length && src[pos] == '\uFEFF') pos++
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
                val keyOffset = pos
                val key = parseString()
                if (fields.containsKey(key)) {
                    // Duplicate keys are rejected rather than last-wins. Last-wins would be exactly
                    // the silent data loss this module exists to prevent: {"version":1,"version":99}
                    // would quietly decode as 99 and {"light":{"exposure":0.5,"exposure":0}} as 0,
                    // with the reader unable to tell that a value had been dropped. No writer here
                    // emits duplicates, so a document that has them was hand-edited or corrupted,
                    // and saying so is more useful to the caller than picking one of the values.
                    failAt("Duplicate object key \"$key\"", keyOffset)
                }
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
            var lastUnitOffset = pos
            var closed = false
            while (!closed) {
                if (pos >= src.length) fail("Unterminated string")
                val ch = src[pos]
                when {
                    ch == '"' -> {
                        if (out.isNotEmpty() && out[out.length - 1].isHighSurrogate()) {
                            failAt(
                                "Unpaired high surrogate " +
                                    describeCodeUnit(out[out.length - 1]) + " in string",
                                lastUnitOffset
                            )
                        }
                        pos++
                        closed = true
                    }

                    ch == '\\' -> {
                        val escapeStart = pos
                        pos++
                        appendCodeUnit(out, parseEscape(), escapeStart)
                        lastUnitOffset = escapeStart
                    }

                    // Raw control characters are invalid in JSON strings; rejecting them keeps the
                    // writer/reader pair symmetric and catches corrupted bytes early.
                    ch.code < 0x20 -> fail("Unescaped control character in string")

                    else -> {
                        appendCodeUnit(out, ch, pos)
                        lastUnitOffset = pos
                        pos++
                    }
                }
            }
            return out.toString()
        }

        /**
         * Appends one UTF-16 code unit, refusing to build a string that could not survive UTF-8.
         *
         * A surrogate is half a character: a high one (0xD800..0xDBFF) must be immediately followed by
         * a low one (0xDC00..0xDFFF), and a low one must follow a high one. Anything else is unpaired,
         * and `String.toByteArray(UTF_8)` replaces an unpaired surrogate with '?', so the string would
         * compare equal to itself in memory and be destroyed by the very next save. Pairing is checked
         * as each unit arrives, and again at the closing quote for a high surrogate left dangling at
         * the end of the string.
         *
         * [offset] is the source index of the unit that made the pairing impossible, so the message
         * points at the culprit rather than at the start of the string.
         */
        private fun appendCodeUnit(out: StringBuilder, unit: Char, offset: Int) {
            val previous = if (out.isEmpty()) null else out[out.length - 1]
            if (unit.isLowSurrogate()) {
                if (previous == null || !previous.isHighSurrogate()) {
                    failAt("Unpaired low surrogate " + describeCodeUnit(unit) + " in string", offset)
                }
            } else if (previous != null && previous.isHighSurrogate()) {
                // Either an ordinary character or a second high surrogate followed a high surrogate:
                // in both cases the earlier one has no partner and can never get one.
                failAt("Unpaired high surrogate " + describeCodeUnit(previous) + " in string", offset)
            }
            out.append(unit)
        }

        /** Renders a code unit as `U+XXXX`, ASCII only, so the message is always loggable. */
        private fun describeCodeUnit(unit: Char): String =
            "U+" + unit.code.toString(16).uppercase().padStart(4, '0')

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

        /** As [fail], but reports a caller-supplied offset instead of the current read position. */
        private fun failAt(message: String, offset: Int): Nothing {
            throw RecipeFormatException("$message at index $offset")
        }
    }
}
