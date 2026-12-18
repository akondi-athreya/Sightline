package app.sightline.render.export

/*
 * How an export ended.
 *
 * [TiledExporter.export] returns one of these and never throws. The reason is the call site: an export
 * runs on a GL thread with an EGL context current, inside a `GLSurfaceView.Renderer` callback or a
 * worker thread that owns a shared context. An exception thrown there unwinds through driver code and
 * through whatever the surface is doing, and the app dies somewhere that has nothing to do with the
 * export. A sealed result forces the caller to look at the failure, and keeps every cleanup path in one
 * place (the exporter's `finally`).
 */

/**
 * The outcome of one export.
 *
 * Exhaustive by construction: a `when` over it has no `else`, so adding a case later breaks the
 * compile instead of silently falling through to a "did it work?" branch that guesses.
 */
sealed class ExportResult {

    /** True when the export wrote a complete file. */
    val isSuccess: Boolean
        get() = this is Success

    /**
     * The file was written completely.
     *
     * [bytesWritten] and [durationMs] are reported rather than logged because the editor shows them
     * ("12.4 MB in 5.9 s") and because a benchmark of this path is how the P2 exit criterion - 50 MP in
     * under six seconds - gets measured on a real device instead of guessed at.
     */
    data class Success(

        /** Absolute path of the written file. */
        val path: String,

        /** Width of the written image in pixels, including any frame border. */
        val width: Int,

        /** Height of the written image in pixels, including any frame border. */
        val height: Int,

        /** Size of the file on disk. */
        val bytesWritten: Long,

        /** Wall-clock time from the start of [TiledExporter.export] to the last byte written. */
        val durationMs: Long,

        /** How many tiles were rendered. Reported so a slow export can be told apart from a large one. */
        val tileCount: Int = 0
    ) : ExportResult() {

        /** Bytes per second over the whole export, including decode and encode. Zero when instantaneous. */
        val bytesPerSecond: Long
            get() = if (durationMs <= 0L) 0L else bytesWritten * 1000L / durationMs
    }

    /**
     * The export did not produce a file.
     *
     * [reason] is a sentence fit to show a user; [cause] is for the log. They are separate because a
     * driver exception's message ("glGetError returned 0x502 after pass 'lut'") is exactly what a
     * developer needs and exactly what a user must not be shown.
     */
    data class Failure(

        /** Human-readable explanation, safe to display. */
        val reason: String,

        /** The underlying exception, if there was one. Never surfaced raw to the user. */
        val cause: Throwable? = null,

        /**
         * True when the caller asked to stop and the export stopped between tiles.
         *
         * Cancellation is a failure only in the sense that no file was produced; it is a separate flag
         * because the UI must not show a cancel as an error, and because the partial file has already
         * been deleted by the time this is returned.
         */
        val cancelled: Boolean = false
    ) : ExportResult() {

        /** A failure caused by the caller cancelling, with the progress it reached. */
        companion object {

            /** Builds the standard cancellation result. */
            fun cancelled(completedTiles: Int, totalTiles: Int): Failure = Failure(
                reason = "Export cancelled after $completedTiles of $totalTiles tiles",
                cause = null,
                cancelled = true
            )
        }
    }
}
