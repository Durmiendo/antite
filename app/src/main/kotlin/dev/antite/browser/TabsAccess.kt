package dev.antite.browser

import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.HistoryStore
import dev.antite.browser.data.Options
import dev.antite.browser.data.NtpStore
import dev.antite.browser.data.Entry
import dev.antite.browser.data.Site
import dev.antite.browser.data.fallbackTab
import dev.antite.browser.data.Tab
import dev.antite.browser.data.TabStore
import dev.antite.browser.l10n.T
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

// Tabs on the disk are under the keys of their categories (TabStore): with a password on the key ring they come only
// after it. What the browser shows before it is a setting: the password at once, the last tab outside locked
// categories, or a new uncategorized tab.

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
fun Browser.loadAvailableTabs(replacePlaceholder: Boolean = false) {
    moveOldHistory()
    val more = TabTiming.stage("disk") { store.load(tabNames()) }
    val known = tabs.map { it.id }.toSet()
    val fresh = more.tabs.filter { it.tab.id !in known }
    for (p in fresh) tabs.add(p.pos.coerceIn(0, tabs.size), p.tab)
    val placeholder = current?.takeIf { replacePlaceholder && Urls.isBlank(it.url) && fresh.isNotEmpty() }
    if (current == null || placeholder != null) {
        val sel = tabs.firstOrNull { it.id == more.selected } ?: if (categoryToResume != null) {
            fallbackTab(tabs, alwaysNew = false) { !tabLocked(it) }
        } else fresh.lastOrNull()?.tab ?: tabs.lastOrNull()
        if (sel != null && sel !== current) switchTo(sel)
        placeholder?.let { if (it !== current) closeTab(it) }
    }
    if (fresh.isNotEmpty()) scheduleSave()
}

private fun Browser.moveOldHistory() {
    if (prefs.bool("historyMoved", false)) return
    val targets = listOf<CategoryId?>(null) + categories.list.map { it.id }
    activity.lifecycleScope.launch {
        db.io {
            if (prefs.bool("historyMoved", false)) return@io
            val pages = oldHistory()
            val moved = pages.isEmpty() || historyOr(false) {
                targets.forEach { import(it, pages) }
                true
            }
            if (moved) {
                dropOldHistory()
                prefs.edit { putBoolean("historyMoved", true) }
            }
        }
    }
}

fun Browser.restoreTabs() {
    store.dropOldThumbs(categories.list.filter { categoryLocked(it.id) }.map { it.id.value })
    loadAvailableTabs()
    if (!ring.unlocked) enterLocked()
}

internal fun Browser.loadThumb(t: Tab) {
    if (t.incognito || tabLocked(t) || t.thumb != null || t.thumbRequested) return
    val category = t.category
    val generation = t.sessionGeneration
    t.thumbRequested = true
    activity.lifecycleScope.launch {
        val preview = store.loadThumb(category, t.id)
        if (t.sessionGeneration != generation) return@launch
        t.thumbRequested = false
        if (t.category == category && !tabLocked(t) && t.thumb == null) t.thumb = preview
    }
}

internal fun Browser.captureSoon(t: Tab, delayMs: Long, onlyWhenLoaded: Boolean) {
    if (t !== current) return
    val generation = t.sessionGeneration
    main.postDelayed({
        if (t === current && generation == t.sessionGeneration && !(onlyWhenLoaded && t.loading)) captureThumb(t)
    }, delayMs)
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
        else -> askPassword(T.keysUnlock, { loadAvailableTabs(replacePlaceholder = true) }, { if (current == null) newTabAndFocus(false, null) })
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

internal data class NtpContent(val category: CategoryId?, val pins: List<Entry>, val frequent: List<Site>)

internal suspend fun Browser.loadNtp(tab: Tab) {
    val category = tab.category
    if (tab.incognito || categoryLocked(category)) return
    val version = locks.categoryVersion(category)
    val count = prefs.pick("ntpFrequent", Options.frequentSites, 3, Options.customFrequent)
    val name = HistoryStore.nameOf(category)
    val (pins, frequent) = db.io {
        moveOldPages()
        val list = ntp.pins(listOf(name))
        val hidden = ntp.hidden(name)
        list to historyOr(emptyList()) { frequent(category, hidden + list.map { Urls.host(it.url) }, count) }
    }
    if (current === tab && tab.category == category && locks.categoryAccess(category, version)) {
        ntpContent = NtpContent(category, pins, frequent)
    }
}

// Closed tabs, pins and hidden sites from before the sealed stores move in as the keys come; the old rows go. On the
// database's thread.
private fun Browser.moveOldPages() {
    var moved = false
    val oldClosed = db.closed(null)
    if (oldClosed.isNotEmpty() && closedTabs.import(oldClosed)) {
        db.clearClosed()
        moved = true
    }
    val pins = db.pins()
    val hidden = prefs.stringSet("hiddenHosts")
    if (pins.isNotEmpty() || hidden.isNotEmpty()) {
        var all = true
        for (n in tabNames()) {
            val mine = pins.filter { p -> (p.extra?.takeIf { categories.byId(CategoryId.parse(it)) != null } ?: HistoryStore.NONE) == n }
            if (ntp.moveOld(n, mine, hidden)) mine.forEach { db.deletePin(it.id) } else all = false
        }
        if (all) prefs.edit { remove("hiddenHosts") }
        moved = moved || pins.isNotEmpty()
    }
    if (moved) db.vacuum()
}

fun Browser.changeNtp(category: CategoryId?, write: NtpStore.(name: String) -> Unit) {
    if (categoryLocked(category)) return
    val name = HistoryStore.nameOf(category)
    activity.lifecycleScope.launch {
        db.io { if (!categoryLocked(category)) ntp.write(name) }
        ntpRevision++
    }
}

fun Browser.selectNtpCategory(tab: Tab, category: CategoryId?, cancelled: () -> Unit) {
    fun select() {
        if (current !== tab || !Urls.isBlank(tab.url) || tab.incognito || categoryLocked(category)) return cancelled()
        val container = categories.byId(category)?.container?.takeIf { containers.byId(it) != null }
        tab.category = category
        if (tab.container != container) {
            tab.container = container
            tab.state = null
            engineView?.show(null)
            tab.engineTab?.close()
            tab.engineTab = null
            switchTo(tab)
        }
        suggestQuery = ""
        urlFocused = false
        scheduleSave()
    }
    val target = categories.byId(category)
    if (category != null && target == null) return cancelled()
    if (target != null && categoryLocked(category)) unlockCategory(target, cancelled, ::select) else select()
}

// What was read with the keys leaves memory with them; read again once they are back.
internal fun Browser.recryptPages() = tabFiles.recrypt(tabNames(), listOf("closed", "ntp", "icons"))

internal fun Browser.closeSealedPages() {
    invalidateSealedPages()
    closedTabs.close()
    ntp.close()
}

internal fun Browser.invalidateSealedPages() {
    ntpContent = null
    ntpRevision++
    icons.close()
}
