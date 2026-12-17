package com.skarm.launcher

import com.skarm.launcher.ModsList.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Mods page filters. The same cases run on iOS (SKModsListTests.m). */
class ModsListTest {
    private fun item(file: String, enabled: Boolean = true, warning: Boolean = false, vararg tags: String, author: String = "") =
        ModsList.Item(file, file.substringBefore('.'), enabled, warning, tags.toSet(), ModsList.searchText(file.substringBefore('.'), file, author, "", tags.toList()))

    private val items = listOf(
        item("Alpha.zip", true, false, "textures"),
        item("Beta.zip", false, true, "audio", "textures"),
        item("Gamma.modpack", true, true, "modpack", "code"),
        item("Delta.jar", false, false, "code", author = "Sam"),
    )

    private fun files(list: List<ModsList.Item>) = list.map { it.file }

    @Test
    fun aModMustPassAllThreeFilters() {
        assertEquals(4, ModsList.shown(items, Status.ALL, "", "").size)
        assertEquals(listOf("Alpha.zip", "Gamma.modpack"), files(ModsList.shown(items, Status.ENABLED, "", "")))
        assertEquals(listOf("Beta.zip", "Delta.jar"), files(ModsList.shown(items, Status.DISABLED, "", "")))
        assertEquals(listOf("Beta.zip", "Gamma.modpack"), files(ModsList.shown(items, Status.WARNINGS, "", "")))
        assertEquals(listOf("Alpha.zip"), files(ModsList.shown(items, Status.ENABLED, "textures", "")))
        assertEquals(listOf("Delta.jar"), files(ModsList.shown(items, Status.DISABLED, "code", "SAM ")))
    }

    @Test
    fun searchLooksInTitleFileAuthorDescriptionAndTags() {
        assertEquals(listOf("Delta.jar"), files(ModsList.shown(items, Status.ALL, "", "sam")))
        assertEquals(listOf("Beta.zip"), files(ModsList.shown(items, Status.ALL, "", "AUDIO")))
        assertEquals(listOf("Gamma.modpack"), files(ModsList.shown(items, Status.ALL, "", "  .modpack")))
        assertTrue(ModsList.shown(items, Status.ALL, "", "nothing like this").isEmpty())
    }

    @Test
    fun aCountSaysWhatTheChipWouldListGivenTheOtherTwoFilters() {
        assertEquals(1, ModsList.statusCount(items, Status.WARNINGS, "textures", ""))
        assertEquals(2, ModsList.statusCount(items, Status.ENABLED, "", ""))
        assertEquals(1, ModsList.tagCount(items, Status.ENABLED, "code", ""))
        assertEquals(2, ModsList.tagCount(items, Status.ALL, "textures", ""))
    }

    @Test
    fun aFilterWithNothingBehindItFallsBackToAll() {
        val clean = items.map { item(it.file, it.enabled, false) }
        assertEquals(Status.ALL, ModsList.effectiveStatus(clean, Status.WARNINGS))
        assertEquals(Status.WARNINGS, ModsList.effectiveStatus(items, Status.WARNINGS))
        assertEquals("", ModsList.effectiveTag(items, "text"))
        assertEquals("audio", ModsList.effectiveTag(items, "audio"))
    }

    @Test
    fun typesListedAreOnlyThoseThatExistInAFixedOrder() {
        assertEquals(listOf("modpack", "code", "textures", "audio"), ModsList.tagsPresent(items).map { it.id })
        assertTrue(ModsList.tagsPresent(emptyList()).isEmpty())
    }

    @Test
    fun filteringIsAnyNonDefaultFilter() {
        assertFalse(ModsList.isFiltering(Status.ALL, "", "  "))
        assertTrue(ModsList.isFiltering(Status.ALL, "code", ""))
        assertTrue(ModsList.isFiltering(Status.DISABLED, "", ""))
        assertTrue(ModsList.isFiltering(Status.ALL, "", "x"))
    }
}
