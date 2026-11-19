package dev.antite.browser

import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.HistoryStore
import dev.antite.browser.data.Tab
import dev.antite.browser.data.TabStore
import dev.antite.browser.l10n.T

// Tabs on the disk are under the keys of their categories (TabStore): with a password on the key ring they come only
// after it. What the browser shows before it is a setting: the password at once, the last tab outside locked
// categories, or a new tab in "All".

object LockedStart {
    const val PREF = "lockedStart"
    const val PASSWORD = 0
    const val LAST = 1
    const val NEW = 2
}

private val Browser.lockedStart get() = prefs.int(LockedStart.PREF, LockedStart.PASSWORD)

private fun Browser.tabNames() = listOf(HistoryStore.NONE) + categories.list.map { it.id.value }

// Tabs of every category whose key can be had now and that were not read yet, put back where they were. With no tab
// shown yet, the one selected before is.
fun Browser.loadAvailableTabs() {
    val more = store.load(tabNames())
    val known = tabs.map { it.id }.toSet()
    val fresh = more.tabs.filter { it.tab.id !in known }
    for (p in fresh) tabs.add(p.pos.coerceIn(0, tabs.size), p.tab)
    val placeholder = current?.takeIf { lockedStart == LockedStart.PASSWORD && Urls.isBlank(it.url) && fresh.isNotEmpty() }
    if (current == null || placeholder != null) {
        val sel = tabs.firstOrNull { it.id == more.selected } ?: fresh.lastOrNull()?.tab ?: tabs.lastOrNull()
        if (sel != null && sel !== current) switchTo(sel)
        placeholder?.let { if (it !== current) closeTab(it) }
    }
    if (fresh.isNotEmpty()) scheduleSave()
}

fun Browser.restoreTabs() {
    store.dropOldThumbs(categories.list.filter { categoryLocked(it.id) }.map { it.id.value })
    loadAvailableTabs()
    if (!ring.unlocked) enterLocked()
}

// A tab goes into a locked category only once it is open: its tabs are written under its key, read first.
fun Browser.moveToCategory(t: Tab, category: CategoryId?) {
    if (t.incognito) return
    val c = categories.byId(category)
    if (c != null && categoryLocked(c.id)) return unlockCategory(c) { moveToCategory(t, category) }
    t.category = category
    scheduleSave()
}

fun Browser.enterLocked() {
    when (lockedStart) {
        LockedStart.LAST -> {
            val t = store.loadLast()?.takeIf { l -> tabs.none { it.id == l.id } }
            if (t != null) {
                tabs.add(t)
                switchTo(t)
            } else if (current == null) newTabAndFocus(false, null)
        }
        LockedStart.NEW -> if (current == null) newTabAndFocus(false, null)
        else -> askPassword(T.keysUnlock, { loadAvailableTabs() }, { if (current == null) newTabAndFocus(false, null) })
    }
}

// The tab shown before the password next time: the last used outside incognito and locked categories.
internal fun Browser.lastToKeep(): TabStore.Keep {
    if (!ring.mode.usesPassword || lockedStart != LockedStart.LAST) return TabStore.Keep.None
    val t = tabs.filter { !it.incognito && categories.byId(it.category ?: return@filter true)?.locked != true }.maxByOrNull { it.lastUsed }
    return if (t != null) TabStore.Keep.This(t) else TabStore.Keep.Same
}

// The key ring locks: the tabs are written while their keys are still there, then leave memory; coming back shows
// what the setting says, as at the start.
internal fun Browser.dropTabsForLock() {
    captureThumb(current)
    saveNow()
    store.flush()
    store.unload()
    val gone = tabs.filter { !it.incognito }
    if (current?.incognito != true) {
        engineView?.show(null)
        current = null
    }
    for (t in gone) {
        t.engineTab?.close()
        t.engineTab = null
        tabs.remove(t)
    }
}

// Back after the lock emptied the tabs: what the locked start says, as at the start.
fun Browser.reenter() {
    if (!store.emptied) return
    store.emptied = false
    if (ring.unlocked) loadAvailableTabs() else enterLocked()
}
