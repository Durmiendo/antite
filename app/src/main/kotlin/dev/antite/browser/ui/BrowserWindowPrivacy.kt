package dev.antite.browser.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.antite.browser.Browser
import dev.antite.browser.Overlay
import dev.antite.browser.data.Tab
import dev.antite.browser.data.TabsPage
import dev.antite.browser.ring

@Composable
internal fun BrowserWindowPrivacy(b: Browser, t: Tab?) {
    // Incognito stays out of screenshots, screen recordings and the recent apps preview.
    val incognitoSecure = b.prefs.bool("incognitoSecure", true) &&
        (t?.incognito == true || (b.overlay == Overlay.SWITCHER && b.switcherPage == TabsPage.Incognito))
    // The system keeps the recent apps preview on its disk: no page of a locked category, nor any page while
    // the tabs are under a password. Android 13 can leave the screenshots alone; before it, only FLAG_SECURE.
    val sealed = t != null && !t.incognito && (b.categories.byId(t.category)?.locked == true || b.ring.mode.usesPassword)
    val recentsOnly = android.os.Build.VERSION.SDK_INT >= 33
    val secure = incognitoSecure || (sealed && !recentsOnly)
    LaunchedEffect(secure) {
        val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
        if (secure) b.activity.window.addFlags(flag) else b.activity.window.clearFlags(flag)
    }
    if (recentsOnly) LaunchedEffect(sealed) { b.activity.setRecentsScreenshotEnabled(!sealed) }
}
