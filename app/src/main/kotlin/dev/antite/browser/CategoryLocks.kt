package dev.antite.browser

import android.app.KeyguardManager
import android.util.Log
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.HistoryStore
import dev.antite.browser.data.TabCategory
import dev.antite.browser.data.TabsPage
import dev.antite.browser.data.fallbackTab
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import dev.antite.keys.KeyMode
import kotlinx.coroutines.launch

// Locked categories (decision 0011): what locks a category's key, opening it, choosing its lock. The device part is
// asked right before the key is used: the device key store lets that key out only for a short time after the unlock.

fun Browser.lockOf(c: TabCategory): KeyMode? = categoryKeys.lockOf(c.id.value)

fun Browser.deviceSecure(): Boolean = activity.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

// A ring left by a lock put on just before a stop marks the category locked, so it never shows open by mistake.
fun Browser.reconcileCategoryLocks() {
    val withRing = try {
        categoryKeys.locked().toSet()
    } catch (e: java.io.IOException) {
        Log.w("Antite", "category locks unreadable", e)
        emptySet()
    }
    var changed = false
    for (c in categories.list) if (c.id.value in withRing && !c.locked) {
        c.locked = true
        changed = true
    }
    if (changed) categories.save()
}

// After leaving the browser the keys of locked categories go, and the history read with them.
fun Browser.closeLockedCategories() {
    categories.list.filter { it.locked && !categoryLocked(it.id) }.forEach { closeCategory(it, keepCurrent = true) }
}

internal fun Browser.showForCategory(id: CategoryId?, dialog: UiDialog) {
    if (id == null) return show(dialog)
    val version = locks.categoryVersion(id)
    if (locks.categoryAccess(id, version)) show(UiDialog.Scoped(id, dialog) { locks.categoryAccess(id, version) })
}

private fun Browser.withDevice(c: TabCategory, work: () -> Unit, done: () -> Unit, cancelled: () -> Unit = {}) =
    Auth.require(activity, T.categoryUnlockReason(name = c.name), {
        keyWork(work) { e ->
            if (e == null) done() else {
                toast(e)
                cancelled()
            }
        }
    }, cancelled, strict = true)

// The category opened with what its lock asks for. One locked before its key had a lock of its own gets the device
// lock at its first opening.
fun Browser.unlockCategory(c: TabCategory, cancelled: () -> Unit = {}, then: () -> Unit = {}) {
    if (!categoryLocked(c.id)) return then()
    val name = c.id.value
    val version = locks.categoryVersion(c.id)
    var submitted = false
    var abandoned = false
    val dismissed = {
        if (!submitted) {
            abandoned = true
            cancelled()
        }
    }
    fun opened() {
        if (abandoned || locks.categoryVersion(c.id) != version || activity.isFinishing || activity.isDestroyed) {
            if (categoryLocked(c.id)) categoryKeys.close(name)
            return
        }
        locks.openCategory(c.id)
        loadAvailableTabs()
        then()
    }
    when (lockOf(c)) {
        null -> withDevice(c, { categoryKeys.setLock(name, KeyMode.DEVICE, null) }, ::opened, cancelled)
        KeyMode.DEVICE -> withDevice(c, { categoryKeys.open(name, null) }, ::opened, cancelled)
        KeyMode.PASSWORD -> show(UiDialog.Password(T.categoryUnlockReason(name = c.name), onSubmit = { chars, done ->
            val bytes = chars.toSecretBytes()
            keyWork({ categoryKeys.open(name, bytes) }) { e ->
                if (e == null) submitted = true
                done(e)
                if (e == null) opened()
            }
        }, onDismiss = dismissed))
        KeyMode.BOTH -> show(UiDialog.Password(T.categoryUnlockReason(name = c.name), onSubmit = { chars, done ->
            val bytes = chars.toSecretBytes()
            submitted = true
            done(null)
            withDevice(c, { categoryKeys.open(name, bytes) }, ::opened) {
                bytes.fill(0)
                cancelled()
            }
        }, onDismiss = dismissed))
    }
}

fun Browser.closeCategory(c: TabCategory) = closeCategory(c, keepCurrent = false)

private fun Browser.closeCategory(c: TabCategory, keepCurrent: Boolean) {
    if (!c.locked || categoryLocked(c.id)) return
    locks.closeCategory(c.id)
    dialogs.filterIsInstance<UiDialog.Scoped>().filter { it.category == c.id }.forEach { dialog ->
        if (dialogs.remove(dialog)) dialog.onDismiss()
    }
    if (switcherPage == TabsPage.Of(c.id)) switcherPage = TabsPage.Unsorted
    if (current?.category == c.id) {
        menuOpen = false
        urlFocused = false
        hideFind()
        dismissLoginOffer()
        translateOffer = null
        if (overlay == Overlay.SETTINGS && settingsSite != null) {
            settingsSite = null
            overlay = Overlay.NONE
        }
        engineView?.show(null)
        if (!keepCurrent) showAvailableTab(alwaysNew = false)
    }
    val parked = tabs.filter { it.category == c.id }
    parked.forEach { tab ->
        tab.sessionGeneration++
        media.closeTab(tab.id)
        tab.engineTab?.close()
        tab.engineTab = null
        tab.thumb = null
        tab.thumbRequested = false
        tab.loading = false
    }
    invalidateSealedPages()
    vaultAccess.stopUploads(c.id)
    downloads.closeCategory(c)
    saveNow()
    val version = locks.categoryVersion(c.id)
    activity.lifecycleScope.launch {
        store.awaitWrites()
        db.io {
            history.close()
            closedTabs.close()
            ntp.close()
            if (categoryLocked(c.id) && locks.categoryVersion(c.id) == version) categoryKeys.close(c.id.value)
        }
    }
}

