package app.sightline.trace

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Turns the trace in memory into the one file the user sends, and opens the share sheet for it.
 *
 * ## Why this class is the point of the whole feature
 *
 * A trace in app-private storage is a trace nobody sends. The person who has it is not going to run
 * `adb pull`, and he cannot see a file the app wrote into its own sandbox from any file manager. So
 * the export ends in [Intent.ACTION_SEND] through a [FileProvider] URI: the user taps once, picks
 * WhatsApp or Gmail from the sheet he already knows, and the file is in a conversation. That is the
 * whole difference between a diagnostic that reaches the developer in a minute and the day-long
 * "I tapped it and nothing happened" loop this exists to end.
 *
 * ## Why `text/plain` and not a custom type
 *
 * The file IS plain text - a header, one line per event, then JSON - and a type no app recognises
 * would filter WhatsApp, Gmail and every other target out of the sheet. The JSON is after a
 * separator line inside the same text file, so nothing is lost by sending it as text.
 *
 * ## Threading
 *
 * [write] does file I/O and must not be called on the main thread; [share] is a suspend function
 * that moves the write to [Dispatchers.IO] and starts the chooser back on the caller's dispatcher,
 * which is the main thread when it is called from a click handler.
 */
object TraceExport {

    /** The directory under `filesDir` the exported reports live in, matching `file_paths.xml`. */
    const val REPORT_DIRECTORY: String = "session"

    /** The suffix of the one file the user sends. */
    const val FILE_SUFFIX: String = ".txt"

    /** The authority the manifest declares, built from the application id. */
    fun authority(context: Context): String = context.packageName + ".fileprovider"

    /**
     * The device and build facts, read from the platform once.
     *
     * Every field here is one the report header prints, and every one has been the answer to a real
     * "it doesn't work" report. `minSdkVersion` comes from the package's own metadata rather than a
     * constant so a library-only module cannot disagree with the manifest.
     */
    fun device(context: Context): TraceDevice {
        val application = context.applicationContext ?: context
        val metrics = application.resources.displayMetrics
        val packageInfo = try {
            application.packageManager.getPackageInfo(application.packageName, 0)
        } catch (notFound: PackageManager.NameNotFoundException) {
            Trace.warn(
                Trace.AREA_UI,
                "export.version-unavailable",
                notFound.javaClass.name + ": could not read this package's version",
            )
            null
        }
        val density = if (metrics.density > 0f) metrics.density else 1f
        return TraceDevice(
            manufacturer = Build.MANUFACTURER ?: "unknown",
            model = Build.MODEL ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            release = Build.VERSION.RELEASE ?: "unknown",
            versionName = packageInfo?.versionName ?: "unknown",
            versionCode = packageInfo?.longVersionCode ?: -1L,
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels,
            screenWidthDp = (metrics.widthPixels / density).toInt(),
            screenHeightDp = (metrics.heightPixels / density).toInt(),
            minSdk = application.applicationInfo.minSdkVersion,
        )
    }

    /**
     * `sightline-<versionName>-<model>-<timestamp>.txt`.
     *
     * The model is in the name because a developer with four reports open has to be able to tell
     * which phone produced which without opening them, and the timestamp is UTC so two reports from
     * the same phone sort in the order they were taken. Everything outside `[A-Za-z0-9._-]` is
     * folded to `-`: a model name with a space or a slash in it would otherwise produce a path that
     * cannot be shared.
     */
    fun fileName(device: TraceDevice, startedAtMs: Long): String {
        val stamp = FILE_STAMP_FORMAT.format(
            Instant.ofEpochMilli(startedAtMs).atOffset(ZoneOffset.UTC),
        )
        return "sightline-" + sanitise(device.versionName) + "-" + sanitise(device.model) +
            "-" + stamp + FILE_SUFFIX
    }

