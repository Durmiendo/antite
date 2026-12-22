package dev.antite.browser.data

import dev.antite.browser.data.MediaVault.Item
import dev.antite.keys.KeyRing
import dev.antite.operations.ImportResult
import dev.antite.operations.ImportStorage
import dev.antite.operations.IncompleteCopy
import dev.antite.operations.Stages
import dev.antite.operations.importFile
import java.io.File
import java.io.IOException
import java.io.InputStream

internal fun VaultCore.store(
    item: Item,
    size: () -> Long? = { null },
    delete: (() -> Boolean)? = null,
    stages: Stages = Stages(),
    source: () -> InputStream,
): ImportResult {
    val storage = VaultImport(this, item, size, delete, source)
    return try {
        importFile(storage, item.size.takeIf { it > 0 }, delete != null, stages)
    } catch (e: IncompleteCopy) {
        throw IOException(e)
    }
}

private class VaultImport(
    private val core: VaultCore,
    private val item: Item,
    private val sizeOf: () -> Long?,
    private val delete: (() -> Boolean)?,
    private val source: () -> InputStream,
) : ImportStorage {
    private var owned = false

    override fun generation() = core.importGeneration()
    override fun size() = sizeOf()
    override fun sync() = core.disk.syncFolder(core.dir)
    override fun verifiedSize() = core.verifiedSize(item)
    override fun publish(generation: Long, size: Long) = synchronized(core) {
        if (generation() != generation || synchronized(core.fileKeys) { item.id !in core.fileKeys }) {
            throw IOException("vault session changed")
        }
        try {
            core.saveContents(core.contents.copy(items = core.items + item.copy(size = size)))
        } catch (e: Exception) {
            core.unreadable = true
            throw e
        }
    }

    override fun deleteOriginal(generation: Long): Boolean {
        val remove = delete ?: return false
        synchronized(core) {
            if (!core.opened || core.unreadable || generation() != generation) return false
            val stored = core.items.singleOrNull { it.id == item.id } ?: return false
            try {
                val index = core.ring.withKey(KeyRing.VAULT) {
                    VaultIndex.read(core.disk, File(core.dir, "index.box"), it)
                }
                val box = synchronized(core.fileKeys) { core.fileKeys[item.id] }
                if (stored !in index.items || box == null || !box.contentEquals(index.keys[item.id]) ||
                    !core.disk.exists(core.file(item))) throw IOException("vault publication not confirmed")
            } catch (e: Exception) {
                core.unreadable = true
                throw e
            }
            if (!core.deletingSources.add(item.id)) return false
        }
        // Keep the entry pinned without holding the vault monitor across a provider call.
        try {
            return remove()
        } finally {
            synchronized(core) { core.deletingSources.remove(item.id) }
        }
    }

    override fun discard(generation: Long) {
        if (owned) core.abandonImport(item, generation)
    }

    private fun writer(version: Long) = synchronized(core) {
        if (generation() != version || core.items.any { it.id == item.id } ||
            synchronized(core.fileKeys) { item.id in core.fileKeys }) throw IOException("vault slot unavailable")
        core.newKey(item).close()
        owned = true
        core.output(item)
    }

    override fun copy(generation: Long, stages: Stages): Long = source().use { src ->
        writer(generation).use { output ->
            val buffer = ByteArray(64 * 1024)
            var copied = 0L
            try {
                while (true) {
                    val count = stages.step("read") { src.read(buffer) }
                    if (count < 0) break
                    if (count == 0) throw IOException("source made no progress")
                    stages.step("write") { output.write(buffer, 0, count) }
                    copied = Math.addExact(copied, count.toLong())
                    stages.progress(copied, item.size)
                }
                copied
            } finally {
                buffer.fill(0)
            }
        }
    }
}
