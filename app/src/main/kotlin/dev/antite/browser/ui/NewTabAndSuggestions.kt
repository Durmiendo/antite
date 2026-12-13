package dev.antite.browser.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.antite.browser.Browser
import dev.antite.browser.DialogButton
import dev.antite.browser.NtpPins
import dev.antite.browser.FormField
import dev.antite.browser.R
import dev.antite.browser.UiDialog
import dev.antite.browser.changeNtp
import dev.antite.browser.loadNtpFrequent
import dev.antite.browser.loadNtpPins
import dev.antite.browser.migrateOldPagesLater
import dev.antite.browser.unlockCategory
import dev.antite.browser.Urls
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.Entry
import dev.antite.browser.data.NtpStore
import dev.antite.browser.data.Site
import dev.antite.browser.data.Tab
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import kotlinx.coroutines.delay
import org.json.JSONArray

@Composable
fun SiteIcon(bitmap: Bitmap?, host: String, size: Int) {
    if (bitmap != null) {
        Image(bitmap.asImageBitmap(), null, Modifier.size(size.dp).clip(CircleShape))
        return
    }
    val hue = (host.hashCode() % 360).let { if (it < 0) -it else it }.toFloat()
    Box(
        Modifier.size(size.dp).background(Color.hsv(hue, 0.45f, 0.75f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(host.firstOrNull()?.uppercase() ?: "?", color = Color.White, fontWeight = FontWeight.Bold, fontSize = (size / 2).sp)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NewTabPage(b: Browser, tab: Tab, category: CategoryId?, modifier: Modifier) {
    val selected = tab.category == category
    val categoryInfo = b.categories.byId(category)
    val locked = b.categoryLocked(category)
    val revision = b.ntpRevision
    var content by remember(tab, category, revision, locked) { mutableStateOf<NtpPins?>(null) }
    var frequent by remember(tab, category, revision, locked) { mutableStateOf(emptyList<Site>()) }
    val pins = content?.items.orEmpty()
    LaunchedEffect(tab, category, revision, locked) {
        if (!locked) content = b.loadNtpPins(tab, category)
    }
    LaunchedEffect(tab, category, selected, content) {
        val loaded = content
        if (selected && loaded != null) {
            frequent = b.loadNtpFrequent(tab, category, loaded)
            b.migrateOldPagesLater()
        }
    }
    fun change(write: NtpStore.(name: String) -> Unit) = b.changeNtp(category, write)

    fun editPin(pin: Entry?) = b.show(UiDialog.Form(
        if (pin == null) T.ntpTileNew else T.ntpTileEdit, null,
        listOf(FormField(T.ntpTileName, pin?.title ?: "", FormField.Kind.NAME),
            FormField(T.ntpTileAddress, pin?.url ?: "", FormField.Kind.URL)),
        onConfirm = { v ->
            var u = v[1].trim()
            if (u.isEmpty()) {
                b.toast(T.ntpTileNeedAddress)
                return@Form false
            }
            if ("://" !in u) u = "https://$u"
            if (!Urls.canOpenTyped(u)) {
                b.toast(T.addressNotWeb)
                return@Form false
            }
            val label = v[0].trim().ifEmpty { Urls.host(u) }
            val target = u
            change { n -> if (pin == null) add(n, target, label) else update(listOf(n), pin.id, target, label) }
            true
        },
    ))

    BoxWithConstraints(modifier.dismissAddressOnTap(b)) {
        val cols = (maxWidth.value / 88).toInt().coerceIn(4, 8)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 8.dp)) {
            Header(categoryInfo?.name ?: T.tabsUnsorted)
            if (locked || !selected && (content == null || categoryInfo?.locked == true)) return@Column
            Header(T.ntpPinned)
            if (content?.unreadable == true) Header(T.ntpTilesUnreadable)
            TileGrid(cols, pins.map { pin ->
                TileData(pin.title ?: Urls.host(pin.url), pin.url ?: "", { b.openPin(pin.url ?: return@TileData, pin.extra, false) }, category = CategoryId.parse(pin.extra), menu = {
                    b.show(UiDialog.Items(pin.title?.ifEmpty { null } ?: Urls.host(pin.url), listOf(
                        DialogButton(T.openInNewTab) { b.openPin(pin.url ?: "", pin.extra, true) },
                        DialogButton(T.actionEdit) { editPin(pin) },
                        DialogButton(T.ntpPinCategory(name = b.categories.byId(category)?.name ?: T.tabsUnsorted)) {
                            b.show(UiDialog.Items(T.ntpPinCategory(name = b.categories.byId(category)?.name ?: T.tabsUnsorted),
                                listOf(DialogButton(T.tabsUnsorted) { change { n -> setCategory(listOf(n), pin.id, null) } }) +
                                    b.categories.list.map { c ->
                                        DialogButton(c.name) {
                                            b.unlockCategory(c) { change { n -> setCategory(listOf(n), pin.id, c.id) } }
                                        }
                                    }))
                        },
                        DialogButton(T.ntpMoveLeft) { change { n -> move(listOf(n), pin.id, -1) } },
                        DialogButton(T.ntpMoveRight) { change { n -> move(listOf(n), pin.id, 1) } },
                        DialogButton(T.ntpUnpin) { change { n -> delete(listOf(n), pin.id) } },
                    )))
                })
            } + listOfNotNull(TileData(T.actionAdd, "", { editPin(null) }, null, add = true).takeIf { content?.unreadable != true }), b, selected)
            if (frequent.isNotEmpty()) {
                Header(T.ntpFrequent)
                TileGrid(cols, frequent.map { s ->
                    TileData(s.host, s.url, { b.load(s.url, false) }, category = category, menu = {
                        b.show(UiDialog.Items(s.host, listOf(
                            DialogButton(T.openInNewTab) { b.load(s.url, true) },
                            DialogButton(T.ntpPin) { change { n -> add(n, s.url, s.host) } },
                            DialogButton(T.ntpRemoveFrequent) { change { hide(it, s.host) } },
                        )))
                    })
                }, b, selected)
            }
        }
    }
}

private fun Modifier.dismissAddressOnTap(b: Browser): Modifier = if (!b.urlFocused) this else pointerInput(b) {
    awaitEachGesture {
        awaitFirstDown()
        val up = waitForUpOrCancellation() ?: return@awaitEachGesture
        up.consume()
        b.urlFocused = false
    }
}

private class TileData(val label: String, val url: String, val open: () -> Unit, val menu: (() -> Unit)?, val add: Boolean = false,
                       val category: CategoryId? = null)

@Composable
internal fun Header(text: String) {
    Text(text, color = LocalPalette.current.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 16.dp, bottom = 8.dp))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TileGrid(cols: Int, tiles: List<TileData>, b: Browser, selected: Boolean) {
    val p = LocalPalette.current
    tiles.chunked(cols).forEach { row ->
        Row(Modifier.fillMaxWidth()) {
            row.forEach { tile ->
                Column(
                    Modifier.weight(1f).combinedClickable(enabled = selected, onClick = tile.open, onLongClick = tile.menu)
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.size(56.dp).background(p.card, CircleShape), contentAlignment = Alignment.Center) {
                        if (tile.add) Ico(R.drawable.ic_add) else SiteIcon(b.icons.get(tile.category, Urls.host(tile.url)), Urls.host(tile.url), 36)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(tile.label, color = p.text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }
            repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
fun Suggestions(b: Browser, modifier: Modifier) {
    val p = LocalPalette.current
    val text = b.suggestQuery.trim()
    val tab = b.current
    val incognito = tab?.incognito == true
    val category = tab?.category
    var local by remember(tab, category) { mutableStateOf(emptyList<Entry>()) }
    var remote by remember(tab, category) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(text, tab, category) {
        remote = emptyList()
        if (text.isEmpty()) {
            local = emptyList()
            return@LaunchedEffect
        }
        local = if (incognito) emptyList() else b.db.io {
            val marks = if (Browser.BOOKMARKS_ENABLED) bookmarkSuggestions(text, 5) else emptyList()
            val seen = marks.mapNotNull { it.url }.toHashSet()
            (marks + b.historyOr(emptyList()) { suggest(category, text, 10) }.filter { seen.add(it.url ?: "") }).take(5)
        }
        if (!Urls.canSuggest(text) || !b.prefs.bool("searchSuggest", true)) return@LaunchedEffect
        if (incognito && !b.prefs.bool("searchSuggestIncognito", false)) return@LaunchedEffect
        val suggest = b.prefs.suggestUrl ?: return@LaunchedEffect
        delay(150)
        if (dev.antite.browser.data.PageProxies.enabled(b.prefs, category)) return@LaunchedEffect
        val receive: (ByteArray?) -> Unit = fetch@{ bytes ->
            if (bytes == null || b.suggestQuery.trim() != text || b.current !== tab ||
                tab?.category != category || (tab != null && b.tabLocked(tab))) return@fetch
            remote = catching {
                val items = JSONArray(String(bytes)).getJSONArray(1)
                (0 until minOf(items.length(), 6)).map { items.getString(it) }
            }.getOrDefault(emptyList())
        }
        val url = suggest + Uri.encode(text)
        if (incognito) (b.engine as? dev.antite.engine.PageNetwork)?.privateFetch(url, 64 * 1024, receive)
        else b.engine.fetch(url, 64 * 1024, receive)
    }
    if (text.isEmpty()) return
    val looksUrl = (' ' !in text && '.' in text && !text.endsWith(".")) || "://" in text
    val panel = if (b.current?.url?.let(Urls::isBlank) == true) modifier.dismissAddressOnTap(b) else modifier
    LazyColumn(panel) {
        item {
            SuggestRow(if (looksUrl) R.drawable.ic_public else R.drawable.ic_search, null, text,
                if (looksUrl) T.suggestGo else T.suggestSearch, { b.navigate(text) }, null)
        }
        items(local) { e ->
            SuggestRow(if (e.extra == "b") R.drawable.ic_star else R.drawable.ic_history, e.url,
                e.title?.ifEmpty { null } ?: e.url ?: "", e.url, { b.navigate(e.url ?: "") }, { b.suggestFill = e.url })
        }
        items(remote) { s -> SuggestRow(R.drawable.ic_search, null, s, null, { b.navigate(s) }, { b.suggestFill = s }) }
    }
}

@Composable
private fun SuggestRow(icon: Int, url: String?, title: String, sub: String?, go: () -> Unit, fill: (() -> Unit)?) {
    val p = LocalPalette.current
    Row(Modifier.fillMaxWidth().clickable(onClick = go).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val host = url?.let { Urls.host(it) }
        if (host != null) {
            val b = LocalBrowser.current
            val bmp = b?.icons?.get(b.current?.category, host)
            if (bmp != null) SiteIcon(bmp, host, 24) else Ico(icon)
        } else Ico(icon)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(title, color = p.text, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, color = p.textSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (fill != null) {
            androidx.compose.material3.IconButton(onClick = fill) {
                Ico(R.drawable.ic_arrow_back, modifier = Modifier.rotate(45f))
            }
        }
    }
}

val LocalBrowser = androidx.compose.runtime.staticCompositionLocalOf<Browser?> { null }
