package dev.antite.browser

import android.net.Uri
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.data.SitePerms
import dev.antite.browser.data.Tab
import dev.antite.browser.data.PageProxies
import dev.antite.browser.l10n.T
import dev.antite.engine.PageRoute
import dev.antite.engine.PageProxy
import dev.antite.browser.ui.paletteOf
import dev.antite.engine.AndroidPermissionRequest
import dev.antite.engine.ContentPermissionRequest
import dev.antite.engine.ContextInfo
import dev.antite.engine.DownloadRequest
import dev.antite.engine.Engine
import dev.antite.engine.EngineTab
import dev.antite.engine.LoadError
import dev.antite.engine.MediaEvent
import dev.antite.engine.MediaPermissionRequest
import dev.antite.engine.Prompt
import dev.antite.engine.SecurityInfo
import dev.antite.engine.TabCallbacks
import dev.antite.engine.TabOptions
import dev.antite.engine.TranslationState
import kotlinx.coroutines.launch

// Engine events of one tab, turned into the browser's state.
internal class TabSession(private val b: Browser, val t: Tab) : TabCallbacks, PageRoute {
    private var routeKey = ""
    private var routeBox = ""
    private var route: PageProxy? = null

    override fun proxy(): PageProxy? {
        if (!active()) return PageProxy.BLOCK
        val key = PageProxies.source(b.prefs, t.category)
        val box = b.prefs.string(key, "")
        if (box == PageProxies.DIRECT || box.isEmpty()) {
            route = null
            routeKey = ""
            return if (box.isEmpty()) null else PageProxy.DIRECT
        }
        if (!b.ring.unlocked) {
            route = null
            routeKey = ""
            return PageProxy.BLOCK
        }
        if (key != routeKey || box != routeBox || route === PageProxy.BLOCK) {
            routeKey = key
            routeBox = box
            route = PageProxies.read(b.prefs, key, b.ring)
        }
        return route
    }

    override fun proxyUnavailable() {
        if (active() && t === b.current) b.toast(T.proxyUnavailable)
    }

    private val sessionGeneration = t.sessionGeneration
    private var documentGeneration = 0

    override fun active() = t.sessionGeneration == sessionGeneration && !b.categoryLocked(t.category)

    private fun documentAccess(): () -> Boolean {
        val document = documentGeneration
        val category = t.category
        val version = b.locks.categoryVersion(category)
        return { active() && b.current === t && document == documentGeneration && t.category == category && b.locks.categoryAccess(category, version) }
    }
    // A new session first loads about:blank, also when it restores a page; like Firefox, that b.load is ignored.
    private var initialBlank = !Urls.isBlank(t.url)

    private fun skipInitialBlank(url: String): Boolean {
        if (!initialBlank) return false
        if (Urls.isBlank(url)) return true
        initialBlank = false
        return false
    }

    override fun onLocationChange(url: String) {
        if (b.current === t) TabTiming.mark("gecko.location")
        if (!active() || skipInitialBlank(url)) return
        if (url != t.url) documentGeneration++
        t.url = url
        b.refreshBookmarked(t)
    }

    override fun errorPage(url: String, error: LoadError): String {
        if (error == LoadError.HTTPS_ONLY) t.httpsOnlyFailed = url
        return ErrorPage.html(url, error, paletteOf(b.prefs.isDark(), b.prefs.isOled()))
    }

    override fun onTitleChange(title: String) {
        if (!active()) return
        t.title = title
        if (!t.incognito) {
            val url = t.url
            val category = t.category
            val version = b.locks.categoryVersion(category)
            b.activity.lifecycleScope.launch { b.db.io {
                if (b.locks.categoryAccess(category, version)) b.historyOr(Unit) { title(category, url, title) }
            } }
        }
        b.scheduleSave()
    }

    override fun onPageStart(url: String) {
        if (b.current === t) TabTiming.mark("gecko.start")
        if (!active() || skipInitialBlank(url)) return
        documentGeneration++
        t.invalidatePreview()
        if (url != t.httpsOnlyFailed) t.httpsOnlyFailed = null
        t.loading = true
        t.progress = 0
        // A new page starts at the top; until Gecko reports a scroll, pull to refresh stays allowed.
        if (t === b.current) b.pageScrollY = 0
        if (t === b.current) b.toolbarMotion.resetScroll()
        if (t === b.current) b.toolbarMotion.show()
    }

    override fun onPageStop(success: Boolean) {
        if (b.current === t) TabTiming.mark(if (success) "gecko.stop" else "gecko.failed")
        if (!active() || initialBlank) return
        t.loading = false
        if (t === b.current) b.pageStops++
        b.captureSoon(t, 1000, true)
    }

    override fun onProgress(percent: Int) {
        if (active()) t.progress = percent
    }

    override fun onSecurityChange(info: SecurityInfo) {
        if (!active()) return
        t.secure = info.secure
        if (info.secure) t.httpsOnlyFailed = null
        t.securityHost = info.host
        t.issuer = info.issuer
    }

