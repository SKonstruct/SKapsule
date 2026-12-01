package com.skarm.launcher

import android.app.Application
import android.util.Log

/** Runs in every process, so the crash handler covers the launcher and the :game host; a dump is offered on next start. */
class SkApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // An Activity-independent Context so the keep-alive can start SteamAuthService as the Activity surface tears down.
        NativeBridge.attachContext(this)
        // Before installCrashHandler(): Sentry's handler becomes `previous`, so the chain is ours (dump), Sentry, platform default.
        CrashReporting.init(this)
        installCrashHandler()
    }

    /** Then the platform's default handling runs (Android shows the crash and tears the process down). */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            Log.e(TAG, "Uncaught exception on ${thread.name}", error)
            try {
                val dump = LogExporter.captureCrash(this)
                // Attach first: Sentry's handler sends the event with whatever is on the scope then.
                if (dump != null) CrashReporting.attachCrashLog(dump)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to generate crash log", t)
            }
            previous?.uncaughtException(thread, error) ?: run {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    private companion object {
        const val TAG = "SkApplication"
    }
}
