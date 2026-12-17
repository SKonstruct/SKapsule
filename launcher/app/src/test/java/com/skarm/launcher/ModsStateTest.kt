package com.skarm.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The mods state file and its rules. The same cases run on iOS (SKModsStateTests.m) and mirror SKradle's
 * `core::mods::list` tests; the fixtures under test/resources are copies of the iOS ones.
 */
class ModsStateTest {
    private fun dir(vararg names: String): File = kotlin.io.path.createTempDirectory("modsstate").toFile().apply {
        deleteOnExit()
        names.forEach { File(this, it).writeBytes(byteArrayOf(1)) }
    }

    private fun fixture(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    private val files = arrayOf("b.zip", "A.zip", "c.JAR", "d.modpack")

    private fun present(d: File) = ModsState.modFiles(d).map { it.name }.toSet()

    private fun invalid(reason: ModsState.Reason, block: () -> Unit) {
        try {
            block()
            fail("expected $reason")
        } catch (e: ModsState.InvalidException) {
            assertEquals(reason, e.reason)
        }
    }

    @Test
    fun onlyModFilesAreListedByNameIgnoringCase() {
        val d = dir(*files, "notes.txt", ".hidden.zip", "e.zip.part", ".modpack-synced")
        File(d, "sub").mkdir()
        assertEquals(listOf("A.zip", "b.zip", "c.JAR", "d.modpack"), ModsState.modFiles(d).map { it.name })
        assertTrue(ModsState.modFiles(File(d, "missing")).isEmpty())
    }

    @Test
    fun everythingIsOnUntilSwitchedOff() {
        val d = dir(*files)
        assertEquals(emptySet<String>(), ModsState.read(d).disabled)
        val s = ModsState.update(d) { it.withEnabled(listOf("b.zip"), false) }
        assertEquals(setOf("b.zip"), s.disabled)
        assertTrue(File(d, ModsState.FILE).readText().contains("\"b.zip\""))
        ModsState.update(d) { it.withEnabled(listOf("b.zip"), true) }
        assertEquals(emptySet<String>(), ModsState.read(d).disabled)
    }

    @Test
    fun aDamagedStateFileIsAnErrorNotAllEnabled() {
        val d = dir(*files)
        for (bad in listOf("{ nope", """{"disabled": 3}""", """{"disabled": [1]}""", """{"auto_sort": "yes"}""", """{"presets": {"a": "b"}}""", "[]")) {
            File(d, ModsState.FILE).writeText(bad)
            try {
                ModsState.read(d)
                fail("accepted $bad")
            } catch (e: ModsState.DamagedException) {
                assertTrue(e is UserActionException)
            }
        }
        File(d, ModsState.FILE).writeText("{}")
        assertEquals(ModsState.State(), ModsState.read(d))
    }

    @Test
    fun anOldFileWithoutPresetsStillLoadsAndKeepsItsSwitches() {
        val d = dir("A.zip", "b.zip")
        File(d, ModsState.FILE).writeText(fixture("mods-state-legacy.json"))
        val s = ModsState.read(d)
        assertEquals(setOf("A.zip"), s.disabled)
        assertTrue(s.presets.isEmpty())
        assertTrue(s.isAuto)
        val (saved, _) = s.savedPreset("Mine", s.enabledNow(present(d)))
        ModsState.write(d, saved)
        val text = File(d, ModsState.FILE).readText()
        assertTrue(text.contains("\"disabled\"") && text.contains("\"Mine\""))
    }

    @Test
    fun theSharedFixtureReadsAndWritesBackTheSame() {
        val s = ModsState.parse(fixture("mods-state-full.json"))
        assertEquals(setOf("Old Look.zip"), s.disabled)
        assertEquals(listOf("Sounds.jar", "Pack.modpack", "Old Look.zip"), s.order)
        assertEquals(false, s.autoSort)
        assertFalse(s.isAuto)
        assertEquals(setOf("Sounds.jar"), s.presets["Sounds only"])
        assertEquals(s, ModsState.parse(ModsState.serialize(s)))
    }

    @Test
    fun orderIsAutomaticUnlessThePlayerChoseOne() {
        assertTrue(ModsState.State().isAuto)
        assertFalse(ModsState.State(order = listOf("a.zip")).isAuto)
        assertTrue(ModsState.State(order = listOf("a.zip"), autoSort = true).isAuto)
        assertFalse(ModsState.State(autoSort = false).isAuto)
    }

    @Test
    fun aChosenOrderIsKeptAndNewModsComeLast() {
        val shown = listOf("A.zip", "b.zip", "c.JAR", "d.modpack")
        var s = ModsState.State().moved(shown, "d.modpack", 0)
        assertEquals(listOf("d.modpack", "A.zip", "b.zip", "c.JAR"), s.order)
        assertEquals(false, s.autoSort)
        s = s.moved(s.order, "A.zip", 99)
        assertEquals(listOf("d.modpack", "b.zip", "c.JAR", "A.zip"), s.order)
        assertEquals(listOf("d.modpack", "b.zip", "c.JAR", "A.zip", "0new.zip"), ModsState.inChosenOrder(listOf("0new.zip", "A.zip", "b.zip", "c.JAR", "d.modpack"), s.order))
        invalid(ModsState.Reason.NO_SUCH_MOD) { s.moved(shown, "nope.zip", 0) }
    }

    @Test
    fun switchingAutoOffKeepsTheOrderInUseAndOnWorksItOutAgain() {
        val shown = listOf("big.zip", "mid.zip", "Alpha.zip", "small.zip")
        val off = ModsState.State().withAutoSort(false, shown)
        assertEquals(shown, off.order)
        assertFalse(off.isAuto)
        // Already manual: the order is not replaced by what is shown.
        assertEquals(listOf("x.zip"), ModsState.State(order = listOf("x.zip"), autoSort = false).withAutoSort(false, shown).order)
        assertTrue(off.withAutoSort(true, shown).isAuto)
    }

    @Test
    fun enabledModsApplyInTheAutomaticOrderOrTheSavedOne() {
        val d = dir()
        fun put(name: String, size: Int) = File(d, name).writeBytes(ByteArray(size))
        put("small.zip", 1)
        put("big.zip", 3)
        put("Alpha.zip", 1)
        put("off.zip", 1)
        val weight = mapOf("small.zip" to 1, "big.zip" to 3, "Alpha.zip" to 1, "off.zip" to 9)
        ModsState.update(d) { it.withEnabled(listOf("off.zip"), false) }
        assertEquals(listOf("big.zip", "Alpha.zip", "small.zip"), ModsState.enabledInApplyOrder(d) { weight.getValue(it.name) }.map { it.name })
        ModsState.update(d) { it.moved(listOf("big.zip", "Alpha.zip", "small.zip", "off.zip"), "small.zip", 0) }
        assertEquals(listOf("small.zip", "big.zip", "Alpha.zip"), ModsState.enabledInApplyOrder(d) { weight.getValue(it.name) }.map { it.name })
        put("new.zip", 1)
        assertEquals("new.zip", ModsState.enabledInApplyOrder(d) { 0 }.last().name)
    }

    @Test
    fun theFingerprintCountsOnlyEnabledModsAndAManualOrder() {
        val home = kotlin.io.path.createTempDirectory("home").toFile().apply { deleteOnExit() }
        val mods = File(home, "mods").apply { mkdirs() }
        File(mods, "a.zip").writeBytes(byteArrayOf(1))
        File(mods, "b.jar").writeBytes(byteArrayOf(1, 2))
        val both = ModsSync.modsFingerprint(home)
        assertTrue(both.contains("a.zip:") && both.contains("b.jar:") && !both.contains("#"))
        ModsState.update(mods) { it.withEnabled(listOf("a.zip"), false) }
        assertFalse(ModsSync.modsFingerprint(home).contains("a.zip"))
        ModsState.update(mods) { it.withEnabled(listOf("b.jar"), false) }
        assertEquals("", ModsSync.modsFingerprint(home))
        ModsState.update(mods) { it.withEnabled(listOf("a.zip", "b.jar"), true) }
        val manual = ModsState.update(mods) { it.moved(listOf("a.zip", "b.jar"), "b.jar", 0) }
        assertEquals(listOf("b.jar", "a.zip"), manual.order)
        assertTrue(ModsSync.modsFingerprint(home).endsWith("#b.jar,a.zip"))
        File(mods, ModsState.FILE).writeText("{ nope")
        assertTrue(ModsSync.modsFingerprint(home).endsWith("#?"))
    }

    @Test
    fun presetNamesAreTrimmedCheckedAndTheModpacksCannotBeTaken() {
        assertEquals("Quiet", ModsState.cleanPresetName("  Quiet  "))
        for (bad in listOf("", "   ", "a\nb", "x".repeat(61))) invalid(ModsState.Reason.NAME_INVALID) { ModsState.cleanPresetName(bad) }
        assertEquals(60, ModsState.cleanPresetName("x".repeat(60)).length)
        invalid(ModsState.Reason.NAME_IS_PACK) { ModsState.cleanPresetName("sirdank's modpack") }
        var s = ModsState.State().savedPreset("One", setOf("a.zip")).first.savedPreset("Two", setOf("b.zip")).first
        invalid(ModsState.Reason.NAME_TAKEN) { s.renamedPreset("One", "Two") }
        invalid(ModsState.Reason.NAME_IS_PACK) { s.renamedPreset("One", ModsState.PACK_PRESET) }
        invalid(ModsState.Reason.BUILTIN) { s.deletedPreset(ModsState.PACK_PRESET) }
        invalid(ModsState.Reason.NO_SUCH_PRESET) { s.deletedPreset("Nope") }
        s = s.renamedPreset("One", "Uno").first
        assertEquals(listOf("Two", "Uno"), s.presets.keys.toList())
    }

    @Test
    fun thePackPresetIsTheSyncedFilesStillHereAndIsNeverStored() {
        val d = dir(*files)
        File(d, ModsState.MANIFEST).writeText("b.zip\ngone.zip\n../x.zip\nnotes.txt\n")
        val synced = ModsState.syncedFiles(d)
        assertEquals(setOf("b.zip", "gone.zip"), synced)
        val list = ModsState.State().presetList(present(d), synced)
        assertEquals(1, list.size)
        assertEquals(ModsState.PACK_PRESET to true, list[0].name to list[0].builtin)
        assertEquals(setOf("b.zip"), list[0].files)
        assertTrue(ModsState.State().presetList(present(d), emptySet()).isEmpty())
        val saved = ModsState.State().savedPreset("Mine", setOf("A.zip")).first
        ModsState.write(d, saved)
        assertFalse(File(d, ModsState.FILE).readText().contains(ModsState.PACK_PRESET))
    }

    @Test
    fun activatingAPresetTurnsEveryOtherModOffAndThenReadsAsCurrent() {
        val d = dir(*files)
        File(d, ModsState.MANIFEST).writeText("b.zip\nd.modpack\n")
        val synced = ModsState.syncedFiles(d)
        val here = present(d)
        var s = ModsState.State()
        assertNull(s.currentPreset(here, synced))
        s = s.withPreset(ModsState.PACK_PRESET, here, synced)
        assertEquals(setOf("A.zip", "c.JAR"), s.disabled)
        assertEquals(ModsState.PACK_PRESET, s.currentPreset(here, synced))
        // A mod switched on by hand makes it Custom again, and so does a mod added later.
        assertNull(s.withEnabled(listOf("A.zip"), true).currentPreset(here, synced))
        assertNull(s.currentPreset(here + "new.zip", synced))
        invalid(ModsState.Reason.NO_SUCH_PRESET) { s.withPreset("Nope", here, synced) }
    }

    @Test
    fun aSavedPresetKeepsWhatWasOnAndReplacesTheSameName() {
        val d = dir(*files)
        val here = present(d)
        var s = ModsState.State().withEnabled(listOf("A.zip", "c.JAR"), false)
        val (withQuiet, name) = s.savedPreset("  Quiet ", s.enabledNow(here))
        assertEquals("Quiet", name)
        s = withQuiet.withEnabled(listOf("A.zip", "c.JAR"), true)
        assertEquals(here, s.enabledNow(here))
        s = s.withPreset("Quiet", here, emptySet())
        assertEquals(setOf("b.zip", "d.modpack"), s.enabledNow(here))
        assertEquals("Quiet", s.currentPreset(here, emptySet()))
        s = s.withEnabled(listOf("A.zip"), true).savedPreset("Quiet", s.enabledNow(here) + "A.zip").first
        assertEquals(setOf("A.zip", "b.zip", "d.modpack"), s.presets["Quiet"])
        // A preset holds no order.
        assertTrue(s.order.isEmpty())
    }

    @Test
    fun forgettingAModTakesItOutOfEverythingTheStateKeeps() {
        val s = ModsState.parse(fixture("mods-state-full.json")).forget("Old Look.zip")
        assertFalse("Old Look.zip" in s.disabled)
        assertFalse("Old Look.zip" in s.order)
        assertTrue(s.presets.values.none { "Old Look.zip" in it })
        assertEquals(setOf("Pack.modpack"), s.presets["Quiet"])
    }

    @Test
    fun fileNameChecks() {
        for (ok in listOf("a.zip", "A.JAR", "x y.modpack")) assertTrue(ok, ModsState.isModFileName(ok))
        for (bad in listOf("", ".hidden.zip", "a/b.zip", "a\\b.zip", "notes.txt", "a.zip.part")) assertFalse(bad, ModsState.isModFileName(bad))
    }
}
