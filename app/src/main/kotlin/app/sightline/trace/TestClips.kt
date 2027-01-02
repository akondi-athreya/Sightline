package app.sightline.trace

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import app.sightline.feature_camera.ClipWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Test clips: what the coach saw, recorded on the phone and shared only when the user says so. */
internal object TestClips {

    private const val KEPT = 10

    fun newFile(context: Context): File {
        val folder = File(context.filesDir, TraceExport.REPORT_DIRECTORY).apply { mkdirs() }
        folder.listFiles { file -> file.extension == "slc" }.orEmpty()
            .sortedByDescending(File::lastModified)
            .drop(KEPT - 1)
            .forEach(File::delete)
        val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        return File(folder, "clip-$name.slc")
    }

    suspend fun finishAndShare(context: Context, clip: ClipWriter) {
        withContext(Dispatchers.IO) { clip.close() }
        val uri = FileProvider.getUriForFile(context, TraceExport.authority(context), clip.file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(clip.file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(send, "Send the clip").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
