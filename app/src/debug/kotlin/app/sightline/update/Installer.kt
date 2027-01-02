package app.sightline.update

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Hands a checked file to Android's own installer, which closes the app when it puts the new one in. */
internal object Installer {
    private const val DONE = "app.sightline.update.INSTALLED"

    /** Returns only when it did not work out: after a success this process is gone. */
    suspend fun install(activity: Activity, apk: File, version: NewVersion): Outcome {
        val app = activity.applicationContext
        val inside = withContext(Dispatchers.IO) { app.packageManager.getPackageArchiveInfo(apk.path, 0) }
            ?: throw IOException("not an app")
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) inside.longVersionCode else inside.versionCode.toLong()
        if (inside.packageName != app.packageName || code != version.code) throw IOException("another app: ${inside.packageName} $code")

        val outcome = CompletableDeferred<Outcome>()
        val listener = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> try {
                        activity.startActivity(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)!!)
                    } catch (failure: RuntimeException) {
                        outcome.complete(Outcome.Failed("can't ask: $failure"))
                    }
                    PackageInstaller.STATUS_SUCCESS -> Unit
                    PackageInstaller.STATUS_FAILURE_ABORTED -> outcome.complete(Outcome.Declined)
                    else -> outcome.complete(Outcome.Failed("$status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}"))
                }
            }
        }
        ContextCompat.registerReceiver(app, listener, IntentFilter(DONE), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val installer = app.packageManager.packageInstaller
            withContext(Dispatchers.IO) {
                for (old in installer.mySessions) runCatching { installer.abandonSession(old.sessionId) }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(app.packageName)
                params.setSize(apk.length())
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("sightline", 0, apk.length()).use { to ->
                        apk.inputStream().use { it.copyTo(to, 256 * 1024) }
                        session.fsync(to)
                    }
                    val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    val answer = PendingIntent.getBroadcast(
                        app, id, Intent(DONE).setPackage(app.packageName), PendingIntent.FLAG_UPDATE_CURRENT or mutable,
                    )
                    session.commit(answer.intentSender)
                }
            }
            return outcome.await()
        } finally {
            app.unregisterReceiver(listener)
        }
    }

    sealed interface Outcome {
        data object Declined : Outcome
        data class Failed(val why: String) : Outcome
    }
}
