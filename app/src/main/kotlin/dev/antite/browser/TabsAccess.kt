package dev.antite.browser

import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.HistoryStore
import dev.antite.browser.data.Options
import dev.antite.browser.data.Secure
import dev.antite.browser.data.NtpStore
import dev.antite.browser.data.Entry
import dev.antite.browser.data.Site
import dev.antite.browser.data.fallbackTab
import dev.antite.browser.data.Tab
import dev.antite.browser.data.TabStore
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

// Tabs on the disk are under the keys of their categories (TabStore): with a password on the key ring they come only
// after it. What the browser shows before it is a setting: the password at once, the last tab outside locked
// categories, or a new uncategorized tab.

object LockedStart {
    const val PREF = "lockedStart"
    const val PASSWORD = 0
    const val LAST = 1
    const val NEW = 2
}

internal fun Browser.createTabStore() = TabStore(
    Secure.disk(activity), activity.filesDir, { categoryKeys.key(it) }, { Secure.cipher(activity) }, Secure.LastTab,
).also { store -> store.onSaveFailure = { main.post { toast(T.tabsSaveFailed) } } }

private val Browser.lockedStart get() = prefs.int(LockedStart.PREF, LockedStart.PASSWORD)

internal fun Browser.tabNames() = listOf(HistoryStore.NONE) + categories.list.map { it.id.value }

// Tabs of every category whose key can be had now and that were not read yet, put back where they were. With no tab
// shown yet, the one selected before is.
fun Browser.loadAvailableTabs(replacePlaceholder: Boolean = false) {
    moveOldHistory()
    val more = TabTiming.stage("disk") { store.load(tabNames()) }
    val known = tabs.mapTo(HashSet()) { it.id }
    val fresh = more.tabs.filter { !containers.deleted(it.tab.container) && known.add(it.tab.id) }
    for (p in fresh) tabs.add(p.pos.coerceIn(0, tabs.size), p.tab)
    val placeholder = current?.takeIf { replacePlaceholder && Urls.isBlank(it.url) && fresh.isNotEmpty() }
    if (current == null || placeholder != null) {
        val sel = tabs.firstOrNull { it.id == more.selected } ?: if (categoryToResume != null) {
            fallbackTab(tabs, alwaysNew = false) { !tabLocked(it) }
        } else fresh.lastOrNull()?.tab ?: tabs.lastOrNull()
        if (sel != null && sel !== current) switchTo(sel)
        placeholder?.let { if (it !== current) closeTab(it) }
    }
    if (more.tabs.isNotEmpty()) scheduleSave()
}

private fun Browser.moveOldHistory() {
    if (categories.loadError != null || prefs.bool("historyMoved", false)) return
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
    if (categories.loadError != null) toast(categoryStorageError())
    store.dropOldThumbs(categories.list.filter { categoryLocked(it.id) }.map { it.id.value })
    loadAvailableTabs()
    if (!ring.unlocked) enterLocked()
}

internal fun Browser.loadThumb(t: Tab) {
    if (t.incognito || tabLocked(t) || t.thumb != null || t.thumbRequested) return
    val category = t.category
    val generation = t.previewRevision
    t.thumbRequested = true
    activity.lifecycleScope.launch {
        val preview = store.loadThumb(category, t.id)
        if (t.previewRevision != generation) return@launch
        t.thumbRequested = false
        if (t.category == category && !tabLocked(t) && t.thumb == null) t.thumb = preview
    }
}

