package app.sightline.edit.frame

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * Renders the burned-in date stamp: a capture timestamp plus a pattern, out to the string that gets
 * printed on the frame.
 *
 * ## WHY LOCALE.ROOT IS NOT A DETAIL
 *
 * `SimpleDateFormat("dd.MM.yyyy")` and `String.format("%02d")` both follow the *default locale of the
 * device*. On a phone set to Arabic (Egypt), `dd.MM.yyyy` renders in Eastern Arabic-Indic digits
 * (٠٩.٠٣.٢٠٢٤); on Hindi (India) with the `hi-IN-u-nu-deva` extension it renders in Devanagari. The
 * stamp then looks different for two users who applied the same recipe to the same photo — and, far
 * worse, it changes when a user changes their phone language, retroactively altering the look of a
 * photo they already exported and posted.
 *
 * A date burned into a photograph is part of the picture, not part of the UI chrome. It is read by
 * people who are not necessarily speakers of the device's locale, it goes to Instagram where nobody
 * can switch it back, and it must be byte-identical on every device that replays the recipe. So the
 * formatter is always built with [Locale.ROOT]: ASCII digits, `.` as the separator, and Gregorian
 * months for the patterns that spell a month out. This is the same reasoning the Specs formatter
 * applies to `f/1.8` never becoming `f/1,8`.
 *
 * ## WHY THE PATTERN IS WHITELISTED
 *
 * `FrameRecipe.dateStamp.format` is a string from a saved file. Handing an arbitrary string to
 * `DateTimeFormatter.ofPattern` has two failure modes: it throws `IllegalArgumentException` on an
 * invalid pattern (a crash in the renderer, from data), and it happily accepts patterns that produce
 * absurd output (`EEEE, MMMM d, yyyy 'at' HH:mm:ss zzzz` is 45 characters and cannot fit any frame).
 * Only the patterns in [SUPPORTED_PATTERNS] are honoured; anything else — blank, unknown, corrupt,
 * or from a future build — falls back to [DEFAULT_PATTERN]. The recipe degrades to the default stamp
 * instead of throwing or printing something the layout never budgeted for.
 *
 * ## WHY ZERO MEANS "NO STAMP"
 *
 * `ShotMeta.capturedAt` defaults to `""`, and a screenshot or a re-shared image has no capture time
 * at all. The compositor parses it with [parseIsoToEpochMillis], which returns `0L` for "could not
 * read a date". Printing `01.01.1970` there would be a fabricated fact about the photo, and printing
 * the word "Invalid" would be worse: it is not a date and it looks broken. The empty string is the
 * caller's signal to draw nothing, which is exactly what "we do not know when this was taken" should
 * look like.
 */
object DateStamp {

    /**
     * The default pattern, matching `FrameRecipe.dateStamp.format`.
     *
     * Dotted and day-first because it is unambiguous to the largest set of readers and because it is
     * what the product specified; it also sorts legibly next to the Specs block's `f/1.8` typography.
     */
    const val DEFAULT_PATTERN: String = "dd.MM.yyyy"

    /**
     * Every pattern the frame will print, in the order the settings UI offers them.
     *
     * All are numeric or short-month, and all are short enough to fit the stamp column at the
     * smallest supported print size. `MMM` under [Locale.ROOT] gives English three-letter months,
     * which is a deliberate choice: it is the one form that is stable across all devices, and a
     * month name in the wrong language would be a worse outcome than a month name in English.
     */
    val SUPPORTED_PATTERNS: List<String> = listOf(
        DEFAULT_PATTERN,
        "dd/MM/yyyy",
        "yyyy-MM-dd",
        "dd.MM.yy",
        "dd MMM yyyy",
        "MMM yyyy",
    )

    /** The pattern actually used for [pattern]: itself when supported, else [DEFAULT_PATTERN]. */
    fun resolvePattern(pattern: String): String {
        val trimmed = pattern.trim()
        return if (SUPPORTED_PATTERNS.contains(trimmed)) trimmed else DEFAULT_PATTERN
    }

    /** True when [pattern] would be honoured as given rather than replaced by the default. */
    fun isSupportedPattern(pattern: String): Boolean =
        SUPPORTED_PATTERNS.contains(pattern.trim())

    /**
     * Formats [epochMillis] in [pattern], in the device's own zone.
     *
     * @return the stamp, or `""` when the timestamp is absent (see the class note on zero).
     */
    fun format(epochMillis: Long, pattern: String): String =
        format(epochMillis, pattern, ZoneId.systemDefault())

