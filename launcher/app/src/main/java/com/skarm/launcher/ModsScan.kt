package com.skarm.launcher

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * What the Mods page knows about a mod file, read from the archive and never trusted. The rules are SKradle's
 * (`core::mods::{model,tags,list}`) as far as the apply pipeline here follows them: only what apply would write counts
 * (metadata, protected game files and paths leaving the root are not files), a modpack's mods are its top-level `.zip`
 * entries, and a class mod built for another game version is skipped. SKapsule-iOS's `SKModsScan` keeps the same rules.
 */
object ModsScan {
    private const val MAX_ENTRIES = 50_000
    private const val MAX_JSON_BYTES = 1 shl 20
    private const val MAX_IMAGE_BYTES = 512 * 1024
    private const val MAX_IMAGE_SIDE = 1024

    private val IMAGE = setOf("png", "jpg", "jpeg", "tga", "dds", "bmp", "gif")
    private val SOUND = setOf("ogg", "wav", "mp3", "mid", "midi")

    enum class Tag(val id: String) { MODPACK("modpack"), CODE("code"), TEXTURES("textures"), AUDIO("audio"), TEXT("text"), RESOURCES("resources") }

    enum class Kind { UNREADABLE, INCOMPATIBLE, PART_SKIPPED, PROTECTED_LEFT_OUT, ALL_UNDER_RSRC, BAD_MOD_JSON, OVERRIDES, OVERRIDDEN_BY }

    /** [text] is the other mod's title or the game version it needs, [count] the files involved. The page words each kind itself. */
    data class Warning(val kind: Kind, val text: String = "", val count: Int = 0)

    data class Info(
        val name: String? = null,
        val description: String? = null,
        val author: String? = null,
        val version: String? = null,
        val type: String? = null,
        val pxVersion: String? = null,
        val icon: String? = null,
        val locale: Map<String, Map<String, String>> = emptyMap(),
    ) {
        val isClass: Boolean get() = "class".equals(type, ignoreCase = true)
        val localeChanges: Int get() = locale.values.sumOf { it.size }
    }

    /** One mod: the archive itself, or one of the `.zip` mods inside a modpack. [files] are what apply writes, normalised. */
    class Part(val label: String, val info: Info, val files: List<String>, val protectedLeft: Int, val badModJson: Boolean) {
        val isClass: Boolean get() = info.isClass
        val allUnderRsrc: Boolean get() = !isClass && files.isNotEmpty() && files.all { it.startsWith("rsrc/") }
    }

    class Scanned(
        val file: String,
        val size: Long,
        val modpack: Boolean,
        /** The mod's own `mod.json` (the pack's, for a modpack). */
        val info: Info,
        val parts: List<Part>,
        val tags: List<Tag>,
        val files: Int,
        val warnings: List<Warning>,
        /** Entry name of the picture the mod names (or `mod.png`); not yet checked, see [readImage]. */
        val imageEntry: String?,
        val incompatible: Boolean,
    ) {
        val title: String get() = info.name?.takeIf { it.isNotBlank() } ?: stem(file)
        val holdsChanges: Boolean get() = parts.any { it.files.isNotEmpty() || it.info.localeChanges > 0 }
    }

    /** Why a file cannot be used, for the row: [detail] is the engine's own text, for a log and a tooltip. */
    class Unusable(val file: String, val size: Long, val detail: String)

    sealed class Result {
        class Ok(val mod: Scanned) : Result()
        class Bad(val problem: Unusable) : Result()
    }

    fun stem(fileName: String): String = fileName.substringBeforeLast('.', fileName)

