package com.skarm.launcher

import android.util.Log
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** The listing was refused (403 or 429): the unauthenticated API allows 60 requests an hour per address. Not a defect, not the network. */
class GithubLimitedException(code: Int) : UserActionException("GitHub is limiting requests from this connection (HTTP $code). Try again in an hour.")

object ModsDownloader {
    private const val TAG = "ModsDownloader"
    private const val GITHUB_API_URL = "https://api.github.com/repos/SirDank/Spiral-Knights-Modpack/contents/mods"

    private const val SYNCED_MANIFEST = ".modpack-synced"

    /** One path component, no traversal: the listing is remote data. */
    internal fun isSafeModName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name && '\u0000' !in name

    /** The contents API serves files from raw.githubusercontent.com; anything else is not believed. */
    internal fun isTrustedDownloadUrl(url: String): Boolean {
        val uri = try { java.net.URI(url) } catch (e: Exception) { return false }
        return uri.scheme == "https" && uri.host == "raw.githubusercontent.com"
    }

    data class SyncStats(
        var downloaded: Int = 0,
        var skipped: Int = 0,
        var deleted: Int = 0,
        /** File name and why it could not be brought up to date; the others still were. */
        val failed: MutableList<Pair<String, String>> = mutableListOf(),
        /** Stopped on request: files after the stop were not looked at and nothing was deleted. */
        var cancelled: Boolean = false,
    )

    data class ModFile(
        val name: String,
        val downloadUrl: String,
        val sha: String,
        val size: Long = -1,
    )

    enum class PackState { NOT_INSTALLED, UPDATE, CURRENT }

    data class PackStatus(val state: PackState, val toDownload: Int, val toDelete: Int)

    @Volatile
    var lastStatus: PackStatus? = null

    /**
     * As SKradle decides: the modpack is installed when any of its files is here; a file to fetch or drop means an update,
     * none means current. Only names an earlier sync wrote are dropped (the folder also holds the player's own mods).
     */
    internal fun packStatus(
        remote: List<ModFile>,
        previouslySynced: Set<String>,
        exists: (String) -> Boolean,
        isCurrent: (ModFile) -> Boolean,
    ): PackStatus {
        val remoteNames = remote.mapTo(HashSet()) { it.name }
        val toDownload = remote.count { !isCurrent(it) }
        val toDelete = previouslySynced.count { isSafeModName(it) && it !in remoteNames && exists(it) }
        val installed = remote.any { exists(it.name) } || previouslySynced.any { exists(it) }
        val state = when {
            installed && toDownload + toDelete > 0 -> PackState.UPDATE
            !installed && toDownload > 0 -> PackState.NOT_INSTALLED
            else -> PackState.CURRENT
        }
        return PackStatus(state, toDownload, toDelete)
    }

    /** A file whose size differs is out of date without being read; only the others are hashed. */
    suspend fun checkStatus(modsDir: File): PackStatus = withContext(Dispatchers.IO) {
        val remote = fetchRemoteModsList()
        if (remote.isEmpty()) throw IOException("No mods found in the remote repository.")
        val synced = ModsState.syncedFiles(modsDir)
        val status = packStatus(
            remote,
            synced,
            exists = { File(modsDir, it).isFile },
            isCurrent = { mod ->
                val file = File(modsDir, mod.name)
                file.isFile && mod.sha.isNotEmpty() && (mod.size < 0 || file.length() == mod.size) &&
                    runCatching { calculateGitBlobSha(file) == mod.sha }.getOrDefault(false)
            },
        )
        lastStatus = status
        ModsState.rememberPackFiles(modsDir, remote.map { it.name }.filter { isSafeModName(it) })
        status
    }

