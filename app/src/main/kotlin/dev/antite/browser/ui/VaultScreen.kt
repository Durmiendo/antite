package dev.antite.browser.ui

import android.app.KeyguardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.antite.browser.Browser
import dev.antite.browser.R
import dev.antite.browser.data.MediaVault
import dev.antite.browser.data.document
import dev.antite.browser.data.VaultEntryId
import dev.antite.browser.data.VaultFolderId
import dev.antite.browser.data.VaultIndex
import dev.antite.browser.l10n.T
import dev.antite.browser.ring
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private const val SORT = "vaultSort"
private val TOP = VaultFolderId(-1L)

private fun sorted(items: List<MediaVault.Item>, sort: String) = when (sort) {
    "name" -> items.sortedBy { it.name.lowercase() }
    "size" -> items.sortedByDescending { it.size }
    else -> items.sortedByDescending { it.time }
}

// Selected entries dragged onto a folder tile or a step of the path move there. Targets and the finger are in window
// coordinates; TOP is the top of the storage.
private class FolderDrop {
    val targets = mutableStateMapOf<VaultFolderId, LayoutCoordinates>()
    var dragging by mutableStateOf(false)
    var finger by mutableStateOf(Offset.Unspecified)

    val target: VaultFolderId? get() = if (!dragging || !finger.isSpecified) null else
        targets.entries.firstOrNull { it.value.isAttached && it.value.boundsInWindow().contains(finger) }?.key

    fun finish(b: Browser, selected: Set<VaultEntryId>, clear: () -> Unit) {
        val to = target
        cancel()
        if (to != null && selected.isNotEmpty()) b.vaultMoveTo(selected, to.takeIf { it != TOP }, clear)
    }

    fun cancel() {
        dragging = false
        finger = Offset.Unspecified
    }
}

@Composable
fun VaultScreen(b: Browser, shown: Boolean) {
    var filter by remember { mutableStateOf("") }
    var viewer by remember { mutableStateOf<MediaVault.Item?>(null) }
    // The open folder; null is the top of the storage.
    var folder by remember { mutableStateOf<VaultFolderId?>(null) }
    var selected by remember { mutableStateOf(emptySet<VaultEntryId>()) }
    var sort by remember { mutableStateOf(b.prefs.string(SORT, "date")) }
    // Closed with the page: it comes back to the search and the grid, not to the file that was open.
    LaunchedEffect(shown) {
        if (shown) return@LaunchedEffect
        delay(Motion.closeMs().toLong())
        filter = ""
        viewer = null
        folder = null
        selected = emptySet()
    }
    val all = b.mediaVault.items
    val folders = b.mediaVault.folders
    if (folder != null && folders.none { it.id == folder }) folder = null
    // Files that went away (moved by another way, deleted) leave the selection.
    val present = remember(all, folders) { all.map { it.id }.toSet<VaultEntryId>() + folders.map { it.id } }
    if (selected.any { it !in present }) selected = selected.filter { it in present }.toSet()
    val items = remember(all, folder, sort) { sorted(all.filter { it.folder == folder }, sort) }
    // The search looks through every folder.
    val found = remember(items, all, filter, sort) { if (filter.isEmpty()) items else sorted(all.filter { it.name.contains(filter, true) }, sort) }
    BackHandler(enabled = shown && viewer == null && selected.isNotEmpty()) { selected = emptySet() }
    BackHandler(enabled = shown && viewer == null && selected.isEmpty() && folder != null) {
        folder = folders.firstOrNull { it.id == folder }?.parent
    }
    val viewable = remember(found) { found.filter(::viewable) }
    val drop = remember { FolderDrop() }
    val root = remember { arrayOfNulls<LayoutCoordinates>(1) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { root[0] = it }) {
        val focus = LocalFocusManager.current
        // The search keeps no focus under the viewer, or the keyboard comes back over it when the app is reopened.
        VaultGrid(b, VaultGridState(filter, items, found, folder, selected, sort, drop),
            onFilter = { filter = it },
            onFolder = { folder = it },
            onSort = { s ->
                sort = s
                b.prefs.edit { putString(SORT, s) }
            },
            onSelect = { selected = it },
            open = { focus.clearFocus(); viewer = it })
        // What is being dragged follows the finger: a count over the target.
        val at = drop.finger
        val local = root[0]?.takeIf { it.isAttached && at.isSpecified }?.windowToLocal(at)
        if (drop.dragging && local != null) {
            Text("${selected.size}", color = LocalPalette.current.background, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.offset { IntOffset(local.x.roundToInt() - 20, local.y.roundToInt() - 60) }
                    .clip(RoundedCornerShape(16.dp)).background(LocalPalette.current.accent).padding(horizontal = 12.dp, vertical = 6.dp))
        }
        val viewing = viewer?.takeIf { b.vaultAccess.open }
        if (viewing != null) {
            BackHandler(enabled = shown) { viewer = null }
            val kind = viewing.document()
            if (kind != null) VaultDocumentViewer(b, viewing, kind) { viewer = null }
            else VaultViewer(b, viewing, { viewer = null }, viewable)
        }
    }
}

