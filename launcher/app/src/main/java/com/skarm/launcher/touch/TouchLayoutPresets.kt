package com.skarm.launcher.touch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Saved layouts by name; the built-in default ([TouchControlManager.createDefaultLayout]) is never stored or deleted.
 *
 * Apart from the live layout (`touch_controls_prefs`), so Reset and edits never touch a preset. Opened from both processes and
  * SharedPreferences is cached per process, so this is a plain file read fresh and replaced atomically. Entries are stored in the
  * export format and re-validated through [TouchLayoutShare.parse] on every read: a corrupt one is skipped, never applied.
 */
class TouchLayoutPresets(context: Context) {
    private val file = File(context.applicationContext.filesDir, FILE_NAME)

    private class State(val active: String?, val presets: List<SharedLayout>)

    private fun read(): State {
        val root = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return State(null, emptyList())
        val array = root.optJSONArray("presets") ?: JSONArray()
        val presets = (0 until array.length()).mapNotNull { i ->
            val entry = array.optJSONObject(i) ?: return@mapNotNull null
            runCatching { TouchLayoutShare.parse(entry.toString()) }.getOrNull()
        }
        return State(root.optString("active").takeIf { it.isNotEmpty() }, presets)
    }

    private fun write(state: State) {
        val root = JSONObject().apply {
            state.active?.let { put("active", it) }
            put("presets", JSONArray().apply { state.presets.forEach { put(JSONObject(TouchLayoutShare.toJson(it))) } })
        }
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(file)) tmp.delete()
    }

    /** For the list's checkmark: a marker, not a promise (editing afterwards does not clear it). */
    var active: String?
        get() = read().active
        set(value) = write(State(value, read().presets))

    fun all(): List<SharedLayout> = read().presets

    fun get(name: String): SharedLayout? = all().firstOrNull { it.name == name }

    /** Returns the name it got ("name (2)" when taken or the built-in's); never overwrites; null when the list is full. */
    fun add(layout: SharedLayout): String? {
        val state = read()
        if (state.presets.size >= MAX_PRESETS) return null
        val taken = state.presets.map { it.name.lowercase() }.toSet() + BUILT_IN_NAME.lowercase()
        val base = TouchLayoutShare.cleanName(layout.name)
        var name = base
        var n = 2
        while (name.lowercase() in taken) {
            val suffix = " ($n)"
            name = base.take(TouchLayoutShare.MAX_NAME - suffix.length).trim() + suffix
            n++
        }
        write(State(state.active, state.presets + SharedLayout(name, layout.globalOpacity, layout.actionBarVisible, layout.nodes)))
        return name
    }

    fun delete(name: String) {
        val state = read()
        write(State(state.active.takeIf { it != name }, state.presets.filter { it.name != name }))
    }

    companion object {
        private const val FILE_NAME = "touch_layout_presets.json"
        const val MAX_PRESETS = 32

        const val BUILT_IN_NAME = "Default"
    }
}