    fun scan(file: File, gameVersion: String?): Result {
        val size = file.length()
        return try {
            ZipFile(file).use { zip ->
                val names = zip.entries().asSequence().take(MAX_ENTRIES + 1).map { it.name }.toList()
                if (names.size > MAX_ENTRIES) return Result.Bad(Unusable(file.name, size, "more than $MAX_ENTRIES entries"))
                val modpack = ModsState.isModpack(file.name)
                val (info, jsonBad) = readInfo(names, { zip.getEntry(it)?.let { e -> zip.getInputStream(e).use { s -> readLimited(s, MAX_JSON_BYTES) } } })
                val parts = ArrayList<Part>()
                val skipped = ArrayList<String>()
                if (modpack) {
                    for (inner in names.filter { '/' !in it && !it.endsWith("/") && it.endsWith(".zip") }) {
                        val entry = zip.getEntry(inner) ?: continue
                        try {
                            zip.getInputStream(entry).use { parts += partOfStream(inner, it) }
                        } catch (e: Exception) {
                            skipped += inner
                        }
                    }
                } else {
                    parts += Part(file.name, info, applicable(names), protectedCount(names), jsonBad)
                }
                Result.Ok(build(file.name, size, modpack, info, parts, skipped, jsonBad, gameVersion, imageEntryOf(names, info)))
            }
        } catch (e: Exception) {
            Result.Bad(Unusable(file.name, size, e.message ?: e.javaClass.simpleName))
        }
    }

