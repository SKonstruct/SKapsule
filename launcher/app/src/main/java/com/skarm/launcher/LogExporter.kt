package com.skarm.launcher

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * An app can read its own UID's logcat (since API 16): [capture] runs `logcat -d` and gets the launcher, the :game JVM and
 * SK, including stdout/stderr that sklauncher.c funnels in as sk-stdout/sk-stderr. The dump is shared via [share].
 */
object LogExporter {

    private const val TAG = "LogExporter"
    private const val LOG_SUBDIR = "logs"
    private const val MANUAL_PREFIX = "log"
    private const val CRASH_PREFIX = "crash"
    private const val KEEP_FILES = 8 // prune older dumps beyond this
    private const val LAUNCH_MARKER = ".launch_attempted"

    private val authority = { ctx: Context -> "${ctx.packageName}.fileprovider" }

    private fun logDir(context: Context): File = File(context.cacheDir, LOG_SUBDIR).apply { mkdirs() }

    private fun timestamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    /** [prefix] distinguishes manual exports from auto-saved crashes. */
    fun capture(context: Context, prefix: String = MANUAL_PREFIX): File? = try {
        val out = File(logDir(context), "$prefix-${timestamp()}.txt")
        // -d dumps and exits; -v threadtime adds timestamp and pid/tid. Our own UID only: no permission needed.
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime")
            .redirectErrorStream(true)
            .start()
        out.outputStream().use { sink -> process.inputStream.copyTo(sink) }
        process.waitFor()
        runCatching { appendDiagnostics(context, out) }
            .onFailure { Log.w(TAG, "could not append diagnostics", it) }
        val scrubbed = runCatching {
            val dirs = listOf(context.applicationInfo.dataDir, "/data/data/${context.packageName}")
            val tmp = File(out.parentFile, out.name + ".tmp")
            try {
                out.bufferedReader().use { r ->
                    tmp.bufferedWriter().use { w ->
                        r.forEachLine { w.write(LogScrubber.scrub(it, dirs)); w.write("\n") }
                    }
                }
                check(tmp.renameTo(out)) { "rename failed" }
            } finally {
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "could not scrub the log", it) }.isSuccess
        prune(context)
        // Never hand out a log that may still hold tokens, emails or passwords: an unscrubbed one is dropped.
        if (scrubbed && out.length() > 0L) {
            out
        } else {
            out.delete()
            null
        }
    } catch (t: Throwable) {
        Log.e(TAG, "logcat capture failed", t)
        null
    }

    fun diagDir(context: Context): File = File(context.filesDir, "diag").apply { mkdirs() }

