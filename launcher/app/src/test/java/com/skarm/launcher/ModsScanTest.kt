package com.skarm.launcher

import com.skarm.launcher.ModsScan.Kind
import com.skarm.launcher.ModsScan.Tag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What the Mods page reads out of an archive. The same cases run on iOS (SKModsScanTests.m); the rules are SKradle's. */
class ModsScanTest {
    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((n, b) in entries) {
                z.putNextEntry(ZipEntry(n))
                z.write(b)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun e(name: String, text: String = "1") = name to text.toByteArray()

    private val dir = kotlin.io.path.createTempDirectory("modsscan").toFile().apply { deleteOnExit() }

    private fun file(name: String, bytes: ByteArray) = File(dir, name).apply { writeBytes(bytes); deleteOnExit() }

    private fun scan(name: String, bytes: ByteArray, game: String? = null): ModsScan.Scanned =
        (ModsScan.scan(file(name, bytes), game) as ModsScan.Result.Ok).mod

    private fun ids(m: ModsScan.Scanned) = m.tags.map { it.id }

    @Test
    fun texturesAudioAndOtherResources() {
        assertEquals(listOf("textures", "audio"), ids(scan("a.zip", zip(e("ui/a.PNG"), e("snd/b.ogg")))))
        assertEquals(listOf("resources"), ids(scan("b.zip", zip(e("item/x/model.dat")))))
        assertEquals(listOf("textures", "resources"), ids(scan("c.zip", zip(e("a.png"), e("item/x/model.dat")))))
    }

    @Test
    fun classAndLocaleModsAndAJarReadLikeAZip() {
        val json = """{"mod":{"type":"class","locale":{"messages.properties":{"k":"v"}}}}"""
        val m = scan("c.jar", zip(e("mod.json", json), e("a/B.class")))
        assertEquals(listOf("code", "text"), ids(m))
        assertEquals(1, m.parts.size)
        assertTrue(m.parts[0].isClass)
    }

    @Test
    fun aModpackHasItsOwnTagAndThoseOfItsMods() {
        val inner = zip(e("a.png"))
        val cls = zip(e("mod.json", """{"type":"class"}"""), e("A.class"))
        val m = scan("p.modpack", zip("one.zip" to inner, "two.zip" to cls))
        assertEquals(2, m.parts.size)
        assertEquals(listOf("modpack", "code", "textures"), ids(m))
    }

    @Test
    fun metadataFilesAloneEarnNoTagAndHoldNothing() {
        val m = scan("e.zip", zip(e("mod.json", "{}"), e("mod.png", "x")))
        assertTrue(m.tags.isEmpty())
        assertTrue(!m.holdsChanges)
    }

    @Test
    fun titleAndDetailsComeFromModJsonWithItsQuirks() {
        val json = "﻿{\"mod\": {\"name\": \"Acheron Trail\", \"author\": \"Ann\", \"version\": \"1.0\", \"description\": \"d\",}}\r\n"
        val m = scan("some file.zip", zip(e("mod.json", json), e("a.png")))
        assertEquals("Acheron Trail", m.title)
        assertEquals("Ann", m.info.author)
        assertEquals("1.0", m.info.version)
        // Fields may sit at the top level, and a mod without a name is titled by its file.
        assertEquals("Plain", scan("Plain.zip", zip(e("a.png"))).title)
        assertEquals("Top", scan("t.zip", zip(e("mod.json", """{"name":"Top"}"""), e("a.png"))).title)
    }

    @Test
    fun anUnreadableModJsonIsAWarningAndTheModStillScans() {
        val m = scan("m.zip", zip(e("mod.json", "{ nope"), e("a.png")))
        assertTrue(m.warnings.any { it.kind == Kind.BAD_MOD_JSON })
        assertEquals(1, m.files)
    }

    @Test
    fun protectedFilesAreLeftOutAndSaidSo() {
        val m = scan("p.zip", zip(e("config/item.dat"), e("Config/WALL.dat"), e("a.png")))
        assertEquals(1, m.files)
        assertEquals(2, m.warnings.single { it.kind == Kind.PROTECTED_LEFT_OUT }.count)
    }

    @Test
    fun filesAllUnderRsrcAreWarnedAbout() {
        assertTrue(scan("r.zip", zip(e("rsrc/a.png"))).warnings.any { it.kind == Kind.ALL_UNDER_RSRC })
        assertTrue(scan("s.zip", zip(e("rsrc/a.png"), e("b.png"))).warnings.none { it.kind == Kind.ALL_UNDER_RSRC })
    }

    @Test
    fun aClassModForAnotherGameVersionIsIncompatible() {
        val bytes = zip(e("mod.json", """{"type":"class","pxVersion":"20261110044614"}"""), e("A.class"))
        assertTrue(scan("c.zip", bytes, "20261201000000").incompatible)
        assertTrue(!scan("d.zip", bytes, "20261110044614").incompatible)
        assertTrue(!scan("e.zip", bytes, null).incompatible)
        assertEquals("20261110044614", scan("f.zip", bytes, "x").warnings.single { it.kind == Kind.INCOMPATIBLE }.text)
    }

    @Test
    fun aBadFileIsReportedNotThrown() {
        assertTrue(ModsScan.scan(file("bad.zip", "not a zip".toByteArray()), null) is ModsScan.Result.Bad)
        assertTrue(ModsScan.scan(File(dir, "missing.zip"), null) is ModsScan.Result.Bad)
    }

    @Test
    fun aModpackPartThatCannotBeReadIsSkippedWithAWarning() {
        val m = scan("h.modpack", zip("good.zip" to zip(e("a.png")), "bad.zip" to "nope".toByteArray()))
        assertEquals(1, m.parts.size)
        assertEquals("bad.zip", m.warnings.single { it.kind == Kind.PART_SKIPPED }.text)
    }

    @Test
    fun conflictsNameTheLaterModAsTheWinner() {
        val a = scan("1_first.zip", zip(e("texture/a.png"), e("texture/b.png"), e("only1.png")))
        val b = scan("2_second.zip", zip(e("Texture/A.png"), e("texture/b.png"), e("only2.png")))
        val c = scan("3_third.zip", zip(e("texture/a.png")))
        val found = ModsScan.conflicts(listOf(a, b, c))
        fun count(l: String, w: String) = found.firstOrNull { it.loser == l && it.winner == w }?.count
        assertEquals(2, count("1_first.zip", "2_second.zip"))
        assertEquals(1, count("1_first.zip", "3_third.zip"))
        assertEquals(1, count("2_second.zip", "3_third.zip"))
        assertTrue(found.all { it.examples.size in 1..3 })
        val notes = ModsScan.withConflictWarnings(listOf(a, b, c), found)
        assertTrue(notes.getValue("1_first.zip").all { it.kind == Kind.OVERRIDDEN_BY })
        assertTrue(notes.getValue("3_third.zip").all { it.kind == Kind.OVERRIDES })
        // A class and a resource of the same path are different files.
        val cls = scan("4_class.zip", zip(e("mod.json", """{"type":"class"}"""), e("texture/a.png")))
        assertTrue(ModsScan.conflicts(listOf(c, cls)).isEmpty())
    }

    private fun pngHeader(w: Int, h: Int): ByteArray {
        val b = ByteArray(32)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(b)
        fun put(at: Int, v: Int) { b[at] = (v shr 24).toByte(); b[at + 1] = (v shr 16).toByte(); b[at + 2] = (v shr 8).toByte(); b[at + 3] = v.toByte() }
        put(16, w)
        put(20, h)
        return b
    }

    @Test
    fun aPictureIsCheckedByItsHeaderAndSize() {
        assertNotNull(ModsScan.checkedImage(pngHeader(64, 64)))
        assertNull(ModsScan.checkedImage(pngHeader(2000, 64)))
        assertNull(ModsScan.checkedImage(pngHeader(0, 64)))
        assertNull(ModsScan.checkedImage("GIF89a".toByteArray()))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xC0.toByte(), 0, 11, 8, 0, 32, 0, 48, 3, 1, 0, 0)
        assertEquals("jpg", ModsScan.checkedImage(jpeg)?.extension)
    }

    @Test
    fun theModPicturePathMustBeAPlainPathInsideTheArchive() {
        val png = pngHeader(8, 8)
        fun picture(vararg entries: Pair<String, ByteArray>): ModsScan.Image? {
            val f = file("pic.zip", zip(*entries))
            val m = (ModsScan.scan(f, null) as ModsScan.Result.Ok).mod
            return ModsScan.readImage(f, m)
        }
        assertNotNull(picture("mod.png" to png, e("a.png")))
        assertNotNull(picture("art/logo.png" to png, e("mod.json", """{"icon":"art/logo.png"}"""), e("a.png")))
        // A name the archive does not hold, or that climbs out, is "no picture"; mod.png is not substituted for it.
        assertNull(picture("mod.png" to png, e("mod.json", """{"icon":"missing.png"}"""), e("a.png")))
        assertNull(picture("mod.png" to png, e("mod.json", """{"icon":"../x.png"}"""), e("a.png")))
    }
}
