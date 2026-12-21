package app.sightline.selftest

/**
 * The self-test run that happened this session, if one did.
 *
 * WHY a process-wide holder rather than a parameter: the two things that need it - the self-test
 * screen's own summary and the "Save session report" button - are in different composables, and the
 * run is produced by a background coroutine that neither of them owns. A holder is one line to
 * write and one line to read, and it is exactly the lifetime that matters: a report describes THIS
 * session, so a run from a previous process is not evidence about the current one.
 *
 * Both fields are `@Volatile`: a run is published from the runner's dispatcher and read from the
 * main thread when the user taps the button.
 */
object SelfTestSession {

    @Volatile
    private var device: SelfTestDevice? = null

    @Volatile
    private var run: SelfTestRun? = null

    /** Publishes a finished run so a later export can include it. */
    fun record(device: SelfTestDevice, run: SelfTestRun) {
        this.device = device
        this.run = run
    }

    /** The last run this session, or null when none has finished. */
    fun latest(): SelfTestRun? = run

    /**
     * The last run as the text a person reads, or null when no run happened.
     *
     * The text form and not the JSON: the session report embeds it for a human to read, and the
     * JSON of the whole document already carries the trace in machine form.
     */
    fun text(): String? {
        val currentRun = run ?: return null
        val currentDevice = device ?: return null
        return SelfTestReport.text(currentDevice, currentRun)
    }

    /** Forgets the run. Used by a fresh run so a stale report is never offered as the current one. */
    fun clear() {
        device = null
        run = null
    }
}
