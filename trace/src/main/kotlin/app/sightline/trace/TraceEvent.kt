package app.sightline.trace

/**
 * How badly the recorder wanted to be read.
 *
 * WHY a closed enum and not a string or an Int: the level is rendered into a fixed five-character
 * column and compared in tests, and a free-form string is the one field in a trace line that can
 * silently change width on a device and push every later column out of alignment. Three levels is
 * also the whole vocabulary a camera trace needs - the interesting question is never "how severe",
 * it is "did the frame path keep working".
 *
 * [INFO] is the per-frame, per-callback chatter; [WARN] is something recovered from; [ERROR] is
 * something that was swallowed at a boundary and would otherwise have crashed.
 */
enum class Level {
    INFO,
    WARN,
    ERROR,
}

/**
 * One thing that happened, as it happened.
 *
 * WHY two timestamps and not one: `atMs` is wall-clock and is what a developer lines up against
 * logcat and against a screenshot's timestamp; `sinceStartMs` is the offset from the moment the
 * recorder was created and is what makes a trace readable at a glance ("the bind took 812 ms") and
 * what survives a device clock that steps mid-session. A single wall clock gives one or the other,
 * never both.
 *
 * WHY [detail] is nullable and not an empty string: "no detail" and "an empty detail" render
 * differently - the first leaves the line ending at the event column, the second adds a trailing
 * column of nothing - and the report has to have no trailing whitespace.
 *
 * This type has no Android imports on purpose: it is the value the ring buffer holds and the report
 * renders, and both have to be provable in a JVM unit test without Robolectric or a phone.
 *
 * @param atMs wall-clock milliseconds since the Unix epoch, from the recorder's injected clock.
 * @param sinceStartMs milliseconds since the recorder was created. Never derived from `atMs`, so a
 *   clock step cannot make a later event look earlier than an earlier one.
 * @param level [Level.INFO], [Level.WARN] or [Level.ERROR].
 * @param area the subsystem that emitted the event, one of the `Trace.AREA_*` constants. Expected
 *   to be eight characters or fewer; the report clips longer values so the columns never shift.
 * @param event the stable, machine-greppable name of what happened, e.g. `bind` or `capture_request`.
 * @param detail free text for a human: the values, the state, the exception. Already folded to one
 *   line and clipped by the recorder, so a renderer can append it without checking.
 */
data class TraceEvent(
    val atMs: Long,
    val sinceStartMs: Long,
    val level: Level,
    val area: String,
    val event: String,
    val detail: String? = null,
)
