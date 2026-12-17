package com.skarm.launcher

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.TreeMap
import java.util.TreeSet

/**
 * Which mods are on, in what order, and the player's presets, kept in `.skapsule-mods.json` beside the mods. Same file
 * format and rules as SKradle's `core::mods::list` and SKapsule-iOS's `SKModsState`; the shared fixtures in the tests
 * keep the three readable by each other. A mod is on unless the file lists it under `disabled`.
 */
object ModsState {
    const val FILE = ".skapsule-mods.json"
    const val PACK_PRESET = "SirDank's Modpack"

    /** The files the last modpack sync wrote. */
    const val MANIFEST = ".modpack-synced"
    const val KNOWN = ".modpack-known"
    private const val MAX_STATE_BYTES = 1024 * 1024
    private const val MAX_PRESET_NAME = 60

    /** The state file cannot be used. Never read as "everything on": switching a mod back on by accident is worse than asking. */
    class DamagedException(message: String) : UserActionException(message)

    enum class Reason { NAME_INVALID, NAME_IS_PACK, NAME_TAKEN, NO_SUCH_PRESET, NO_SUCH_MOD, BUILTIN }

    class InvalidException(val reason: Reason) : IllegalArgumentException(reason.name)

    data class Preset(val name: String, val builtin: Boolean, val files: Set<String>)

    /** Immutable; every change returns a new one. [presets] and the sets in it are sorted, so the file is stable to read and to diff. */
    data class State(
        val disabled: Set<String> = emptySet(),
        /** The order the player chose, first applied first; a later mod wins a shared file. Mods not named come after, by name. */
        val order: List<String> = emptyList(),
        /** Absent means automatic, unless the player already chose an order (then that order stays theirs). */
        val autoSort: Boolean? = null,
        val presets: Map<String, Set<String>> = emptyMap(),
    ) {
        val isAuto: Boolean get() = autoSort ?: order.isEmpty()

        fun withEnabled(files: Collection<String>, enabled: Boolean): State {
            val next = if (enabled) disabled - files.toSet() else disabled + files
            return copy(disabled = next.toCollection(TreeSet()))
        }

        /** Takes a file out of the switches, the order and every preset (the mod was removed). */
        fun forget(file: String): State = copy(
            disabled = disabled - file,
            order = order - file,
            presets = presets.mapValues { (_, files) -> files - file }.toSortedMap(),
        )

        /** [shown] is the order in use; the mod goes to [to] (0 is applied first) and the whole order is kept as the player's own. */
        fun moved(shown: List<String>, file: String, to: Int): State {
            val from = shown.indexOf(file)
            if (from < 0) throw InvalidException(Reason.NO_SUCH_MOD)
            val names = shown.toMutableList().apply { removeAt(from) }
            names.add(to.coerceIn(0, names.size), file)
            return copy(order = names, autoSort = false)
        }

        /** Off keeps the order in use ([shown]) as the player's own; it does not fall back to alphabetical. On works the order out again. */
        fun withAutoSort(on: Boolean, shown: List<String>): State = when {
            !on && isAuto -> copy(order = shown, autoSort = false)
            else -> copy(autoSort = on)
        }

        fun savedPreset(name: String, enabledNow: Set<String>): Pair<State, String> {
            val clean = cleanPresetName(name)
            return copy(presets = (presets + (clean to enabledNow.toCollection(TreeSet()))).toSortedMap()) to clean
        }

        fun renamedPreset(from: String, to: String): Pair<State, String> {
            val clean = cleanPresetName(to)
            val files = presets[from] ?: throw InvalidException(Reason.NO_SUCH_PRESET)
            if (from != clean && presets.containsKey(clean)) throw InvalidException(Reason.NAME_TAKEN)
            return copy(presets = (presets - from + (clean to files)).toSortedMap()) to clean
        }

        fun deletedPreset(name: String): State {
            if (!presets.containsKey(name)) throw InvalidException(if (name == PACK_PRESET) Reason.BUILTIN else Reason.NO_SUCH_PRESET)
            return copy(presets = (presets - name).toSortedMap())
        }

        /** The pack's preset first (when a sync wrote mods that are still here), then the player's by name. [present] are the files in the folder. */
        fun presetList(present: Set<String>, synced: Set<String>): List<Preset> {
            val out = ArrayList<Preset>()
            val pack = synced.filterTo(TreeSet()) { it in present }
            if (pack.isNotEmpty()) out += Preset(PACK_PRESET, true, pack)
            presets.forEach { (name, files) -> out += Preset(name, false, files.filterTo(TreeSet()) { it in present }) }
            return out
        }

        fun enabledNow(present: Set<String>): Set<String> = present.filterTo(TreeSet()) { it !in disabled }

        /** The first preset that is exactly what is on now; null is "Custom". */
        fun currentPreset(present: Set<String>, synced: Set<String>): String? {
            val now = enabledNow(present)
            return presetList(present, synced).firstOrNull { it.files == now }?.name
        }

        /** Every mod in the folder that the preset does not hold goes off; entries for files that are not in the folder stay. */
        fun withPreset(name: String, present: Set<String>, synced: Set<String>): State {
            val preset = presetList(present, synced).firstOrNull { it.name == name } ?: throw InvalidException(Reason.NO_SUCH_PRESET)
            val off = TreeSet(disabled)
            for (f in present) if (f in preset.files) off.remove(f) else off.add(f)
            return copy(disabled = off)
        }
    }

    /** Trimmed, 1 to 60 characters, no control characters, and not the pack's own name. */
    fun cleanPresetName(name: String): String {
        val clean = name.trim()
        if (clean.isEmpty() || clean.codePointCount(0, clean.length) > MAX_PRESET_NAME || clean.any { it.isISOControl() }) {
            throw InvalidException(Reason.NAME_INVALID)
        }
        if (clean.equals(PACK_PRESET, ignoreCase = true)) throw InvalidException(Reason.NAME_IS_PACK)
        return clean
    }

