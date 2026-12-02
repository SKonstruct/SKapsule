package com.skarm.launcher

/**
 * There is no manual order. A later mod wins on a shared file, so, as SKradle's "optimal" (`core::mods::list`) and
 * SKapsule-iOS's `SKModOrder`: most files first, equal ones by name, so a small targeted mod beats a broad one. A total
 * order, independent of the filesystem's listing order (undefined for `File.listFiles`).
 */
object ModsOrder {
    /**
     * Exactly the entries `ModsApplier.extractZipToDirectory` writes: not directories, `mod.json`/`mod.png` at any depth, protected
     * game files ([protectedFiles], lowercase, case-insensitive) or paths climbing out of the extraction root.
     */
    fun filesWritten(entryNames: Sequence<String>, protectedFiles: Set<String>): Int =
        entryNames.count { name ->
            !name.endsWith("/") &&
                !isMetadata(name) &&
                normalized(name) !in protectedFiles &&
                staysInside(name)
        }

    /** The path a zip entry lands on, lowercase: "./config/x", "config//x" and "a/../config/x" all name config/x. */
    fun normalized(entryName: String): String {
        val parts = ArrayDeque<String>()
        for (part in entryName.replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> {}
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(part)
            }
        }
        return parts.joinToString("/").lowercase()
    }

    /** Most files first, then name ignoring case, then exact name; [filesChanged] is read once per mod. */
    fun <T> optimal(mods: List<T>, name: (T) -> String, filesChanged: (T) -> Int): List<T> =
        mods.map { Triple(it, name(it), filesChanged(it)) }
            .sortedWith(
                compareByDescending<Triple<T, String, Int>> { it.third }
                    .thenBy { it.second.lowercase() }
                    .thenBy { it.second },
            )
            .map { it.first }

    private fun isMetadata(name: String): Boolean {
        val base = name.substringAfterLast('/')
        return base == "mod.json" || base == "mod.png"
    }

    private fun staysInside(name: String): Boolean {
        if (name.isEmpty() || name.startsWith("/") || name.startsWith("\\") || '\u0000' in name) return false
        var depth = 0
        for (part in name.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (--depth < 0) return false
                else -> depth++
            }
        }
        return true
    }
}
