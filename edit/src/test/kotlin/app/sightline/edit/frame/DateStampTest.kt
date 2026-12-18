package app.sightline.edit.frame

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/**
 * Proofs for the burned-in date stamp.
 *
 * The locale tests are the reason this class exists. `SimpleDateFormat` and `String.format` follow
 * the *device* locale, so the same recipe renders a different stamp on a phone set to Arabic or
 * Hindi — and the stamp then changes retroactively when the user switches language. These tests pin
 * the output to [Locale.ROOT] by running the formatter with three very different default locales and
 * demanding byte-identical results.
 */
class DateStampTest {

    /** 2024-03-09T00:00:00Z, in epoch milliseconds. */
    private val fixedEpochMillis = 1_709_942_400_000L

    /** UTC, so the expected strings below are hand-checkable. */
    private val utc: ZoneId = ZoneId.of("UTC")

    private var previousDefault: Locale? = null

    @Before
    fun rememberLocale() {
        previousDefault = Locale.getDefault()
    }

    @After
    fun restoreLocale() {
        val restore = previousDefault
        if (restore != null) {
            Locale.setDefault(restore)
        }
    }

    /**
     * THE LOCALE-INDEPENDENCE TEST.
     *
     * German (dotted dates, comma decimal mark), Egyptian Arabic (Eastern Arabic-Indic digits, right
     * to left) and US (month-first, slash) are three of the locales most likely to change a date
     * string. The stamp must be identical in all three, because it is baked into a photo that has
     * already left the phone.
     */
    @Test
    fun fixedEpochFormatsIdenticallyUnderGermanEgyptianArabicAndUsLocales() {
        val locales = listOf(
            Locale.GERMANY,
            Locale("ar", "EG"),
            Locale.US,
        )
        for (locale in locales) {
            Locale.setDefault(locale)
            val stamp = DateStamp.format(fixedEpochMillis, DateStamp.DEFAULT_PATTERN, utc)
            assertEquals(
                "stamp must not follow the device locale (${locale.toLanguageTag()})",
                "09.03.2024",
                stamp,
            )
        }
    }

    /** The same, for the pattern that spells a month out: `MMM` must stay English under ROOT. */
    @Test
    fun monthNamePatternIsAlsoLocaleIndependent() {
        val expected = "09 Mar 2024"
        for (locale in listOf(Locale.GERMANY, Locale("ar", "EG"), Locale.US, Locale.FRANCE)) {
            Locale.setDefault(locale)
            assertEquals(
                "month name must not localise (${locale.toLanguageTag()})",
                expected,
                DateStamp.format(fixedEpochMillis, "dd MMM yyyy", utc),
            )
        }
    }

    /** An absent capture time prints nothing — never 1970, never the word "Invalid". */
    @Test
    fun zeroTimestampProducesEmptyString() {
        assertEquals("", DateStamp.format(0L, DateStamp.DEFAULT_PATTERN, utc))
        assertEquals("", DateStamp.format(0L, "yyyy-MM-dd", utc))
        // A zero timestamp is the "no date" sentinel in every pattern, supported or not.
        assertEquals("", DateStamp.format(0L, "not a pattern at all", utc))
    }

    /** A negative timestamp is equally not a capture time. */
    @Test
    fun negativeTimestampProducesEmptyString() {
        assertEquals("", DateStamp.format(-1L, DateStamp.DEFAULT_PATTERN, utc))
        assertEquals("", DateStamp.format(Long.MIN_VALUE, DateStamp.DEFAULT_PATTERN, utc))
    }

    /** An unknown pattern falls back to the default instead of throwing. */
    @Test
    fun unknownPatternFallsBackToDefault() {
        assertEquals(
            "09.03.2024",
            DateStamp.format(fixedEpochMillis, "EEEE, MMMM d, yyyy 'at' HH:mm:ss zzzz", utc),
        )
        assertEquals("09.03.2024", DateStamp.format(fixedEpochMillis, "garbage", utc))
        // A pattern with characters ofPattern would reject outright must not escape as an exception.
        assertEquals("09.03.2024", DateStamp.format(fixedEpochMillis, "yyyy-MM-dd'T'", utc))
    }

    /** A blank pattern falls back too: an empty key in a recipe is a missing value, not a format. */
    @Test
    fun blankPatternFallsBackToDefault() {
        assertEquals("09.03.2024", DateStamp.format(fixedEpochMillis, "", utc))
        assertEquals("09.03.2024", DateStamp.format(fixedEpochMillis, "   ", utc))
    }

    /** The pattern resolver is the single place the fallback happens. */
    @Test
    fun resolvePatternReportsWhatWillActuallyBeUsed() {
        assertEquals(DateStamp.DEFAULT_PATTERN, DateStamp.resolvePattern(""))
        assertEquals(DateStamp.DEFAULT_PATTERN, DateStamp.resolvePattern("yyyy/MM/dd HH:mm"))
        assertEquals("yyyy-MM-dd", DateStamp.resolvePattern("  yyyy-MM-dd  "))
        assertTrue(DateStamp.isSupportedPattern("dd/MM/yyyy"))
        assertFalse(DateStamp.isSupportedPattern("dd-MM-yyyy"))
    }

