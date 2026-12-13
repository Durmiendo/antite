package dev.antite.browser.transfer

import android.util.Xml
import dev.antite.browser.data.Categories
import dev.antite.browser.data.Secure
import dev.antite.keys.readAll
import org.json.JSONArray
import org.xmlpull.v1.XmlPullParser
import dev.antite.browser.l10n.T
import dev.antite.keys.CategoryKeys
import dev.antite.keys.KeyRing
import dev.antite.keys.DeviceKeys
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

internal fun backupRing(disk: Disk, root: File, name: String): KeyRing {
    val domains = listOf(CategoryKeys.DATA)
    // Recover staged mode changes without retiring keys of the current profile.
    val device = object : DeviceKeys by Secure.AuthKeystore {
        override fun destroy(alias: String) = Unit
    }
    return KeyRing(disk, File(root, "files/history/keys/locked-$name"), device, Secure.Argon2,
        prefix = Secure.categoryKeyPrefix(name), domains = domains, first = domains)
}

internal fun categoryLabels(disk: Disk, root: File): Map<String, String> {
    val file = File(root, "shared_prefs/antite.xml")
    if (!disk.exists(file)) return emptyMap()
    val parser = Xml.newPullParser()
    parser.setInput(disk.readAll(file).inputStream(), "UTF-8")
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        if (parser.eventType != XmlPullParser.START_TAG || parser.name != "string" ||
            parser.getAttributeValue(null, "name") != Categories.PREF) continue
        val rows = JSONArray(parser.nextText())
        return buildMap {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val label = row.optString("name").trim()
                if (label.isNotEmpty()) put(row.getString("id"), label)
            }
        }
    }
    return emptyMap()
}
