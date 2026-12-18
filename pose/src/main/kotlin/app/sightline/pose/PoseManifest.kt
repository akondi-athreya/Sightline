package app.sightline.pose

import kotlin.math.floor

/**
 * Thrown when a pose manifest is not well-formed JSON, or is JSON of the wrong shape.
 *
 * There is exactly one exception type for the whole parse because the manifest is a
 * build-time asset: whoever hits this needs one sentence saying what broke and where, not a
 * hierarchy to catch. [offset] is the character offset into the manifest string where the
 * problem was detected, so a truncated or hand-edited file can be found in seconds.
 *
 * @property offset zero-based character offset of the offending input.
 */
class PoseManifestException(message: String, val offset: Int) : Exception("$message (at offset $offset)")

/**
 * A point as it appears in the manifest, before validation.
 *
 * Coordinates stay nullable because a missing or partial point is a *skipped pose with a
 * reason* rather than a hard parse failure — the registry counts it and carries on, which is
 * what makes a partly broken manifest diagnosable instead of fatal.
 */
internal data class PoseManifestPoint(val x: Double?, val y: Double?)

/** The four anchors as they appear in the manifest, before validation. See [PoseManifestPoint]. */
internal data class PoseManifestAnchors(
    val head: PoseManifestPoint?,
    val leftHand: PoseManifestPoint?,
    val rightHand: PoseManifestPoint?,
    val feet: PoseManifestPoint?,
)

/**
 * One entry of the manifest as parsed, with no semantic validation applied.
 *
 * Deliberately "raw": this type mirrors the JSON, and [PoseRegistry] is the only thing that
 * decides whether an entry is usable. Keeping the two apart is what lets the registry report
 * *why* an entry was dropped instead of the parser throwing on the first bad row and hiding
 * the other 243.
 */
internal data class PoseManifestEntry(
    val id: String?,
    val category: String?,
    val facing: String?,
    val file: String?,
    val width: Int?,
    val height: Int?,
    val anchors: PoseManifestAnchors?,
    val licence: String?,
    val source: String?,
    val devOnly: Boolean?,
    val figureCount: Int?,
)

/**
 * A parsed `tools/poses/poses.json`.
 *
 * The envelope fields are exposed because they are cheap diagnostics: a manifest whose
 * [declaredCount] disagrees with the number of [entries] was truncated by hand, and a
 * [schemaVersion] with a major this build does not know is rejected outright (see
 * [PoseRegistry.load]).
 *
 * @property schemaVersion semantic version of the manifest contract.
 * @property generator repo-relative path of the script that produced the manifest.
 * @property seed master RNG seed, so a reviewer can reproduce the assets byte for byte.
 * @property declaredCount the `count` field the generator wrote.
 */
