package dev.antite.browser.data

import dev.antite.browser.data.MediaVault.Folder
import dev.antite.browser.data.MediaVault.Item
import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.SealedFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.File
import java.nio.ByteBuffer

// The secure storage's index without the disk: what goes in it, and the folder tree.
object VaultIndex {
    data class Contents(val items: List<Item>, val folders: List<Folder>)

    enum class MoveFailure { MISSING, CYCLE, BROKEN_TARGET }

    class MoveException(val reason: MoveFailure) : IOException(reason.name)
    // keys: per file, the box of its key under the vault's data key (version 3), or, from a version 2 index, the key
    // itself (raw), which the caller must put into the core and wipe at once.
    class Index(val items: List<Item>, val folders: List<Folder>, val keys: Map<VaultFileId, ByteArray>,
                val raw: Boolean = false, val downloads: List<Item> = emptyList())

    private const val VERSION = 3
    val associatedData get() = "antite-vault-index".encodeToByteArray()

    fun read(disk: Disk, file: File, key: CoreKey): Index {
        val plain = SealedFile(disk, file, associatedData).read(key)
        try {
            return decode(plain)
        } finally {
            plain.fill(0)
        }
    }

    internal fun fileAad(id: VaultFileId) = "antite-vault-file-$id".encodeToByteArray()

    internal fun fileKey(vaultKey: CoreKey, id: VaultFileId, box: ByteArray?, raw: Boolean = false): CoreKey {
        if (box == null) throw IOException("no key for vault file $id")
        if (raw) return CoreKey.import(box.copyOf())
        return CoreKey.unwrap(vaultKey, box, fileAad(id)) ?: throw IOException("vault file $id key damaged")
    }

    // The length of the JSON, the JSON, then id, length and box of the key of every file. Keys stay out of the JSON.
    fun encode(items: List<Item>, folders: List<Folder>, boxes: Map<VaultFileId, ByteArray>, downloads: List<Item> = emptyList()): ByteArray {
        val json = JSONObject().put("v", VERSION).put("items", itemsJson(items)).put("folders", foldersJson(folders)).apply {
            if (downloads.isNotEmpty()) put("downloads", itemsJson(downloads))
        }.toString().toByteArray()
        val kept = (items + downloads).mapNotNull { i -> boxes[i.id]?.let { i.id to it } }
        val out = ByteBuffer.allocate(4 + json.size + kept.sumOf { 8 + 2 + it.second.size }).putInt(json.size).put(json)
        kept.forEach { (id, box) -> out.putLong(id.value).putShort(box.size.toShort()).put(box) }
        json.fill(0)
        return out.array()
    }

    fun decode(plain: ByteArray): Index {
        val buf = ByteBuffer.wrap(plain)
        if (buf.remaining() < Int.SIZE_BYTES) throw IOException("vault index length is missing")
        val length = buf.int
        if (length <= 0 || length > buf.remaining()) throw IOException("invalid vault index length")
        val json = ByteArray(length).also { buf.get(it) }
        val o = JSONObject(String(json))
        json.fill(0)
        val keys = HashMap<VaultFileId, ByteArray>()
        val version = o.optInt("v", 2)
        if (version !in 2..VERSION) throw IOException("unsupported vault index version $version")
        val raw = version == 2
        if (raw) {
            while (buf.remaining() >= 8 + Cipher256.KEY) keys[VaultFileId(buf.long)] = ByteArray(Cipher256.KEY).also { buf.get(it) }
        } else {
            while (buf.remaining() >= 8 + 2) {
                val id = VaultFileId(buf.long)
                val n = buf.short.toInt() and 0xffff
                if (n > buf.remaining()) throw java.io.IOException("vault index cut short")
                keys[id] = ByteArray(n).also { buf.get(it) }
            }
        }
        if (buf.hasRemaining()) throw IOException("vault index key entry cut short")
        val downloads = if (o.has("downloads")) parseItems(o.getJSONArray("downloads")) else emptyList()
        return Index(parseItems(o.getJSONArray("items")), parseFolders(o.getJSONArray("folders")), keys, raw, downloads)
    }

    // The JSON of a version 1 index: no keys in it.
    fun decodeV1(json: String): Index {
        val o = JSONObject(json)
        return Index(parseItems(o.getJSONArray("items")), parseFolders(o.getJSONArray("folders")), emptyMap())
    }