internal fun Browser.captureSoon(t: Tab, delayMs: Long, onlyWhenLoaded: Boolean) {
    if (t !== current) return
    val request = ++t.previewRevision
    t.thumbRequested = false
    main.postDelayed({
        if (t === current && request == t.previewRevision && !(onlyWhenLoaded && t.loading)) captureThumb(t)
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
            val t = store.loadLast()?.takeIf { l -> !containers.deleted(l.container) && tabs.none { it.id == l.id } }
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

internal suspend fun saveLatest(revision: () -> Long, save: () -> Deferred<Boolean>): Boolean {
    do {
        val saving = save()
        val snapshot = revision()
        if (!saving.await()) return false
    } while (snapshot != revision())
    return true
}

internal fun Browser.saveBeforeLeaving(done: () -> Unit) = activity.lifecycleScope.launch {
    if (leaving) return@launch
    leaving = true
    try {
        val saved = catching {
            saveLatest({ saveRevision }) {
                val required = if (ring.unlocked) {
                    val occupied = tabs.filterNot { it.incognito }.mapTo(HashSet()) { HistoryStore.nameOf(it.category) }
                    openCategories().map { HistoryStore.nameOf(it) }.filterTo(HashSet()) { store.isLoaded(it) || it in occupied }
                } else emptySet()
                saveNow(required)
            }
        }.getOrDefault(false)
        if (!saved || store.pending()) return@launch toast(T.tabsSaveFailed)
        done()
    } finally {
        leaving = false
    }
}

private fun Browser.saveForLock() {
    catching {
        val saving = saveNow(forLock = true)
        runBlocking { saving.await() }
    }.onFailure { toast(T.tabsSaveFailed) }
}

// The key ring locks: the tabs are written while their keys are still there, then leave memory; coming back shows
// what the setting says, as at the start.
internal fun Browser.dropTabsForLock() {
    captureThumb(current)
    saveForLock()
    store.unload()
    val gone = tabs.filter { !it.incognito }
    if (current?.incognito != true) {
        engineView?.show(null)
        current = null
    }
    for (t in gone) {
        t.releaseSession()
        tabs.remove(t)
    }
}

// Back after the lock emptied the tabs: what the locked start says, as at the start.
fun Browser.reenter() {
    if (!store.emptied) return
    store.emptied = false
    if (ring.unlocked) loadAvailableTabs() else enterLocked()
}

internal data class NtpPins(val items: List<Entry>, val hidden: Set<String>, val unreadable: Boolean)

internal suspend fun Browser.loadNtpPins(tab: Tab, category: CategoryId?) = readNtp(tab, category) {
    val name = HistoryStore.nameOf(category)
    catching { NtpPins(ntp.pins(listOf(name)), ntp.hidden(name), false) }.getOrElse { error ->
        android.util.Log.w("Antite", "start page unavailable for $name", error)
        NtpPins(emptyList(), emptySet(), true)
    }
}

internal suspend fun Browser.loadNtpFrequent(tab: Tab, category: CategoryId?, pins: NtpPins): List<Site> {
    val count = prefs.pick("ntpFrequent", Options.frequentSites, 3, Options.customFrequent)
    val hidden = pins.hidden + pins.items.map { Urls.host(it.url) }
    return readNtp(tab, category) {
        if (tab.category == category) historyOr(emptyList()) { frequent(category, hidden, count) } else emptyList()
    }.orEmpty()
}

private suspend fun <T> Browser.readNtp(tab: Tab, category: CategoryId?, read: () -> T): T? {
    if (current !== tab || tab.incognito || categoryLocked(category)) return null
    val version = locks.categoryVersion(category)
    val revision = ntpRevision
    val content = db.io { if (locks.categoryAccess(category, version)) read() else null }
    return content?.takeIf { current === tab && ntpRevision == revision && locks.categoryAccess(category, version) }
}

internal fun Browser.migrateOldPagesLater() {
    if (ntp.legacyMigrated || ntp.legacyMigrationRunning) return
    ntp.legacyMigrationRunning = true
    activity.lifecycleScope.launch {
        try {
            catching { db.io { moveOldPages() } }
                .onFailure { android.util.Log.w("Antite", "legacy pages not moved", it) }
                .onSuccess { (complete, changed) ->
                    ntp.legacyMigrated = complete
                    if (changed) ntpRevision++
                }
        } finally {
            ntp.legacyMigrationRunning = false
        }
    }
}

// Closed tabs, pins and hidden sites from before the sealed stores move in as the keys come; the old rows go. On the
// database's thread.
private fun Browser.moveOldPages(): Pair<Boolean, Boolean> {
    val oldClosed = db.closed(null)
    val closedSaved = oldClosed.isEmpty() || catching { closedTabs.import(oldClosed) }
        .onFailure { android.util.Log.w("Antite", "closed tabs not moved", it) }.getOrDefault(false)
    val closedRemoved = oldClosed.isNotEmpty() && closedSaved
    if (closedRemoved) db.clearClosed()
    val pins = db.pins()
    val hidden = prefs.stringSet("hiddenHosts")
    if (pins.isEmpty() && hidden.isEmpty() || categories.loadError != null) {
        if (closedRemoved) db.vacuum()
        return (closedSaved && pins.isEmpty() && hidden.isEmpty()) to false
    }
    var all = true
    var pinsRemoved = false
    var hiddenChanged = false
    for (n in tabNames()) {
        val mine = pins.filter { p -> (p.extra?.takeIf { categories.byId(CategoryId.parse(it)) != null } ?: HistoryStore.NONE) == n }
        val saved = catching {
            val before = ntp.hidden(n)
            ntp.moveOld(n, mine, hidden).also { if (it) hiddenChanged = hiddenChanged || ntp.hidden(n) != before }
        }.onFailure { android.util.Log.w("Antite", "start page not moved for $n", it) }.getOrDefault(false)
        if (saved) {
            mine.forEach { db.deletePin(it.id) }
            pinsRemoved = pinsRemoved || mine.isNotEmpty()
        } else all = false
    }
    if (all) prefs.edit { remove("hiddenHosts") }
    if (closedRemoved || pinsRemoved) catching { db.vacuum() }.onFailure { android.util.Log.w("Antite", "legacy database not compacted", it) }
    return (closedSaved && all) to (pinsRemoved || hiddenChanged)
}

internal fun Browser.categoryStorageError() = categories.loadError.let { index ->
    if (index == null || index == 0) T.categoriesUnreadable else T.categoriesEntryUnreadable(index = index)
}

fun Browser.changeNtp(category: CategoryId?, write: NtpStore.(name: String) -> Unit) {
    if (categoryLocked(category)) return
    val name = HistoryStore.nameOf(category)
    activity.lifecycleScope.launch {
        catching { db.io { if (!categoryLocked(category)) ntp.write(name) } }
            .onSuccess { ntpRevision++ }.onFailure {
                android.util.Log.w("Antite", "start page change failed for $name", it)
                if (!categoryLocked(category)) toast(T.ntpTilesSaveFailed)
            }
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
            tab.releaseSession()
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
    ntpRevision++
    icons.close()
}

internal fun Tab.releaseSession() {
    sessionGeneration++
    invalidatePreview()
    val old = engineTab
    engineTab = null
    old?.close()
}

internal fun Tab.invalidatePreview() {
    previewRevision++
    thumbRequested = false
}

internal fun Browser.trimPreviews() {
    icons.close()
    if (overlay == Overlay.SWITCHER) return
    for (tab in tabs) {
        if (tab === current || tab === restoreCover || tab.incognito) continue
        tab.invalidatePreview()
        tab.thumb = null
    }
}