fun Browser.resumeLockedCategory() {
    if (resumingCategory || overlay != Overlay.NONE || !ring.unlocked) return
    val previous = current
    val id = categoryToResume ?: previous?.category
    val category = categories.byId(id)
    if (category == null || !categoryLocked(category.id)) {
        categoryToResume = null
        return
    }
    resumingCategory = true
    unlockCategory(category, cancelled = {
        resumingCategory = false
        categoryToResume = null
        if (current === previous) showAvailableTab(prefs.int("categoryUnlockFallback", 0) == 1)
    }) {
        resumingCategory = false
        categoryToResume = null
        if (current === previous) {
            val tab = previous?.takeIf { it.category == category.id } ?: tabs.filter { it.category == category.id }
                .maxByOrNull { it.lastUsed }
            if (tab != null) switchTo(tab) else showAvailableTab(alwaysNew = false)
        }
    }
}

internal fun Browser.startupCategory(allowed: Boolean) =
    if (allowed && ring.unlocked && prefs.int("startup", 0) == 0) store.loadLastCategory() else null

internal fun Browser.categoryToRemember() =
    categoryToResume ?: current?.category?.takeIf { categories.byId(it)?.locked == true }

internal fun Browser.showAvailableTab(alwaysNew: Boolean) {
    val tab = fallbackTab(tabs, alwaysNew) { !tabLocked(it) }
    if (tab == null) openTab("about:blank", false, null, true) else switchTo(tab)
}

// A new lock for the category, or none. The category is opened first; a password is asked twice; the device part
// is asked last, right before the key is wrapped again.
fun Browser.setCategoryLock(c: TabCategory, mode: KeyMode?) {
    if (mode?.usesDevice == true && !deviceSecure()) return toast(T.authNeedScreenLock)
    if (mode == lockOf(c) && (mode != null || !c.locked)) return
    val name = c.id.value
    fun applied() {
        c.locked = mode != null
        if (mode != null) locks.openCategory(c.id)
        categories.save()
        toast(T.keysApplied)
    }
    fun apply(password: ByteArray?) {
        val work = { categoryKeys.setLock(name, mode, password) }
        if (mode?.usesDevice == true) withDevice(c, work, ::applied) else keyWork(work) { e -> if (e == null) applied() else toast(e) }
    }
    unlockCategory(c) {
        if (mode?.usesPassword != true) return@unlockCategory apply(null)
        show(UiDialog.Password(T.categoryPasswordNew, T.categoryPasswordNewWarning, twice = true, onSubmit = { chars, done ->
            done(null)
            apply(chars.toSecretBytes())
        }))
    }
}

class LockChoice(val title: String, val summary: String, val selected: Boolean, val choose: () -> Unit)

// The four locks with what each means; one locked before its key had a lock of its own shows as the device lock.
fun Browser.lockChoices(c: TabCategory): List<LockChoice> {
    val current = if (c.locked) lockOf(c) ?: KeyMode.DEVICE else null
    val secure = deviceSecure()
    return listOf(
        Triple(null, T.categoryLockNone, T.categoryLockNoneSummary),
        Triple(KeyMode.DEVICE, T.categoryLockDevice, if (secure) T.categoryLockDeviceSummary else T.authNeedScreenLock),
        Triple(KeyMode.PASSWORD, T.categoryLockPassword, T.categoryLockPasswordSummary),
        Triple(KeyMode.BOTH, T.categoryLockBoth, if (secure) T.categoryLockBothSummary else T.authNeedScreenLock),
    ).map { (mode, title, summary) -> LockChoice(title, summary, mode == current) { setCategoryLock(c, mode) } }
}

internal suspend fun Browser.deleteCategory(c: TabCategory): Boolean {
    if (categories.loadError != null) {
        toast(categoryStorageError())
        return false
    }
    if (!ring.unlocked || categoryLocked(c.id)) {
        toast(T.tabsSaveFailed)
        return false
    }
    if (!deletingCategories.add(c.id)) return false
    val version = locks.categoryVersion(c.id)
    try {
        if (!saveCategoryTabs(c)) return false
        catching {
            db.io {
                if (!ring.unlocked || !locks.categoryAccess(c.id, version)) throw java.io.IOException("category locked during removal")
                ntp.release(c.id.value)
            }
        }.onFailure {
            Log.w("Antite", "category pins not moved", it)
            toast(T.ntpTilesSaveFailed)
            return false
        }
        if (!saveCategoryTabs(c)) return false
        categories.delete(c)
        closedTabs.forget(c.id.value)
        ntp.forget(c.id.value)
        store.forget(c.id.value)
        if (switcherPage == TabsPage.Of(c.id)) switcherPage = TabsPage.Unsorted
        scheduleSave()
        catching {
            db.io {
                eraseHistory(listOf(c.id))
                categoryKeys.forget(c.id.value)
            }
        }.onFailure { error ->
            Log.w("Antite", "removed category could not be cleaned up", error)
            toast(T.libraryChangeFailed)
        }
        ntpRevision++
        return true
    } finally {
        deletingCategories.remove(c.id)
    }
}

private suspend fun Browser.saveCategoryTabs(c: TabCategory): Boolean {
    while (true) {
        val moving = tabs.filter { it.category == c.id }
        if (moving.isEmpty()) return true
        moving.forEach { it.category = null }
        val saved = catching { saveNow(setOf(HistoryStore.NONE)).await() }.getOrElse {
            Log.w("Antite", "category tabs not saved", it)
            false
        }
        if (!saved) {
            moving.filter { it in tabs && it.category == null }.forEach { it.category = c.id }
            scheduleSave()
            toast(T.tabsSaveFailed)
            return false
        }
    }
}
