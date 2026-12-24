package com.skarm.launcher

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import java.util.concurrent.TimeUnit

/**
 * Seasonal looks that follow the game's own events. A theme is on only while its event is running (the window comes from
 * the news feed and is kept in the prefs, so every screen knows without fetching) and only if the player has not turned
 * event effects off.
 */
object EventTheme {

    /** [boot] is the game's own loading picture shown while the game starts; [music] its own track for the event; [snowCap] lays a white line of settled snow on each card's top edge. */
    enum class Kind(val keyword: String, @DrawableRes val boot: Int, @RawRes val music: Int, val snowCap: Boolean = false) {
        WINTERFEST("winterfest", R.drawable.boot_bg_winterfest, R.raw.event_music_winterfest, snowCap = true),
    }

    private const val PREFS_NAME = "launcher_prefs"
    private const val KEY_KIND = "event_theme_kind"
    private const val KEY_START = "event_theme_start"
    private const val KEY_END = "event_theme_end"
    private const val KEY_ENABLED = "event_effects"
    private val UNKNOWN_END_MS = TimeUnit.DAYS.toMillis(1)

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    /** A feed that listed events replaces the stored window; an empty one (offline, host down) keeps the last known. */
    fun update(context: Context, events: List<NewsFeed.Event>, now: Long = System.currentTimeMillis()) {
        if (events.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        val match = Kind.entries.firstNotNullOfOrNull { kind ->
            events.firstOrNull { it.title.contains(kind.keyword, ignoreCase = true) && (it.endsAt == 0L || it.endsAt > now) }
                ?.let { kind to it }
        }
        if (match == null) {
            prefs.remove(KEY_KIND).remove(KEY_START).remove(KEY_END)
        } else {
            val (kind, event) = match
            prefs.putString(KEY_KIND, kind.name)
                .putLong(KEY_START, event.startsAt)
                .putLong(KEY_END, if (event.endsAt == 0L) now + UNKNOWN_END_MS else event.endsAt)
        }
        prefs.apply()
    }

    /** The running theme, or null when none is or the player turned them off. */
    fun active(context: Context, now: Long = System.currentTimeMillis()): Kind? {
        if (!enabled(context)) return null
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val kind = prefs.getString(KEY_KIND, null)?.let { name -> Kind.entries.firstOrNull { it.name == name } } ?: return null
        return if (now >= prefs.getLong(KEY_START, 0L) && now < prefs.getLong(KEY_END, 0L)) kind else null
    }
}