    /** Every supported pattern renders what it says it will, for a known instant. */
    @Test
    fun everySupportedPatternRendersTheExpectedStamp() {
        val expected = mapOf(
            "dd.MM.yyyy" to "09.03.2024",
            "dd/MM/yyyy" to "09/03/2024",
            "yyyy-MM-dd" to "2024-03-09",
            "dd.MM.yy" to "09.03.24",
            "dd MMM yyyy" to "09 Mar 2024",
            "MMM yyyy" to "Mar 2024",
        )
        for (pattern in DateStamp.SUPPORTED_PATTERNS) {
            val want = expected[pattern]
            assertTrue("$pattern is supported but has no expectation", want != null)
            if (want != null) {
                assertEquals(pattern, want, DateStamp.format(fixedEpochMillis, pattern, utc))
            }
        }
        assertEquals("the shipped default must match the recipe's default", "dd.MM.yyyy", DateStamp.DEFAULT_PATTERN)
    }

    /** The stamp uses only ASCII digits and a `.` separator, whatever the locale. */
    @Test
    fun stampUsesAsciiDigitsAndDotSeparator() {
        Locale.setDefault(Locale("ar", "EG"))
        val stamp = DateStamp.format(fixedEpochMillis, DateStamp.DEFAULT_PATTERN, utc)
        for (character in stamp) {
            assertTrue(
                "unexpected character in stamp: $character",
                character == '.' || (character in '0'..'9'),
            )
        }
    }

    /** A capture that records its own offset is stamped with that offset's date. */
    @Test
    fun captureWithOffsetIsStampedInItsOwnZone() {
        // 07:00 on 10 March in Tokyo is still 22:00 on 9 March in UTC.
        val capture = "2024-03-10T07:00:00+09:00"
        assertEquals("10.03.2024", DateStamp.formatCapture(capture, DateStamp.DEFAULT_PATTERN, utc))
        assertEquals("10.03.2024", DateStamp.formatCapture(capture, DateStamp.DEFAULT_PATTERN, ZoneId.of("Asia/Tokyo")))
    }

    /** A capture with no offset is read in the zone the caller supplies. */
    @Test
    fun captureWithoutOffsetIsReadInTheSuppliedZone() {
        val capture = "2024-03-10T07:00:00"
        assertEquals(
            "10.03.2024",
            DateStamp.formatCapture(capture, DateStamp.DEFAULT_PATTERN, ZoneId.of("Asia/Tokyo")),
        )
    }

    /** A bare date is accepted as the start of that day, which is how a stripped EXIF arrives. */
    @Test
    fun bareDateIsAcceptedAsStartOfDay() {
        assertEquals("09.03.2024", DateStamp.formatCapture("2024-03-09", DateStamp.DEFAULT_PATTERN, utc))
        assertEquals(
            1_709_942_400_000L,
            DateStamp.parseIsoToEpochMillis("2024-03-09", utc),
        )
    }

    /** A UTC instant is accepted, and read in the supplied zone. */
    @Test
    fun utcInstantIsAccepted() {
        assertEquals(
            fixedEpochMillis,
            DateStamp.parseIsoToEpochMillis("2024-03-09T00:00:00Z", utc),
        )
        assertEquals("09.03.2024", DateStamp.formatCapture("2024-03-09T00:00:00Z", DateStamp.DEFAULT_PATTERN, utc))
    }

    /** Unreadable or missing metadata produces no stamp at all. */
    @Test
    fun unreadableCaptureTimeProducesNoStamp() {
        val unreadable = listOf("", "   ", "yesterday", "0000-00-00", "2024-13-45T99:99:99Z")
        for (value in unreadable) {
            assertEquals(
                "unparseable capture '$value' must not print a stamp",
                "",
                DateStamp.formatCapture(value, DateStamp.DEFAULT_PATTERN, utc),
            )
            assertEquals(0L, DateStamp.parseIsoToEpochMillis(value, utc))
        }
    }

    /** The parse sentinel and the format sentinel are the same value, so the two agree. */
    @Test
    fun absentCaptureAndAbsentTimestampAgree() {
        assertEquals(
            DateStamp.format(0L, DateStamp.DEFAULT_PATTERN, utc),
            DateStamp.formatCapture("", DateStamp.DEFAULT_PATTERN, utc),
        )
    }

    /** An unsupported pattern on an unreadable capture is still empty, not the default date. */
    @Test
    fun unsupportedPatternOnAbsentCaptureStaysEmpty() {
        assertEquals("", DateStamp.formatCapture("", "garbage", utc))
    }
}
