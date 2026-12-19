package com.skarm.launcher

import android.content.Context
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * SKradle's editors pack (Silverweave and the other Clyde tools), downloaded from its rolling `editors` release. The jar is
 * stored without the desktop LWJGL classes and natives it carries: they would shadow the Android LWJGL on the class path.
 * The release publishes that jar itself (`mobile_jar`); an older release has only the full one, which is stripped here.
 */
object EditorsPack {
    const val SILVERWEAVE = "com.lucasluqui.silverweave.SilverweaveTool"

    private const val BASE = "https://github.com/SKonstruct/SKradle/releases/download/editors/"
    private const val MANIFEST = "editors.json"
    private const val JAR = "skradle-editors.jar"

    class Manifest(val jarName: String, val jarSha256: String, val jarSize: Long, val gameCodeSha256: String)

    fun dir(context: Context): File = File(context.filesDir, "editors")
    fun jar(context: Context): File = File(dir(context), JAR)

    internal fun parseManifest(json: String): Manifest? = try {
        val root = JsonParser.parseString(json).asJsonObject
        val jar = root.getAsJsonObject("mobile_jar") ?: root.getAsJsonObject("jar")
        val name = jar.get("name").asString
        val sha = jar.get("sha256").asString.lowercase()
        if (sha.length != 64 || name.contains('/')) null
        else Manifest(name, sha, jar.get("size").asLong, root.getAsJsonObject("game").get("code_sha256").asString.lowercase())
    } catch (e: Exception) {
        null
    }

    internal fun isDesktopNative(name: String): Boolean =
        name.startsWith("org/lwjgl/") || name.startsWith("META-INF/native/") ||
            name.endsWith(".so") || name.endsWith(".dll") || name.endsWith(".dylib") || name.endsWith(".jnilib")

    /** What is stored now, or null when there is no usable pack. */
    fun installed(context: Context): Manifest? {
        if (!jar(context).isFile) return null
        val file = File(dir(context), MANIFEST)
        return if (file.isFile) parseManifest(file.readText()) else null
    }

    /** The newest published pack; a network or format problem is a [UserActionException]. */
    suspend fun fetchManifest(): Manifest = withContext(Dispatchers.IO) {
        val text = try {
            open(MANIFEST).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (e: IOException) {
            throw UserActionException("Could not reach the editors download (${e.message}).")
        }
        parseManifest(text) ?: throw UserActionException("The editors download is not in a form this app understands.")
    }

    suspend fun download(context: Context, manifest: Manifest, onProgress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        val dir = dir(context).apply { mkdirs() }
        val raw = File(dir, "$JAR.download")
        val out = File(dir, "$JAR.part")
        val ready = manifest.jarName != JAR
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val conn = try { open(manifest.jarName) } catch (e: IOException) {
                throw UserActionException("Could not reach the editors download (${e.message}).")
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: manifest.jarSize
            var done = 0L
            var shown = -1
            try {
                conn.inputStream.use { input ->
                    raw.outputStream().use { sink ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            sink.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                            if (pct != shown) { shown = pct; onProgress(pct) }
                        }
                    }
                }
            } catch (e: IOException) {
                throw UserActionException("The editors download was interrupted (${e.message}).")
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (sha != manifest.jarSha256) throw UserActionException("The editors download did not match its checksum.")
            if (ready) raw.renameTo(out) else strip(raw, out)
            jar(context).delete()
            if (!out.renameTo(jar(context))) throw IOException("Could not store the editors")
            File(dir, MANIFEST).writeText(
                """{"mobile_jar":{"name":"${manifest.jarName}","sha256":"${manifest.jarSha256}","size":${manifest.jarSize}},"game":{"code_sha256":"${manifest.gameCodeSha256}"}}""",
            )
        } finally {
            raw.delete()
            out.delete()
        }
    }

    internal fun strip(source: File, target: File) {
        ZipFile(source).use { zip ->
            ZipOutputStream(target.outputStream().buffered()).use { out ->
                for (entry in zip.entries()) {
                    if (isDesktopNative(entry.name)) continue
                    out.putNextEntry(ZipEntry(entry.name))
                    if (!entry.isDirectory) zip.getInputStream(entry).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
    }

    /** The pack is compiled against one game version; a different one may fail in odd ways. */
    suspend fun gameCodeSha256(context: Context): String? = withContext(Dispatchers.IO) {
        val file = File(context.filesDir, "sk/code/projectx-pcode.jar")
        if (!file.isFile) return@withContext null
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun open(name: String): HttpURLConnection =
        (URL(BASE + name).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            if (responseCode != 200) throw IOException("HTTP $responseCode")
        }
}