    /**
     * Formats [epochMillis] in [pattern], read in [zone].
     *
     * [zone] is explicit rather than implied because the date on the photo is the date *where the
     * photo was taken*. A shot at 23:40 in Tokyo belongs to that day even when the export happens in
     * London, so the compositor passes the offset carried by `ShotMeta.capturedAt` when it has one.
     *
     * @return the stamp, or `""` for a zero or negative timestamp.
     */
    fun format(epochMillis: Long, pattern: String, zone: ZoneId): String {
        if (epochMillis <= 0L) {
            return ""
        }
        val safePattern = resolvePattern(pattern)
        val formatter = buildFormatter(safePattern)
        return formatter.format(Instant.ofEpochMilli(epochMillis).atZone(zone))
    }

    /**
     * Formats an ISO-8601 capture time from `ShotMeta.capturedAt`.
     *
     * This is the entry point the compositor uses, and it is here rather than in the compositor
     * because the parsing rules (which ISO shapes are accepted, and that a failure is silent) belong
     * next to the formatting rules they feed.
     *
     * @return the stamp, or `""` when [capturedAtIso] cannot be read as a date.
     */
    fun formatCapture(capturedAtIso: String, pattern: String, zone: ZoneId): String {
        val text = capturedAtIso.trim()
        if (text.isEmpty()) {
            return ""
        }
        // When the capture carries its own offset, that offset is the local date at the shutter, so
        // it wins over [zone]. Otherwise the date is read in the caller's zone, which is the best
        // available guess for a capture that recorded no offset.
        val offsetDateTime = tryParseOffsetDateTime(text)
        if (offsetDateTime != null) {
            return format(offsetDateTime.toInstant().toEpochMilli(), pattern, offsetDateTime.getOffset())
        }
        return format(parseIsoToEpochMillis(text, zone), pattern, zone)
    }

    /**
     * Reads an ISO-8601 timestamp into epoch milliseconds.
     *
     * Accepted shapes, in order of preference: a full offset date-time
     * (`2024-03-09T14:05:00+05:30`, the shape our camera writes), a UTC instant
     * (`2024-03-09T08:35:00Z`), a zone-less local date-time (assumed to be in [zone]), and a bare
     * date (`2024-03-09`, taken as the start of that day in [zone]).
     *
     * @return the epoch milliseconds, or `0L` when the text is blank or matches none of the shapes.
     *   `0L` is the "absent" sentinel throughout this object.
     */
    fun parseIsoToEpochMillis(capturedAtIso: String, zone: ZoneId): Long {
        val text = capturedAtIso.trim()
        if (text.isEmpty()) {
            return 0L
        }
        val offsetDateTime = tryParseOffsetDateTime(text)
        if (offsetDateTime != null) {
            return offsetDateTime.toInstant().toEpochMilli()
        }
        val instant = tryParseInstant(text)
        if (instant != null) {
            return instant.toEpochMilli()
        }
        val localDateTime = tryParseLocalDateTime(text)
        if (localDateTime != null) {
            return localDateTime.atZone(zone).toInstant().toEpochMilli()
        }
        val localDate = tryParseLocalDate(text)
        if (localDate != null) {
            return localDate.atStartOfDay(zone).toInstant().toEpochMilli()
        }
        // Unreadable metadata is not an error: it is a shot with no date, and it gets no stamp.
        return 0L
    }

    /**
     * Builds the formatter for an already-validated pattern.
     *
     * [Locale.ROOT] is passed twice over: as the locale, which fixes the digits and the month names,
     * and implicitly as the decimal style, which fixes `.` in any numeric field. The catch is
     * defence in depth for a pattern list that a future edit might extend with something
     * `ofPattern` rejects; falling back to the default keeps the renderer alive.
     */
    private fun buildFormatter(pattern: String): DateTimeFormatter {
        return try {
            DateTimeFormatter.ofPattern(pattern, Locale.ROOT)
        } catch (invalidPattern: IllegalArgumentException) {
            // A pattern in SUPPORTED_PATTERNS that ofPattern refuses is a programming error we can
            // still survive: the default stamp is always printable.
            DateTimeFormatter.ofPattern(DEFAULT_PATTERN, Locale.ROOT)
        }
    }

    private fun tryParseOffsetDateTime(text: String): OffsetDateTime? {
        return try {
            OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        } catch (notThisShape: DateTimeParseException) {
            // Not an offset date-time; the caller tries the next shape.
            null
        }
    }

    private fun tryParseInstant(text: String): Instant? {
        return try {
            Instant.parse(text)
        } catch (notThisShape: DateTimeParseException) {
            // Not a bare UTC instant; the caller tries the next shape.
            null
        }
    }

    private fun tryParseLocalDateTime(text: String): LocalDateTime? {
        return try {
            LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        } catch (notThisShape: DateTimeParseException) {
            // Not a zone-less local date-time; the caller tries the next shape.
            null
        }
    }

    private fun tryParseLocalDate(text: String): LocalDate? {
        return try {
            LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE)
        } catch (notThisShape: DateTimeParseException) {
            // Not a bare date either, so the metadata carries no usable time at all.
            null
        }
    }
}
