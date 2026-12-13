package dev.antite.browser.ui

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.Browser
import dev.antite.browser.DialogButton
import dev.antite.browser.FormField
import dev.antite.browser.LibraryKind
import dev.antite.browser.lang.catching
import dev.antite.browser.R
import dev.antite.browser.UiDialog
import dev.antite.browser.Urls
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.Db
import dev.antite.browser.data.Entry
import dev.antite.browser.l10n.T
import dev.antite.browser.restoreClosed
import dev.antite.browser.service.Downloads
import dev.antite.browser.showForCategory
import dev.antite.browser.unlockCategory
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

fun ago(time: Long): String {
    if (System.currentTimeMillis() - time < DateUtils.MINUTE_IN_MILLIS) return T.timeJustNow
    return DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE).toString()
}

private data class LibraryResult(val entries: List<Entry>, val unavailable: List<CategoryId?> = emptyList())

@Composable
fun LibraryScreen(b: Browser, shown: Boolean) {
    val p = LocalPalette.current
    val kind = b.libraryKind
    // Each list is kept from its last load, so a page opens with it at once and only refreshes it.
    val accessRevision = b.locks.categoryRevision
    var filter by remember(accessRevision) { mutableStateOf("") }
    val lists = remember(accessRevision) { mutableStateMapOf<LibraryKind, LibraryResult>() }
    var found by remember(accessRevision) { mutableStateOf<Pair<LibraryKind, LibraryResult>?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var closes by remember { mutableIntStateOf(0) }
    val downloadsRevision = b.downloads.revision.intValue
    suspend fun load(k: LibraryKind, f: String) = b.db.io {
        when (k) {
            LibraryKind.HISTORY, LibraryKind.CLOSED -> {
                val unavailable = ArrayList<CategoryId?>()
                val entries = b.historyCategories().flatMap { category ->
                    catching {
                        if (k == LibraryKind.HISTORY) b.history.list(listOf(category), f, 2000)
                        else b.closedTabs.list(listOf(category), f)
                    }.getOrElse { error ->
                        android.util.Log.w("Antite", "$k unavailable for category $category", error)
                        unavailable += category
                        emptyList()
                    }
                }
                LibraryResult(entries.sortedByDescending { it.time }.take(if (k == LibraryKind.CLOSED) 50 else 2000), unavailable)
            }
            LibraryKind.BOOKMARKS -> LibraryResult(bookmarks(f))
            LibraryKind.DOWNLOADS -> LibraryResult(downloads(f))
        }
    }
    LaunchedEffect(accessRevision) {
        for (k in LibraryKind.entries) if (k !in lists) lists[k] = load(k, "")
    }
    val scope = b.historyScope
    val scoped = kind == LibraryKind.HISTORY || kind == LibraryKind.CLOSED
    val scopeLocked = scoped && b.categoryLocked(scope)
    LaunchedEffect(kind, filter, reload, downloadsRevision, shown, scope, scopeLocked, accessRevision) {
        if (!shown && kind in lists) return@LaunchedEffect
        if (filter.isEmpty()) {
            lists[kind] = load(kind, "")
        } else {
            // Typing in the search box: one query when the typing pauses, not one per letter.
            delay(150)
            found = kind to load(kind, filter)
        }
    }
    LaunchedEffect(shown) {
        if (shown) return@LaunchedEffect
        delay(Motion.closeMs().toLong())
        filter = ""
        found = null
        closes++
    }
    val result = if (filter.isEmpty()) lists[kind] else found?.takeIf { it.first == kind }?.second
    val cached = result?.entries.orEmpty()
    val unavailable = result?.unavailable.orEmpty().filter { (scope == null || scope == it) && !b.categoryLocked(it) }
    val items = if (scoped || kind == LibraryKind.DOWNLOADS) cached.filter { entry ->
        val id = entry.category
        (!scoped || scope == null || scope == id) && !b.categoryLocked(id)
    } else cached
    val loaded = if (filter.isEmpty()) kind in lists else found?.first == kind
    fun change(write: Db.() -> Unit) {
        b.activity.lifecycleScope.launch {
            catching { b.db.io(write) }.onSuccess { reload++ }.onFailure { error ->
                android.util.Log.w("Antite", "library change failed", error)
                b.toast(T.libraryChangeFailed)
            }
        }
    }

    val title = when (kind) {
        LibraryKind.HISTORY -> T.menuHistory
        LibraryKind.BOOKMARKS -> T.menuBookmarks
        LibraryKind.CLOSED -> T.menuRecentTabs
        LibraryKind.DOWNLOADS -> T.menuDownloads
    }
    val empty = when (kind) {
        LibraryKind.HISTORY -> T.libraryHistoryEmpty
        LibraryKind.BOOKMARKS -> T.libraryBookmarksEmpty
        LibraryKind.CLOSED -> T.libraryClosedEmpty
        LibraryKind.DOWNLOADS -> T.libraryDownloadsEmpty
    }
    val icon = when (kind) {
        LibraryKind.HISTORY -> R.drawable.ic_history
        LibraryKind.BOOKMARKS -> R.drawable.ic_star
        LibraryKind.CLOSED -> R.drawable.ic_tab
        LibraryKind.DOWNLOADS -> R.drawable.ic_download_done
    }

    fun open(e: Entry, newTab: Boolean) {
        val id = e.category
        if (b.categoryLocked(id)) return
        when (kind) {
            LibraryKind.CLOSED -> b.restoreClosed(e.id, id)
            LibraryKind.DOWNLOADS -> b.downloads.open(e)
            LibraryKind.HISTORY -> {
                val url = e.url ?: return
                b.overlay = dev.antite.browser.Overlay.NONE
                val current = b.current
                if (!newTab && current != null && !current.incognito && current.category == id) b.load(url, false)
                else b.openTab(url, false, null, true, id)
            }
            LibraryKind.BOOKMARKS -> {
                b.overlay = dev.antite.browser.Overlay.NONE
                b.load(e.url ?: return, newTab)
            }
        }
    }

    fun actions(e: Entry) {
        val name = e.title?.ifEmpty { null } ?: e.url ?: ""
        val list = when (kind) {
            LibraryKind.HISTORY -> listOf(
                DialogButton(T.openInNewTab) { open(e, true) },
                DialogButton(T.actionCopyLink) { b.activity.copy(e.url ?: "") },
                DialogButton(T.libraryDeleteFromHistory) { change { b.history.delete(e) } },
            )
            LibraryKind.BOOKMARKS -> listOf(
                DialogButton(T.openInNewTab) { open(e, true) },
                DialogButton(T.actionRename) {
                    b.show(UiDialog.Form(T.libraryBookmarkName, null, listOf(FormField(T.ntpTileName, e.title ?: "")),
                        onConfirm = { v -> change { renameBookmark(e.id, v[0].trim()) }; true }))
                },
                DialogButton(T.actionCopyLink) { b.activity.copy(e.url ?: "") },
                DialogButton(T.actionDelete) { change { deleteBookmark(e.id) } },
            )
            LibraryKind.CLOSED -> listOf(
                DialogButton(T.actionRestore) { open(e, false) },
                DialogButton(T.actionCopyLink) { b.activity.copy(e.url ?: "") },
                DialogButton(T.libraryRemoveFromList) { change { b.closedTabs.take(e.id, e.category) } },
            )
            LibraryKind.DOWNLOADS -> if (Downloads.loading(e)) listOf(
                DialogButton(T.libraryCancelDownload) { b.downloads.cancel(e) },
            ) else buildList {
                add(DialogButton(T.actionOpen) { b.downloads.open(e) })
                add(DialogButton(T.actionShare) { b.downloads.share(e) })
                if (Downloads.done(e)) add(DialogButton(T.vaultMoveIn) { b.vaultAccess.add(e) })
                add(DialogButton(T.libraryDropFromList) { change { deleteDownload(e.id) } })
            }
        }
        val id = e.category
        val version = b.locks.categoryVersion(id)
        b.showForCategory(id, UiDialog.Items(name, list.map { action ->
            DialogButton(action.label) { if (b.locks.categoryAccess(id, version)) action.action() }
        }))
    }

    fun clearAll() = when (kind) {
        LibraryKind.HISTORY -> b.confirm(T.libraryClearHistory, T.actionDelete) { change { b.eraseHistory(b.historyCategories()) } }
        LibraryKind.CLOSED -> change { b.closedTabs.clear(b.historyCategories()) }
        LibraryKind.DOWNLOADS -> b.confirm(T.libraryClearDownloads, T.actionClear) {
            val access = b.openCategories().filterNotNull().associateWith(b.locks::categoryVersion)
            change {
                val known = if (b.categories.loadError == null) b.categories.list.mapTo(HashSet()) { it.id } else null
                clearDownloads(access.filter { (id, version) -> b.locks.categoryAccess(id, version) }.keys, known)
            }
        }
        LibraryKind.BOOKMARKS -> {}
    }

    CompositionLocalProvider(LocalPageReset provides closes) {
        PageScaffold(title, { b.overlay = dev.antite.browser.Overlay.NONE }, actions = {
            if (kind != LibraryKind.BOOKMARKS) TextButton(onClick = ::clearAll) { Text(T.actionClear, color = p.accent) }
        }) {
            item { SearchField(filter) { filter = it } }
            if (scoped && b.categories.list.isNotEmpty()) item { HistoryScope(b) }
            if (scopeLocked) b.categories.byId(scope)?.let { note(T.categoryLocked(name = it.name)) }
            else if (loaded && items.isEmpty() && unavailable.isEmpty()) note(empty)
            for (category in unavailable) {
                val name = b.categories.byId(category)?.name ?: T.tabsUnsorted
                note(if (kind == LibraryKind.HISTORY) T.libraryHistoryUnreadable(name = name) else T.libraryClosedUnreadable(name = name))
            }
            if (kind == LibraryKind.DOWNLOADS && b.prefs.int("dlLayout", 0) == 1) {
                downloadBlocks(b, items, { open(it, false) }, ::actions)
                return@PageScaffold
            }
            // History of several categories together may repeat an id: the category keeps keys apart.
            items(items, key = { "${it.category}/${it.id}" }) { e ->
                val host = Urls.host(e.url)
                val sub = when (kind) {
                    LibraryKind.HISTORY -> "$host · ${ago(e.time)}"
                    LibraryKind.BOOKMARKS -> e.url
                    LibraryKind.CLOSED -> T.libraryClosedAt(host = host, ago = ago(e.time))
                    LibraryKind.DOWNLOADS -> "${Downloads.status(e)} · ${ago(e.time)}"
                }
                SettingRow(
                    e.title?.ifEmpty { null } ?: e.url ?: "", sub,
                    onClick = { open(e, false) }, onLongClick = { actions(e) },
                    leading = {
                        if (kind == LibraryKind.DOWNLOADS) Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                            MediaThumb(b, e, Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)), 80) { Ico(icon) }
                        } else {
                            val bmp = b.icons.get(e.category, host)
                            if (bmp != null) SiteIcon(bmp, host, 24) else Ico(icon)
                        }
                    },
                )
            }
        }
    }
}

// Whose history the page lists: all open categories together or one of them; a locked one asks to be opened.
@Composable
private fun HistoryScope(b: Browser) {
    val p = LocalPalette.current
    val all = listOf<Pair<CategoryId?, String>>(null to T.tabsAll) + b.categories.list.map { it.id to it.name }
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(all, key = { it.first?.value ?: "" }) { (key, name) ->
            val selected = b.historyScope == key
            val locked = key != null && b.categoryLocked(key)
            Row(
                Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(if (selected) p.accent else Color.Transparent)
                    .then(if (selected) Modifier else Modifier.border(1.dp, p.divider, RoundedCornerShape(17.dp)))
                    .clickable {
                        b.historyScope = key
                        if (locked) b.categories.byId(key)?.let(b::unlockCategory)
                    }.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (locked) Ico(R.drawable.ic_shield_lock, if (selected) p.background else p.text, 16, Modifier.padding(end = 4.dp))
                Text(name, color = if (selected) p.background else p.text, fontSize = 14.sp, maxLines = 1)
            }
        }
    }
}