private class VaultGridState(
    val filter: String, val items: List<MediaVault.Item>, val found: List<MediaVault.Item>, val folder: VaultFolderId?,
    val selected: Set<VaultEntryId>, val sort: String, val drop: FolderDrop,
)

@Composable
private fun VaultGrid(
    b: Browser, s: VaultGridState, onFilter: (String) -> Unit, onFolder: (VaultFolderId?) -> Unit, onSort: (String) -> Unit,
    onSelect: (Set<VaultEntryId>) -> Unit, open: (MediaVault.Item) -> Unit,
) {
    val p = LocalPalette.current
    val selecting = s.selected.isNotEmpty()
    val folders = b.mediaVault.folders
    val subfolders = if (s.filter.isEmpty()) folders.filter { it.parent == s.folder }.sortedBy { it.name.lowercase() } else emptyList()
    val cycles = remember(folders) { VaultIndex.cycleFolders(folders) }
    val chosen = { (b.mediaVault.items + b.mediaVault.folders).filter { it.id in s.selected } }
    fun toggle(id: VaultEntryId) = onSelect(if (id in s.selected) s.selected - id else s.selected + id)
    fun dropped(id: VaultEntryId) = s.drop.finish(b, s.selected + id) { onSelect(emptySet()) }
    PageScaffold(
        if (selecting) T.vaultSelected(count = s.selected.size) else T.vaultTitle,
        { if (selecting) onSelect(emptySet()) else b.overlay = dev.antite.browser.Overlay.NONE },
        actions = {
            if (!b.vaultAccess.open || b.mediaVault.indexUnreadable) return@PageScaffold
            if (selecting) {
                IconBtn(R.drawable.ic_select_all, T.vaultSelectAll) { onSelect(s.found.map { it.id }.toSet<VaultEntryId>() + subfolders.map { it.id }) }
                IconBtn(R.drawable.ic_folder, T.vaultToFolder) { b.vaultMove(chosen()) { onSelect(emptySet()) } }
                IconBtn(R.drawable.ic_delete, T.actionDelete) { b.vaultDelete(chosen()) { onSelect(emptySet()) } }
                IconBtn(R.drawable.ic_more_vert, T.vaultMore) { b.vaultFileMenu(chosen()) { onSelect(emptySet()) } }
            } else {
                IconBtn(R.drawable.ic_sort, T.vaultSort) { b.vaultSortMenu(s.sort, onSort) }
                IconBtn(R.drawable.ic_add, T.vaultAdd) { b.vaultAddMenu(s.folder, onFolder) }
            }
        },
    ) {
        if (!b.ring.mode.usesPassword && b.activity.getSystemService(KeyguardManager::class.java)?.isDeviceSecure != true) {
            item { Badge(T.vaultNoLockBadge, Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) }
        }
        if (!b.vaultAccess.open) {
            item {
                Column(
                    Modifier.fillMaxWidth().padding(top = 64.dp, bottom = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Ico(R.drawable.ic_shield_lock, size = 44, modifier = Modifier.padding(bottom = 16.dp))
                    Text(T.vaultLocked, color = p.text, fontSize = 16.sp, modifier = Modifier.padding(bottom = 16.dp))
                    TextButton(onClick = { b.vaultAccess.unlock() }) { Text(T.vaultUnlock, color = p.accent) }
                }
            }
            return@PageScaffold
        }
        if (b.mediaVault.indexUnreadable) {
            note(T.vaultIndexUnreadable)
            return@PageScaffold
        }
        item { SearchField(s.filter, onFilter) }
        item(key = "path") { PathLine(b, s.folder, s.drop, onFolder) }
        if (b.mediaVault.failedDownloads > 0) note(T.vaultDownloadRecoveryFailed)
        if (b.mediaVault.pending.isNotEmpty()) item { Badge(T.vaultEncrypting, Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) }
        if (s.folder == null && s.filter.isEmpty() && cycles.isNotEmpty()) {
            note(T.vaultFolderCycle)
            items(cycles, key = { "repair:${it.id}" }) { folder ->
                SettingRow(folder.name, T.vaultRecoverFolder, onClick = {
                    b.confirm(T.vaultRecoverFolderConfirm(name = folder.name), T.vaultRecoverFolder) {
                        b.vaultMoveTo(setOf(folder.id), null)
                    }
                })
            }
        }
        if (s.items.isEmpty() && subfolders.isEmpty()) {
            note(if (s.folder == null) T.vaultEmpty else T.vaultFolderEmpty)
            if (s.folder == null) item(key = "ways") { AddWays() }
        } else if (s.filter.isNotEmpty() && s.found.isEmpty()) {
            note(T.vaultNotFound)
        }
        subfolders.chunked(2).forEach { row ->
            item(key = "folders:${row.first().id}") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { f ->
                        val on = f.id in s.selected
                        val action = Modifier.weight(1f).entryGesture(f.id, on, s.drop,
                            tap = { if (selecting) toggle(f.id) else onFolder(f.id) },
                            hold = { onSelect(s.selected + f.id) }, dropped = { dropped(f.id) })
                        FolderTile(f, on, s.drop, action)
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        s.found.chunked(2).forEach { row ->
            item(key = "row:${row.first().id}") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { i ->
                        val on = i.id in s.selected
                        val action = Modifier.weight(1f).entryGesture(i.id, on, s.drop,
                            tap = {
                                when {
                                    selecting -> toggle(i.id)
                                    i.id in b.mediaVault.pending -> b.toast(T.vaultEncrypting)
                                    viewable(i) || i.document() != null -> open(i)
                                    else -> onSelect(setOf(i.id))
                                }
                            },
                            hold = { onSelect(s.selected + i.id) },
                            dropped = { dropped(i.id) })
                        Column(action.padding(vertical = 3.dp)) { VaultTileContent(b.mediaVault, i, on) }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

// How files get in, as plates instead of a paragraph.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddWays() {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(T.vaultWayAdd, T.vaultWayShare, T.vaultWayDownloads, T.vaultWayDownloadHere).forEach { Badge(it) }
    }
}

private fun Modifier.dropTarget(drop: FolderDrop, id: VaultFolderId): Modifier = onGloballyPositioned { drop.targets[id] = it }

// Where the grid is: the top of the storage and the folders down to the open one, each a step back and a place to
// drop files on. New folders come from "+" at the top, which stays in reach however deep the path gets.
@Composable
private fun PathLine(b: Browser, folder: VaultFolderId?, drop: FolderDrop, onFolder: (VaultFolderId?) -> Unit) {
    val p = LocalPalette.current
    val path = b.mediaVault.path(folder)
    LazyRow(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        item(key = "top") {
            val aimed = drop.target == TOP
            Text(T.vaultTitle, color = if (folder == null) p.text else p.accent, fontSize = 14.sp, maxLines = 1,
                modifier = Modifier.dropTarget(drop, TOP).clip(RoundedCornerShape(8.dp))
                    .background(if (aimed) p.pill else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable { onFolder(null) }.padding(6.dp))
        }
        items(path, key = { it.id.value }) { f ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("›", color = p.textSecondary, fontSize = 14.sp)
                val aimed = drop.target == f.id
                Text(f.name, color = if (f.id == folder) p.text else p.accent, fontSize = 14.sp, maxLines = 1,
                    modifier = Modifier.dropTarget(drop, f.id).clip(RoundedCornerShape(8.dp))
                        .background(if (aimed) p.pill else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable { onFolder(f.id) }.padding(6.dp))
            }
        }
    }
}

@Composable
private fun FolderTile(f: MediaVault.Folder, on: Boolean, drop: FolderDrop, modifier: Modifier) {
    val p = LocalPalette.current
    val aimed = drop.target == f.id
    Row(
        modifier.height(56.dp).dropTarget(drop, f.id).clip(RoundedCornerShape(12.dp)).background(p.pill)
            .then(if (on || aimed) Modifier.border(2.dp, p.accent, RoundedCornerShape(12.dp)) else Modifier)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ico(R.drawable.ic_folder, size = 24, modifier = Modifier.padding(end = 10.dp))
        Text(f.name, color = p.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (on) Ico(R.drawable.ic_check_circle, p.accent, 24)
    }
}

// A tap opens (or, while selecting, picks); a long press selects, and a finger kept down after it drags the
// selection onto a folder.
@Composable
private fun Modifier.entryGesture(
    id: VaultEntryId, on: Boolean, drop: FolderDrop, tap: () -> Unit, hold: () -> Unit, dropped: () -> Unit,
): Modifier {
    val coords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val onTap by rememberUpdatedState(tap)
    val onHold by rememberUpdatedState(hold)
    val onDropped by rememberUpdatedState(dropped)
    return onGloballyPositioned { coords[0] = it }
        .semantics(mergeDescendants = true) {
            selected = on
            onClick { onTap(); true }
            onLongClick { onHold(); true }
        }.pointerInput(id) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val long = awaitLongPressOrCancellation(down.id)
                if (long == null) {
                    val up = currentEvent.changes.firstOrNull { it.id == down.id }
                    if (up != null && up.changedToUp() && !up.isConsumed) onTap()
                    return@awaitEachGesture
                }
                onHold()
                drop.dragging = true
                try {
                    val completed = drag(long.id) { change ->
                        coords[0]?.takeIf { it.isAttached }?.let { drop.finger = it.localToWindow(change.position) }
                        change.consume()
                    }
                    if (completed) onDropped()
                } finally {
                    drop.cancel()
                }
            }
        }
}
