package dev.antite.browser.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class SessionTest {
    private class Entry(n: Long, override val incognito: Boolean = false, override val container: ContainerId? = null) : SessionTab {
        override val id = TabId(n)
        override var savedPosition: Int? = null
        override val parentId = null
        override val lastUsed = 0L
        override val url = "https://example.com/"
        override val title = ""
        override val state = null
        override val restoredFrom = null
        override val desktop = false
        override val category = null
    }

    @Test
    fun restoreFiltersBeforeInserting() {
        val existing = Entry(1)
        val tabs = mutableListOf(existing)
        val left = Entry(2)
        val right = Entry(3)
        val rows = listOf(PlacedTab(-1, left), PlacedTab(0, Entry(1)), PlacedTab(1, Entry(4, true)),
            PlacedTab(2, Entry(3, container = ContainerId("removed"))), PlacedTab(99, right))
        assertSame(right, restoreTabs(tabs, rows) { it != null })
        assertEquals(listOf(left, existing, right), tabs)
        assertNull(restoreTabs(tabs, rows) { it != null })
        assertEquals(listOf(1 to existing), groupSession(listOf(Entry(4, true), existing)) { "-" }["-"])
    }

    @Test
    fun unlockAfterSavingVisibleTabsKeepsLegacyGaps() {
        val tabs = mutableListOf<Entry>()
        val first = Entry(2)
        val second = Entry(3)
        val third = Entry(4)
        restoreTabs(tabs, listOf(PlacedTab(2, second))) { false }
        assertEquals(listOf(2 to second), groupSession(tabs) { "-" }["-"])
        restoreTabs(tabs, listOf(PlacedTab(1, first), PlacedTab(3, third))) { false }
        assertEquals(listOf(first, second, third), tabs)
        tabs.reverse()
        assertEquals(listOf(0 to third, 1 to second, 2 to first), groupSession(tabs) { "-" }["-"])
    }

    @Test
    fun subfolderUsesUtf8Limit() {
        assertNull(DownloadSubfolder.parse("漢".repeat(81)))
        assertEquals("a/b", DownloadSubfolder.parse(" a / b ").toString())
    }
}
