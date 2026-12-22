package dev.antite.browser.data

import dev.antite.browser.data.MediaVault.Folder
import dev.antite.browser.data.MediaVault.Item
import dev.antite.browser.lang.catching
import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.KeyRing
import dev.antite.keys.SealedFile
import dev.antite.keys.VaultFile
import dev.antite.keys.deleteDurably
import dev.antite.keys.input
import dev.antite.keys.output
import dev.antite.keys.readAll
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.URLConnection

// The secure storage on the disk, without Android: the index, the encrypted files and every step that changes them,
// each one made durable before the next, so a stop anywhere leaves what was there or what was asked for. MediaVault
// runs these on its worker and shows the result.
class VaultCore(
    internal val disk: Disk,
    internal val dir: File,
    internal val ring: KeyRing,
    internal val legacyUnwrap: (ByteArray) -> ByteArray,
    internal val cipher: () -> Cipher256,
    private val zeros: () -> Boolean,
    internal val warn: (String, Throwable) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        internal fun previewFile(dir: File, item: Item) = File(dir, "${item.id}.preview")

        internal fun preview(disk: Disk, dir: File, item: Item) =
            SealedFile(disk, previewFile(dir, item), "preview/${item.id}".encodeToByteArray())

        private const val QUIET_MS = 10 * 60_000L
    }

    private val index = File(dir, "index.box")
    internal val v1Index = File(dir, "index.enc")
    private val oldIndex = File(dir, "index.json")

    @Volatile
    var items = emptyList<Item>()
    @Volatile
    var folders = emptyList<Folder>()
    @Volatile
    var opened = false
        private set
    // The box of each file's key under the vault's data key: what the index holds. A key is opened in the core only for
    // the length of a read or a write.
    internal val fileKeys = HashMap<VaultFileId, ByteArray>()
    private val downloads = VaultDownloads(disk, dir)
    var failedDownloads = 0
        private set
    internal val deletingSources = mutableSetOf<VaultFileId>()
    private var generation = 0L
    private var nextId = 1L
    // An index that could not be read is never written over: the files it lists would be lost for good.
    var unreadable = false
        internal set

    init {
        disk.mkdirs(dir)
    }

    @Synchronized
    fun newFileId() = VaultFileId(nextId++)

    @Synchronized
    fun newFolderId() = VaultFolderId(nextId++)

    @Synchronized
    fun open() {
        if (opened) return
        ring.recover(KeyRing.VAULT) { k -> catching { readIndex(k) }.isSuccess }
        unreadable = false
        catching {
            when {
                disk.exists(index) -> ring.withKey(KeyRing.VAULT) { k -> apply(readIndex(k), k) }
                disk.exists(v1Index) -> apply(readV1Index(), null)
                disk.exists(oldIndex) -> items = VaultIndex.parseItems(JSONArray(String(disk.readAll(oldIndex))))
            }
        }.onFailure {
            warn("vault index unreadable", it)
            unreadable = true
        }
        if (!unreadable) adoptStrays()
        nextId = maxOf(nextId, ((items + downloads.pending).maxOfOrNull { it.id.value } ?: 0) + 1, (folders.maxOfOrNull { it.id.value } ?: 0) + 1)
        opened = true
        if (!unreadable) {
            catching { reconcileDownloads(); downloads.cleanMarkers() }.onFailure { warn("vault downloads not recovered", it) }
            dropOrphans()
        }
    }

    // Forgets the index and the boxes of the file keys; used when the key ring locks.
    @Synchronized
    fun close() {
        generation++
        synchronized(fileKeys) {
            fileKeys.keys.retainAll(downloads.active)
        }
        downloads.pending = emptyList()
        failedDownloads = 0
        items = emptyList()
        folders = emptyList()
        unreadable = false
        opened = false
    }

    internal fun aadOf(id: VaultFileId) = VaultIndex.fileAad(id)

    // A version 2 index held the file keys themselves: they go into the core, are boxed under the data key and wiped,
    // and the index is written again as version 3 right away.
    private fun apply(i: VaultIndex.Index, dataKey: CoreKey?) {
        items = i.items
        folders = i.folders
        downloads.pending = i.downloads
        val boxes = if (!i.raw) i.keys else i.keys.mapValues { (id, raw) ->
            CoreKey.import(raw).use { it.wrapUnder(dataKey ?: throw IOException("no data key"), cipher(), aadOf(id)) }
        }
        synchronized(fileKeys) { fileKeys.putAll(boxes) }
        if (i.raw) save(dataKey!!, force = true)
    }

    private fun readIndex(dataKey: CoreKey): VaultIndex.Index = VaultIndex.read(disk, index, dataKey)

    // The version 1 index: a version 1 vault file, its key wrapped by the old device key.
    private fun readV1Index(): VaultIndex.Index {
        val k = VaultFile.v1Key(VaultFile.head(disk, v1Index), legacyUnwrap)
        return VaultIndex.decodeV1(String(VaultFile.Reader(disk, v1Index, k).stream().use { it.readBytes() }))
    }


    // Under the ring's hold on the key: leaving the app cannot wipe it while the index is sealed with it.
    @Synchronized
    fun save() = ring.withKey(KeyRing.VAULT) { save(it) }

    val contents get() = VaultIndex.Contents(items, folders)

    @Synchronized
    fun saveContents(next: VaultIndex.Contents) {
        ring.withKey(KeyRing.VAULT) { save(it, next = next) }
        items = next.items
        folders = next.folders
    }

    // boxes: those of the keys under dataKey (by default the current ones); force: also before open() has finished.
    private fun save(dataKey: CoreKey, boxes: Map<VaultFileId, ByteArray> = synchronized(fileKeys) { HashMap(fileKeys) },
                     force: Boolean = false, next: VaultIndex.Contents = contents, pending: List<Item> = downloads.pending) {
        if (!opened && !force) throw KeyRing.LockedException()
        if (unreadable) throw IOException("the vault index could not be read")
        if (deletingSources.any { id -> next.items.none { it.id == id } }) throw IOException("source deletion in progress")
        val plain = VaultIndex.encode(next.items, next.folders, boxes, pending)
        try {
            SealedFile(disk, index, VaultIndex.associatedData).write(dataKey, cipher(), plain)
        } finally {
            plain.fill(0)
        }
        disk.deleteDurably(oldIndex)
    }

    // A file's key goes away with a new data key: the index that held it can never be opened again. The boxes of the
    // keys that stay are made again under the new data key and written with it in one index.
    @Synchronized
    fun saveRotated() = saveRotated(contents, emptySet())

    private fun saveRotated(next: VaultIndex.Contents, removed: Set<VaultFileId>) {
        if (deletingSources.any { id -> id in removed || next.items.none { it.id == id } }) {
            throw IOException("source deletion in progress")
        }
        var moved: Map<VaultFileId, ByteArray>? = null
        ring.rotate(KeyRing.VAULT) { old, fresh ->
            val boxes = synchronized(fileKeys) { HashMap(fileKeys) }.filterKeys { it !in removed }.mapValues { (id, box) ->
                (CoreKey.unwrap(old, box, aadOf(id)) ?: throw IOException("vault file $id key damaged")).use { it.wrapUnder(fresh, cipher(), aadOf(id)) }
            }
            save(fresh, boxes, next = next)
            moved = boxes
        }
        moved?.let { m -> synchronized(fileKeys) { fileKeys.clear(); fileKeys.putAll(m) } }
    }


    // An open file missing from the index (an older version could lose its entry) would never be encrypted: it is
    // taken in under a made-up name and encrypted with the rest.
    private fun adoptStrays() {
        val known = items.map { it.id }.toSet()
        val strays = disk.list(dir).mapNotNull { f -> f.name.toLongOrNull()?.let(::VaultFileId)?.takeIf { it !in known }?.let { it to f } }
        items = items + strays.map { (id, f) ->
            val mime = catching { disk.input(f).buffered().use { URLConnection.guessContentTypeFromStream(it) } }.getOrNull()
            Item(id, "recovered-$id", mime ?: "application/octet-stream", disk.length(f), disk.modified(f), "")
        }
    }

    fun file(item: Item) = File(dir, "${item.id}.enc")

    internal fun oldFile(item: Item) = File(dir, item.id.toString())

    fun needsWork(item: Item): Boolean {
        if (disk.exists(oldFile(item))) return true
        val f = file(item)
        if (!disk.exists(f)) return false
        val head = catching { VaultFile.head(disk, f) }.getOrNull() ?: return false
        return head.version == 1 || synchronized(fileKeys) { item.id !in fileKeys }
    }

    // The file's key opened in the core; the caller closes it (a reader or a writer does it with itself).
    private fun keyOf(item: Item): CoreKey {
        val box = synchronized(fileKeys) { fileKeys[item.id] }
        return ring.withKey(KeyRing.VAULT) { VaultIndex.fileKey(it, item.id, box) }
    }

    fun reader(item: Item) = VaultFile.Reader(disk, file(item), keyOf(item))

    internal fun verifiedSize(item: Item) = reader(item).use { it.verify(); it.length }

    fun cipherOf(item: Item): Cipher256? = catching { VaultFile.head(disk, file(item)).cipher }.getOrNull()

    // A small preview, encrypted with the file's own key next to it, so the grid does not decrypt whole files.
    fun thumb(item: Item): ByteArray? = catching {
        if (disk.exists(previewFile(dir, item))) keyOf(item).use { preview(disk, dir, item).read(it) } else null
    }.getOrNull()

    fun saveThumb(item: Item, jpeg: ByteArray) {
        keyOf(item).use { preview(disk, dir, item).write(it, cipher(), jpeg) }
    }

    // A new key for the file, boxed into the index map; the caller closes the key.
    internal fun newKey(item: Item): CoreKey {
        val k = CoreKey.random()
        try {
            val box = ring.withKey(KeyRing.VAULT) { d -> k.wrapUnder(d, cipher(), aadOf(item.id)) }
            synchronized(fileKeys) { fileKeys[item.id] = box }
        } catch (e: Throwable) {
            k.close()
            throw e
        }
        return k
    }

    private fun forgetKey(id: VaultFileId) {
        synchronized(fileKeys) { fileKeys.remove(id) }
    }

    // A download straight into the vault: the entry is made up front, its file is written by the download and the
    // entry joins the index only once the file is complete.
    @Synchronized
    fun reserve(item: Item): Item {
        if (!opened) throw KeyRing.LockedException()
        newKey(item).close()
        val pending = downloads.pending + item
        try {
            ring.withKey(KeyRing.VAULT) { save(it, pending = pending) }
        } catch (e: Throwable) {
            forgetKey(item.id)
            throw e
        }
        downloads.pending = pending
        downloads.active += item.id
        return item
    }

    // The file is on the disk when the stream is closed.
    fun output(item: Item): OutputStream {
        val algorithm = cipher()
        val key = keyOf(item)
        val out = try { disk.output(file(item), sync = true) } catch (e: Throwable) { key.use { throw e } }
        return VaultFile.writer(out, algorithm, key)
    }

    @Synchronized
    fun discard(item: Item) {
        downloads.forget(item)
        erase(file(item))
        forgetKey(item.id)
        if (opened) reconcileDownloads()
    }

    @Synchronized
    fun finishDownload(item: Item) = downloads.finish(item)

    @Synchronized
    fun receive(item: Item): Boolean {
        if (opened && items.any { it.id == item.id }) return true
        downloads.finish(item)
        if (!opened) return false
        reconcileDownloads()[item.id]?.let { throw it }
        if (items.none { it.id == item.id }) throw IOException("vault download ${item.id} is missing from the index")
        return true
    }

    private fun reconcileDownloads(): Map<VaultFileId, IOException> {
        val recovery = downloads.plan(folders, ::verifiedSize)
        failedDownloads = recovery.failed.size
        recovery.failed.forEach { (id, error) -> warn("vault download $id could not be recovered", error) }
        val retired = recovery.interrupted + recovery.completed
        if (retired.isEmpty()) return recovery.failed
        val kept = items + recovery.completed
        val abandoned = recovery.interrupted.mapTo(HashSet()) { it.id }
        val boxes = synchronized(fileKeys) { fileKeys.filterKeys { it !in abandoned } }
        ring.withKey(KeyRing.VAULT) { save(it, boxes, next = VaultIndex.Contents(kept, folders), pending = recovery.keep) }
        items = kept
        downloads.pending = recovery.keep
        recovery.interrupted.forEach { item ->
            forgetKey(item.id)
            catching { erase(file(item)) }.onFailure { warn("interrupted vault download ${item.id} not removed", it) }
        }
        retired.forEach { item ->
            catching { downloads.forget(item) }.onFailure { warn("vault download ${item.id} marker not removed", it) }
        }
        return recovery.failed
    }

    private fun erase(f: File) {
        if (!disk.exists(f)) return
        if (zeros()) VaultFile.wipe(disk, f) else disk.deleteDurably(f)
    }

    // One file put under the given cipher, under a new id: the index switches to it in one write, so a stop leaves
    // either the old or the new file listed, and the other is an orphan for dropOrphans().
    fun recrypt(item: Item, target: Cipher256) {
        val moved = item.copy(id = newFileId())
        reader(item).stream().use { input ->
            newKey(moved).use { key ->
                VaultFile.writer(disk.output(file(moved), sync = true), target, key).use { input.copyTo(it) }
            }
        }
        disk.syncFolder(dir)
        verifiedSize(moved)
        val next = contents.copy(items = items.map { if (it.id == item.id) moved else it })
        saveContents(next)
        forgetKey(item.id)
        erase(file(item))
        erase(previewFile(dir, item))
        erase(File(dir, "${item.id}.thumb"))
    }

    // Encrypted files no entry points to: left by a stop between writing a file and the index, or the other way.
    // A recent one may still be in work.
    private fun dropOrphans() {
        val known = (items + downloads.pending).map { it.id }.toSet() + downloads.active
        val t = now()
        for (f in disk.list(dir)) {
            if (t - disk.modified(f) < QUIET_MS) continue
            val id = f.nameWithoutExtension.toLongOrNull()?.let(::VaultFileId)
            val orphan = f.extension in setOf("enc", "preview") && id != null && id !in known
            val obsoletePreview = f.extension == "thumb" && id != null
            if (f.extension == "tmp" || orphan || obsoletePreview) catching { erase(f) }.onFailure { warn("vault orphan ${f.name} not erased", it) }
        }
    }

    @Synchronized
    internal fun importGeneration(): Long {
        if (!opened || unreadable) throw IOException("vault unavailable")
        return generation
    }

    @Synchronized
    internal fun abandonImport(item: Item, version: Long) {
        if (generation != version || items.any { it.id == item.id }) return
        forgetKey(item.id)
        erase(file(item))
    }

    // The private copy goes with the entry: nothing hidden stays behind after a restore or a delete. The index is
    // written under a new data key, so the file's key cannot be read back from any old copy of the index.
    fun remove(item: Item) = removeAll(listOf(item))

    // Many at once under one new data key: one rotation however many files go.
    @Synchronized
    fun removeAll(gone: List<Item>, next: VaultIndex.Contents? = null) {
        if (gone.isEmpty()) {
            if (next != null) saveContents(next)
            return
        }
        val ids = gone.map { it.id }.toSet()
        val kept = next ?: VaultIndex.Contents(items.filter { it.id !in ids }, folders)
        saveRotated(kept, ids)
        items = kept.items
        folders = kept.folders
        for (item in gone) {
            erase(file(item))
            erase(previewFile(dir, item))
            erase(File(dir, "${item.id}.thumb"))
            erase(oldFile(item))
        }
    }
}
