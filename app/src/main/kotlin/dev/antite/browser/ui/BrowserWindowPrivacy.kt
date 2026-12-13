package dev.antite.browser.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import dev.antite.browser.Browser
import dev.antite.browser.Overlay
import dev.antite.browser.UiDialog
import dev.antite.browser.data.Tab
import dev.antite.browser.data.TabsPage
import dev.antite.browser.ring

@Composable
internal fun BrowserWindowPrivacy(b: Browser, t: Tab?, from: Overlay, to: Overlay) {
    // Incognito stays out of screenshots, screen recordings and the recent apps preview.
    val incognitoSecure = b.prefs.bool("incognitoSecure", true) &&
        (t?.incognito == true || ((from == Overlay.SWITCHER || to == Overlay.SWITCHER) && b.switcherPage == TabsPage.Incognito))
    // The system keeps the recent apps preview on its disk: no page of a locked category, nor any page while
    // the tabs are under a password. Android 13 can leave the screenshots alone; before it, only FLAG_SECURE.
    val sealed = t != null && !t.incognito && (b.categories.byId(t.category)?.locked == true || b.ring.mode.usesPassword)
    val queued = b.dialogs.firstOrNull()
    val scoped = queued as? UiDialog.Scoped
    val vaultContent = from == Overlay.VAULT || to == Overlay.VAULT || (scoped?.dialog ?: queued) is UiDialog.VaultFiles
    fun protected(overlay: Overlay) = when (overlay) {
        Overlay.SWITCHER -> b.tabs.any { tab ->
            b.categories.byId(tab.category)?.locked == true && b.switcherPage.shows(tab.incognito, tab.category, b.tabLocked(tab))
        }
        Overlay.LIBRARY -> b.openCategories().any { b.categories.byId(it)?.locked == true }
        else -> false
    }
    val protectedOverlay = protected(from) || protected(to) || b.categories.byId(scoped?.category)?.locked == true
    val recentsOnly = android.os.Build.VERSION.SDK_INT >= 33
    val storage = b.storageScreens > 0
    val secure = incognitoSecure || vaultContent || protectedOverlay || ((sealed || storage) && !recentsOnly)
    val privateContent = sealed || vaultContent || protectedOverlay || storage
    DisposableEffect(secure, privateContent) {
        val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
        if (secure) b.activity.window.addFlags(flag) else b.activity.window.clearFlags(flag)
        if (recentsOnly) b.activity.setRecentsScreenshotEnabled(!privateContent)
        onDispose {}
    }
}