    override fun onNavigationState(canGoBack: Boolean, canGoForward: Boolean) {
        if (!active()) return
        t.canGoBack = canGoBack
        t.canGoForward = canGoForward
    }

    override fun onStateChange(state: String) {
        if (!active() || t.incognito) return
        t.state = state
        b.scheduleSave()
    }

    override fun onFirstPaint() {
        if (!active()) return
        if (b.current === t) TabTiming.mark("gecko.paint")
        if (b.restoreCover === t) b.restoreCover = null
        b.captureSoon(t, 1500, false)
    }

    override fun onScroll(y: Int) {
        if (active()) b.onScroll(t, y)
    }

    override fun onFullscreen(full: Boolean) {
        if (t === b.current && active()) b.activity.setFullscreen(full)
    }

    override fun onFocusRequest() {
        if (t !== b.current && active()) b.main.post { if (active()) b.switchTo(t) }
    }

    override fun onCloseRequest() { if (active()) b.closeTab(t) }

    override fun onCrash() { if (active()) b.recover(t) }

    override fun onNewTab(url: String, create: (TabOptions, TabCallbacks) -> EngineTab): EngineTab {
        val child = Tab.create(t.incognito)
        child.url = url
        child.parentId = t.id
        child.category = t.category
        // The engine requires the same storage for a window a page opens.
        child.container = t.container
        child.desktop = b.prefs.bool("desktopDefault", false)
        b.tabs.add(b.tabs.indexOf(t) + 1, child)
        val tab = create(b.options(child, false), TabSession(b, child))
        child.engineTab = tab
        b.main.post { if (active()) b.switchTo(child) }
        return tab
    }

    override fun allowJavascript(url: String) = b.perms.decide(SitePerms.JS, Urls.siteHost(url)) == SitePerms.ALLOW

    override fun onVisit(url: String, title: String?): Boolean {
        if (!active() || t.incognito || !Urls.isWeb(url)) return false
        val name = if (t.url == url) t.title else null
        val category = t.category
        val version = b.locks.categoryVersion(category)
        b.activity.lifecycleScope.launch { b.db.io {
            if (b.locks.categoryAccess(category, version)) b.historyOr(Unit) { visit(category, url, name) }
        } }
        return true
    }

    override fun isVisited(urls: List<String>, done: (BooleanArray) -> Unit) {
        val category = t.category
        val version = b.locks.categoryVersion(category)
        val empty = BooleanArray(urls.size)
        b.activity.lifecycleScope.launch {
            val result = b.db.io { b.historyOr(empty) { visited(category, urls) } }
            done(if (active() && b.locks.categoryAccess(category, version)) result else empty)
        }
    }

    override fun onContextMenu(info: ContextInfo) {
        val allowed = documentAccess()
        if (allowed()) b.showContextMenu(t, info, allowed)
    }

    override fun onDownload(request: DownloadRequest) {
        if (active()) b.downloads.start(request, t) else b.downloads.closeBody(request.body)
    }

    override fun onPageMeta(pageUrl: String, iconUrl: String?, themeColor: Int?) {
        if (!active() || t.incognito) return
        // Only the tab's own site sets its icon: a late message from the page before a navigation must not.
        val h = Urls.host(t.url)
        if (h.isEmpty() || Urls.host(pageUrl) != h) return
        val page = Uri.parse(t.url)
        b.icons.setTheme(t.category, h, themeColor)
        if (!PageProxies.enabled(b.prefs, t.category)) {
            b.icons.onPageIcon(t.category, h, iconUrl, "${page.scheme}://${page.host}")
        }
    }

    override fun onPrompt(prompt: Prompt) {
        if (active()) b.onPrompt(t, prompt, documentAccess()) else prompt.dismiss()
    }

    override fun onContentPermission(request: ContentPermissionRequest) = b.onContentPermission(t, request, documentAccess())

    override fun onMediaPermission(request: MediaPermissionRequest) = b.onMediaPermission(t, request, documentAccess())

    override fun onAndroidPermission(request: AndroidPermissionRequest) = b.askAndroidPermission(request, documentAccess())

    override fun onTranslationOffer() {
        val allowed = documentAccess()
        if (!allowed() || b.translation == null || !b.prefs.bool("b.translateOffer", true)) return
        val from = t.docLang?.let { Urls.langName(it) + " → " } ?: ""
        b.translateOffer = T.translateOffer(languages = from + Urls.langName(b.prefs.translateTarget))
        b.main.postDelayed({ if (allowed()) b.translateOffer = null }, 15000)
    }

    override fun onTranslationState(state: TranslationState) {
        if (!active()) return
        state.pageLanguage?.let { t.docLang = it }
        t.translated = state.translated
        if (state.error != null && t === b.current) b.toast(T.translateError(reason = state.error))
    }

    override fun onMedia(event: MediaEvent) {
        if (!active() && event !is MediaEvent.Deactivated && event !is MediaEvent.Stopped) return
        b.activity.pip.onMedia(event, t === b.current)
        b.media.onEvent(event, t.id, t.title, Urls.host(t.url), b.icons.get(t.category, Urls.host(t.url))) {
            b.activity.requestNotificationPermission(true)
        }
    }
}
