package dev.antite.browser.data

import dev.antite.browser.data.MediaVault.Item
import dev.antite.keys.Disk
import dev.antite.keys.deleteDurably
import dev.antite.keys.replace
import java.io.File
import java.io.IOException

internal class VaultDownloads(private val disk: Disk, private val dir: File) {
    val active = HashSet<VaultFileId>()
    var pending = emptyList<Item>()

    data class Recovery(
        val keep: List<Item>, val completed: List<Item>, val interrupted: List<Item>, val failed: Map<VaultFileId, IOException>,
    )

    private fun marker(id: VaultFileId) = File(dir, "$id.downloaded")

    fun finish(item: Item) {
        if (disk.exists(marker(item.id))) return
        if (item.id !in active) throw IOException("no active vault download")
        disk.syncFolder(dir)
        disk.replace(marker(item.id), byteArrayOf())
    }

    fun plan(folders: List<MediaVault.Folder>, verifiedSize: (Item) -> Long): Recovery {
        val completed = ArrayList<Item>()
        val interrupted = ArrayList<Item>()
        val keep = ArrayList<Item>()
        val failed = LinkedHashMap<VaultFileId, IOException>()
        val folderIds = folders.mapTo(HashSet()) { it.id }
        for (item in pending) {
            val id = item.id
            when {
                disk.exists(marker(id)) -> {
                    try {
                        val size = verifiedSize(item)
                        completed += item.copy(size = size, folder = item.folder?.takeIf { it in folderIds })
                    } catch (e: IOException) {
                        failed[id] = e
                        keep += item
                    }
                }
                id in active -> keep += item
                else -> interrupted += item
            }
        }
        return Recovery(keep, completed, interrupted, failed)
    }

    fun forget(item: Item) {
        active -= item.id
        disk.deleteDurably(marker(item.id))
    }

    fun cleanMarkers() {
        val reserved = pending.mapTo(HashSet()) { it.id }
        for (file in disk.list(dir)) {
            if (file.extension != "downloaded") continue
            val id = file.nameWithoutExtension.toLongOrNull()?.let(::VaultFileId) ?: continue
            if (id !in reserved && id !in active) disk.deleteDurably(file)
        }
    }
}
