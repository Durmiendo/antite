package dev.antite.browser

import android.net.Uri
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.HistoryStore
import dev.antite.browser.data.Tab
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import dev.antite.engine.ContextInfo
import dev.antite.engine.DataKind
import dev.antite.engine.EngineTab
import kotlinx.coroutines.launch

fun Browser.showFind() {
    findVisible = true
    findResult = ""
}

fun Browser.hideFind() {
    if (!findVisible) return
    findVisible = false
    current?.engineTab?.clearFind()
}

fun Browser.find(text: String?, backwards: Boolean = false) {
    val tab = current?.engineTab ?: return
    if (text != null && text.isEmpty()) {
        tab.clearFind()
        findResult = ""
        return
    }
    tab.find(text, backwards) { cur, total ->
        if (findVisible && current?.engineTab === tab) findResult = if (total > 0) "$cur/$total" else "0/0"
    }
}

fun Browser.toggleDesktop(t: Tab) {
    t.desktop = !t.desktop
    val s = ensureSession(t)
    s.desktopMode = t.desktop
    s.reload()
    scheduleSave()
}

// Pull to refresh: the reload is like the toolbar one (the cache is used); the spinner hides on page stop.
fun Browser.pageRefresh() {
    val t = current ?: return
    pullRefreshTab = t
    ensureSession(t).reload()
}

fun Browser.toggleDark() {
    prefs.edit { putInt("theme", if (prefs.isDark()) 1 else 2) }
    applyEngineSettings()
}

internal fun Browser.refreshBookmarked(t: Tab) {
    if (!Urls.isWeb(t.url)) {
        t.bookmarked = false
        return
    }
    val url = t.url
    activity.lifecycleScope.launch {
        val b = db.io { isBookmarked(url) }
        if (url == t.url) t.bookmarked = b
    }
}

fun Browser.toggleBookmark(t: Tab) {
    val url = t.url
    val title = t.title
    val add = !t.bookmarked
    t.bookmarked = add
    activity.lifecycleScope.launch { db.io { if (add) addBookmark(url, title) else removeBookmark(url) } }
    toast(if (add) T.bookmarkAdded else T.bookmarkRemoved)
}

fun Browser.bookmarkAllTabs() {
    val pages = tabs.filter { !it.incognito && !tabLocked(it) && Urls.isWeb(it.url) }
    val data = pages.map { it.url to it.title }
    activity.lifecycleScope.launch { db.io { data.forEach { addBookmark(it.first, it.second) } } }
    pages.forEach { it.bookmarked = true }
    toast(T.bookmarksAddedTabs(count = pages.size))
}

fun Browser.translate(t: Tab) {
    if (tabLocked(t) || !Urls.isWeb(t.url)) return
    val s = ensureSession(t)
    val allowed = { current === t && t.engineTab === s && !tabLocked(t) }
    if (t.translated) {
        s.restoreOriginal { if (allowed()) t.translated = false }
        return
    }
    val to = prefs.translateTarget
    val from = t.docLang
    if (!from.isNullOrEmpty()) {
        runTranslation(s, from, to, allowed)
        return
    }
    val tr = translation ?: return toast(T.translateUnavailable)
    tr.supported({ fromList, _ ->
        if (allowed()) showForCategory(t.category, UiDialog.Items(T.translatePageLanguage, fromList.map { l ->
            DialogButton(l.name) { if (allowed()) runTranslation(s, l.code, to, allowed) }
        }))
    }, { if (allowed()) toast(T.translateUnavailable) })
}

private fun Browser.runTranslation(s: EngineTab, from: String, to: String, allowed: () -> Boolean) {
    if (from == to) return toast(T.translateSameLanguage)
    toast(T.translateInProgress)
    s.translate(from, to) { err -> if (err != null && allowed()) toast(T.translateFailed(reason = err)) }
}

fun Browser.clearData(cache: Boolean, siteData: Boolean, permissions: Boolean, history: Boolean) {
    if (cache) icons.clear()
    val kinds = buildSet {
        if (cache) add(DataKind.CACHE)
        if (siteData) add(DataKind.COOKIES_AND_SITE_DATA)
        if (permissions) add(DataKind.PERMISSIONS)
    }
    activity.lifecycleScope.launch {
        val historyCleared = !history || categories.loadError == null && catching {
            val ids = listOf<CategoryId?>(null) + categories.list.map { it.id }
            db.io {
                eraseHistory(ids)
                closedTabs.clearAll()
                clearLegacyBrowsingData()
            }
            tabs.forEach {
                it.engineTab?.purgeHistory()
                it.state = null
            }
            saveNow(ids.mapTo(HashSet()) { HistoryStore.nameOf(it) }).await()
        }.getOrDefault(false)
        engine.storage.clear(kinds) { ok ->
            toast(when {
                !ok -> T.clearDataFailed
                !historyCleared -> T.clearDataHistoryIncomplete
                else -> T.clearDataDone
            })
        }
    }
}

fun Browser.openExtensionsMenu() {
    val ext = engine.extensions
    val list = ext?.list().orEmpty()
    if (ext == null || list.isEmpty()) return toast(T.extensionsNone)
    show(UiDialog.Items(T.extensionsTitle, list.map { e ->
        DialogButton(e.name) {
            if (e.hasAction) ext.clickAction(e.id) else e.optionsUrl?.let { openTab(it, false, current, true) }
        }
    }))
}

