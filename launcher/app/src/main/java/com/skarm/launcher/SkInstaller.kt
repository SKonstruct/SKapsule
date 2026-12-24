package com.skarm.launcher

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

/** Bootstraps the Spiral Knights getdown layout under filesDir/sk/. */
object SkInstaller {

    private const val TAG = "SkInstaller"
    private const val DIR_NAME = "sk"
    const val REBUILDING_MARKER = ".rsrc_rebuilding"
    private const val MANIFEST_MAX_BYTES = 64 * 1024
    private const val GETDOWN_PRO_ASSET = "sk/getdown-pro.jar"
    private const val SK_BOOTSTRAP_ASSET = "sk/sk-bootstrap.jar"
    private const val MANIFEST_URL = "https://gamemedia2.spiralknights.com/spiral/latest/getdown.txt"

    fun homeDir(context: Context): File = File(context.filesDir, DIR_NAME)
    fun codeDir(context: Context): File = File(homeDir(context), "code")
    fun tmpDir(context: Context): File = File(homeDir(context), "tmp")
    fun getdownJar(context: Context): File = File(codeDir(context), "getdown-pro.jar")
    fun bootstrapJar(context: Context): File = File(codeDir(context), "sk-bootstrap.jar")
    fun manifest(context: Context): File = File(homeDir(context), "getdown.txt")

    fun bootstrapClasspath(context: Context): String = listOf(
        bootstrapJar(context).absolutePath,
        getdownJar(context).absolutePath,
    ).joinToString(":")

    fun isBootstrapped(context: Context): Boolean = isUsableJar(getdownJar(context)) && isUsableJar(bootstrapJar(context)) && !needsManifest(context)

    /** No digests means no install finished, and an old manifest may name a version the server has dropped. */
    private fun needsManifest(context: Context): Boolean = !manifest(context).isFile || !File(homeDir(context), "digest2.txt").isFile

    /** A copy killed halfway still passes isFile(), and the JVM then skips a jar it cannot open without saying so. */
    fun isUsableJar(jar: File): Boolean = jar.isFile && jar.length() > 0 &&
        runCatching { ZipFile(jar).use { it.size() > 0 } }.getOrDefault(false)

    fun unusableJars(classpath: String): List<File> = classpath.split(":").filter { it.isNotEmpty() }.map(::File).filterNot(::isUsableJar)

    /** Temp file, so a kill mid-copy never leaves a truncated file under the final name. */
    private fun stageAsset(context: Context, asset: String, dest: File) {
        val tmp = File(dest.path + ".part")
        context.assets.open(asset).use { input ->
            tmp.outputStream().use { out ->
                input.copyTo(out)
                out.fd.sync()
            }
        }
        if (!tmp.renameTo(dest)) {
            dest.delete()
            check(tmp.renameTo(dest)) { "could not stage ${dest.name}" }
        }
    }

    /**
     * Getdown calls a resource valid when the file and its `.jarv` marker exist and never re-hashes, so a jar our mod path
     * rewrote into something zip cannot read would stay broken (the game dies in its config code). The entry checked is the
     * first one SK's ConfigManager asks for. Refetching replaces the jar, so baked-in locale mods need re-applying.
     */
    fun repairGameJars(context: Context) {
        repairJar(File(codeDir(context), "projectx-config.jar"), "rsrc/config/manager.properties")
        // A truncated config.jar (a mod apply cut short) would otherwise fail every launch at the connection edit.
        repairJar(File(codeDir(context), "config.jar"), "deployment.properties")
    }

    private fun repairJar(jar: File, entry: String) {
        if (!jar.isFile) return
        val ok = runCatching { ZipFile(jar).use { it.getEntry(entry) != null } }.getOrDefault(false)
        if (ok) return
        Log.w(TAG, "${jar.name} yields no $entry; refetching (mods in it need re-applying)")
        dropGetdownResource(jar)
    }

