package app.sightline.library

/**
 * Serialises the whole shot library - rows plus a schema version - to one
 * document, and reads it back.
 *
 * This mirrors the discipline of `RecipeCodec` on purpose, so that there is
 * one set of rules about versions in the codebase rather than two:
 *
 *  - only an **absent** version means "the first format, version 1". Every
 *    other unreadable version is an error, never a guess;
 *  - a version that is present but not a JSON integer (a quoted `"2"`, a
 *    fractional `1.5`, an explicit `null`) throws and names the value it
 *    found, because silently picking a number out of it would mean guessing
 *    which format the file is in;
 *  - a version **newer** than this build throws instead of downgrading. An
 *    older build that "helpfully" reads a newer file drops fields it does not
 *    know about and writes them back missing - it destroys the user's edits
 *    while appearing to work. Refusing is the only safe response; the app can
 *    then tell the user to update.
 *
 * [migrate] is the seam for the day version 2 exists: add a branch, transform
 * the parsed document, and let the current-version branch do the rest. It is
 * separate from [decode] so that callers who need the migration step to be
 * explicit can ask for it by name.
 */
object ShotStoreCodec {

    /** The schema version this build writes. */
    const val CURRENT_VERSION: Int = 1

    private const val VERSION_KEY = "version"

    /**
     * Writes the versioned envelope: `{"version":1,"entries":[...]}`.
     *
     * The rows come from [ShotIndex.entriesJson] rather than from a second
     * serialiser, so the envelope and the bare index document can never drift
     * apart.
     */
    fun encode(index: ShotIndex): String =
        "{\"$VERSION_KEY\":$CURRENT_VERSION,\"entries\":" + index.entriesJson() + "}"

    /** Reads a document, migrating older schemas to [CURRENT_VERSION]. */
    fun decode(text: String): ShotIndex = migrate(text)

    /**
     * Reads a document of any version this build understands and returns it at
     * [CURRENT_VERSION]. Throws [ShotFormatException] for a version it cannot
     * read, naming the value.
     */
    fun migrate(text: String): ShotIndex {
        val root = JsonText.asObject(JsonText.parse(text), WHAT)
        val version = readVersion(root)
        if (version > CURRENT_VERSION) {
            throw ShotFormatException(
                "$WHAT schema version $version is newer than this build supports " +
                    "($CURRENT_VERSION); refusing to read it, because rewriting a newer " +
                    "document would drop fields this build does not know about"
            )
        }
        if (version < 1) {
            throw ShotFormatException("$WHAT schema version $version is not a valid version")
        }
        return when (version) {
            // The only format that exists today. A load/save at this version is
            // byte-identical apart from row order, so there is nothing to do.
            1 -> ShotIndex.fromValue(root)
            else -> throw ShotFormatException(
                "$WHAT schema version $version has no migration path in this build"
            )
        }
    }

    /**
     * Reads the version field under the rules above. Returns 1 only when the
     * key is genuinely absent.
     */
    private fun readVersion(root: Map<String, Any?>): Int {
        if (!root.containsKey(VERSION_KEY)) return 1
        val raw = root[VERSION_KEY]
        val asLong = raw as? Long
            ?: throw ShotFormatException(
                "$WHAT schema version must be a JSON integer, found ${JsonText.describe(raw)}"
            )
        if (asLong > Int.MAX_VALUE || asLong < Int.MIN_VALUE) {
            throw ShotFormatException("$WHAT schema version $asLong is out of range")
        }
        return asLong.toInt()
    }

    private const val WHAT = "shot index"
}

/**
 * A minimal JSON reader/writer, hand-written for the same reason the recipe
 * codec is hand-written: `org.json` is an Android platform class and is not on
 * the JVM unit-test classpath, and the library must be testable on a plain JVM
 * with no Android runtime.
 *
 * It lives in this file because this file is the serialisation home of the
 * library; [ShotEntry] and [ShotIndex] are its clients.
 *
 * Parsed values are represented as: `Map<String, Any?>` for objects,
 * `List<Any?>` for arrays, `String`, `Long` for integers, `Double` for
 * anything with a fraction or an exponent, `Boolean`, and `null`.
 */
internal object JsonText {

    fun parse(text: String): Any? {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.readValue()
        parser.skipWhitespace()
        if (!parser.atEnd()) {
            throw ShotFormatException("unexpected trailing characters at offset ${parser.offset}")
        }
        return value
    }

    fun asObject(value: Any?, what: String): Map<String, Any?> {
        val map = value as? Map<*, *>
            ?: throw ShotFormatException("$what must be a JSON object, found ${describe(value)}")
        val typed = LinkedHashMap<String, Any?>(map.size)
        for ((key, item) in map) {
            if (key is String) typed[key] = item
        }
        return typed
    }

    /**
     * A required string field. A missing key and a key holding a non-string
     * produce different messages, because they are different bugs: the first is
     * a document from a build that never wrote the field, the second is a
     * document that was corrupted or hand-edited.
     */
    fun requireString(obj: Map<String, Any?>, key: String, what: String): String {
        if (!obj.containsKey(key)) {
            throw ShotFormatException("$what is missing required field \"$key\"")
        }
        val value = obj[key]
        return value as? String
            ?: throw ShotFormatException(
                "field \"$key\" of $what must be a JSON string, found ${describe(value)}"
            )
    }