    /**
     * As SKradle's `sync_cancellable`. A mod is claimed (listed in the manifest, so a later sync may delete it) only when this
     * sync wrote it or an earlier one had; a file that merely matched the pack stays the player's. One failing file is
     * reported and does not stop the others. [cancel] is asked before each file: the download running then completes,
     * nothing is deleted and earlier claims are kept.
     */
    suspend fun sync(
        modsDir: File,
        onProgress: (status: String, current: Int, total: Int) -> Unit,
        cancel: () -> Boolean = { false },
    ): SyncStats = withContext(Dispatchers.IO) {
        val stats = SyncStats()

        if (!modsDir.exists() && !modsDir.mkdirs()) {
            throw IOException("Failed to create mods directory: ${modsDir.absolutePath}")
        }

        onProgress("Fetching mods list from GitHub…", 0, 0)
        val remoteMods = fetchRemoteModsList()
        if (remoteMods.isEmpty()) {
            throw IOException("No mods found in the remote repository.")
        }

        val remoteNames = remoteMods.mapTo(HashSet()) { it.name }
        val manifest = File(modsDir, SYNCED_MANIFEST)
        val previouslySynced = ModsState.syncedFiles(modsDir)
        val owned = java.util.TreeSet<String>()

        val total = remoteMods.size
        for ((index, mod) in remoteMods.withIndex()) {
            if (cancel()) {
                stats.cancelled = true
                break
            }
            val current = index + 1
            val destFile = File(modsDir, mod.name)
            onProgress("[$current/$total] ${mod.name}", current, total)
            try {
                if (destFile.isFile && mod.sha.isNotEmpty() && runCatching { calculateGitBlobSha(destFile) == mod.sha }.getOrDefault(false)) {
                    stats.skipped++
                    if (mod.name in previouslySynced) owned += mod.name
                } else {
                    downloadFile(mod.downloadUrl, destFile, mod.sha)
                    stats.downloaded++
                    owned += mod.name
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "Could not bring ${mod.name} up to date", e)
                stats.failed += mod.name to (e.message ?: e.javaClass.simpleName)
                if (mod.name in previouslySynced && destFile.exists()) owned += mod.name
            }
        }

        if (stats.cancelled) {
            owned += previouslySynced
        } else {
            // Only what an earlier sync wrote and the pack has dropped: the player keeps their own mods in this folder too.
            previouslySynced.forEach { name ->
                if (name !in remoteNames) {
                    val file = File(modsDir, name)
                    if (file.isFile) {
                        Log.i(TAG, "Deleting removed mod: $name")
                        if (file.delete()) stats.deleted++ else owned += name
                    }
                }
            }
        }
        runCatching { if (owned.isEmpty()) manifest.delete() else manifest.writeText(owned.joinToString("\n") + "\n") }
            .onFailure { Log.w(TAG, "could not record the synced mods", it) }
        if (!stats.cancelled && stats.failed.isEmpty()) lastStatus = PackStatus(PackState.CURRENT, 0, 0)
        stats
    }

    private fun fetchRemoteModsList(): List<ModFile> {
        val url = URL(GITHUB_API_URL)
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.setRequestProperty("User-Agent", "SKapsule-Launcher")

        try {
            conn.connect()
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                // GitHub limits unauthenticated requests per address: the user's network, not a defect.
                if (conn.responseCode == 403 || conn.responseCode == 429) throw GithubLimitedException(conn.responseCode)
                throw IOException("GitHub API returned HTTP ${conn.responseCode}")
            }
            val mods = mutableListOf<ModFile>()
            JsonReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                reader.beginArray()
                while (reader.hasNext()) {
                    reader.beginObject()
                    var type = ""
                    var name = ""
                    var downloadUrl = ""
                    var sha = ""
                    var size = -1L
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull()
                            continue
                        }
                        when (key) {
                            "type" -> type = reader.nextString()
                            "name" -> name = reader.nextString()
                            "download_url" -> downloadUrl = reader.nextString()
                            "sha" -> sha = reader.nextString()
                            "size" -> size = if (reader.peek() == JsonToken.NUMBER) reader.nextLong() else { reader.skipValue(); -1L }
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                    if (type != "file") continue
                    if (!isSafeModName(name) || !isTrustedDownloadUrl(downloadUrl)) {
                        Log.w(TAG, "Ignoring listing entry with an unexpected name or URL: $name")
                        continue
                    }
                    mods.add(ModFile(name, downloadUrl, sha, size))
                }
                reader.endArray()
            }
            return mods
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadFile(urlString: String, destFile: File, expectedSha: String) {
        val url = URL(urlString)
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000

        try {
            conn.connect()
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Server returned HTTP ${conn.responseCode} for $urlString")
            }
            destFile.parentFile?.mkdirs()
            // Temp file then rename: an interrupted download must not leave a truncated jar in mods/.
            val tmp = File(destFile.absolutePath + ".part")
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            // Verified against the listing's git blob hash: a captive portal's page or truncated transfer must not become a mod.
            if (expectedSha.isNotEmpty() && calculateGitBlobSha(tmp) != expectedSha) {
                tmp.delete()
                throw IOException("${destFile.name} did not match its published hash")
            }
            destFile.delete()
            if (!tmp.renameTo(destFile)) {
                tmp.delete()
                throw IOException("Failed to move downloaded file into ${destFile.name}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun calculateGitBlobSha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val size = file.length()
        val header = "blob $size\u0000"
        digest.update(header.toByteArray(Charsets.UTF_8))
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (input.read(buffer).also { read = it } >= 0) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
