package com.skarm.launcher

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Adding mod files to the mods folder, as SKradle's `mods::import`: each file is checked first, copied to a hidden name,
 * checked again (the source may change while it is read) and only then given its final name. A name already in use gets a
 * number (`Name (2).zip`); an existing mod is never overwritten. SKapsule-iOS's `SKModsImport` keeps the same rules.
 */
object ModsImport {
    const val MAX_FILE_BYTES = 1024L * 1024 * 1024

    /** Why a file was not added; the page words each one. */
    enum class Why { NOT_A_MOD_FILE, HIDDEN_NAME, BAD_NAME, TOO_LARGE, NOT_USABLE, EMPTY_MODPACK, NO_FILES, UNREADABLE, COPY_FAILED, TOO_MANY_SAME_NAME }

    class Refusal(val why: Why, val detail: String = "")

    class Imported(val fileName: String, val renamed: Boolean)

    sealed class Outcome {
        class Added(val imported: Imported) : Outcome()
        class Refused(val refusal: Refusal) : Outcome()
    }

    /** The checks that need only the name and size, before any byte is read. */
    fun checkName(name: String, size: Long): Refusal? = when {
        !(name.endsWith(".zip", true) || name.endsWith(".jar", true) || name.endsWith(".modpack", true)) -> Refusal(Why.NOT_A_MOD_FILE)
        name.startsWith(".") -> Refusal(Why.HIDDEN_NAME)
        !ModsState.isModFileName(name) -> Refusal(Why.BAD_NAME)
        size > MAX_FILE_BYTES -> Refusal(Why.TOO_LARGE)
        else -> null
    }

    /** The scanned file as a mod, or why not: it must open, and hold something a mod could change. */
    fun checkContents(file: File, gameVersion: String?): Refusal? {
        val scanned = when (val r = ModsScan.scan(file, gameVersion)) {
            is ModsScan.Result.Bad -> return Refusal(Why.NOT_USABLE, r.problem.detail)
            is ModsScan.Result.Ok -> r.mod
        }
        if (scanned.parts.isEmpty()) return Refusal(Why.EMPTY_MODPACK)
        if (!scanned.holdsChanges) return Refusal(Why.NO_FILES)
        return null
    }

    /** `Name.zip`, `Name (2).zip`, `Name (3).zip`, ... */
    fun numbered(name: String, n: Int): String {
        if (n <= 1) return name
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
    }

    /**
     * Copies [open]'s bytes into [modsDir] under [name] (or the next free numbered name) when they are a usable mod.
     * [size] is what the source declares, or -1 when it does not say.
     */
    fun add(modsDir: File, name: String, size: Long, gameVersion: String?, open: () -> InputStream?): Outcome {
        checkName(name, size)?.let { return Outcome.Refused(it) }
        if (!modsDir.isDirectory && !modsDir.mkdirs()) return Outcome.Refused(Refusal(Why.COPY_FAILED, "the mods folder cannot be created"))
        val tmp = File(modsDir, ".adding-${System.nanoTime()}-$name")
        try {
            val input = open() ?: return Outcome.Refused(Refusal(Why.UNREADABLE))
            var copied = 0L
            input.use { src ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        copied += n
                        if (copied > MAX_FILE_BYTES) return Outcome.Refused(Refusal(Why.TOO_LARGE))
                        out.write(buf, 0, n)
                    }
                    out.flush()
                    out.fd.sync()
                }
            }
            checkContents(tmp, gameVersion)?.let { return Outcome.Refused(it) }
            for (n in 1..999) {
                val candidate = numbered(name, n)
                val dest = File(modsDir, candidate).toPath()
                if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) continue
                // Neither call replaces: a hard link and a plain move both fail when the name was taken meanwhile.
                try {
                    try {
                        Files.createLink(dest, tmp.toPath())
                    } catch (e: java.nio.file.FileAlreadyExistsException) {
                        throw e
                    } catch (e: Exception) {
                        Files.move(tmp.toPath(), dest)
                    }
                    return Outcome.Added(Imported(candidate, n > 1))
                } catch (e: java.nio.file.FileAlreadyExistsException) {
                    continue
                }
            }
            return Outcome.Refused(Refusal(Why.TOO_MANY_SAME_NAME))
        } catch (e: IOException) {
            return Outcome.Refused(Refusal(Why.COPY_FAILED, e.message.orEmpty()))
        } finally {
            tmp.delete()
        }
    }
}
