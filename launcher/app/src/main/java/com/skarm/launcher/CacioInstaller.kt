package com.skarm.launcher

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Stages caciocavallo (cacio-shared + cacio-tta), a non-X11 AWT toolkit so cursors, dialogs and clipboard work without a
 * display. The jars go on the JVM's bootclasspath and cacio-tta is also the -javaagent (see sklauncher.c). Built by
 * scripts/build-cacio.sh; re-staged whenever the APK changed.
 */
object CacioInstaller {

    private const val TAG = "CacioInstaller"
    private const val DIR_NAME = "cacio"
    private val JARS = listOf("cacio-shared.jar", "cacio-tta.jar")

    fun homeDir(context: Context): File = File(context.filesDir, DIR_NAME)
    fun sharedJar(context: Context): File = File(homeDir(context), "cacio-shared.jar")
    fun ttaJar(context: Context): File = File(homeDir(context), "cacio-tta.jar")

    /** Stages the cacio jars from assets, unless they already came from this APK, and returns the install dir. */
    fun stage(context: Context): File {
        val home = homeDir(context)
        home.mkdirs()
        if (SkInstaller.stagedFromThisApk(context, DIR_NAME, JARS.map { File(home, it) })) return home
        for (name in JARS) {
            val target = File(home, name)
            context.assets.open("$DIR_NAME/$name").use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            }
            target.setReadable(true, false)
        }
        SkInstaller.markStagedFromThisApk(context, DIR_NAME)
        Log.i(TAG, "Staged cacio jars at $home (${JARS.joinToString()})")
        return home
    }
}
