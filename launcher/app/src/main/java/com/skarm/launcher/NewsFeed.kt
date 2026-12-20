package com.skarm.launcher

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The home-screen announcement from KnightLauncher's "Flamingo" feed (the desktop launcher's, so both show the same
 * thing). The service is plain HTTP on port 6060, so everything it hands us is hostile: image and link are dropped unless
 * HTTPS, and the download is size-capped.
 */
object NewsFeed {

    private const val TAG = "NewsFeed"

    // The service answers 500 unless the User-Agent is KnightLauncher's and the id is a name-based (v3) UUID. Like
    // KnightLauncher's, the id is made once per install; it is random, not derived from the device or the player.
    private const val STATUS_URL = "http://flamingo.knightlauncher.com:6060/status/"
    internal const val URL_BASE = "http://flamingo.knightlauncher.com:6060/server-list/?machineId="
    private const val KEY_MACHINE_ID = "machine_id"
    internal const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 6.1; WOW64) AppleWebKit/537.11 (KHTML, like Gecko) Chrome/23.0.1271.95 Safari/537.11"

    private const val PREFS_NAME = "launcher_prefs"
    private const val KEY_CACHE = "news_cache_json"
    private const val KEY_CACHE_TIME = "news_cache_time"
    private val CACHE_TTL_MS = TimeUnit.HOURS.toMillis(6)

    private val IMAGE_MAX_AGE_MS = TimeUnit.DAYS.toMillis(30)
    private const val MAX_IMAGE_BYTES = 1024 * 1024
    private const val MAX_FEED_BYTES = 256 * 1024
    private const val MAX_IMAGE_SIDE = 4096
    private const val MAX_IMAGE_PIXELS = 8_000_000L

    const val ROTATE_INTERVAL_MS = 8_000L

    private val ENDING_SOON_MS = TimeUnit.DAYS.toMillis(2)

    /** [imageUrl] and [link] are null when absent or not HTTPS. */
    data class Event(
        val title: String,
        val body: String,
        val imageUrl: String?,
        val link: String?,
        val startsAt: Long,
        val endsAt: Long,
    ) {
        fun isEndingSoon(now: Long = System.currentTimeMillis()): Boolean = endsAt != 0L && startsAt <= now && now < endsAt && endsAt - now < ENDING_SOON_MS
    }

    suspend fun fetch(context: Context): List<Event> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY_CACHE, null)?.takeIf { isFeed(it) }
        val age = System.currentTimeMillis() - prefs.getLong(KEY_CACHE_TIME, 0L)

        val body = if (cached != null && age in 0 until CACHE_TTL_MS) {
            cached
        } else {
            val raw = runCatching { request(machineId(prefs)) }.getOrElse {
                Log.w(TAG, "news fetch failed", it); null
            }
            // The service answers 200 with `500` when it refuses a request.
            if (raw != null && !isFeed(raw)) {
                Log.w(TAG, "not a feed: ${raw.length} chars, starts \"${raw.take(40).filter { !it.isISOControl() }}\"")
            }
            val fetched = raw?.takeIf { isFeed(it) }
            if (fetched != null) {
                prefs.edit()
                    .putString(KEY_CACHE, fetched)
                    .putLong(KEY_CACHE_TIME, System.currentTimeMillis())
                    .apply()
            }
            // A stale cache still beats an empty home screen when the host is down.
            fetched ?: cached
        } ?: return@withContext emptyList()

        runCatching { parse(body) }.getOrElse { Log.w(TAG, "malformed news payload", it); emptyList() }
    }

    /** The service can answer 200 with an error body (`500`); parse first so it never replaces a good cache. */
    internal fun isFeed(payload: String): Boolean =
        runCatching { JSONObject(stripTrailingCommas(payload)).has("serverlist") }.getOrDefault(false)

    internal fun machineId(prefs: SharedPreferences): String {
        prefs.getString(KEY_MACHINE_ID, null)?.takeIf { isMachineId(it) }?.let { return it }
        val id = UUID.nameUUIDFromBytes(ByteArray(16).also { SecureRandom().nextBytes(it) }).toString()
        prefs.edit().putString(KEY_MACHINE_ID, id).apply()
        return id
    }

    internal fun isMachineId(id: String): Boolean =
        runCatching { UUID.fromString(id).let { it.version() == 3 && it.toString() == id.lowercase() } }.getOrDefault(false)

    /** The service answers the feed with `500` until the caller's address has asked for its status, as KnightLauncher does at start. */
    private fun greet() {
        runCatching {
            val conn = (URL(STATUS_URL).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", USER_AGENT)
                connectTimeout = 10_000
                readTimeout = 10_000
            }
            try {
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun request(machineId: String): String? {
        greet()
        val conn = (URL(URL_BASE + machineId).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", USER_AGENT)
            connectTimeout = 10_000
            readTimeout = 10_000
        }
        return try {
            val code = conn.responseCode
            if (code != 200) {
                Log.w(TAG, "feed answered HTTP $code")
                null
            } else {
                conn.inputStream.use { it.readCapped(MAX_FEED_BYTES) }
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Mirrors KnightLauncher 2.8's `updateBanner`: the Official server's `events` minus ended ones (upcoming stay), and
     * `defaultEvent*` only when nothing else is left. The legacy `announce*` fields are ignored, as upstream does. `banner`
     * is `url|intensity` (we use our own scrim), `content` is `title|body`; timestamps arrive as JSON strings.
     */
    internal fun parse(payload: String, now: Long = System.currentTimeMillis()): List<Event> {
        val servers = JSONObject(stripTrailingCommas(payload)).optJSONArray("serverlist")
            ?: return emptyList()
        val all = (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
        val server = all.firstOrNull { it.optString("name") == "Official" } ?: all.firstOrNull()
            ?: return emptyList()

        val listed = server.optJSONArray("events")
        val events = (0 until (listed?.length() ?: 0))
            .mapNotNull { listed!!.optJSONObject(it) }
            .mapNotNull {
                event(
                    it.optString("banner"), it.optString("content"), it.optString("link"),
                    it.optString("startsAt"), it.optString("endsAt"),
                )
            }
            .filter { it.endsAt == 0L || it.endsAt > now }
        if (events.isNotEmpty()) return events

        return listOfNotNull(
            event(
                server.optString("defaultEventBanner"),
                server.optString("defaultEventContent"), server.optString("defaultEventLink"),
                server.optString("defaultEventStartsAt"), server.optString("defaultEventEndsAt"),
            ),
        )
    }

    /**
     * Null without a title. Image and link are kept only when HTTPS; such an event still shows, as upstream, without a
     * banner or tap target.
     */
    private fun event(banner: String, content: String, link: String, startsAt: String, endsAt: String): Event? {
        val title = content.substringBefore('|').trim()
        if (title.isEmpty() || title.equals("null", ignoreCase = true)) return null
        return Event(
            title = title,
            body = if ('|' in content) content.substringAfter('|').replace("\\n", "\n") else "",
            imageUrl = banner.substringBefore('|').takeIf { it.startsWith("https://") },
            link = link.takeIf { it.startsWith("https://") },
            startsAt = startsAt.toLongOrNull() ?: 0L,
            endsAt = endsAt.toLongOrNull() ?: 0L,
        )
    }

    /**
     * Flamingo writes a trailing comma after the last field of every event (`"endsAt":"…",}`): reference org.json accepts it,
     * Android's rejects the whole payload. Drops a comma directly before `}` or `]`, outside strings.
     */
    internal fun stripTrailingCommas(json: String): String {
        val out = StringBuilder(json.length)
        var inString = false
        var escaped = false
        for (c in json) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else if (c == '"') {
                inString = true
            } else if (c == '}' || c == ']') {
                var i = out.length - 1
                while (i >= 0 && out[i].isWhitespace()) i--
                if (i >= 0 && out[i] == ',') out.deleteCharAt(i)
            }
            out.append(c)
        }
        return out.toString()
    }

    /** Null when neither bound is set: an evergreen event has nothing to count down. */
    fun statusLabel(context: Context, startsAt: Long, endsAt: Long): String? {
        val now = System.currentTimeMillis()
        return when {
            startsAt <= 0L && endsAt <= 0L -> null
            startsAt > now -> context.getString(R.string.news_starts_in, until(context, startsAt - now))
            endsAt in 1 until now -> context.getString(R.string.news_ended)
            endsAt > 0L -> context.getString(R.string.news_ends_in, until(context, endsAt - now))
            else -> null
        }
    }

    private fun until(context: Context, remaining: Long): String {
        val hours = TimeUnit.MILLISECONDS.toHours(remaining)
        return when {
            hours >= 48 -> context.getString(R.string.news_duration_days, hours / 24)
            hours >= 1 -> context.getString(R.string.news_duration_hours, hours)
            else -> context.getString(R.string.news_duration_soon)
        }
    }

    suspend fun image(context: Context, url: String, reqWidth: Int): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "news").apply { mkdirs() }
            val file = File(dir, url.hashCode().toUInt().toString(16) + ".img")
            if (!file.exists()) {
                download(url, file)
            } else if (isStale(file.lastModified(), System.currentTimeMillis())) {
                // A picture can change behind the same address; if looking again fails, the old one stays.
                runCatching { download(url, file) }
                    .onFailure { Log.w(TAG, "banner refresh failed, keeping the cached one", it) }
            }
            decode(file, reqWidth)
        }.getOrElse { Log.w(TAG, "banner image failed", it); null }
    }

    /** A cached banner older than a month is fetched again. */
    internal fun isStale(lastModifiedMs: Long, nowMs: Long): Boolean = nowMs - lastModifiedMs > IMAGE_MAX_AGE_MS

    private fun download(url: String, dest: File) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", USER_AGENT)
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
        }
        try {
            if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
            val tmp = File(dest.absolutePath + ".part")
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        // Unauthenticated cleartext must not decide how much of the cache directory to fill.
                        if (total > MAX_IMAGE_BYTES) throw java.io.IOException("banner too large")
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                throw java.io.IOException("failed to stage banner")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun decode(file: File, reqWidth: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // A tiny file can still declare a huge canvas.
        if (bounds.outWidth > MAX_IMAGE_SIDE || bounds.outHeight > MAX_IMAGE_SIDE ||
            bounds.outWidth.toLong() * bounds.outHeight > MAX_IMAGE_PIXELS
        ) {
            return null
        }

        var sample = 1
        while (reqWidth > 0 && bounds.outWidth / sample > reqWidth * 2) sample *= 2
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }
}

/** The feeds read with this arrive over unauthenticated or third-party links, so their size is bounded. */
internal fun java.io.InputStream.readCapped(max: Int): String {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        if (out.size() + read > max) throw java.io.IOException("response over $max bytes")
        out.write(buffer, 0, read)
    }
    return out.toString("UTF-8")
}
