package dev.antite.browser.data

import dev.antite.browser.lang.catching
import dev.antite.keys.KeyRing
import dev.antite.keys.VaultFile
import dev.antite.keys.deleteDurably
import dev.antite.keys.input
import dev.antite.keys.output
import dev.antite.keys.renameDurably
import java.io.File

// From version 1 to the key ring, each step durable before the next, so a stop anywhere loses nothing:
// version 1 keys go into the new index before their headers are rewritten; an open file is encrypted under its
// final name before it is erased. The old device key is no longer needed after that. done() is told of each file
// finished; the result says whether nothing of version 1 is left.
internal fun VaultCore.moveOver(done: (VaultFileId) -> Unit): Boolean {
    val v1 = items.filter { disk.exists(file(it)) && catching { VaultFile.head(disk, file(it)).version == 1 }.getOrDefault(false) }
    for (item in v1) {
        if (synchronized(fileKeys) { item.id in fileKeys }) continue
        catching {
            VaultFile.v1Key(VaultFile.head(disk, file(item)), legacyUnwrap).use { k ->
                val box = ring.withKey(KeyRing.VAULT) { d -> k.wrapUnder(d, cipher(), aadOf(item.id)) }
                synchronized(fileKeys) { fileKeys[item.id] = box }
            }
        }
            .onFailure { warn("vault file ${item.id} key unreadable", it) }
    }
    if (catching { save() }.onFailure { warn("vault index not moved over", it) }.isFailure) return false
    val allKeysSaved = synchronized(fileKeys) { v1.all { it.id in fileKeys } }
    if (allKeysSaved) disk.deleteDurably(v1Index)
    for (item in v1) {
        if (synchronized(fileKeys) { item.id !in fileKeys }) continue
        if (catching { verifiedSize(item); VaultFile.upgradeHeader(disk, file(item)) }
                .onFailure { warn("vault file ${item.id} header not upgraded", it) }.isFailure) continue
        done(item.id)
    }
    for (item in items) {
        val old = oldFile(item)
        if (!disk.exists(old)) continue
        // Its key in the index means its encrypted copy is complete: what is left is the wiping, cut short, of a
        // copy that may be half zeros by now and must not be encrypted again over the good one.
        if (synchronized(fileKeys) { item.id in fileKeys } && disk.exists(file(item))) {
            if (catching { verifiedSize(item); VaultFile.wipe(disk, old) }
                    .onFailure { warn("vault file ${item.id} left open", it) }.isSuccess) done(item.id)
            continue
        }
        var saved = false
        val completed = catching {
            val tmp = File(dir, "${item.id}.enc.tmp")
            disk.input(old).use { input ->
                newKey(item).use { key ->
                    VaultFile.writer(disk.output(tmp, sync = true), cipher(), key).use { input.copyTo(it) }
                }
            }
            disk.renameDurably(tmp, file(item))
            verifiedSize(item)
            save()
            saved = true
            VaultFile.wipe(disk, old)
        }.onFailure {
            if (!saved) synchronized(fileKeys) { fileKeys.remove(item.id) }
            warn("vault file ${item.id} not encrypted", it)
        }.isSuccess
        if (completed) done(item.id)
    }
    return !disk.exists(v1Index) && items.none { disk.exists(oldFile(it)) ||
        catching { VaultFile.head(disk, file(it)).version == 1 }.getOrDefault(false) }
}
