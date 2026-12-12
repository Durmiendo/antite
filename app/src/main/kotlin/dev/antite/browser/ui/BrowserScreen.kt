package dev.antite.browser.ui

import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.Image
import android.os.SystemClock
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.antite.browser.Browser
import dev.antite.browser.Overlay
import dev.antite.browser.R
import dev.antite.browser.Urls
import dev.antite.browser.closePopup
import dev.antite.browser.data.Options
import dev.antite.browser.l10n.T
import dev.antite.browser.pageRefresh
import dev.antite.browser.translate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BrowserScreen(b: Browser) {
    // Counted by tools/e2e/recompose_scroll.py: not composed again on every frame of a scroll or of the bars hiding.
    SideEffect { if (android.util.Log.isLoggable("AntiteCompose", android.util.Log.VERBOSE)) android.util.Log.v("AntiteCompose", "BrowserScreen") }
    val p = LocalPalette.current
    val density = LocalDensity.current
    val toolbarPx = with(density) { 56.dp.toPx() }
    b.toolbarHeightPx = toolbarPx
    b.navDeadZonePx = with(density) { b.prefs.pick("navDeadZone", Options.navDeadZones, 2, Options.customNavDeadZone).dp.toPx() }
    val t = b.current
    val bar = if (t?.incognito == true) p.toolbarIncognito else p.toolbar
    val insets = rememberScreenInsets()
    val navHidden by remember {
        derivedStateOf { !b.fullscreen && b.barsHidden && b.overlay == Overlay.NONE && !b.urlFocused }
    }
    // The navigation bar never resizes the page: Gecko treats it as part of the dynamic toolbar and moves fixed bottom
    // elements with it frame by frame (tools/e2e/fixed_bottom_frames.py).
    // Back with the keyboard open hides the keyboard; like Firefox, that also ends address editing.
    var imeWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(insets.imeUp) {
        if (imeWasVisible && !insets.imeUp && b.urlFocused) b.urlFocused = false
        if (imeWasVisible && !insets.imeUp) b.dismissLoginOffer()
        imeWasVisible = insets.imeUp
    }
    // Pull to refresh: the circle stays until the reload it started finishes and the finger is off the screen.
    LaunchedEffect(t, b.pageStops) {
        if (t?.loading == false && b.pullRefreshTab === t) {
            snapshotFlow { b.toolbarMotion.touching }.first { !it }
            if (b.pullRefreshTab === t) b.pullRefreshTab = null
        }
    }

    Box(
        Modifier.fillMaxSize().background(bar)
            .then(if (b.fullscreen) Modifier else Modifier.windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top)))
            // Watched by the common parent of the page and the interface, so neither loses touches; positions match
            // the full-screen pages, which start at the same corner.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                        changes.forEach {
                            if (it.pressed && !it.previousPressed) b.lastTap = it.position
                            if (it.pressed != it.previousPressed) b.lastTapAt = SystemClock.uptimeMillis()
                        }
                        b.toolbarMotion.onFinger(changes.filter { it.pressed }.singleOrNull()?.position?.y)
                    }
                }
            },
    ) {
        val view = b.engineView
        if (view != null) {
            val bottomGap = if (b.fullscreen) 0 else insets.imeSettled
            // Under the keyboard the navigation bar is already outside the page, so it counts as gone.
            val navBars = WindowInsets.navigationBars
            val keyboardUp by rememberUpdatedState(insets.imeSettled > 0)
            val navMax by rememberUpdatedState(insets.navFull)
            val clipping = {
                if (b.fullscreen) 0
                else -(b.hidden.toInt() + if (keyboardUp) navMax else navMax - navBars.getBottom(density))
            }
            // Pull to refresh, as in Chrome: on a web page, also while it loads, while no interface is over it and
            // nothing under the finger can scroll up. The circle follows the shell palette; it hides with the load started by the refresh itself.
            val pullReady = t != null && !Urls.isBlank(t.url) && !b.urlFocused &&
                b.overlay == Overlay.NONE && !b.fullscreen && !b.pip && !b.tabLocked(t)
            val pullRefreshing = t != null && b.pullRefreshTab === t
            AndroidView(
                factory = { ctx ->
                    // The engine's answer for this touch knows inner scrolling boxes and pages that take the touch
                    // themselves; the page's own scroll is only the fallback of an engine that cannot tell.
                    PageRefreshLayout(ctx, { view.canPullToRefresh() ?: (b.pageScrollY == 0) }, { b.pageRefresh() })
                        .apply { setPage(view.view) }
                },
                update = { r ->
                    // Disabling the layout resets the circle, so it stays enabled while its own reload is running.
                    r.isEnabled = pullReady || pullRefreshing
                    r.setColorSchemeColors(p.accent.toArgb())
                    r.setProgressBackgroundColorSchemeColor(
                        (if (t?.incognito == true) p.toolbarIncognito else p.toolbar).toArgb())
                    r.setRefreshing(pullRefreshing)
                },
                modifier = Modifier.fillMaxSize()
                    .padding(bottom = with(density) { bottomGap.toDp() })
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val e = awaitPointerEvent(PointerEventPass.Initial)
                                b.toolbarMotion.onTouch(e.changes.any { it.pressed })
                            }
                        }
                    }
                    .graphicsLayer {
                        translationY = if (b.fullscreen) 0f else toolbarPx - b.hidden
                        // Sent from the frame that moves the page, so fixed bottom elements are not a frame behind.
                        view.setVerticalClipping(clipping())
                    },
            )
            if (t != null && b.restoreCover === t) t.thumb?.let { thumb ->
                Image(thumb.asImageBitmap(), null, contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize().padding(bottom = with(density) { bottomGap.toDp() })
                        .graphicsLayer { translationY = if (b.fullscreen) 0f else toolbarPx - b.hidden })
            }
            // Full screen and PiP have no bars, else Gecko keeps an empty strip for them at the bottom. Gecko resets the
            // clipping to 0 whenever the max height is set, so it is set only when it changes and the clipping is resent.
            val maxHeight = if (b.pip || b.fullscreen) 0 else toolbarPx.toInt() + insets.navFull
            val sentMax = remember(view) { intArrayOf(-1) }
            SideEffect {
                if (sentMax[0] != maxHeight) {
                    sentMax[0] = maxHeight
                    view.setToolbarMaxHeight(maxHeight)
                    view.setVerticalClipping(clipping())
                }
            }
            // Gecko drops the clipping when the view is resized (the keyboard), so it is sent again.
            DisposableEffect(view) {
                val listener = android.view.View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                    if (bottom - top != oldBottom - oldTop) view.setVerticalClipping(clipping())
                }
                view.view.addOnLayoutChangeListener(listener)
                onDispose { view.view.removeOnLayoutChangeListener(listener) }
            }
        }
        // The page under a full-screen page stays drawn until that page covers it, so it does not vanish when the page
        // starts coming in and is there at once when it starts leaving.
        val overlayMotion = updateTransition(b.overlay, label = "overlay")
        BrowserWindowPrivacy(b, t, overlayMotion.currentState, overlayMotion.targetState)
        val covered = overlayMotion.currentState != Overlay.NONE && overlayMotion.targetState != Overlay.NONE
        b.engineView?.let { HideCoveredPage(it, overlayMotion.targetState != Overlay.NONE || (t != null && b.tabLocked(t))) }
        // The picture-in-picture window shows the video alone.
        if (!b.pip) Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.ime.only(WindowInsetsSides.Bottom))) {
            // Under a full-screen page it stays composed but is not placed, so closing that page shows it at once.
            val categoryLocked = t != null && !t.incognito && b.categoryLocked(t.category)
            if (t != null && !t.incognito && !categoryLocked && Urls.isBlank(t.url)) {
                NewTabPager(b, t, Modifier.layout { m, c ->
                    val placeable = m.measure(c)
                    layout(placeable.width, placeable.height) { if (!covered) placeable.place(0, 0) }
                }.then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)
                    .padding(top = 56.dp).fillMaxSize().background(p.background))
            }
            // Full-screen pages cover the toolbar, so it must not stay focusable or tappable under them.
            if (!b.fullscreen && !covered && !categoryLocked) {
                Box(Modifier.fillMaxWidth().clipToBounds()) {
                    Toolbar(b, Modifier.offset { IntOffset(0, -b.hidden.toInt()) })
                }
                if (b.urlFocused) Suggestions(b, Modifier.padding(top = 56.dp).fillMaxSize().background(bar))
                if (b.findVisible) FindBar(b)
            }
            // A locked incognito tab shows neither its page nor its address until the device is unlocked.
            if (t != null && t.incognito && b.incognitoLocked && !covered) {
                IncognitoLock(b, Modifier.fillMaxSize().background(p.background)
                    .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }, showTabs = true)
            }
            if (categoryLocked && !covered) {
                Box(Modifier.fillMaxSize().background(p.background)
                    .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } })
            }
            // The navigation bar is transparent with edge-to-edge; while it is shown the page must not show through it.
            // It stays at the screen bottom under the keyboard: hidden while the keyboard inset was not zero, the page
            // flashed through the bar on the frames where the keyboard window had already gone.
            if (!b.fullscreen && insets.navShown) {
                Box(Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, insets.ime.getBottom(this)) }.fillMaxWidth()
                    .insetHeight(insets.navBars).background(bar))
            }
            b.translateOffer?.let { TranslateBar(b, it, Modifier.align(Alignment.BottomCenter).bottomInset(insets.navBars)) }
            b.loginOffer?.let { if (insets.imeUp && !b.urlFocused && b.overlay == Overlay.NONE) LoginBar(b, it, Modifier.align(Alignment.BottomCenter)) }
            if (b.defaultBrowser.shown && b.translateOffer == null && !b.fullscreen && !b.urlFocused && b.overlay == Overlay.NONE) {
                DefaultBrowserBar(b, Modifier.align(Alignment.BottomCenter).bottomInset(insets.navBars))
            }
            if (b.indexExpired > 0 && !b.defaultBrowser.shown && b.translateOffer == null && !b.fullscreen && !b.urlFocused && b.overlay == Overlay.NONE) {
                IndexExpiredBar(b, Modifier.align(Alignment.BottomCenter).bottomInset(insets.navBars))
            }
            // Composed ahead, a little after start, so opening one only shows it.
            var warm by remember { mutableIntStateOf(0) }
            LaunchedEffect(Unit) {
                repeat(KEPT.size) {
                    delay(700)
                    warm++
                }
            }
            KEPT.forEachIndexed { i, o ->
                KeptOverlay(b, overlayMotion, o, warm > i) { shown ->
                    when (o) {
                        Overlay.SWITCHER -> TabSwitcher(b, shown)
                        Overlay.SETTINGS -> SettingsScreen(b, shown)
                        Overlay.LIBRARY -> LibraryScreen(b, shown)
                        Overlay.NONE, Overlay.VAULT -> {}
                    }
                }
            }
            // The vault is composed on its first open, not warmed ahead of start: its content waits for the unlock.
            KeptOverlay(b, overlayMotion, Overlay.VAULT, warm = false) { shown -> VaultScreen(b, shown) }
            BrowserMenu(b)
            b.extensionPopup?.let { ExtensionPopup(b, it) }
            DialogHost(b)
            Messages(b, Modifier.align(Alignment.BottomCenter).bottomInset(insets.navBars, 12.dp))
        }
    }

    LaunchedEffect(Unit) {
        snapshotFlow { navHidden }.collect { b.activity.setNavigationBarHidden(it) }
    }
}

