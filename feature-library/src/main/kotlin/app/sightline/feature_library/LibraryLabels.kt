package app.sightline.feature_library

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The words a grid cell says to a screen reader, derived from the shot rather than stored in it.
 *
 * WHY THIS IS A PURE FUNCTION AND NOT A STRING BUILT IN THE COMPOSABLE. A cell has no visible text -
 * the design system allows text in five places and a grid cell is not one of them - so the
 * accessibility label is the only thing that tells a TalkBack user what the cell is and what it
 * does. That makes it a decision worth pinning: a cell that says only "image" is a cell a blind user
 * cannot use, and a cell that omits the long-press gesture hides the delete behind a gesture nobody
 * announced. `LibraryStateTest` asserts the shape of the label on a fixed instant.
 */

/** How a shot's capture time reads: day, short month, year, 24-hour time. */
private const val STAMP_PATTERN = "d MMM yyyy, HH:mm"

/** What TalkBack says about one cell. */
private const val CELL_PREFIX = "Shot from"

/** The two gestures, named. */
private const val CELL_HINT = "Tap to open. Press and hold to delete."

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

/**
 * What TalkBack says about [shot]'s cell.
 *
 * The date is spoken because it is the only way to tell two cells apart without seeing them; the two
 * gestures are spoken because neither is visible on screen.
 */
fun cellDescription(shot: LibraryShot): String = "$CELL_PREFIX ${shotStamp(shot.capturedAt)}. $CELL_HINT"
