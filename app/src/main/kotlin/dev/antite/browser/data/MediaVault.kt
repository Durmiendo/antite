package dev.antite.browser.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.antite.browser.lang.catching
import dev.antite.browser.service.DownloadService
import dev.antite.browser.service.Downloads
import dev.antite.keys.Cipher256
import dev.antite.keys.Disk
import dev.antite.keys.KeyRing
import dev.antite.operations.ImportResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.OutputStream

// Files taken out of the downloads list, downloaded straight into it or added from other apps: the file lives in the
// app's private folder, encrypted (VaultFile), so other apps and the gallery do not see
// it. Every file has its own key; names, folders and those keys live in the index, sealed by the vault data key of the
// key ring. Deleting a file replaces the data key, so the file's key is gone for good with the old one.
// What reads a file of the storage, for the interface: it needs no part of the key ring for that.
typealias VaultReader = dev.antite.keys.VaultFile.Reader

sealed interface VaultEntry {
    val id: VaultEntryId
    val name: String
}

class MediaVault(
    private val context: Context,
    dir: File = File(context.filesDir, "vault"),
    ring: KeyRing = Secure.ring(context),
    legacyUnwrap: (ByteArray) -> ByteArray = Crypto::open,
    cipher: () -> Cipher256 = { Secure.cipher(context) },
    zeros: () -> Boolean = { Secure.wipeZeros(context) },
    private val legacyMoved: () -> Unit = { Secure.legacyMoved(context, "vault") },
    disk: Disk = Secure.disk(context),
) {
    companion object {
        @Volatile
        private var instance: MediaVault? = null

        // One per process: two on the same folder would tidy away each other's unfinished files.
        fun get(context: Context): MediaVault =
            instance ?: synchronized(this) { instance ?: MediaVault(context.applicationContext).also { instance = it } }

        private fun sanitize(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\n\r]"), "_").take(100).ifEmpty { "file" }
    }

    data class Item(
        override val id: VaultFileId, override val name: String, val mime: String, val size: Long, val time: Long, val source: String,
        val folder: VaultFolderId? = null,
    ) : VaultEntry

    // Folders nest: parent is the folder it sits in, null for the top.
    data class Folder(override val id: VaultFolderId, override val name: String, val parent: VaultFolderId? = null) : VaultEntry

    private val core = VaultCore(disk, dir, ring, legacyUnwrap, cipher, zeros, { m, e -> Log.w("Antite", m, e) })

    // One worker: every operation rewrites the whole index, so two at once would lose each other's entries.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val io = CoroutineScope(SupervisorJob() + dispatcher)
    private val main = Handler(Looper.getMainLooper())

    var items by mutableStateOf(emptyList<Item>())
        private set
    var folders by mutableStateOf(emptyList<Folder>())
        private set
    // Whether the index is read: with a password the vault stays closed until the key ring is unlocked.
    var opened by mutableStateOf(false)
        private set
    // Files still waiting for their encryption or for the new cipher; they cannot be opened meanwhile.
    var pending by mutableStateOf(emptySet<VaultFileId>())
        private set
    var indexUnreadable by mutableStateOf(false)
        private set
    var failedDownloads by mutableIntStateOf(0)
        private set
    val revision = mutableIntStateOf(0)

    init {
        if (ring.unlocked) catching { open() }.onFailure { Log.w("Antite", "vault not opened", it) }
    }

    // Reads the index; the key ring must be unlocked.
    @Synchronized
    fun open() {
        if (opened) return
        core.open()
        opened = true
        show()
        pending = items.filter { core.needsWork(it) }.map { it.id }.toSet()
        io.launch { moveOver() }
        refresh()
    }

    // Forgets the index and wipes the file keys; used when the key ring locks.
    @Synchronized
    fun close() {
        VaultShare.revokeAll(context)
        core.close()
        show()
        pending = emptySet()
        opened = false
        refresh()
    }

    // The core's lists, as the interface sees them.
    private fun show() {
        items = core.items
        folders = core.folders
        indexUnreadable = core.unreadable
        failedDownloads = core.failedDownloads
    }

    private fun refresh() {
        main.post { revision.intValue++ }
    }

    fun reader(item: Item) = core.reader(item)

    fun thumb(item: Item): ByteArray? = core.thumb(item)

    fun saveThumb(item: Item, jpeg: ByteArray) {
        catching { core.saveThumb(item, jpeg) }.onFailure { Log.w("Antite", "vault preview not saved", it) }
    }

    // A download straight into the vault: the entry is made up front, its file is written by the download and the
    // entry joins the index only once the file is complete.
    fun reserve(name: String, mime: String, source: String): Item {
        if (!opened) throw KeyRing.LockedException()
        return core.reserve(Item(core.newFileId(), sanitize(name), mime, 0, System.currentTimeMillis(), source))
    }

    suspend fun reserveDownload(name: String, mime: String, source: String, folder: DownloadSubfolder?): Item =
        kotlinx.coroutines.withContext(dispatcher) {
            if (!opened) throw KeyRing.LockedException()
            var next = core.folders
            var parent: VaultFolderId? = null
            for (part in folder?.parts.orEmpty()) {
                val found = next.firstOrNull { it.parent == parent && it.name == part }
                    ?: Folder(core.newFolderId(), part, parent).also { next = next + it }
                parent = found.id
            }
            if (next !== core.folders) {
                core.saveContents(VaultIndex.Contents(core.items, next))
                show()
                refresh()
            }
            core.reserve(Item(core.newFileId(), sanitize(name), mime, 0, System.currentTimeMillis(), source, parent))
    }

    fun output(item: Item): OutputStream = core.output(item)

    fun discard(item: Item) {
        io.launch { catching { core.discard(item) }.onFailure { Log.w("Antite", "vault download not discarded", it) } }
    }

    fun finishDownload(item: Item) = core.finishDownload(item)

    fun receive(item: Item, done: (Result<Boolean>) -> Unit = {}) {
        io.launch {
            val result = catching { core.receive(item) }.onFailure { Log.w("Antite", "vault download not added to the index", it) }
            main.post { done(result) }
            show()
            refresh()
        }
    }

    private fun moveOver() {
        val clean = core.moveOver { id -> pending = pending - id }
        if (clean) legacyMoved()
        show()
        refresh()
    }

    // Puts every file under the given cipher, one at a time, then replaces the data key so the old file keys die.
    // Whether a file of the open vault is still sealed with another cipher than target.
    fun waitsForCipher(target: Cipher256): Boolean = items.any { core.cipherOf(it).let { c -> c != target } }

    fun recrypt(target: Cipher256, done: (Throwable?) -> Unit = {}) {
        io.launch {
            var failure: Throwable? = null
            val todo = items.filter { core.cipherOf(it).let { c -> c != null && c != target } }
            pending = pending + todo.map { it.id }
            for (item in todo) {
                catching { core.recrypt(item, target) }.onFailure {
                    failure = failure ?: it
                    Log.w("Antite", "vault file ${item.id} not re-encrypted", it)
                }
                show()
                pending = pending - item.id
                refresh()
            }
            if (opened && failure == null) catching { core.saveRotated() }.onFailure {
                failure = it
                Log.w("Antite", "vault key not replaced", it)
            }
            main.post { done(failure) }
            refresh()
        }
    }

    private fun store(uri: Uri, item: Item, delete: Boolean): ImportResult {
        val resolver = context.contentResolver
        val size = {
            catching {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
                }
            }.getOrNull()
        }
        try {
            return core.store(item, size, if (delete) ({ deleteFile(uri) }) else null) {
                resolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
            }
        } finally {
            show()
        }
    }

    // A download entry moves in: the file is copied and indexed, only then the original (if asked) goes away
    // together with its downloads row.
    fun add(e: Entry, deleteOriginal: Boolean, done: (ImportResult?) -> Unit) {
        val uri = e.url ?: return done(null)
        val mime = Downloads.mime(e).takeIf { it != "*/*" } ?: "application/octet-stream"
        if (!opened) return done(null)
        val item = Item(core.newFileId(), sanitize(e.title ?: "file"), mime, Downloads.size(e), System.currentTimeMillis(), Downloads.source(e))
        io.launch {
            val result = catching { store(Uri.parse(uri), item, deleteOriginal) }
                .onFailure { Log.w("Antite", "vault add failed", it) }.getOrNull()
            if (result?.moved == true) {
                // The row stays while its file does, so the downloads list keeps showing what is on the device.
                catching { Db.get(context).io { deleteDownload(e.id) } }.onFailure { Log.w("Antite", "download row not removed", it) }
            }
            main.post { done(result) }
            refresh()
        }
    }

    // Files picked in the system file chooser or shared by another app. An original is deleted only where asked and
    // where its provider lets us; a shared file is never ours to delete.
    fun import(uris: List<Uri>, folder: VaultFolderId?, deleteOriginals: Boolean, done: (added: Int, failed: Int) -> Unit) {
        if (!opened) return done(0, uris.size)
        io.launch {
            var added = 0
            val cr = context.contentResolver
            for (uri in uris) {
                val name = catching {
                    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull() ?: uri.lastPathSegment ?: "file"
                val item = Item(core.newFileId(), sanitize(name), catching { cr.getType(uri) }.getOrNull() ?: "application/octet-stream", 0,
                    System.currentTimeMillis(), "", folder?.takeIf { id -> folders.any { it.id == id } })
                val ok = catching { store(uri, item, deleteOriginals) }
                    .onFailure { Log.w("Antite", "vault import failed", it) }.isSuccess
                if (ok) added++
            }
            main.post { done(added, uris.size - added) }
            refresh()
        }
    }

    // Back to the downloads list: a new file appears in the public Downloads folder and in the gallery.
    // Back to the downloads list: a new file appears in the public Downloads folder and in the gallery. The copies
    // that made it out leave the storage together, under one new data key; done gets how many did.
    fun restore(items: List<Item>, done: (Int) -> Unit) {
        io.launch {
            val back = items.filter { copyOut(it) }
            catching { remove(back) }.onFailure { Log.w("Antite", "vault files not removed after restore", it) }
            main.post { done(back.size) }
            refresh()
        }
    }

    private suspend fun copyOut(item: Item): Boolean {
        val cr = context.contentResolver
        val uri = catching {
            val target = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, item.name)
                put(MediaStore.Downloads.MIME_TYPE, item.mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }) ?: throw java.io.IOException("no target")
            try {
                reader(item).stream().use { input ->
                    cr.openOutputStream(target)!!.use { output -> input.copyTo(output) }
                }
                val published = cr.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                if (published != 1) throw java.io.IOException("download destination disappeared before publication")
            } catch (e: Exception) {
                catching { cr.delete(target, null, null) }
                throw e
            }
            target
        }.onFailure { Log.w("Antite", "vault file ${item.id} not restored", it) }.getOrNull() ?: return false
        // The file is back in Downloads either way; only its row in the list may be missing.
        catching {
            Db.get(context).io {
                val id = addDownload(item.name, item.mime, item.source)
                finishDownload(id, uri.toString(), DownloadService.DONE, item.size)
            }
        }.onFailure { Log.w("Antite", "download row of restored ${item.id} not added", it) }
        return true
    }

    fun delete(items: List<Item>, done: () -> Unit = {}) {
        io.launch {
            catching { remove(items) }.onFailure { Log.w("Antite", "vault files not deleted", it) }
            main.post(done)
            refresh()
        }
    }

    fun move(items: List<Item>, folder: VaultFolderId?) {
        move(items.map { it.id }.toSet(), folder) {}
    }

    fun move(selected: Set<VaultEntryId>, folder: VaultFolderId?, done: (Result<Unit>) -> Unit) = updateEntries(done) {
        val next = VaultIndex.moving(core.contents, selected, folder)
        core.saveContents(next)
    }

    fun delete(selected: Set<VaultEntryId>, done: (Result<Unit>) -> Unit) = updateEntries(done) {
        val contents = core.contents
        val next = VaultIndex.removing(contents, selected)
        core.removeAll(contents.items.filter { it.id in selected }, next)
    }

    fun rename(entry: VaultEntry, name: String, done: (Result<Unit>) -> Unit) = updateEntries(done) {
        val contents = core.contents
        val label = sanitize(name)
        val next = when (entry) {
            is Item -> contents.copy(items = contents.items.map { if (it.id == entry.id) it.copy(name = label) else it })
            is Folder -> contents.copy(folders = contents.folders.map { if (it.id == entry.id) it.copy(name = label) else it })
        }
        core.saveContents(next)
    }

    fun addFolder(name: String, parent: VaultFolderId? = null, done: (Result<Folder>) -> Unit = {}) = updateEntries(done) {
        val contents = core.contents
        VaultIndex.moveFailure(contents.folders, emptySet(), parent)?.let { throw VaultIndex.MoveException(it) }
        val folder = Folder(core.newFolderId(), sanitize(name), parent)
        core.saveContents(contents.copy(folders = contents.folders + folder))
        folder
    }

    fun path(id: VaultFolderId?): List<Folder> = VaultIndex.path(folders, id)

    private fun <T> updateEntries(done: (Result<T>) -> Unit, block: () -> T) {
        io.launch {
            val result = catching(block).onFailure { Log.w("Antite", "vault changes not finished", it) }
            show()
            main.post { done(result) }
            refresh()
        }
    }

    // A file saved where the user chose is a document (SAF), which ContentResolver.delete does not remove.
    private fun deleteFile(uri: Uri): Boolean = catching {
        val cr = context.contentResolver
        if (DocumentsContract.isDocumentUri(context, uri)) DocumentsContract.deleteDocument(cr, uri)
        else cr.delete(uri, null, null) > 0
    }.getOrDefault(false)

    private fun remove(items: List<Item>) {
        try {
            core.removeAll(items)
        } finally {
            show()
        }
    }
}