    /**
     * Writes the whole document - header, self-test (when one ran), text trace, JSON - and returns
     * the file.
     *
     * The write goes to a temporary file first and is renamed into place, so a share sheet opened on
     * a half-written file cannot happen and a reader never sees a truncated document.
     *
     * @param context any context; only the application context is used.
     * @param selfTestText the self-test run's text form, or null when no run happened this session.
     * @return the file, or null when it could not be written.
     */
    fun write(context: Context, selfTestText: String?): File? {
        val application = context.applicationContext ?: context
        val device = device(application)
        val events = Trace.snapshot()
        val document = TraceReport.document(
            device = device,
            events = events,
            startedAtMs = Trace.recorder.startedAtMs,
            droppedEvents = Trace.droppedCount(),
            selfTestText = selfTestText,
        )
        val directory = File(application.filesDir, REPORT_DIRECTORY)
        val target = File(directory, fileName(device, Trace.recorder.startedAtMs))
        return try {
            if (!directory.exists() && !directory.mkdirs()) {
                Trace.warn(
                    Trace.AREA_UI,
                    "export.failed",
                    "could not create the " + REPORT_DIRECTORY + " directory",
                )
                return null
            }
            val temporary = File(directory, target.name + ".part")
            temporary.writeText(document)
            if (!temporary.renameTo(target)) {
                // A rename that fails leaves the complete document behind under a different name;
                // sending that is better than sending nothing.
                Trace.warn(
                    Trace.AREA_UI,
                    "export.rename-failed",
                    "keeping " + temporary.name + " instead of " + target.name,
                )
                temporary
            } else {
                target
            }
        } catch (throwable: Throwable) {
            // A trace that cannot be exported must not crash the screen the user is on; the failure
            // is recorded (so it appears in the NEXT report) and reported to the caller as null.
            Trace.error(Trace.AREA_UI, "export.failed", throwable, "file=" + target.name)
            null
        }
    }

    /**
     * The share intent for [file], granting the receiving app read access to exactly that file.
     *
     * `ClipData` is set as well as the extra stream because some receivers read the clip and some
     * read the stream, and the grant flag only covers URIs the chooser can see in the intent.
     */
    fun intentFor(context: Context, file: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(context, authority(context), file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Sightline session report")
            putExtra(
                Intent.EXTRA_TEXT,
                "Sightline session report: " + file.name +
                    " (attached). It contains what the app did and what went wrong.",
            )
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Send the session report").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // The context may be a themed wrapper rather than an Activity, and starting an activity
            // from one of those needs its own task.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Writes the report and opens the share sheet.
     *
     * One tap, one file, one sheet. Every failure is absorbed and reported as `false` so a
     * non-technical user never sees a crash from the button that exists to explain crashes.
     *
     * @param context any context; the chooser is started from the application context.
     * @param selfTestText the self-test run's text form, or null when no run happened this session.
     * @return true when the sheet was opened.
     */
    suspend fun share(context: Context, selfTestText: String?): Boolean {
        val application = context.applicationContext ?: context
        val file = withContext(Dispatchers.IO) { write(application, selfTestText) }
        if (file == null) {
            Trace.warn(Trace.AREA_UI, "export.not-shared", "the report file could not be written")
            return false
        }
        return try {
            Trace.info(
                Trace.AREA_UI,
                "export.shared",
                "file=" + file.name + " events=" + Trace.snapshot().size,
            )
            application.startActivity(intentFor(application, file))
            true
        } catch (throwable: Throwable) {
            // A device with no app that accepts a text file, or a chooser that is not there: the
            // file still exists and the screen can say where it is.
            Trace.error(Trace.AREA_UI, "export.share-failed", throwable, "file=" + file.name)
            false
        }
    }

    /** Folds anything that is not safe in a file name to `-`, and never returns an empty string. */
    fun sanitise(value: String): String {
        val builder = StringBuilder(value.length)
        for (character in value) {
            val safe = character in 'a'..'z' || character in 'A'..'Z' ||
                character in '0'..'9' || character == '.' || character == '_' || character == '-'
            builder.append(if (safe) character else '-')
        }
        val folded = builder.toString().trim('-')
        return if (folded.isEmpty()) "unknown" else folded
    }

    private val FILE_STAMP_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
}
