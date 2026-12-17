package com.skarm.launcher

import com.skarm.launcher.ModsImport.Outcome
import com.skarm.launcher.ModsImport.Why
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Adding mod files. The same cases run on iOS (SKModsImportTests.m); the rules are SKradle's `mods::import`. */
class ModsImportTest {
    private fun zip(vararg names: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for (n in names) {
                z.putNextEntry(ZipEntry(n))
                z.write(1)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun mods() = kotlin.io.path.createTempDirectory("modsimport").toFile().apply { deleteOnExit() }

    private fun add(dir: File, name: String, bytes: ByteArray) = ModsImport.add(dir, name, bytes.size.toLong(), null) { ByteArrayInputStream(bytes) }

    private fun refusal(o: Outcome) = (o as Outcome.Refused).refusal

    private fun left(dir: File) = dir.list().orEmpty().sorted()

    @Test
    fun aValidModIsCopiedAndNothingIsLeftBehind() {
        val dir = mods()
        val good = zip("ui/a.png")
        val got = (add(dir, "Nice.zip", good) as Outcome.Added).imported
        assertEquals("Nice.zip", got.fileName)
        assertFalse(got.renamed)
        assertArrayEquals(good, File(dir, "Nice.zip").readBytes())
        assertEquals(listOf("Nice.zip"), left(dir))
    }

    @Test
    fun anExistingNameIsNeverOverwritten() {
        val dir = mods()
        File(dir, "Nice.zip").writeText("theirs")
        val good = zip("ui/a.png")
        val first = (add(dir, "Nice.zip", good) as Outcome.Added).imported
        assertEquals("Nice (2).zip", first.fileName)
        assertTrue(first.renamed)
        assertEquals("Nice (3).zip", (add(dir, "Nice.zip", good) as Outcome.Added).imported.fileName)
        assertEquals("theirs", File(dir, "Nice.zip").readText())
    }

    @Test
    fun refusalsSayWhyAndLeaveTheFolderAsItWas() {
        val dir = mods()
        val good = zip("ui/a.png")
        assertEquals(Why.NOT_A_MOD_FILE, refusal(add(dir, "notes.txt", good)).why)
        assertEquals(Why.HIDDEN_NAME, refusal(add(dir, ".hidden.zip", good)).why)
        assertEquals(Why.BAD_NAME, refusal(add(dir, "a\\b.zip", good)).why)
        assertEquals(Why.NOT_USABLE, refusal(add(dir, "broken.zip", "not a zip".toByteArray())).why)
        assertEquals(Why.NO_FILES, refusal(add(dir, "empty.zip", zip("mod.json"))).why)
        assertEquals(Why.NOT_USABLE, refusal(add(dir, "p.modpack", "nope".toByteArray())).why)
        assertEquals(Why.EMPTY_MODPACK, refusal(add(dir, "q.modpack", zip("readme.txt"))).why)
        assertEquals(Why.TOO_LARGE, refusal(ModsImport.add(dir, "big.zip", ModsImport.MAX_FILE_BYTES + 1, null) { ByteArrayInputStream(good) }).why)
        assertEquals(Why.UNREADABLE, refusal(ModsImport.add(dir, "gone.zip", -1, null) { null }).why)
        assertTrue(left(dir).isEmpty())
    }

    @Test
    fun aJarIsAcceptedLikeAZip() {
        val dir = mods()
        assertEquals("X.jar", (add(dir, "X.jar", zip("a.png")) as Outcome.Added).imported.fileName)
    }

    @Test
    fun numbering() {
        assertEquals("A.zip", ModsImport.numbered("A.zip", 1))
        assertEquals("A.b (2).zip", ModsImport.numbered("A.b.zip", 2))
        assertEquals("noext (3)", ModsImport.numbered("noext", 3))
    }
}
