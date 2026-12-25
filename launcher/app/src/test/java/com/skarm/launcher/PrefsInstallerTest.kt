package com.skarm.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PrefsInstallerTest {
    @get:Rule val folder = TemporaryFolder()

    private fun prefs(vararg entries: Pair<String, String>) = entries.joinToString("", "<map MAP_XML_VERSION=\"1.0\">\n", "</map>\n") {
        "  <entry key=\"${it.first}\" value=\"${it.second}\"/>\n"
    }

    private fun value(text: String, key: String) = Regex("key=\"$key\" value=\"([^\"]*)\"").findAll(text).map { it.groupValues[1] }.toList()

    @Test
    fun graphicsAreSetAndNothingElseChanges() {
        val old = prefs("auto_target" to "true", "compatibility_mode" to "true", "render_effects" to "false", "render_quality" to "LOW")
        val new = prefs("auto_target" to "true", "compatibility_mode" to "false", "render_effects" to "true", "render_quality" to "HIGH")
        assertEquals(new, PrefsInstaller.migrated(old, setGraphics = true))
        assertEquals(old, PrefsInstaller.migrated(old, setGraphics = false))
    }

    @Test
    fun missingKeysAreAdded() {
        val new = PrefsInstaller.migrated(prefs("music_volume" to "0.5"), setGraphics = true)
        assertEquals(listOf("false"), value(new, "compatibility_mode"))
        assertEquals(listOf("false"), value(new, "auto_target"))
        assertEquals(listOf("true"), value(new, "render_effects"))
        assertEquals(listOf("HIGH"), value(new, "render_quality"))
        assertEquals(listOf("0.5"), value(new, "music_volume"))
    }

    @Test
    fun damagedFileIsLeftAlone() {
        assertEquals("<map", PrefsInstaller.migrated("<map", setGraphics = true))
        val file = File(folder.root, "projectx/prefs.xml").apply { parentFile!!.mkdirs() }
        file.writeText("<map")
        PrefsInstaller.seedDefaults(folder.root)
        assertEquals("<map", file.readText())
        assertTrue(!File(folder.root, PrefsInstaller.GRAPHICS_MARKER).exists())
    }

    @Test
    fun onlyTheFirstLaunchAfterTheUpdateSetsThem() {
        val file = File(folder.root, "projectx/prefs.xml").apply { parentFile!!.mkdirs() }
        file.writeText(prefs("auto_target" to "true", "compatibility_mode" to "true", "render_quality" to "LOW"))
        PrefsInstaller.seedDefaults(folder.root)
        assertEquals(listOf("false"), value(file.readText(), "compatibility_mode"))
        assertEquals(listOf("HIGH"), value(file.readText(), "render_quality"))
        val chosen = prefs("auto_target" to "true", "compatibility_mode" to "true", "render_effects" to "false", "render_quality" to "LOW")
        file.writeText(chosen)
        PrefsInstaller.seedDefaults(folder.root)
        assertEquals(chosen, file.readText())
    }

    @Test
    fun freshInstallStartsWithThemAndKeepsAPlayersChoice() {
        PrefsInstaller.seedDefaults(folder.root)
        val file = File(folder.root, "projectx/prefs.xml")
        assertEquals(listOf("false"), value(file.readText(), "compatibility_mode"))
        assertEquals(listOf("true"), value(file.readText(), "render_effects"))
        assertEquals(listOf("HIGH"), value(file.readText(), "render_quality"))
        file.writeText(file.readText().replace("mode\" value=\"false", "mode\" value=\"true"))
        PrefsInstaller.seedDefaults(folder.root)
        assertEquals(listOf("true"), value(file.readText(), "compatibility_mode"))
    }
}
