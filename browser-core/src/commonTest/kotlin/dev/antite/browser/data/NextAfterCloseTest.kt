package dev.antite.browser.data

import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.Test

class NextAfterCloseTest {
    private class Entry(
        override val id: TabId,
        override val incognito: Boolean,
        override val parentId: TabId?,
        override val lastUsed: Long,
    ) : SelectableTab

    private fun tab(id: Long, incognito: Boolean = false, parent: Long = 0L, used: Long = 0L) =
        Entry(TabId(id), incognito, parent.takeIf { it != 0L }?.let(::TabId), used)

    @Test
    fun theOpenerComesFirst() {
        val a = tab(1); val b = tab(2); val c = tab(3, parent = 1)
        assertSame(a, nextAfterClose(listOf(a, b), c, 2))
    }

    @Test
    fun elseTheNearestBeforeThenAfter() {
        val a = tab(1); val b = tab(2); val c = tab(3); val d = tab(4)
        assertSame(b, nextAfterClose(listOf(a, b, d), c, 2))
        assertSame(b, nextAfterClose(listOf(b, c, d), a, 0))
    }

    @Test
    fun staysOnItsSideOfIncognito() {
        val n = tab(1); val i1 = tab(2, incognito = true); val closed = tab(3, incognito = true); val n2 = tab(4)
        assertSame(i1, nextAfterClose(listOf(n, i1, n2), closed, 2))
        val normal = tab(5)
        assertSame(n, nextAfterClose(listOf(i1, n), normal, 1))
    }

    @Test
    fun theLastIncognitoGoesToTheLastUsedNormalTab() {
        val old = tab(1, used = 10); val recent = tab(2, used = 20); val closed = tab(3, incognito = true)
        assertSame(recent, nextAfterClose(listOf(old, recent), closed, 2))
        assertNull(nextAfterClose(emptyList(), closed, 0))
    }

    @Test
    fun cancellingCategoryUnlockRespectsTheFallbackPreference() {
        val available = tab(1, used = 10)
        val privateTab = tab(2, incognito = true, used = 20)
        val locked = tab(3, used = 30)
        val tabs = listOf(available, privateTab, locked)
        assertSame(available, fallbackTab(tabs, alwaysNew = false) { it !== locked })
        assertNull(fallbackTab(tabs, alwaysNew = true) { it !== locked })
        assertNull(fallbackTab(listOf(privateTab, locked), alwaysNew = false) { it !== locked })
    }

    @Test
    fun closingATabSkipsALockedOpenerAndLockedNeighbours() {
        val available = tab(1)
        val opener = tab(2)
        val closed = tab(3, parent = 2)
        val locked = tab(4)
        assertSame(available, nextAfterClose(listOf(available, opener, locked), closed, 2) { it === available })
    }
}