    fun optionalString(obj: Map<String, Any?>, key: String, what: String): String? {
        if (!obj.containsKey(key)) return null
        val value = obj[key] ?: return null
        return value as? String
            ?: throw ShotFormatException(
                "field \"$key\" of $what must be a JSON string, found ${describe(value)}"
            )
    }

    fun optionalLong(obj: Map<String, Any?>, key: String, what: String, fallback: Long): Long {
        if (!obj.containsKey(key)) return fallback
        val value = obj[key] ?: return fallback
        return value as? Long
            ?: throw ShotFormatException(
                "field \"$key\" of $what must be a JSON integer, found ${describe(value)}"
            )
    }

    fun optionalInt(obj: Map<String, Any?>, key: String, what: String, fallback: Int): Int {
        val value = optionalLong(obj, key, what, fallback.toLong())
        if (value > Int.MAX_VALUE || value < Int.MIN_VALUE) {
            throw ShotFormatException("field \"$key\" of $what is out of range: $value")
        }
        return value.toInt()
    }

    /** Renders a value for an error message, so the message names what it found. */
    fun describe(value: Any?): String = when (value) {
        null -> "null"
        is String -> "\"" + value + "\""
        is Map<*, *> -> "an object"
        is List<*> -> "an array"
        else -> value.toString()
    }

    /** Writes a JSON string literal with the escapes the parser accepts. */
    fun quote(text: String): String {
        val out = StringBuilder(text.length + 2)
        out.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> {
                    if (ch < ' ') {
                        out.append("\\u")
                        val code = ch.code
                        out.append(HEX[(code shr 12) and 0xF])
                        out.append(HEX[(code shr 8) and 0xF])
                        out.append(HEX[(code shr 4) and 0xF])
                        out.append(HEX[code and 0xF])
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
        return out.toString()
    }

    private const val HEX = "0123456789abcdef"

    private class Parser(private val text: String) {

        var offset: Int = 0
            private set

        fun atEnd(): Boolean = offset >= text.length

        fun skipWhitespace() {
            while (offset < text.length) {
                val ch = text[offset]
                if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') offset++ else return
            }
        }

        fun readValue(): Any? {
            if (atEnd()) throw ShotFormatException("unexpected end of JSON input")
            return when (val ch = text[offset]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                else -> {
                    if (ch == '-' || ch.isDigit()) readNumber() else {
                        throw ShotFormatException(
                            "unexpected character '$ch' at offset $offset"
                        )
                    }
                }
            }
        }

        private fun readObject(): Map<String, Any?> {
            expect('{')
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                offset++
                return result
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                result[key] = readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> offset++
                    '}' -> {
                        offset++
                        return result
                    }
                    else -> throw ShotFormatException(
                        "expected ',' or '}' at offset $offset"
                    )
                }
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                offset++
                return result
            }
            while (true) {
                skipWhitespace()
                result.add(readValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> offset++
                    ']' -> {
                        offset++
                        return result
                    }
                    else -> throw ShotFormatException(
                        "expected ',' or ']' at offset $offset"
                    )
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw ShotFormatException("unterminated string in JSON input")
                val ch = text[offset]
                offset++
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> out.append(readEscape())
                    else -> out.append(ch)
                }
            }
        }

        private fun readEscape(): Char {
            if (atEnd()) throw ShotFormatException("unterminated escape in JSON input")
            val ch = text[offset]
            offset++
            return when (ch) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (offset + 4 > text.length) {
                        throw ShotFormatException("truncated \\u escape at offset $offset")
                    }
                    val hex = text.substring(offset, offset + 4)
                    offset += 4
                    val code = hex.toIntOrNull(16)
                        ?: throw ShotFormatException("invalid \\u escape \"$hex\"")
                    code.toChar()
                }
                else -> throw ShotFormatException("invalid escape '\\$ch' at offset $offset")
            }
        }

        private fun readNumber(): Any {
            val start = offset
            if (peek() == '-') offset++
            while (!atEnd() && text[offset].isDigit()) offset++
            var fractional = false
            if (!atEnd() && text[offset] == '.') {
                fractional = true
                offset++
                while (!atEnd() && text[offset].isDigit()) offset++
            }
            if (!atEnd() && (text[offset] == 'e' || text[offset] == 'E')) {
                fractional = true
                offset++
                if (!atEnd() && (text[offset] == '+' || text[offset] == '-')) offset++
                while (!atEnd() && text[offset].isDigit()) offset++
            }
            val token = text.substring(start, offset)
            if (token.isEmpty() || token == "-") {
                throw ShotFormatException("invalid number at offset $start")
            }
            return if (fractional) {
                token.toDoubleOrNull()
                    ?: throw ShotFormatException("invalid number \"$token\" at offset $start")
            } else {
                token.toLongOrNull()
                    ?: throw ShotFormatException("invalid integer \"$token\" at offset $start")
            }
        }

        private fun readLiteral(literal: String, value: Any?): Any? {
            if (!text.startsWith(literal, offset)) {
                throw ShotFormatException("invalid literal at offset $offset")
            }
            offset += literal.length
            return value
        }

        private fun peek(): Char {
            if (atEnd()) throw ShotFormatException("unexpected end of JSON input")
            return text[offset]
        }

        private fun expect(expected: Char) {
            if (atEnd()) throw ShotFormatException("unexpected end of JSON input")
            if (text[offset] != expected) {
                throw ShotFormatException(
                    "expected '$expected' at offset $offset, found '${text[offset]}'"
                )
            }
            offset++
        }
    }
}
