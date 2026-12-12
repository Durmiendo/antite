package dev.antite.browser.transfer

import dev.antite.browser.data.Secure
import dev.antite.browser.l10n.T
import dev.antite.keys.CategoryKeys
import dev.antite.keys.Disk
import dev.antite.keys.storedKey
import java.io.File
import java.io.IOException

internal class BackupCategoryKeys(
    private val disk: Disk,
    root: File,
    private val hasDeviceKey: (String) -> Boolean = Secure.AuthKeystore::contains,
) {
    private val directory = File(root, "files/history/keys")

    fun check(): Set<String> = buildSet {
        for (dir in disk.children(directory)) {
            if (!dir.name.startsWith("locked-") || !disk.isDirectory(dir)) continue
            val name = dir.name.removePrefix("locked-")
            if (disk.exists(File(directory, "category-$name.key"))) continue
            val key = storedKey(disk, dir, Secure.categoryKeyPrefix(name), CategoryKeys.DATA) ?: continue
            val alias = key.deviceAlias
            if (alias != null && !hasDeviceKey(alias)) throw IOException(T.transferMissingCategoryDeviceKey(category = name))
            add(name)
        }
    }
}