    fun logMemory(context: Context, event: String = "") {
        runCatching {
            val status = File("/proc/self/status").readLines()
            fun field(key: String) = status.firstOrNull { it.startsWith("$key:") }
                ?.substringAfter(':')?.trim() ?: "?"
            val mi = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mi)
            // PSS by owner (KB) tells a Java-heap problem from a native (malloc) or graphics (GL driver, textures) one.
            val stats = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.memoryStats
            fun pss(key: String) = stats[key] ?: "?"
            val split = "java=${pss("summary.java-heap")} native=${pss("summary.native-heap")} " +
                "gfx=${pss("summary.graphics")} code=${pss("summary.code")} " +
                "other=${pss("summary.private-other")}"
            val line = "${timestamp()} rss=${field("VmRSS")} swap=${field("VmSwap")} " +
                "threads=${field("Threads")} avail=${mi.availMem shr 20}MB " +
                "lowMemory=${mi.lowMemory} pss[$split] $event".trimEnd()
            Log.i(TAG, "mem $line")
            val file = File(diagDir(context), "mem.log")
            if (file.length() > 256 * 1024) file.delete()
            file.appendText(line + "\n")
        }
    }

    private fun tail(file: File, maxBytes: Long): String = RandomAccessFile(file, "r").use { f ->
        val start = (f.length() - maxBytes).coerceAtLeast(0L)
        f.seek(start)
        ByteArray((f.length() - start).toInt()).also { f.readFully(it) }.toString(Charsets.UTF_8)
    }

    private fun appendDiagnostics(context: Context, out: File) {
        out.appendText("\n\n===== device & input =====\n")
        runCatching { out.appendText(deviceSummary(context)) }
            .onFailure { out.appendText("(could not read: ${it.javaClass.simpleName})\n") }
        out.appendText("\n===== process exit reasons =====\n")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val reasons = context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(null, 0, 8).orEmpty()
            for (r in reasons) {
                out.appendText(
                    "${Date(r.timestamp)} process=${r.processName} reason=${exitReasonName(r.reason)} " +
                        "status=${r.status} importance=${r.importance} rss=${r.rss}KB " +
                        "desc=${r.description}\n",
                )
            }
            if (reasons.isEmpty()) out.appendText("(none recorded)\n")
        } else {
            out.appendText("(needs Android 11)\n")
        }
        val dir = diagDir(context)
        val parts = buildList {
            add("game-stdio.old.log" to 256L)
            add("game-stdio.log" to 256L)
            add("gc.log" to 64L)
            add("gc.log.0" to 64L)
            add("gc.log.1" to 64L)
            add("mem.log" to 32L)
            val reports = dir.listFiles { f -> f.name.startsWith("hs_err_pid") }
                ?.sortedByDescending { it.lastModified() }.orEmpty()
            reports.drop(3).forEach { it.delete() }
            reports.take(2).forEach { add(it.name to 128L) }
        }
        for ((name, kb) in parts) {
            val f = File(dir, name)
            if (f.isFile && f.length() > 0) {
                out.appendText("\n===== $name (last ${kb}KB) =====\n" + tail(f, kb * 1024) + "\n")
            }
        }
    }

    /** What decides whether input reaches the game, else "the character will not move" reports cannot be told apart. */
    private fun deviceSummary(context: Context): String = buildString {
        val prefs = context.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
        val metrics = context.resources.displayMetrics
        appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        appendLine("display: ${metrics.widthPixels}x${metrics.heightPixels} @ ${metrics.densityDpi}dpi")
        appendLine("login mode: ${prefs.getString("login_mode", "Web")}, avoid screen edges: ${GfxSettings.avoidEdges(context)}")
        val layout = com.skarm.launcher.touch.TouchControlManager.loadLayout(context)
        appendLine(
            "touch controls: enabled=${layout.controlsEnabled} opacity=${layout.globalOpacity} " +
                "renderScale=${layout.renderScale} nodes=${layout.nodes.size}",
        )
        val ids = InputDevice.getDeviceIds()
        appendLine("input devices (${ids.size}):")
        for (id in ids) {
            val d = InputDevice.getDevice(id) ?: continue
            if (d.isVirtual) continue
            appendLine("  ${d.name}: sources=0x${Integer.toHexString(d.sources)} external=${deviceIsExternal(d)}")
        }
    }

    private fun deviceIsExternal(d: InputDevice): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && d.isExternal

    private fun exitReasonName(reason: Int): String = when (reason) {
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        else -> "UNKNOWN($reason)"
    }

    fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, authority(context), file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.share_logs_subject))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(send, context.getString(R.string.share_logs_chooser))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    fun captureAndShare(context: Context) {
        Thread({
            val file = capture(context)
            Handler(Looper.getMainLooper()).post {
                if (file == null) {
                    Toast.makeText(context, R.string.share_logs_empty, Toast.LENGTH_SHORT).show()
                } else {
                    share(context, file)
                }
            }
        }, "log-export").start()
    }

    /** A marker file is the reliable cross-process channel (multi-process SharedPreferences is unreliable). */
    fun markLaunchAttempted(context: Context) {
        runCatching { File(context.filesDir, LAUNCH_MARKER).createNewFile() }
    }

    fun wasLaunchAttempted(context: Context): Boolean = File(context.filesDir, LAUNCH_MARKER).exists()

    fun captureCrash(context: Context): File? = capture(context, CRASH_PREFIX)

    fun latestCrash(context: Context): File? = logDir(context).listFiles { f -> f.name.startsWith("$CRASH_PREFIX-") }
        ?.maxByOrNull { it.lastModified() }

    /** Else the dialog came back on every cold start until eight newer logs pushed the dump out. */
    fun unseenCrash(context: Context): File? = latestCrash(context)?.takeIf {
        it.lastModified() > context.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE)
            .getLong("crash_seen", 0L)
    }

    fun markCrashSeen(context: Context, crash: File) {
        context.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE).edit()
            .putLong("crash_seen", crash.lastModified()).apply()
    }

    private fun prune(context: Context) {
        logDir(context).listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.drop(KEEP_FILES)
            ?.forEach { it.delete() }
    }
}
