package com.skarm.launcher

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import io.sentry.Attachment
import io.sentry.Sentry
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.android.core.SentryAndroid
import java.io.File

/**
 * Narrow on purpose: uncaught exceptions and failures the launcher already detects, with device/OS/build context and the
 * logcat dump. No tracing, session replay or native crash handling: HotSpot uses SIGSEGV for implicit null checks, so a
 * second set of signal handlers is not an option (hence sentry-android-core).
 */
object CrashReporting {

    private const val TAG = "CrashReporting"
    private const val DSN =
        "https://1cda8191c3344e047f6242dc20d5db55@o458165.ingest.us.sentry.io/4511958841425920"

    /** On by default. */
    const val PREF_KEY = "crash_reporting"

    fun isEnabled(context: Context): Boolean = context.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
        .getBoolean(PREF_KEY, true)

    fun init(app: Application) {
        if (!isEnabled(app)) return
        start(app)
    }

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_KEY, on).apply()
        if (on) {
            (context.applicationContext as? Application)?.let { start(it) }
        } else {
            Sentry.close()
        }
    }

    /** The user's network, not a defect: told to the user, never reported. */
    fun isConnectionProblem(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
        it is java.net.SocketException || it is java.io.InterruptedIOException || it is java.net.UnknownHostException ||
            it is javax.net.ssl.SSLException || it is java.io.EOFException || it is java.net.ProtocolException
    }

    /** A full disk, from a file write (ENOSPC) or from PackageInstaller reserving room for the APK. */
    fun isOutOfStorage(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
        val message = it.message.orEmpty()
        "ENOSPC" in message || "No space left on device" in message || "allocatable" in message
    }

    /** Getdown gave up on the network or the disk, and says so: nothing the app can fix. */
    fun isUpdaterDownloadFailure(message: String): Boolean =
        "unable to download the necessary files" in message || "m.init_error" in message

    fun flush() {
        if (Sentry.isEnabled()) Sentry.flush(2000)
    }

    /** [type] is the grouping key. */
    fun report(type: String, message: String, extra: Map<String, String> = emptyMap()) {
        if (!Sentry.isEnabled()) return
        Sentry.withScope { scope ->
            scope.setTag("failure", type)
            scope.setFingerprint(listOf(type))
            extra.forEach { (k, v) -> scope.setExtra(k, scrub(v)) }
            Sentry.captureMessage(scrub(message), SentryLevel.ERROR)
        }
    }

    /** So the report Sentry's own handler sends a moment later carries it. */
    fun attachCrashLog(file: File) {
        if (!Sentry.isEnabled()) return
        runCatching { Sentry.configureScope { it.addAttachment(Attachment(file.absolutePath)) } }
    }

    private fun start(app: Application) {
        SentryAndroid.init(app) { options ->
            options.dsn = DSN
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            options.release = "skapsule@${info.versionName ?: "0.0.0"}"
            // PackageInfoCompat: longVersionCode is API 28 and this ships to 26, where the miss is a NoSuchMethodError no catch stops.
            options.dist = PackageInfoCompat.getLongVersionCode(info).toString()
            options.environment =
                if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                    "debug"
                } else {
                    "production"
                }
            options.isSendDefaultPii = false
            // The JVM blocks the main thread through its whole boot: ANR detection would fire on every launch.
            options.isAnrEnabled = false
            options.maxBreadcrumbs = 50
            appDirs = listOf(app.applicationInfo.dataDir, "/data/data/${app.packageName}")
            options.beforeBreadcrumb = SentryOptions.BeforeBreadcrumbCallback { crumb, _ ->
                crumb.message = crumb.message?.let { scrub(it) }
                crumb
            }
            options.beforeSend = SentryOptions.BeforeSendCallback { event, _ ->
                event.message?.let { it.formatted = it.formatted?.let { text -> scrub(text) } }
                event.exceptions?.forEach { it.value = it.value?.let { text -> scrub(text) } }
                event
            }
        }
        Sentry.configureScope { it.setTag("process", processName(app)) }
        Log.i(TAG, "crash reporting enabled")
    }

    private fun processName(app: Application): String = runCatching { Application.getProcessName() }.getOrNull()
        ?.substringAfter(':', "main") ?: "main"

    /** Redacts what the JVM's output is known to carry (Steam/getdown credentials and tokens, account email, container path). */
    private fun scrub(text: String): String = LogScrubber.scrub(text, appDirs)

    /** The private data dir in both spellings, set in [start]; shown as `<app>` in reports. */
    @Volatile private var appDirs: List<String> = emptyList()
}