    /** A plain file name: one component, not hidden, with a mod extension (any case, as the applier reads them). */
    fun isModFileName(name: String): Boolean {
        if (name.isEmpty() || name.startsWith('.') || name.any { it == '/' || it == '\\' || it == '\u0000' }) return false
        val lower = name.lowercase()
        return lower.endsWith(".zip") || lower.endsWith(".jar") || lower.endsWith(".modpack")
    }

    fun isModpack(name: String): Boolean = name.endsWith(".modpack", ignoreCase = true)

    /** The regular mod files directly in [dir], by name ignoring case then exactly; a missing folder has none. */
    fun modFiles(dir: File): List<File> = dir.listFiles { f -> f.isFile && isModFileName(f.name) }.orEmpty()
        .sortedWith(compareBy<File>({ it.name.lowercase() }, { it.name }))

    /** `names` with the ones [order] names first, in that order; the rest follow in their own order. */
    fun inChosenOrder(names: List<String>, order: List<String>): List<String> {
        val left = names.toMutableList()
        val out = ArrayList<String>(names.size)
        for (wanted in order) if (left.remove(wanted)) out += wanted
        out += left
        return out
    }

    fun read(dir: File): State {
        val file = File(dir, FILE)
        if (!file.exists()) return State()
        if (!file.isFile || file.length() > MAX_STATE_BYTES) throw DamagedException("the mods state file cannot be used")
        return try {
            parse(file.readText())
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw DamagedException("the mods state file is damaged: ${e.message}")
        }
    }

    /** Throws when a value has the wrong type: a half-understood file is damaged, not "defaults". */
    internal fun parse(text: String): State {
        val root = JSONObject(text)
        fun strings(key: String): List<String> {
            val array = root.optJSONArray(key) ?: return if (root.has(key) && !root.isNull(key)) throw IllegalArgumentException("$key is not a list") else emptyList()
            return List(array.length()) { array.get(it) as? String ?: throw IllegalArgumentException("$key holds a non-text value") }
        }
        val presets = TreeMap<String, Set<String>>()
        root.optJSONObject("presets")?.let { obj ->
            obj.keys().forEach { name ->
                val files = obj.getJSONArray(name)
                presets[name] = List(files.length()) { files.get(it) as? String ?: throw IllegalArgumentException("a preset holds a non-text value") }.toCollection(TreeSet())
            }
        }
        val auto = if (root.has("auto_sort") && !root.isNull("auto_sort")) root.get("auto_sort") as? Boolean ?: throw IllegalArgumentException("auto_sort is not true or false") else null
        return State(strings("disabled").toCollection(TreeSet()), strings("order"), auto, presets)
    }

    internal fun serialize(state: State): String {
        val root = JSONObject()
        root.put("disabled", JSONArray(state.disabled.toList()))
        if (state.order.isNotEmpty()) root.put("order", JSONArray(state.order))
        state.autoSort?.let { root.put("auto_sort", it) }
        if (state.presets.isNotEmpty()) {
            val presets = JSONObject()
            state.presets.forEach { (name, files) -> presets.put(name, JSONArray(files.toList())) }
            root.put("presets", presets)
        }
        return root.toString(2) + "\n"
    }

    /** Written beside the file and renamed over it, so a reader sees the old state or the new one. */
    fun write(dir: File, state: State) {
        dir.mkdirs()
        val tmp = File(dir, "$FILE.tmp")
        tmp.writeText(serialize(state))
        Files.move(tmp.toPath(), File(dir, FILE).toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** Reads, changes and writes only when something changed. */
    fun update(dir: File, change: (State) -> State): State {
        val before = read(dir)
        val after = change(before)
        if (after != before) write(dir, after)
        return after
    }

    /** The file names the last sync wrote; anything that is not a safe mod name is dropped, so a hand-edited manifest cannot aim a deletion elsewhere. */
    fun syncedFiles(dir: File): Set<String> = readNames(File(dir, MANIFEST))

    /** The pack's file names from the last check, claimed or not: only the "SirDank's Modpack" preset uses them, never a delete. */
    fun packFiles(dir: File): Set<String> = syncedFiles(dir) + readNames(File(dir, KNOWN))

    fun rememberPackFiles(dir: File, names: Collection<String>) {
        runCatching { File(dir, KNOWN).writeText(names.sorted().joinToString("\n")) }
    }

    private fun readNames(file: File): Set<String> = runCatching { file.readLines() }.getOrDefault(emptyList())
        .map { it.trim() }.filter { ModsDownloader.isSafeModName(it) && isModFileName(it) }.toCollection(TreeSet())

    /**
     * What apply takes: the enabled mods, in the saved order when the player chose one, else most files first
     * ([ModsOrder.optimal]). [filesChanged] is read once per mod. A damaged state file throws rather than applying everything.
     */
    fun enabledInApplyOrder(dir: File, filesChanged: (File) -> Int): List<File> {
        val state = read(dir)
        val enabled = modFiles(dir).filter { it.name !in state.disabled }
        if (state.isAuto) return ModsOrder.optimal(enabled, { it.name }, filesChanged)
        val byName = enabled.associateBy { it.name }
        return inChosenOrder(enabled.map { it.name }, state.order).map { byName.getValue(it) }
    }

    /** Whether the player's order matters to what apply does, for the fingerprint: the saved order, only when it is in use. */
    fun orderStamp(dir: File): String {
        val state = runCatching { read(dir) }.getOrNull() ?: return "?"
        return if (state.isAuto) "" else state.order.joinToString(",")
    }
}