class PoseManifest internal constructor(
    val schemaVersion: String,
    val generator: String,
    val seed: Long,
    val declaredCount: Int,
    internal val entries: List<PoseManifestEntry>,
) {

    companion object {

        /**
         * Parses a manifest string, or throws [PoseManifestException].
         *
         * Pure Kotlin on purpose: the parser has to run on the JVM unit-test classpath, where
         * neither `org.json` nor Android's `JsonReader` exists, and the module has no business
         * pulling a JSON dependency into the app for one build-time file.
         *
         * The grammar accepted is exactly the manifest's shape and nothing more:
         *
         * ```
         * document := value EOF
         * value    := object | array | string | number | "true" | "false" | "null"
         * object   := '{' (pair (',' pair)*)? '}'
         * pair     := string ':' value
         * array    := '[' (value (',' value)*)? ']'
         * string   := '"' (char | escape)* '"'
         * escape   := '\"' | '\\' | '\/' | '\b' | '\f' | '\n' | '\r' | '\t' | '\uXXXX'
         * number   := '-'? ('0' | [1-9][0-9]*) ('.' [0-9]+)? ([eE] [+-]? [0-9]+)?
         * ```
         *
         * Everything outside that grammar is an error, including the four things a lenient
         * parser would let through: trailing commas, comments, duplicate keys and leading
         * zeros. Strictness is the point — this file is generated, and a manifest that is
         * quietly half-readable shows three poses in the picker instead of 244. Failing at
         * build time with an offset is far cheaper than debugging that from a screenshot.
         */
        fun parse(json: String): PoseManifest {
            val root = PoseJsonReader(json).readDocument().asObject("the manifest root")

            val schemaVersion = root.stringField("schemaVersion")
                ?: throw PoseManifestException(
                    "the manifest is missing the required \"schemaVersion\" string",
                    root.offset,
                )
            val generator = root.stringField("generator")
                ?: throw PoseManifestException(
                    "the manifest is missing the required \"generator\" string",
                    root.offset,
                )
            val seed = root.longField("seed")
                ?: throw PoseManifestException(
                    "the manifest is missing the required \"seed\" integer",
                    root.offset,
                )
            val declaredCount = root.intField("count")
                ?: throw PoseManifestException(
                    "the manifest is missing the required \"count\" integer",
                    root.offset,
                )
            val posesNode = root.fields["poses"]
                ?: throw PoseManifestException("the manifest is missing the required \"poses\" array", root.offset)

            val entries = posesNode.asArray("\"poses\"").items.mapIndexed { index, node -> parseEntry(node, index) }

            return PoseManifest(
                schemaVersion = schemaVersion,
                generator = generator,
                seed = seed,
                declaredCount = declaredCount,
                entries = entries,
            )
        }

        private fun parseEntry(node: PoseJson, index: Int): PoseManifestEntry {
            val entry = node.asObject("pose entry #$index")
            return PoseManifestEntry(
                id = entry.stringField("id"),
                category = entry.stringField("category"),
                facing = entry.stringField("facing"),
                file = entry.stringField("file"),
                width = entry.intField("width"),
                height = entry.intField("height"),
                anchors = parseAnchors(entry.fields["anchors"]),
                licence = entry.stringField("licence"),
                source = entry.stringField("source"),
                devOnly = entry.booleanField("devOnly"),
                figureCount = entry.intField("figureCount"),
            )
        }

        private fun parseAnchors(node: PoseJson?): PoseManifestAnchors? {
            if (node == null) return null
            val anchors = node.asObject("anchors")
            return PoseManifestAnchors(
                head = parsePoint(anchors.fields["head"]),
                leftHand = parsePoint(anchors.fields["leftHand"]),
                rightHand = parsePoint(anchors.fields["rightHand"]),
                feet = parsePoint(anchors.fields["feet"]),
            )
        }

        private fun parsePoint(node: PoseJson?): PoseManifestPoint? {
            if (node == null) return null
            val point = node.asObject("an anchor point")
            return PoseManifestPoint(x = point.numberField("x"), y = point.numberField("y"))
        }
    }
}

/** Deepest nesting the reader accepts; the manifest itself only ever needs three levels. */
private const val MAX_JSON_DEPTH = 32

/**
 * The parsed JSON tree.
 *
 * Every node carries its own [offset] so shape errors ("width must be an integer") can point
 * at the offending value, not just at the whole file.
 */
private sealed interface PoseJson {

    val offset: Int

    data class Obj(val fields: Map<String, PoseJson>, override val offset: Int) : PoseJson

    data class Arr(val items: List<PoseJson>, override val offset: Int) : PoseJson

    data class Str(val value: String, override val offset: Int) : PoseJson

    data class Num(val raw: String, val value: Double, override val offset: Int) : PoseJson

    data class Bool(val value: Boolean, override val offset: Int) : PoseJson

    data class Null(override val offset: Int) : PoseJson
}

/**
 * A strict, single-pass reader for the manifest's JSON subset.
 *
 * Hand-written rather than generated or dependency-backed because the grammar needed is
 * ~200 lines of Kotlin and the alternative is either an Android-only API the unit tests
 * cannot see, or a library dependency for one file read at build time.
 */
private class PoseJsonReader(private val text: String) {

    private var index: Int = 0

    /** Reads exactly one value and requires the input to end there. */
    fun readDocument(): PoseJson {
        val value = readValue(depth = 0)
        skipWhitespace()
        if (index < text.length) {
            fail("unexpected content after the top-level value")
        }
        return value
    }

    private fun readValue(depth: Int): PoseJson {
        if (depth > MAX_JSON_DEPTH) {
            fail("the manifest nests deeper than $MAX_JSON_DEPTH levels")
        }
        skipWhitespace()
        if (index >= text.length) {
            fail("unexpected end of input, expected a value")
        }
        val start = index
        return when (val character = text[index]) {
            '{' -> readObject(depth)
            '[' -> readArray(depth)
            '"' -> PoseJson.Str(readString(), start)
            't' -> {
                expectLiteral("true")
                PoseJson.Bool(true, start)
            }
            'f' -> {
                expectLiteral("false")
                PoseJson.Bool(false, start)
            }
            'n' -> {
                expectLiteral("null")
                PoseJson.Null(start)
            }
            else -> {
                if (character == '-' || character in '0'..'9') {
                    readNumber()
                } else {
                    fail("unexpected character '$character', expected a value")
                }
            }
        }
    }