private val KEPT = listOf(Overlay.SETTINGS, Overlay.LIBRARY, Overlay.SWITCHER)

@Composable
private fun Messages(b: Browser, modifier: Modifier) {
    val text = b.messages.firstOrNull() ?: return
    LaunchedEffect(text, b.messages.size) {
        delay(2500)
        if (b.messages.firstOrNull() == text) b.messages.removeAt(0)
    }
    val p = LocalPalette.current
    Snackbar(modifier.padding(horizontal = 16.dp), containerColor = if (p.dark) p.card else p.text,
        contentColor = if (p.dark) p.text else p.page) { Text(text) }
}

@Composable
private fun LoginBar(b: Browser, offer: dev.antite.engine.Prompt.SelectLogin, modifier: Modifier) {
    val p = LocalPalette.current
    Row(
        modifier.fillMaxWidth().height(48.dp).background(p.menu).padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            offer.options.forEachIndexed { i, o ->
                Row(
                    Modifier.padding(horizontal = 4.dp).height(36.dp).background(p.pill, RoundedCornerShape(18.dp))
                        .clickable { b.pickLogin(i) }.padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Ico(R.drawable.ic_key, size = 18)
                    Text(if (o.generated) T.loginSuggestStrong else o.login.username.ifEmpty { T.passwordNoUsername },
                        color = p.text, fontSize = 14.sp, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
                }
            }
        }
        IconBtn(R.drawable.ic_close, T.actionHide) { b.dismissLoginOffer() }
    }
}