fun Browser.openUboDashboard() {
    val ubo = engine.extensions?.list()?.firstOrNull { it.id == Browser.UBO_ID }?.optionsUrl
    if (ubo == null) return toast(T.uboNotInstalled)
    overlay = Overlay.NONE
    openTab(ubo, false, current, true)
}

fun Browser.closePopup(tab: EngineTab) {
    if (extensionPopup === tab) extensionPopup = null
    tab.close()
}

// Back in the category it was closed in.
fun Browser.restoreClosed(id: Long, category: CategoryId?) {
    val version = locks.categoryVersion(category)
    overlay = Overlay.NONE
    activity.lifecycleScope.launch {
        catching {
            val c = db.io { if (locks.categoryAccess(category, version)) closedTabs.find(id, category) else null } ?: return@launch
            if (!locks.categoryAccess(category, version)) return@launch
            if (c.container != null && containers.byId(c.container) == null) return@launch toast(T.libraryChangeFailed)
            val t = tabs.firstOrNull { it.category == c.category && it.restoredFrom == id && it.container == c.container } ?: Tab.create(false).also {
                it.url = c.url
                it.title = c.title ?: ""
                it.state = c.state
                it.category = c.category
                it.container = c.container
                it.restoredFrom = id
                tabs.add(it)
            }
            val name = HistoryStore.nameOf(c.category)
            if (!saveNow(setOf(name)).await()) throw java.io.IOException("restored tab not saved")
            if (!locks.categoryAccess(category, version)) return@launch
            db.io { if (locks.categoryAccess(category, version)) closedTabs.take(id, category) }
            if (locks.categoryAccess(category, version) && t in tabs) switchTo(t)
        }.onFailure {
            android.util.Log.w("Antite", "closed tab not restored", it)
            if (locks.categoryAccess(category, version)) toast(T.libraryChangeFailed)
        }
    }
}

fun Browser.clearDataDialog() = show(UiDialog.Checks(
    T.clearDataTitle,
    listOf(T.clearDataCache, T.clearDataCookies, T.clearDataPermissions, T.clearDataHistory),
    listOf(true, true, false, false),
    T.actionDelete,
    { c -> clearData(c[0], c[1], c[2], c[3]) },
))

fun Browser.pageInfo() {
    val t = current ?: return
    val host = t.securityHost.ifEmpty { Uri.parse(t.url).host }
    val text = buildString {
        append(t.url).append("\n\n")
        if (t.url.startsWith("https://")) {
            append(if (t.secure) T.pageInfoSecure else T.pageInfoInsecure)
            if (t.issuer.isNotEmpty()) append("\n").append(T.pageInfoCertificate(issuer = issuerName(t.issuer)))
        } else if (t.url.startsWith("http://")) {
            append(T.pageInfoHttp)
        }
        if (t.incognito) append("\n\n").append(T.pageInfoIncognito)
    }
    showForCategory(t.category, UiDialog.Message(
        title = host ?: T.menuPageInfo,
        message = text,
        buttons = buildList {
            add(DialogButton(T.pageInfoCopyUrl) { activity.copy(t.url) })
            if (Urls.isWeb(t.url)) add(DialogButton(T.pageInfoSiteSettings) { showSettings(Urls.siteHost(t.url)) })
            add(DialogButton(T.actionConfirm))
        },
    ))
}

internal fun Browser.issuerName(dn: String): String {
    for (prefix in listOf("O=", "CN=")) {
        dn.split(',').map { it.trim() }.firstOrNull { it.startsWith(prefix) }?.let { return it.removePrefix(prefix) }
    }
    return dn
}

fun Browser.showContextMenu(t: Tab, info: ContextInfo, valid: () -> Boolean) {
    val items = mutableListOf<DialogButton>()
    val link = info.linkUrl
    val src = info.srcUrl
    if (link != null) {
        items += DialogButton(T.openInNewTab) {
            openTab(link, t.incognito, t, false)
            toast(T.contextTabOpened)
        }
        if (!t.incognito) items += DialogButton(T.contextOpenIncognito) { openTab(link, true, null, true) }
        items += DialogButton(T.contextCopyLinkAddress) { activity.copy(link) }
        info.linkText?.takeIf { it.isNotEmpty() }?.let { text ->
            items += DialogButton(T.contextCopyLinkText) { activity.copy(text) }
        }
        items += DialogButton(T.contextShareLink) { activity.share(link, null) }
    }
    if (info.isImage) {
        if (src != null) items += DialogButton(T.contextOpenImage) { openTab(src, t.incognito, t, false) }
        items += DialogButton(T.contextDownloadImage) {
            val save = info.saveImage
            if (save == null) return@DialogButton toast(T.contextDownloadImageFailed)
            save { r ->
                if (!valid()) r?.let { downloads.closeBody(it.body) }
                else if (r != null) downloads.start(r, t) else toast(T.contextDownloadImageFailed)
            }
        }
        if (src != null) items += DialogButton(T.contextCopyImageAddress) { activity.copy(src) }
    }
    if (items.isNotEmpty()) showForCategory(t.category, UiDialog.Items((link ?: src)?.take(240), items.map { item ->
        DialogButton(item.label) { if (valid()) item.action() }
    }))
}
