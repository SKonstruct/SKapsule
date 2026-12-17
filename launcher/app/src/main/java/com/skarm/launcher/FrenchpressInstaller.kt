package com.skarm.launcher

import android.content.Context
import android.util.Log
import java.io.File

/**
 * The jar goes before projectx-pcode.jar on SK's classloader (SkBootstrap, -Dfrenchpress.jar) so its froth classes shadow
 * the bundled ones. Steam mode only: Web runs without it, since its stored token would override an explicit Play(Web).
 * Built by scripts/build-frenchpress-android.sh; re-staged whenever the APK changed, so a rebuilt jar propagates.
 */
object FrenchpressInstaller {

    private const val TAG = "FrenchpressInstaller"
    private const val DIR_NAME = "frenchpress"
    private const val JAR_NAME = "frenchpress.jar"

    fun homeDir(context: Context): File = File(context.filesDir, DIR_NAME)
    fun jar(context: Context): File = File(homeDir(context), JAR_NAME)

    /** FileCredentialStore's file, under the JVM's user.home, outside the getdown sk/ tree so updates cannot wipe it; its presence says whether a first sign-in is needed. */
    fun credFile(context: Context): File = File(context.filesDir, "home/$DIR_NAME/steam.creds")

    /** The token, its half-written copy and the AES key that seals it (frenchpress's own prefs node), so signing out leaves nothing usable. */
    fun clearLogin(context: Context) {
        val cred = credFile(context)
        File(cred.path + ".tmp").delete()
        cred.delete()
        File(context.filesDir, "home/.userPrefs/.java/.userPrefs/co/frenchpress").deleteRecursively()
    }

    /** Stages frenchpress.jar from assets, unless it already came from this APK, and returns the install dir. */
    fun stage(context: Context): File {
        val home = homeDir(context)
        home.mkdirs()
        val target = jar(context)
        if (SkInstaller.stagedFromThisApk(context, DIR_NAME, listOf(target))) return home
        context.assets.open("$DIR_NAME/$JAR_NAME").use { input ->
            target.outputStream().use { out -> input.copyTo(out) }
        }
        target.setReadable(true, false)
        SkInstaller.markStagedFromThisApk(context, DIR_NAME)
        Log.i(TAG, "Staged frenchpress jar at $target")
        return home
    }
}