@Composable
private fun DefaultBrowserBar(b: Browser, modifier: Modifier) {
    val p = LocalPalette.current
    Column(modifier.fillMaxWidth().background(p.menu).padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Ico(R.drawable.ic_public)
            Text(T.defaultBrowserQuestion, color = p.text, fontSize = 14.sp,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            listOf(T.actionNo to { b.defaultBrowser.answer(yes = false, later = false) },
                T.actionLater to { b.defaultBrowser.answer(yes = false, later = true) },
                T.actionYes to { b.defaultBrowser.answer(yes = true, later = false) }).forEach { (label, action) ->
                Text(label, color = p.accent, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                    modifier = Modifier.clickable(onClick = action).padding(12.dp))
            }
        }
    }
}

@Composable
private fun IndexExpiredBar(b: Browser, modifier: Modifier) {
    val p = LocalPalette.current
    val date = remember(b.indexExpired) { java.text.DateFormat.getDateInstance().format(java.util.Date(b.indexExpired * 1000)) }
    Column(modifier.fillMaxWidth().background(p.menu).padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Ico(R.drawable.ic_info, tint = p.insecure)
            Text(T.indexExpiredBar(date = date), color = p.text, fontSize = 14.sp,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            listOf(T.actionLater to { b.engineNews.postponeIndexExpired() },
                T.indexExpiredCheck to { b.engineNews.recheckIndex(); Unit }).forEach { (label, action) ->
                Text(label, color = p.accent, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                    modifier = Modifier.clickable(onClick = action).padding(12.dp))
            }
        }
    }
}

@Composable
private fun TranslateBar(b: Browser, text: String, modifier: Modifier) {
    val p = LocalPalette.current
    Row(
        modifier.fillMaxWidth().background(p.menu).padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ico(R.drawable.ic_translate)
        Text(text, color = p.text, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
        Text(T.translateAction, color = p.accent, fontWeight = FontWeight.Bold, fontSize = 14.sp,
            modifier = Modifier.clickable {
                b.translateOffer = null
                b.current?.let(b::translate)
            }.padding(12.dp))
        IconBtn(R.drawable.ic_close, T.actionClose) { b.translateOffer = null }
    }
}

@Composable
private fun ExtensionPopup(b: Browser, tab: dev.antite.engine.EngineTab) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val view = remember(tab) { b.engine.createView(context).also { it.show(tab) } }
    Dialog(onDismissRequest = { b.closePopup(tab) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // 520dp like a popup sheet, but never taller than most of a short or landscape screen.
        val height = minOf(520, (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.85f).toInt())
        Box(Modifier.fillMaxWidth().height(height.dp).background(LocalPalette.current.page, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))) {
            AndroidView(factory = { view.view }, modifier = Modifier.fillMaxSize())
        }
    }
}