    private fun readObject(depth: Int): PoseJson {
        val start = index
        index++
        val fields = LinkedHashMap<String, PoseJson>()
        skipWhitespace()
        if (index < text.length && text[index] == '}') {
            index++
            return PoseJson.Obj(fields, start)
        }
        while (true) {
            skipWhitespace()
            if (index >= text.length) {
                fail("unexpected end of input inside an object, expected a quoted key", start)
            }
            if (text[index] != '"') {
                fail("expected a quoted key inside an object")
            }
            val keyOffset = index
            val key = readString()
            if (fields.containsKey(key)) {
                fail("duplicate key \"$key\"", keyOffset)
            }
            skipWhitespace()
            expect(':', "expected ':' after an object key")
            fields[key] = readValue(depth + 1)
            skipWhitespace()
            if (index >= text.length) {
                fail("unexpected end of input inside an object, expected ',' or '}'", start)
            }
            when (text[index]) {
                ',' -> index++
                '}' -> {
                    index++
                    return PoseJson.Obj(fields, start)
                }
                else -> fail("expected ',' or '}' inside an object")
            }
        }
    }

    private fun readArray(depth: Int): PoseJson {
        val start = index
        index++
        val items = ArrayList<PoseJson>()
        skipWhitespace()
        if (index < text.length && text[index] == ']') {
            index++
            return PoseJson.Arr(items, start)
        }
        while (true) {
            items += readValue(depth + 1)
            skipWhitespace()
            if (index >= text.length) {
                fail("unexpected end of input inside an array, expected ',' or ']'", start)
            }
            when (text[index]) {
                ',' -> index++
                ']' -> {
                    index++
                    return PoseJson.Arr(items, start)
                }
                else -> fail("expected ',' or ']' inside an array")
            }
        }
    }

    /** Reads a string; the caller has established that [text] at [index] is a quote. */
    private fun readString(): String {
        val start = index
        index++
        val builder = StringBuilder()
        while (true) {
            if (index >= text.length) {
                fail("unterminated string, expected a closing quote", start)
            }
            val character = text[index]
            when {
                character == '"' -> {
                    index++
                    return builder.toString()
                }
                character == '\\' -> {
                    index++
                    if (index >= text.length) {
                        fail("unterminated escape sequence", start)
                    }
                    when (val escape = text[index]) {
                        '"' -> {
                            builder.append('"')
                            index++
                        }
                        '\\' -> {
                            builder.append('\\')
                            index++
                        }
                        '/' -> {
                            builder.append('/')
                            index++
                        }
                        'b' -> {
                            builder.append('\b')
                            index++
                        }
                        'f' -> {
                            builder.append('\u000C')
                            index++
                        }
                        'n' -> {
                            builder.append('\n')
                            index++
                        }
                        'r' -> {
                            builder.append('\r')
                            index++
                        }
                        't' -> {
                            builder.append('\t')
                            index++
                        }
                        'u' -> builder.append(readUnicodeEscape())
                        else -> fail("unsupported escape sequence '\\$escape'")
                    }
                }
                character < ' ' -> {
                    fail("raw control character U+${Integer.toHexString(character.code).uppercase()} in a string")
                }
                else -> {
                    builder.append(character)
                    index++
                }
            }
        }
    }

    /** Reads the four hex digits of a `\uXXXX` escape; the caller has consumed the `u`. */
    private fun readUnicodeEscape(): Char {
        val escapeOffset = index
        if (index + 4 >= text.length) {
            fail("truncated \\u escape sequence", escapeOffset)
        }
        var code = 0
        for (position in 1..4) {
            val digit = text[index + position]
            val value = when (digit) {
                in '0'..'9' -> digit - '0'
                in 'a'..'f' -> digit - 'a' + 10
                in 'A'..'F' -> digit - 'A' + 10
                else -> fail("'$digit' is not a hex digit in a \\u escape sequence", escapeOffset)
            }
            code = code * 16 + value
        }
        index += 5
        return code.toChar()
    }

