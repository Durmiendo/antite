package dev.antite.browser.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.antite.browser.R
import dev.antite.browser.UiDialog
import dev.antite.browser.UploadSource
import dev.antite.browser.data.MediaVault
import dev.antite.browser.data.VaultFileId
import dev.antite.browser.data.VaultFolderId
import dev.antite.browser.data.VaultIndex
import dev.antite.browser.l10n.T
import kotlinx.coroutines.launch

@Composable
internal fun VaultFilesDialog(vault: MediaVault, d: UiDialog.VaultFiles, close: () -> Unit) {
    val p = LocalPalette.current
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var folder by remember(d) { mutableStateOf<VaultFolderId?>(null) }
    var searching by remember(d) { mutableStateOf(false) }
    var query by remember(d) { mutableStateOf("") }
    var list by remember(d) { mutableStateOf(false) }
    var selectedIds by remember(d) { mutableStateOf(emptySet<VaultFileId>()) }

    val path = remember(d, folder) { VaultIndex.path(d.folders, folder) }
    val term = query.trim()
    val visible = remember(d, folder, term) {
        if (term.isNotEmpty()) d.files.filter { it.name.contains(term, ignoreCase = true) }
        else d.files.filter { it.folder == folder }
    }
    val children = remember(d, folder, term) {
        if (term.isEmpty()) d.folders.filter { it.parent == folder }.sortedBy { it.name.lowercase() }
        else emptyList()
    }
    val grid = rememberLazyGridState()
    LaunchedEffect(folder, term) { grid.scrollToItem(0) }

    fun back() {
        when {
            drawer.isOpen -> scope.launch { drawer.close() }
            searching -> { searching = false; query = "" }
            selectedIds.isNotEmpty() -> selectedIds = emptySet()
            folder != null -> folder = path.lastOrNull()?.parent
            else -> close()
        }
    }

    Dialog(onDismissRequest = ::back, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn,
    )) {
        ModalNavigationDrawer(
            drawerState = drawer,
            gesturesEnabled = drawer.isOpen,
            drawerContent = {
                VaultPickerSources({ source -> d.onSource(source); close() }, { scope.launch { drawer.close() } })
            },
        ) {
            Column(Modifier.fillMaxSize().background(p.background)) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (selectedIds.isEmpty()) {
                        IconBtn(R.drawable.ic_menu, T.uploadOpenFrom) { scope.launch { drawer.open() } }
                    } else {
                        IconBtn(R.drawable.ic_close, T.actionClear) { selectedIds = emptySet() }
                    }
                    val title = if (selectedIds.isEmpty()) path.lastOrNull()?.name ?: T.vaultTitle
                        else T.vaultSelected(count = selectedIds.size)
                    Text(title, color = p.text, fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 4.dp))
                    IconBtn(if (searching) R.drawable.ic_close else R.drawable.ic_search, if (searching) T.actionClose else T.librarySearch) {
                        searching = !searching
                        if (!searching) query = ""
                    }
                    if (selectedIds.isNotEmpty()) TextButton(onClick = {
                        d.onPick(d.files.filter { it.id in selectedIds })
                        close()
                    }) { Text(T.actionOpen, color = p.accent) }
                }
                HorizontalDivider(color = p.divider)
                if (searching) SearchField(query) { query = it }
                Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (folder != null && term.isEmpty()) {
                        IconBtn(R.drawable.ic_arrow_back, T.actionBack) { folder = path.lastOrNull()?.parent }
                    }
                    val location = (listOf(T.vaultTitle) + path.map { it.name }).joinToString(" › ")
                    Text(location, color = p.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 16.dp))
                    IconBtn(if (list) R.drawable.ic_grid_view else R.drawable.ic_list, if (list) T.uploadShowGrid else T.uploadShowList) {
                        list = !list
                    }
                }
                LazyVerticalGrid(
                    columns = GridCells.Fixed(if (list) 1 else 2),
                    modifier = Modifier.weight(1f),
                    state = grid,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(children, key = { "folder-${it.id.value}" }) { child ->
                        PickerFolder(child.name) { folder = child.id }
                    }
                    items(visible, key = { "file-${it.id.value}" }) { file ->
                        val on = file.id in selectedIds
                        val click = {
                            if (d.multiple) selectedIds = if (on) selectedIds - file.id else selectedIds + file.id
                            else { d.onPick(listOf(file)); close() }
                        }
                        val item = Modifier.semantics { selected = on }.clickable(onClick = click)
                        if (list) {
                            Row(item.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                                VaultThumb(vault, file, Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).background(p.pill))
                                Text(file.name, color = p.text, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
                                if (on) Ico(R.drawable.ic_check_circle, p.accent, modifier = Modifier.padding(end = 8.dp))
                            }
                        } else Column(item) { VaultTileContent(vault, file, on) }
                    }
                    if (visible.isEmpty() && children.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(if (term.isEmpty()) T.vaultFolderEmpty else T.vaultNotFound, color = p.textSecondary,
                            modifier = Modifier.padding(vertical = 16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun VaultPickerSources(open: (UploadSource) -> Unit, keepVault: () -> Unit) {
    val p = LocalPalette.current
    ModalDrawerSheet(drawerContainerColor = p.background) {
        Text(T.uploadOpenFrom, color = p.text, fontSize = 20.sp,
            modifier = Modifier.padding(start = 20.dp, top = 24.dp, bottom = 12.dp))
        SettingRow(T.uploadRecent, onClick = { open(UploadSource.RECENT) }, leading = { Ico(R.drawable.ic_history) })
        SettingRow(T.uploadImages, onClick = { open(UploadSource.IMAGES) }, leading = { Ico(R.drawable.ic_image) })
        SettingRow(T.uploadDownloads, onClick = { open(UploadSource.DOWNLOADS) }, leading = { Ico(R.drawable.ic_download) })
        SettingRow(T.uploadFromDevice, onClick = { open(UploadSource.DEVICE) }, leading = { Ico(R.drawable.ic_devices) })
        SettingRow(T.vaultTitle, onClick = keepVault, leading = { Ico(R.drawable.ic_shield_lock, p.accent) })
    }
}

@Composable
private fun PickerFolder(name: String, open: () -> Unit) {
    val p = LocalPalette.current
    Row(Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(12.dp)).background(p.pill)
        .clickable(onClick = open).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Ico(R.drawable.ic_folder, modifier = Modifier.padding(end = 10.dp))
        Text(name, color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
