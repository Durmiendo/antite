package dev.antite.browser.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreTest {
    @Test
    fun idsAndOverflow() {
        assertNull(CategoryId.parse("../work"))
        assertNull(CategoryId.parse("a".repeat(65)))
        assertNull(ContainerId.parse(""))
        assertEquals("c:work", TabsPage.Of(CategoryId("work")).key)
        val ids = StoredEntryIds { 5L }
        assertEquals(5L, ids.next(emptyList()))
        assertEquals(6L, ids.next(emptyList()))
        assertEquals(3L, ids.next(listOf(1L, 2L, Long.MAX_VALUE)))
    }

    @Test
    fun skippedVersionsAndOptIn() {
        val new = ReviewGroup.New
        assertTrue(ReviewPolicy.pending(new, 21, 20) { null }.isEmpty())
        assertTrue(ReviewPolicy.pending(new, 18, 20) { null }.isEmpty())
        assertTrue(ReviewPolicy.pending(new, 18, 24, 21) { null }.isEmpty())
        assertTrue(ReviewPolicy.pending(new, 18, 24) { false }.isEmpty())
        assertEquals(ReviewToggle.Wrap, ReviewPolicy.pending(new, 18, 24) { null }.single().toggle)
        val items = ReviewPolicy.pending(ReviewGroup.Recommendations, 18, 24) { null }
        assertEquals(ReviewToggle.Https, items.single().toggle)
        assertTrue(ReviewPolicy.changes(items, mapOf(ReviewToggle.Wrap to false)).isEmpty())
        assertEquals(items, ReviewPolicy.changes(items, mapOf(ReviewToggle.Https to true)))
    }
}