    /** One mod inside a modpack, read in a single pass: names and its `mod.json`. */
    private fun partOfStream(label: String, input: InputStream): Part {
        val names = ArrayList<String>()
        var json: ByteArray? = null
        ZipInputStream(input).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (names.size >= MAX_ENTRIES) throw IllegalStateException("too many entries")
                names += entry.name
                if (!entry.isDirectory && isRootOrFirstFolder(entry.name, "mod.json") && json == null) json = readLimited(zis, MAX_JSON_BYTES)
                zis.closeEntry()
            }
        }
        // ZipInputStream reads garbage as an archive with no entries.
        if (names.isEmpty()) throw IllegalStateException("not an archive")
        val (info, bad) = parseInfo(json)
        return Part(label, info, applicable(names), protectedCount(names), bad)
    }

    private fun isRootOrFirstFolder(name: String, leaf: String) = name == leaf || (name.endsWith("/$leaf") && name.count { it == '/' } == 1)

    private fun readInfo(names: List<String>, read: (String) -> ByteArray?): Pair<Info, Boolean> {
        val entry = names.firstOrNull { it == "mod.json" } ?: names.firstOrNull { it.endsWith("/mod.json") && it.count { c -> c == '/' } == 1 }
            ?: names.firstOrNull { it.endsWith("/mod.json") }
        return parseInfo(entry?.let(read))
    }

    private fun parseInfo(bytes: ByteArray?): Pair<Info, Boolean> {
        if (bytes == null) return Info() to false
        return try {
            var text = String(bytes, Charsets.UTF_8)
            if (text.startsWith("﻿")) text = text.substring(1)
            val root = JSONObject(ModsApplier.stripTrailingCommas(text))
            val o = root.optJSONObject("mod") ?: root
            fun str(key: String) = if (o.isNull(key)) null else o.optString(key, "").takeIf { it.isNotEmpty() }
            val locale = LinkedHashMap<String, Map<String, String>>()
            o.optJSONObject("locale")?.let { l ->
                l.keys().forEach { bundle ->
                    val b = l.getJSONObject(bundle)
                    locale[bundle] = b.keys().asSequence().associateWith { k -> b.getString(k) }
                }
            }
            Info(str("name"), str("description"), str("author"), str("version"), str("type"), str("pxVersion"), str("icon") ?: str("image"), locale) to false
        } catch (e: Exception) {
            Info() to true
        }
    }

    private fun applicable(names: List<String>): List<String> = names.filter { name ->
        !name.endsWith("/") && !isMetadata(name) && ModsOrder.normalized(name) !in ModsApplier.PROTECTED_FILES && staysInside(name)
    }.map { ModsOrder.normalized(it) }

    private fun protectedCount(names: List<String>): Int = names.count { !it.endsWith("/") && !isMetadata(it) && ModsOrder.normalized(it) in ModsApplier.PROTECTED_FILES }

    private fun isMetadata(name: String): Boolean = name.substringAfterLast('/').let { it == "mod.json" || it == "mod.png" }

    private fun staysInside(name: String): Boolean = ModsOrder.filesWritten(sequenceOf(name), emptySet()) == 1

    private fun build(
        file: String, size: Long, modpack: Boolean, info: Info, parts: List<Part>, skipped: List<String>, jsonBad: Boolean,
        gameVersion: String?, imageEntry: String?,
    ): Scanned {
        val warnings = ArrayList<Warning>()
        if (jsonBad) warnings += Warning(Kind.BAD_MOD_JSON)
        skipped.forEach { warnings += Warning(Kind.PART_SKIPPED, it) }
        var incompatible = false
        for (p in parts) {
            if (p.isClass && !compatible(p.info, gameVersion)) {
                incompatible = true
                warnings += Warning(Kind.INCOMPATIBLE, p.info.pxVersion.orEmpty())
            }
            if (modpack && p.badModJson) warnings += Warning(Kind.BAD_MOD_JSON, p.label)
            if (p.protectedLeft > 0) warnings += Warning(Kind.PROTECTED_LEFT_OUT, count = p.protectedLeft)
            if (p.allUnderRsrc) warnings += Warning(Kind.ALL_UNDER_RSRC)
        }
        return Scanned(
            file, size, modpack, info, parts, tagsOf(modpack, info, parts), parts.sumOf { it.files.size },
            warnings.distinct(), imageEntry, incompatible,
        )
    }

    /** As the applier decides it: no pxVersion, or no known game version, is compatible. */
    fun compatible(info: Info, gameVersion: String?): Boolean =
        info.pxVersion.isNullOrEmpty() || gameVersion.isNullOrEmpty() || info.pxVersion.equals(gameVersion, ignoreCase = true)

    private fun extension(path: String): String = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    fun tagsOf(modpack: Boolean, info: Info, parts: List<Part>): List<Tag> {
        val tags = java.util.EnumSet.noneOf(Tag::class.java)
        if (modpack) {
            tags += Tag.MODPACK
            if (info.localeChanges > 0) tags += Tag.TEXT
        }
        for (p in parts) {
            if (p.isClass) tags += Tag.CODE
            if (p.info.localeChanges > 0) tags += Tag.TEXT
            if (!p.isClass) {
                var other = false
                for (f in p.files) {
                    val ext = extension(f)
                    when {
                        ext in IMAGE -> tags += Tag.TEXTURES
                        ext in SOUND -> tags += Tag.AUDIO
                        else -> other = true
                    }
                }
                if (other) tags += Tag.RESOURCES
            }
        }
        return tags.toList()
    }

    /** Where the mod's picture is in the archive: the name it gives, else `mod.png` at the root or beside `mod.json`. */
    private fun imageEntryOf(names: List<String>, info: Info): String? {
        info.icon?.let { return it.takeIf { n -> isPlainRelative(n) && n in names } }
        if ("mod.png" in names) return "mod.png"
        val json = names.firstOrNull { it.endsWith("/mod.json") && it.count { c -> c == '/' } == 1 } ?: return null
        return (json.removeSuffix("mod.json") + "mod.png").takeIf { it in names }
    }

    private fun isPlainRelative(name: String): Boolean = name.isNotEmpty() && !name.startsWith("/") && '\\' !in name && ':' !in name &&
        name.split('/').none { it == ".." || it == "." || it.isEmpty() }

    class Image(val bytes: ByteArray, val extension: String)

    /** The checked picture, or null for none or an unusable one: at most 512 KiB, a PNG or JPEG by its header, at most 1024 by 1024. */
    fun readImage(file: File, mod: Scanned): Image? {
        val entry = mod.imageEntry ?: return null
        return try {
            ZipFile(file).use { zip ->
                val e = zip.getEntry(entry) ?: return null
                if (e.isDirectory || e.size > MAX_IMAGE_BYTES) return null
                val bytes = zip.getInputStream(e).use { readLimited(it, MAX_IMAGE_BYTES) } ?: return null
                checkedImage(bytes)
            }
        } catch (e: Exception) {
            null
        }
    }

    internal fun checkedImage(bytes: ByteArray): Image? {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        if (bytes.size >= 24 && bytes.copyOfRange(0, 8).contentEquals(png)) {
            fun int(at: Int) = ((bytes[at].toInt() and 255) shl 24) or ((bytes[at + 1].toInt() and 255) shl 16) or ((bytes[at + 2].toInt() and 255) shl 8) or (bytes[at + 3].toInt() and 255)
            val w = int(16)
            val h = int(20)
            return if (w in 1..MAX_IMAGE_SIDE && h in 1..MAX_IMAGE_SIDE) Image(bytes, "png") else null
        }
        if (bytes.size > 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            var i = 2
            while (i + 9 < bytes.size) {
                if (bytes[i] != 0xFF.toByte()) { i++; continue }
                val marker = bytes[i + 1].toInt() and 255
                if (marker == 0xFF) { i++; continue }
                if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) { i += 2; continue }
                val len = ((bytes[i + 2].toInt() and 255) shl 8) or (bytes[i + 3].toInt() and 255)
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    val h = ((bytes[i + 5].toInt() and 255) shl 8) or (bytes[i + 6].toInt() and 255)
                    val w = ((bytes[i + 7].toInt() and 255) shl 8) or (bytes[i + 8].toInt() and 255)
                    return if (w in 1..MAX_IMAGE_SIDE && h in 1..MAX_IMAGE_SIDE) Image(bytes, "jpg") else null
                }
                if (len < 2) return null
                i += 2 + len
            }
        }
        return null
    }

    /** At most [limit] bytes, or null when the stream holds more. */
    private fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > limit) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    class Conflict(val loser: String, val winner: String, val count: Int, val examples: List<String>)

    /**
     * The files two enabled mods both change, for every such pair, from the scans in apply order: the later one wins. A mod
     * does not conflict with itself, and a file in `rsrc/` and a class of the same name are different files.
     */
    fun conflicts(inApplyOrder: List<Scanned>): List<Conflict> {
        val writers = HashMap<Pair<Boolean, String>, MutableList<Int>>()
        inApplyOrder.forEachIndexed { i, m ->
            for (p in m.parts) for (f in p.files) {
                val list = writers.getOrPut(p.isClass to f) { ArrayList() }
                if (list.lastOrNull() != i) list += i
            }
        }
        val pairs = java.util.TreeMap<Pair<Int, Int>, Pair<IntArray, MutableList<String>>>(compareBy({ it.first }, { it.second }))
        writers.entries.filter { it.value.size > 1 }.sortedWith(compareBy({ it.key.first }, { it.key.second })).forEach { (key, who) ->
            for (k in who.indices) for (j in k + 1 until who.size) {
                val e = pairs.getOrPut(who[k] to who[j]) { intArrayOf(0) to ArrayList() }
                e.first[0]++
                if (e.second.size < 3) e.second += key.second
            }
        }
        return pairs.map { (ab, v) -> Conflict(inApplyOrder[ab.first].file, inApplyOrder[ab.second].file, v.first[0], v.second) }
    }

    /** What apply would do with these files, to put the overrides on the rows: titles by file name. */
    fun withConflictWarnings(mods: List<Scanned>, conflicts: List<Conflict>): Map<String, List<Warning>> {
        val title = mods.associate { it.file to it.title }
        val out = HashMap<String, MutableList<Warning>>()
        conflicts.forEach { c ->
            out.getOrPut(c.loser) { ArrayList() } += Warning(Kind.OVERRIDDEN_BY, title[c.winner].orEmpty(), c.count)
            out.getOrPut(c.winner) { ArrayList() } += Warning(Kind.OVERRIDES, title[c.loser].orEmpty(), c.count)
        }
        return out
    }
}