    private fun itemsJson(items: List<Item>) = JSONArray().apply {
        items.forEach { i ->
            put(JSONObject()
                .put("id", i.id.value).put("name", i.name).put("mime", i.mime)
                .put("size", i.size).put("time", i.time).put("source", i.source)
                .apply { i.folder?.let { put("folder", it.value) } })
        }
    }

    private fun foldersJson(folders: List<Folder>) = JSONArray().apply {
        folders.forEach { put(JSONObject().put("id", it.id.value).put("name", it.name).apply { it.parent?.let { p -> put("parent", p.value) } }) }
    }

    fun parseItems(a: JSONArray): List<Item> = (0 until a.length()).map { i ->
        val o = a.getJSONObject(i)
        Item(VaultFileId(o.getLong("id")), o.getString("name"), o.getString("mime"), o.getLong("size"),
            o.getLong("time"), o.optString("source"), if (o.has("folder")) VaultFolderId(o.getLong("folder")) else null)
    }

    private fun parseFolders(a: JSONArray): List<Folder> = (0 until a.length()).map { i ->
        a.getJSONObject(i).let { Folder(VaultFolderId(it.getLong("id")), it.getString("name"), if (it.has("parent")) VaultFolderId(it.getLong("parent")) else null) }
    }

    fun removing(contents: Contents, selected: Set<VaultEntryId>): Contents {
        val folders = contents.folders.associateBy { it.id }
        fun parentOf(id: VaultFolderId?): VaultFolderId? {
            var parent = id
            val seen = HashSet<VaultFolderId>()
            while (parent != null && parent in selected) {
                if (!seen.add(parent)) return null
                parent = folders[parent]?.parent
            }
            return parent
        }
        return Contents(
            contents.items.filter { it.id !in selected }.map { item -> item.copy(folder = parentOf(item.folder)) },
            contents.folders.filter { it.id !in selected }.map { folder -> folder.copy(parent = parentOf(folder.parent)) },
        )
    }

    fun moveFailure(folders: List<Folder>, selected: Set<VaultEntryId>, parent: VaultFolderId?): MoveFailure? {
        val byId = folders.associateBy { it.id }
        var p = parent
        val seen = HashSet<VaultFolderId>()
        while (p != null) {
            if (p in selected) return MoveFailure.CYCLE
            if (!seen.add(p)) return MoveFailure.BROKEN_TARGET
            val folder = byId[p] ?: return if (p == parent) MoveFailure.MISSING else MoveFailure.BROKEN_TARGET
            p = folder.parent
        }
        return null
    }

    fun moving(contents: Contents, selected: Set<VaultEntryId>, parent: VaultFolderId?): Contents {
        val present = contents.items.map { it.id }.toSet<VaultEntryId>() + contents.folders.map { it.id }
        if (!present.containsAll(selected)) throw MoveException(MoveFailure.MISSING)
        moveFailure(contents.folders, selected, parent)?.let { throw MoveException(it) }
        return Contents(contents.items.map { if (it.id in selected) it.copy(folder = parent) else it },
            contents.folders.map { if (it.id in selected) it.copy(parent = parent) else it })
    }

    fun cycleFolders(folders: List<Folder>): List<Folder> {
        val byId = folders.associateBy { it.id }
        val visited = HashSet<VaultFolderId>()
        val cycles = HashSet<VaultFolderId>()
        for (start in folders) {
            var cur: VaultFolderId? = start.id
            val chain = LinkedHashSet<VaultFolderId>()
            while (cur != null && cur !in visited && chain.add(cur)) cur = byId[cur]?.parent
            if (cur in chain) cycles += chain.dropWhile { it != cur }
            visited += chain
        }
        return folders.filter { it.id in cycles }
    }

    // The folder and its parents up to the top, for a path line.
    fun path(folders: List<Folder>, id: VaultFolderId?): List<Folder> {
        val out = ArrayList<Folder>()
        val seen = HashSet<VaultFolderId>()
        var cur = id
        while (cur != null && seen.add(cur)) {
            val f = folders.firstOrNull { it.id == cur } ?: break
            out.add(0, f)
            cur = f.parent
        }
        return out
    }
}
