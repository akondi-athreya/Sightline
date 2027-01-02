package app.sightline.feature_library

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** How a shot's capture time reads: day, short month, year, 24-hour time. */
private const val STAMP_PATTERN = "d MMM yyyy, HH:mm"

/** What TalkBack says about one cell. */
private const val CELL_PREFIX = "Photo from"

/**
 * The capture time of a shot as a short, unambiguous stamp.
 *
 * WHY 24-HOUR AND A NAMED MONTH: a grid cell's label is read aloud, so "14:32" is unambiguous where
 * "2:32" is not, and "21 Dec 2026" is unambiguous where "21/12/26" is not. [locale] and [timeZone]
 * are parameters with defaults so the format can be asserted in a test without depending on the
 * machine's settings.
 */
fun shotStamp(
    capturedAt: Long,
    locale: Locale = Locale.getDefault(),
    timeZone: TimeZone = TimeZone.getDefault(),
): String {
    val format = SimpleDateFormat(STAMP_PATTERN, locale)
    format.timeZone = timeZone
    return format.format(Date(capturedAt))
}

/** What TalkBack says about one photo. The date is the only way to tell two apart unseen. */
fun cellDescription(shot: LibraryShot): String = "$CELL_PREFIX ${shotStamp(shot.capturedAt)}"
