package dev.antite.browser.transfer

import android.database.sqlite.SQLiteDatabase
import dev.antite.browser.data.Db
import dev.antite.browser.data.SecretBox
import dev.antite.browser.data.TabWrites
import dev.antite.browser.data.Vault
import dev.antite.browser.data.VaultIndex
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.EncryptedLog
import dev.antite.keys.HistoryKeys
import dev.antite.keys.KeyDomain
import dev.antite.keys.KeyRing
import dev.antite.keys.SealedFile
import dev.antite.keys.VaultFile
import dev.antite.keys.readAll
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal class BackupValidation(
    private val disk: Disk,
    private val root: File,
    private val history: HistoryKeys,
    private val keys: Map<KeyDomain, CoreKey>,
) {
    private var lockedCategories = emptySet<String>()

    fun check(modern: Boolean) {
        if (modern && !keys.keys.containsAll(KeyRing.DOMAINS)) throw IOException(T.transferMissingKeys)
        lockedCategories = BackupCategoryKeys(disk, root).check()
        checkDatabase("antite.db", Db.VERSION)
        checkDatabase("vault.db", Vault.VERSION, keys[KeyRing.SECRETS])
        section(T.vaultTitle) { checkMedia() }
        section(T.menuHistory) { checkHistory() }
        section(T.transferTabStore) { checkPages() }
    }

    private fun checkDatabase(name: String, maxVersion: Int, key: CoreKey? = null) {
        val path = File(root, "databases/$name")
        if (!disk.exists(path)) return
        val version = section(name) {
            SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
        }
        if (version > maxVersion) throw IOException(T.transferNewerBackup)
        section(name) {
            SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("PRAGMA quick_check", null).use { c ->
                    if (!c.moveToFirst() || c.getString(0) != "ok") throw IOException("SQLite integrity check failed for $name")
                }
                checkSchema(db, name)
                if (key != null) for ((table, column) in Vault.SECRET_COLUMNS) {
                    db.rawQuery("SELECT $column FROM $table", null).use { c ->
                        while (c.moveToNext()) SecretBox.open(key, c.getString(0))
                    }
                }
            }
        }
    }

    private fun checkSchema(db: SQLiteDatabase, name: String) {
        val version = db.version
        if (version == 0) {
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'", null).use { c ->
                if (c.moveToFirst()) throw IOException("schema version missing for $name")
            }
            return
        }
        val expected = if (name == "antite.db") buildList {
            add("url, title, visited FROM history")
            add("id, url, title, created FROM bookmarks")
            add("id, uri, name, created, status, mime FROM downloads")
            add("id, url, title, closed, state FROM closed")
            if (version >= 2) addAll(listOf("visits FROM history", "id, url, title, pos FROM pins"))
            if (version >= 3) add("source, size FROM downloads")
            if (version >= 4) add("category FROM pins")
            if (version >= 5) add("category FROM downloads")
            if (version >= 6) add("failure FROM downloads")
        } else listOf("guid, origin, host, form_action, http_realm, username, password, created, used, times FROM logins",
            "host FROM never", "guid, data, used FROM addresses", "guid, name, number, last4, month, year, used FROM cards")
        for (columns in expected) db.rawQuery("SELECT $columns LIMIT 0", null).use { it.columnCount }
    }

    private fun checkMedia() {
        val dir = File(root, "files/vault")
        val file = File(dir, "index.box")
        if (!disk.exists(file)) return
        val key = keys[KeyRing.VAULT] ?: throw IOException(T.transferMissingKeys)
        val index = VaultIndex.read(disk, file, key)
        val buffer = ByteArray(64 * 1024)
        try {
            for (item in index.items + index.downloads.filter { disk.exists(File(dir, "${it.id}.downloaded")) }) {
                val path = File(dir, "${item.id}.enc")
                val box = index.keys[item.id]
                if (box == null && disk.exists(File(dir, item.id.toString()))) continue
                val contentsKey = if (index.raw) box?.let { CoreKey.import(it.copyOf()) } else box?.let {
                    CoreKey.unwrap(key, it, "antite-vault-file-${item.id}".encodeToByteArray())
                }
                if (contentsKey == null || !disk.exists(path)) {
                    contentsKey?.close()
                    throw IOException("vault file ${item.id} or its key is missing")
                }
                VaultFile.Reader(disk, path, contentsKey).stream().use { input ->
                    while (input.read(buffer) >= 0) Unit
                }
            }
        } finally {
            buffer.fill(0)
            if (index.raw) index.keys.values.forEach { it.fill(0) }
        }
    }

    private fun checkHistory() {
        for (name in history.names()) {
            val current = history.current(name) ?: throw IOException("history generation missing for $name")
            if (!disk.exists(current.log) || !disk.exists(current.box)) throw IOException("history snapshot incomplete for $name")
            withCategory(name) { wrapping ->
                history.open(name, current, wrapping).use { key ->
                    EncryptedLog(disk, current.log, key) { Cipher256.XCHACHA }.read().forEach { it.fill(0) }
                }
            }
        }
    }

    private fun checkPages() {
        val tabs = File(root, "files/tabs")
        TabWrites.recoverFiles(disk, tabs)
        val old = File(root, "files/tabs.json")
        if (disk.exists(old)) checkRows(JSONObject(disk.readAll(old).decodeToString()).getJSONArray("tabs"), urlRequired = false)
        for (file in disk.list(tabs)) {
            val kind = file.extension
            if (kind !in setOf("tabs", "closed", "ntp", "icons")) continue
            val name = file.nameWithoutExtension
            withCategory(name) { key ->
                val plain = SealedFile(disk, file, "$kind/$name".encodeToByteArray()).read(key)
                try {
                    val json = JSONObject(plain.decodeToString())
                    if (kind == "tabs" || kind == "closed") checkRows(json.getJSONArray(kind), urlRequired = kind != "tabs")
                    if (kind == "ntp") {
                        checkRows(json.getJSONArray("pins"), urlRequired = true)
                        json.getJSONArray("hidden")
                    }
                } finally {
                    plain.fill(0)
                }
            }
        }
    }

    private fun checkRows(rows: org.json.JSONArray, urlRequired: Boolean) {
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            row.getLong("id")
            if (urlRequired) row.getString("url")
        }
    }

    private fun withCategory(name: String, check: (CoreKey) -> Unit) {
        val dir = File(root, "files/history/keys")
        val file = File(dir, "category-$name.key")
        if (name in lockedCategories) return
        val key = keys[KeyRing.HISTORY] ?: throw IOException(T.transferMissingKeys)
        val category = CoreKey.unwrap(key, disk.readAll(file), name.encodeToByteArray())
            ?: throw IOException("category key unreadable for $name")
        category.use(check)
    }

    private fun <T> section(name: String, block: () -> T): T = catching(block).getOrElse { error ->
        throw IOException(T.transferUnreadableStore(store = name), error)
    }
}
