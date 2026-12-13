package dev.antite.browser.ui

import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.antite.browser.Browser
import dev.antite.browser.DialogButton
import dev.antite.browser.UiDialog
import dev.antite.browser.FormField
import dev.antite.browser.data.MediaVault
import dev.antite.browser.data.VaultEntry
import dev.antite.browser.data.VaultEntryId
import dev.antite.browser.data.VaultIndex
import dev.antite.browser.data.VaultFolderId
import dev.antite.browser.data.VaultShare
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching

// What can be done to files of the storage, from the grid's selection and from the viewer alike. Files leave the
// storage only by "Restore" (back to downloads) and "Share", which streams them decrypted (VaultShare).
fun Browser.vaultMove(items: List<VaultEntry>, done: () -> Unit = {}) {
    val selected = items.map { it.id }.toSet()
    pickFolder(selected) { target -> vaultMoveTo(selected, target, done) }
}

internal fun Browser.vaultMoveTo(selected: Set<VaultEntryId>, target: VaultFolderId?, done: () -> Unit = {}) {
    mediaVault.move(selected, target) { result ->
        result.onSuccess {
            toast(T.vaultMoved(count = selected.size))
            done()
        }.onFailure { error ->
            toast(when ((error as? VaultIndex.MoveException)?.reason) {
                VaultIndex.MoveFailure.MISSING -> T.vaultMoveMissing
                VaultIndex.MoveFailure.CYCLE -> T.vaultMoveCycle
                VaultIndex.MoveFailure.BROKEN_TARGET -> T.vaultMoveBroken
                null -> T.vaultUpdateFailed
            })
        }
    }
}

fun Browser.vaultShare(items: List<MediaVault.Item>) {
    catching { activity.startActivity(VaultShare.intent(activity, items)) }
        .onFailure { android.util.Log.w("Antite", "vault share failed", it) }
}

fun Browser.vaultRestore(items: List<MediaVault.Item>, done: () -> Unit = {}) = mediaVault.restore(items) { n ->
    downloads.revision.intValue++
    toast(if (n == 0) T.vaultRestoreFailed else T.vaultRestoredCount(count = n))
    done()
}

fun Browser.vaultDelete(items: List<VaultEntry>, done: () -> Unit = {}) {
    val message = when {
        items.any { it is MediaVault.Folder } -> T.vaultDeleteSelection(count = items.size)
        items.size == 1 -> T.vaultDeleteConfirm
        else -> T.vaultDeleteCountConfirm(count = items.size)
    }
    confirm(message, T.actionDelete) {
        mediaVault.delete(items.map { it.id }.toSet()) { result ->
            result.onSuccess { toast(T.vaultDeleted); done() }.onFailure { toast(T.vaultDeleteFailed) }
        }
    }
}

fun Browser.vaultRename(i: VaultEntry, done: () -> Unit = {}) {
    val field = if (i is MediaVault.Folder) T.vaultFolderName else T.vaultFileName
    show(UiDialog.Form(T.vaultRename, null, listOf(FormField(field, i.name, FormField.Kind.NAME)), onConfirm = { v ->
        val name = v[0].trim()
        if (name.isEmpty()) return@Form false
        mediaVault.rename(i, name) { result -> result.onSuccess { done() }.onFailure { toast(T.vaultUpdateFailed) } }
        true
    }))
}

fun Browser.vaultInfo(i: MediaVault.Item) {
    val folder = mediaVault.path(i.folder).joinToString(" › ") { it.name }.ifEmpty { T.vaultTitle }
    val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
        .format(java.util.Date(i.time))
    show(UiDialog.Message(i.name, T.vaultInfoText(type = i.mime,
        size = android.text.format.Formatter.formatShortFileSize(activity, i.size), date = date, folder = folder),
        buttons = listOf(DialogButton(T.actionClose))))
}

// Everything at once, for the viewer's menu and for the selection's "more".
fun Browser.vaultFileMenu(items: List<VaultEntry>, done: () -> Unit = {}) {
    val one = items.singleOrNull()
    val files = items.filterIsInstance<MediaVault.Item>()
    val filesOnly = files.isNotEmpty() && files.size == items.size
    show(UiDialog.Items(one?.name ?: T.vaultSelected(count = items.size), listOfNotNull(
        DialogButton(T.vaultToFolder) { vaultMove(items, done) },
        if (filesOnly) DialogButton(T.vaultShare) { vaultShare(files) } else null,
        one?.let { DialogButton(T.vaultRename) { vaultRename(it, done) } },
        (one as? MediaVault.Item)?.let { DialogButton(T.vaultInfo) { vaultInfo(it) } },
        if (filesOnly) DialogButton(T.vaultRestore) { vaultRestore(files, done) } else null,
        DialogButton(T.actionDelete) { vaultDelete(items, done) },
    )))
}

fun Browser.vaultFolderName(title: String, name: String, done: (String) -> Unit) {
    show(UiDialog.Form(title, null, listOf(FormField(T.vaultFolderName, name, FormField.Kind.NAME)), onConfirm = { v ->
        val entered = v[0].trim()
        if (entered.isEmpty()) return@Form false
        done(entered)
        true
    }))
}

// Every folder by its full path, and the top of the storage.
internal fun Browser.pickFolder(selected: Set<VaultEntryId>, done: (VaultFolderId?) -> Unit) {
    val folders = mediaVault.folders
    val list = folders.filter { VaultIndex.moveFailure(folders, selected, it.id) == null }
        .map { f -> mediaVault.path(f.id).joinToString(" › ") { it.name } to f.id }.sortedBy { it.first.lowercase() }
    show(UiDialog.Items(T.vaultToFolder, listOf(DialogButton(T.vaultNoFolder) { done(null) }) +
        list.map { (name, id) -> DialogButton(name) { done(id) } }))
}

// Files from the system file chooser go into the open folder.
fun Browser.vaultImport(folder: VaultFolderId?) = activity.openDocuments { uris ->
    if (uris.isEmpty()) return@openDocuments
    toast(T.vaultAdding(count = uris.size))
    mediaVault.import(uris, folder, prefs.bool("vaultDeleteOriginal", true)) { added, failed -> vaultImported(added, failed) }
}

fun Browser.vaultImported(added: Int, failed: Int) =
    toast(if (failed == 0) T.vaultAdded(count = added) else T.vaultAddedSome(count = added, failed = failed))

internal fun Browser.vaultSortMenu(current: String, onSort: (String) -> Unit) {
    show(UiDialog.Items(T.vaultSort, listOf("date" to T.vaultSortDate, "name" to T.vaultSortName, "size" to T.vaultSortSize)
        .map { (key, label) -> DialogButton(if (key == current) "✓ $label" else label) { onSort(key) } }))
}

// "+" at the top: a folder or files, both into the open folder.
internal fun Browser.vaultAddMenu(folder: VaultFolderId?, onFolder: (VaultFolderId?) -> Unit) {
    show(UiDialog.Items(T.vaultAdd, listOf(
        DialogButton(T.vaultFolderNew) { vaultFolderName(T.vaultFolderNew, "") { name ->
            mediaVault.addFolder(name, folder) { result -> result.onSuccess { onFolder(it.id) }.onFailure { toast(T.vaultUpdateFailed) } }
        } },
        DialogButton(T.vaultAddFiles) { vaultImport(folder) },
    )))
}