    /**
     * Getdown unpacks "uresource" entries once and never looks again, while mod apply/remove rebuilds the tree by hand, so
     * an interrupted run leaves jars and markers with nothing extracted. Only the markers go: the jars still match the
     * digest, so nothing is downloaded, but the unpack re-runs.
     */
    fun repairUnpackedResources(context: Context) {
        val rsrc = File(homeDir(context), "rsrc")
        val interrupted = File(homeDir(context), REBUILDING_MARKER).delete()
        // A missing canary alone is not enough: if the game moves it, every launch would re-unpack over the user's mods.
        if (!interrupted) {
            if (File(rsrc, "ui/hud/default/chatoverlay.dat").exists()) return
            if (File(rsrc, "ui").list()?.isNotEmpty() == true) return
        }
        var dropped = 0
        rsrc.listFiles { f -> f.name.endsWith(".jarv") }?.forEach { if (it.delete()) dropped++ }
        // crucible.jar is a uresource too, beside rsrc rather than inside it.
        if (File(homeDir(context), "crucible.jarv").delete()) dropped++
        if (dropped > 0) Log.w(TAG, "rsrc bundles are not unpacked; cleared $dropped marker(s) to force it")
    }

    private fun dropGetdownResource(file: File) {
        file.delete()
        File(file.path + "v").delete()
    }

    fun stageGetdownJar(context: Context) {
        codeDir(context).mkdirs()
        stageAsset(context, GETDOWN_PRO_ASSET, getdownJar(context))
        Log.i(TAG, "Staged getdown-pro.jar (${getdownJar(context).length()} bytes)")
    }

    /**
     * The stamp is the APK's last update time (it moves with every install, a dev reinstall included), kept in filesDir
     * outside the folders getdown manages.
     */
    internal fun stagedFromThisApk(context: Context, key: String, jars: List<File>): Boolean {
        val current = runCatching {
            File(context.filesDir, ".staged-$key").readText() == apkStamp(context)
        }.getOrDefault(false)
        return current && jars.all(::isUsableJar)
    }

    internal fun markStagedFromThisApk(context: Context, key: String) {
        runCatching { File(context.filesDir, ".staged-$key").writeText(apkStamp(context)) }
    }

    private fun apkStamp(context: Context): String = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()

    fun stageBundledJars(context: Context) {
        val jars = listOf(bootstrapJar(context), getdownJar(context))
        if (stagedFromThisApk(context, "sk", jars)) return
        stageBootstrapJar(context)
        stageGetdownJar(context)
        markStagedFromThisApk(context, "sk")
    }

    /** An app update must replace it. */
    fun stageBootstrapJar(context: Context) {
        codeDir(context).mkdirs()
        stageAsset(context, SK_BOOTSTRAP_ASSET, bootstrapJar(context))
        Log.i(TAG, "Staged sk-bootstrap.jar (${bootstrapJar(context).length()} bytes)")
    }

    fun bootstrap(context: Context, onProgress: (String) -> Unit = {}) {
        codeDir(context).mkdirs()
        tmpDir(context).mkdirs() // java.io.tmpdir target for the FCL JVM

        if (!isUsableJar(getdownJar(context))) {
            onProgress("Staging getdown-pro.jar…")
            stageGetdownJar(context)
        }

        onProgress("Staging sk-bootstrap.jar…")
        stageBootstrapJar(context)

        if (needsManifest(context)) {
            onProgress("Fetching SK manifest…")
            try {
                downloadManifest(context)
            } catch (e: Exception) {
                if (!manifest(context).isFile) throw e
                Log.w(TAG, "Keeping the stored manifest", e)
            }
        }
    }

    private fun downloadManifest(context: Context) {
        val url = URL(MANIFEST_URL)
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        try {
            conn.connect()
            if (conn.responseCode !in 200..299) {
                error("manifest fetch failed: HTTP ${conn.responseCode}")
            }
            // Size-capped, checked to be a manifest at all (a captive portal's page would pass isFile() forever), published by rename.
            // readNBytes is API 33; this ships to 26.
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (out.size() <= MANIFEST_MAX_BYTES) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            check(bytes.size <= MANIFEST_MAX_BYTES) { "manifest is implausibly large" }
            check(Regex("(?m)^\\s*appbase\\s*=").containsMatchIn(bytes.toString(Charsets.UTF_8))) {
                "response is not a getdown manifest"
            }
            val tmp = File(manifest(context).path + ".part")
            tmp.writeBytes(bytes)
            check(tmp.renameTo(manifest(context))) { "could not store the manifest" }
            Log.i(TAG, "Fetched getdown.txt (${bytes.size} bytes) from $MANIFEST_URL")
        } finally {
            conn.disconnect()
        }
    }
}
