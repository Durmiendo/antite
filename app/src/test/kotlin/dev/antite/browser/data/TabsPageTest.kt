package dev.antite.browser.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabsPageTest {
    private val work = CategoryId("work")
    private val personal = CategoryId("personal")

    @Test
    fun allIsOptionalAndAppearsNextToUnsorted() {
        val categories = listOf(work, personal)
        val rest = listOf(TabsPage.Of(work), TabsPage.Of(personal), TabsPage.Incognito)
        assertEquals(listOf(TabsPage.Unsorted) + rest, TabsPage.ordered(categories, showAll = false))
        assertEquals(listOf(TabsPage.Unsorted, TabsPage.All) + rest, TabsPage.ordered(categories, showAll = true))
    }

    @Test
    fun opensOnThePageOfTheCurrentTab() {
        assertEquals(TabsPage.Unsorted, TabsPage.forTab(false, null))
        assertEquals(TabsPage.Of(work), TabsPage.forTab(false, work))
        assertEquals(TabsPage.Incognito, TabsPage.forTab(true, null))
    }

    @Test
    fun pagesShowOnlyTheirUnlockedTabs() {
        assertTrue(TabsPage.Unsorted.shows(false, null, false))
        assertFalse(TabsPage.Unsorted.shows(false, work, false))
        assertFalse(TabsPage.Unsorted.shows(true, null, false))
        assertTrue(TabsPage.All.shows(false, null, false))
        assertTrue(TabsPage.All.shows(false, work, false))
        assertFalse(TabsPage.All.shows(false, work, true))
        assertFalse(TabsPage.All.shows(true, null, false))
        assertTrue(TabsPage.Of(work).shows(false, work, false))
        assertFalse(TabsPage.Of(work).shows(false, personal, false))
        assertFalse(TabsPage.Of(work).shows(false, work, true))
        assertTrue(TabsPage.Incognito.shows(true, null, false))
        assertFalse(TabsPage.Incognito.shows(true, null, true))
    }

    @Test
    fun droppingOnlyMovesAnOrdinaryTabBetweenDifferentCategories() {
        assertTrue(TabsPage.Unsorted.acceptsDrop(false, work))
        assertFalse(TabsPage.Unsorted.acceptsDrop(false, null))
        assertTrue(TabsPage.Of(work).acceptsDrop(false, null))
        assertTrue(TabsPage.Of(work).acceptsDrop(false, personal))
        assertFalse(TabsPage.Of(work).acceptsDrop(false, work))
        assertFalse(TabsPage.Of(work).acceptsDrop(true, null))
        assertFalse(TabsPage.All.acceptsDrop(false, work))
        assertFalse(TabsPage.Incognito.acceptsDrop(false, work))
    }
}
