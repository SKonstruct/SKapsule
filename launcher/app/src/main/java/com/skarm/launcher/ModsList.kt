package com.skarm.launcher

/**
 * The Mods page's three filters, as SKradle's `ModsPage.qml`: one status, one type and the search text, and a mod must pass
 * all three. The number on each status or type counts what it would list given the other two, so a number always matches
 * the list. SKapsule-iOS's `SKModsList` keeps the same rules.
 */
object ModsList {
    enum class Status { ALL, ENABLED, DISABLED, WARNINGS }

    class Item(val file: String, val title: String, val enabled: Boolean, val warning: Boolean, val tags: Set<String>, val search: String)

    /** Lower case, the one string the search box looks in. */
    fun searchText(title: String, file: String, author: String, description: String, tags: Collection<String>): String =
        "$title $file $author $description ${tags.joinToString(" ")}".lowercase()

    private fun passStatus(i: Item, s: Status) = when (s) {
        Status.ALL -> true
        Status.ENABLED -> i.enabled
        Status.DISABLED -> !i.enabled
        Status.WARNINGS -> i.warning
    }

    private fun passTag(i: Item, tag: String) = tag.isEmpty() || tag in i.tags

    private fun passText(i: Item, needle: String) = needle.isEmpty() || needle in i.search

    fun needle(query: String) = query.trim().lowercase()

    /** A Warnings filter whose mods are all gone falls back to All, and so does a type nobody has. */
    fun effectiveStatus(items: List<Item>, status: Status) = if (status == Status.WARNINGS && items.none { it.warning }) Status.ALL else status

    fun effectiveTag(items: List<Item>, tag: String) = if (tag.isNotEmpty() && items.none { tag in it.tags }) "" else tag

    fun shown(items: List<Item>, status: Status, tag: String, query: String): List<Item> {
        val n = needle(query)
        return items.filter { passStatus(it, status) && passTag(it, tag) && passText(it, n) }
    }

    fun statusCount(items: List<Item>, status: Status, tag: String, query: String): Int = shown(items, status, tag, query).size

    fun tagCount(items: List<Item>, status: Status, tag: String, query: String): Int = shown(items, status, tag, query).size

    fun isFiltering(status: Status, tag: String, query: String) = status != Status.ALL || tag.isNotEmpty() || needle(query).isNotEmpty()

    /** The types that exist among the mods, in a fixed order. */
    fun tagsPresent(items: List<Item>): List<ModsScan.Tag> = ModsScan.Tag.values().filter { t -> items.any { t.id in it.tags } }
}