    /** Reads a number, enforcing the JSON grammar exactly. */
    private fun readNumber(): PoseJson {
        val start = index
        if (index < text.length && text[index] == '-') index++
        if (index >= text.length) {
            fail("unexpected end of input inside a number", start)
        }
        when {
            text[index] == '0' -> index++
            text[index] in '1'..'9' -> {
                while (index < text.length && text[index] in '0'..'9') index++
            }
            else -> fail("a number must start with a digit", start)
        }
        if (index < text.length && text[index] == '.') {
            index++
            if (index >= text.length || text[index] !in '0'..'9') {
                fail("a decimal point must be followed by at least one digit")
            }
            while (index < text.length && text[index] in '0'..'9') index++
        }
        if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
            index++
            if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
            if (index >= text.length || text[index] !in '0'..'9') {
                fail("an exponent must be followed by at least one digit")
            }
            while (index < text.length && text[index] in '0'..'9') index++
        }
        val raw = text.substring(start, index)
        val value = raw.toDoubleOrNull()
        if (value == null || !value.isFinite()) {
            fail("\"$raw\" is not a finite number", start)
        }
        return PoseJson.Num(raw, value, start)
    }

    private fun expectLiteral(literal: String) {
        val start = index
        if (!text.startsWith(literal, index)) {
            fail("expected the literal \"$literal\"", start)
        }
        index += literal.length
    }

    private fun expect(expected: Char, message: String) {
        if (index >= text.length || text[index] != expected) {
            fail(message)
        }
        index++
    }

    private fun skipWhitespace() {
        while (index < text.length) {
            val character = text[index]
            if (character == ' ' || character == '\t' || character == '\n' || character == '\r') {
                index++
            } else {
                return
            }
        }
    }

    private fun fail(message: String, at: Int = index): Nothing = throw PoseManifestException(message, at)
}

/** Human-readable name of a node's JSON type, for error messages. */
private fun PoseJson.typeName(): String = when (this) {
    is PoseJson.Obj -> "an object"
    is PoseJson.Arr -> "an array"
    is PoseJson.Str -> "a string"
    is PoseJson.Num -> "a number"
    is PoseJson.Bool -> "a boolean"
    is PoseJson.Null -> "null"
}

private fun PoseJson.asObject(what: String): PoseJson.Obj =
    this as? PoseJson.Obj
        ?: throw PoseManifestException("$what must be a JSON object, found ${typeName()}", offset)

private fun PoseJson.asArray(what: String): PoseJson.Arr =
    this as? PoseJson.Arr
        ?: throw PoseManifestException("$what must be a JSON array, found ${typeName()}", offset)

/** Reads an optional string field; throws if present with the wrong type. */
private fun PoseJson.Obj.stringField(name: String): String? {
    val node = fields[name] ?: return null
    return (node as? PoseJson.Str)?.value
        ?: throw PoseManifestException("field \"$name\" must be a string, found ${node.typeName()}", node.offset)
}

/** Reads an optional integer field; throws if present with the wrong type or a fractional value. */
private fun PoseJson.Obj.intField(name: String): Int? {
    val value = numberField(name) ?: return null
    if (floor(value) != value || value < Int.MIN_VALUE.toDouble() || value > Int.MAX_VALUE.toDouble()) {
        throw PoseManifestException("field \"$name\" must be a 32-bit integer, found $value", fields.getValue(name).offset)
    }
    return value.toInt()
}

/** Reads an optional integer field wide enough for the master seed. */
private fun PoseJson.Obj.longField(name: String): Long? {
    val value = numberField(name) ?: return null
    if (floor(value) != value || value < Long.MIN_VALUE.toDouble() || value > Long.MAX_VALUE.toDouble()) {
        throw PoseManifestException("field \"$name\" must be an integer, found $value", fields.getValue(name).offset)
    }
    return value.toLong()
}

private fun PoseJson.Obj.numberField(name: String): Double? {
    val node = fields[name] ?: return null
    return (node as? PoseJson.Num)?.value
        ?: throw PoseManifestException("field \"$name\" must be a number, found ${node.typeName()}", node.offset)
}

private fun PoseJson.Obj.booleanField(name: String): Boolean? {
    val node = fields[name] ?: return null
    return (node as? PoseJson.Bool)?.value
        ?: throw PoseManifestException("field \"$name\" must be true or false, found ${node.typeName()}", node.offset)
}
