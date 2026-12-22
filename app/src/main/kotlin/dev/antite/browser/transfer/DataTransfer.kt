package dev.antite.browser.transfer

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import dev.antite.browser.data.TabBoxes
import dev.antite.browser.data.SecretBox
import dev.antite.browser.data.Secure
import dev.antite.browser.data.Vault
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import dev.antite.keys.BackupCipher
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.HistoryKeys
import dev.antite.keys.KeyDomain
import dev.antite.keys.KeyRing
import dev.antite.keys.input
import dev.antite.keys.output
import dev.antite.keys.readAll
import dev.antite.keys.replace
import dev.antite.keys.syncTree
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class Progress(val done: Long, val total: Long)

object DataTransfer {
    // 3 adds portable history boxes. 2 carries boxed ring keys, and 1 carries raw ring keys.
    private const val FORMAT = 3
    private const val BOXED_KEYS = 2
    private const val PROTECTED_HISTORY = "files/" + HistoryKeys.DIRECTORY + "/"
    private val HISTORY_ENTRY = Regex("files/" + HistoryKeys.DIRECTORY + "/([A-Za-z0-9_-]+)/(current|[0-9a-f-]{36}\\.(key|log))")
    private const val RAW_KEYS = 1
    private const val MANIFEST = "manifest.json"
    private const val TAB_DB = "files/tabs/" + TabBoxes.FILE
    private const val VAULT = "databases/vault.db"
    // The data keys travel in the open inside the encrypted backup; this device wraps them on import.
    private const val KEYRING = "keyring/"

    // Finishes or clears an import a stop cut short, before anything opens the keys or the data. Skipped while a
    // transfer is running in another process: it finishes its own.
    fun recover(context: Context, disk: Disk = Secure.disk(context), root: File = context.dataDir) {
        locked(disk, root).use { DataSwap(disk, root).recover { adopt -> recoverKeys(Secure.ring(context), disk, root, adopt) } }
    }

    private fun history(disk: Disk, root: File) = HistoryKeys(disk, File(root, PROTECTED_HISTORY), Secure.Keystore)

    private fun recoverKeys(ring: KeyRing, disk: Disk, root: File, adopt: Boolean) {
        if (adopt) ring.adoptImports() else ring.dropImports()
        val retired = history(disk, File(root, if (adopt) DataSwap.OLD_DIR else DataSwap.IN_DIR))
        retired.names().forEach(retired::erase)
    }

    private fun locked(disk: Disk, root: File): java.io.Closeable =
        disk.tryLock(File(root, DataSwap.LOCK)) ?: throw Busy()

    fun export(
        context: Context, root: File, out: OutputStream, password: CharArray, ring: KeyRing = Secure.ring(context),
        disk: Disk = Secure.disk(context), progress: (Progress) -> Unit,
    ) = locked(disk, root).use {
        // The last tab is sealed by this phone's key store: of no use in a backup.
        val history = history(disk, root)
        val active = history.names().mapNotNull { name -> history.current(name)?.let { name to it } }.toMap()
        history.names().forEach { history.prune(it, active[it]) }
        val historyBoxes = active.values.associateBy { it.box }
        val snapshot = active.flatMap { (name, generation) ->
            listOf(history.pointer(name), generation.box, generation.log)
        }.toSet()
        val tabBoxes = TabBoxes(disk, File(root, "files/tabs")).export()
        val files = collect(disk, root).filter { (rel, file) ->
            when {
                rel.startsWith(TAB_DB) -> false
                rel == "files/tabs/${file.nameWithoutExtension}.tabs" -> {
                    if (file.nameWithoutExtension !in tabBoxes) throw IOException("tab snapshot changed during backup")
                    false
                }
                isEngine(rel) || rel == "files/tabs/last.tab" || rel == "files/tabs/last-category" -> false
                rel.startsWith(PROTECTED_HISTORY) -> file in snapshot
                rel.startsWith("files/history/") && rel.endsWith(".log") -> file.nameWithoutExtension !in active
                rel.startsWith("files/history/") && (rel.endsWith(".log.bad") || rel.endsWith(".log.new")) -> false
                else -> true
            }
        }
        if (!snapshot.all { disk.exists(it) }) throw IOException("history snapshot incomplete")
        val total = tabBoxes.values.sumOf { it.size.toLong() } + files.sumOf { (_, f) -> if (disk.isDirectory(f)) 0L else disk.length(f) }
        var done = 0L
        val sealed = BackupCipher.encrypt(out, password, Secure.Argon2, Secure.cipher(context), BackupNotes.text(context).toByteArray())
        ZipOutputStream(sealed).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(JSONObject()
                .put("format", FORMAT)
                .put("package", context.packageName)
                .put("versionCode", context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode)
                .put("created", System.currentTimeMillis())
                .toString().toByteArray())
            zip.closeEntry()
            for ((rel, file) in files) {
                if (disk.isDirectory(file)) {
                    zip.putNextEntry(ZipEntry("$rel/"))
                } else {
                    zip.putNextEntry(ZipEntry(rel))
                    val historyBox = historyBoxes[file]
                    if (historyBox != null) zip.write(history.exportBox(historyBox)) else disk.input(file).use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            zip.write(buf, 0, n)
                            done += n
                            progress(Progress(done, total))
                        }
                    }
                }
                zip.closeEntry()
            }
            for ((name, bytes) in tabBoxes) {
                zip.putNextEntry(ZipEntry("files/tabs/$name.tabs"))
                zip.write(bytes)
                zip.closeEntry()
                done += bytes.size
                progress(Progress(done, total))
            }
            // Only boxes of the keys leave the core, sealed under the backup's own key; never a file of their own.
            for (d in KeyRing.DOMAINS) {
                zip.putNextEntry(ZipEntry("$KEYRING$d"))
                ring.withKey(d) { zip.write(sealed.sealKey(it)) }
                zip.closeEntry()
            }
        }
    }

    fun import(
        context: Context, root: File, input: InputStream, total: Long, password: CharArray, ring: KeyRing = Secure.ring(context),
        disk: Disk = Secure.disk(context),
        unlock: (String, KeyRing) -> Unit = { _, _ -> throw IOException("category authentication required") },
        progress: (Progress) -> Unit,
    ) = locked(disk, root).use {
        val swap = DataSwap(disk, root)
        swap.recover { adopt -> recoverKeys(ring, disk, root, adopt) }
        val stage = swap.stage
        val keys = HashMap<KeyDomain, CoreKey>()
        try {
            disk.mkdirs(stage)
            val counted = CountingStream(input) { progress(Progress(it, total)) }
            val plain = BackupCipher.decrypt(counted, password, Secure.Argon2)
            val format = ZipInputStream(plain).use { zip ->
                val first = zip.nextEntry ?: throw IOException("empty backup")
                if (first.name != MANIFEST) throw IOException("no manifest")
                val manifest = JSONObject(readEntry(zip, 16 * 1024, "manifest").decodeToString())
                val format = manifest.optInt("format")
                if (format !in setOf(FORMAT, BOXED_KEYS, RAW_KEYS)) throw IOException("unsupported backup format")
                if (manifest.optString("package") != context.packageName) throw IOException("backup of another app")
                val base = stage.canonicalFile
                val seen = hashSetOf(MANIFEST)
                while (true) {
                    val e = zip.nextEntry ?: break
                    val target = File(stage, e.name).canonicalFile
                    val relative = if (e.isDirectory) e.name.removeSuffix("/") else e.name
                    if (target.path != base.path + File.separator + relative || target == base) throw IOException("bad entry ${e.name}")
                    if (relative.startsWith(TAB_DB)) throw IOException("unexpected raw tab database")
                    if (!seen.add(relative)) throw IOException(T.transferDuplicateEntry)
                    if (e.name.startsWith(KEYRING)) {
                        val d = KeyDomain(e.name.removePrefix(KEYRING))
                        if (d in KeyRing.DOMAINS && !e.isDirectory) {
                            val bytes = readEntry(zip, 4096, "key")
                            keys[d] = if (format == RAW_KEYS) CoreKey.import(bytes) else plain.openKey(bytes) ?: throw IOException("damaged key $d")
                        }
                        continue
                    }
                    if (e.name.startsWith(PROTECTED_HISTORY)) {
                        val match = HISTORY_ENTRY.matchEntire(e.name) ?: throw IOException("invalid history entry")
                        if (format != FORMAT || e.isDirectory || disk.exists(target)) throw IOException("unexpected history entry")
                        if (match.groupValues[3] == "key") {
                            val box = readEntry(zip, 4096, "history key box")
                            history(disk, stage).importBox(match.groupValues[1], target.nameWithoutExtension, box)
                            continue
                        }
                    }
                    val top = e.name.substringBefore('/')
                    if (top in DataSwap.SKIPPED || isEngine(e.name)) continue
                    if (e.isDirectory) {
                        disk.mkdirs(target)
                    } else {
                        disk.mkdirs(checkNotNull(target.parentFile))
                        disk.output(target, sync = true).use { zip.copyTo(it) }
                    }
                }
                val buf = ByteArray(64 * 1024)
                while (plain.read(buf) >= 0) Unit
                format
            }
            val stagedHistory = history(disk, stage)
            BackupValidation(disk, stage, stagedHistory, keys).check(format == FORMAT, unlock)
            for (name in stagedHistory.names()) {
                stagedHistory.prune(name, stagedHistory.current(name))
            }
            // A backup from before the key ring holds its secrets in the open: they are sealed with this device's key.
            if (keys[KeyRing.SECRETS] == null) File(stage, VAULT).takeIf { disk.exists(it) }?.let { v ->
                ring.withKey(KeyRing.SECRETS) { k -> rewriteSecrets(disk, v) { SecretBox.seal(k, Secure.cipher(context), it) } }
            }
            disk.syncTree(stage)
            for (d in keys.keys.toList()) ring.stageImport(d, keys.remove(d)!!)
            swap.commit()
        } catch (e: Throwable) {
            keys.values.forEach { it.close() }
            val committed = swap.committed()
            catching { swap.recover { adopt -> recoverKeys(ring, disk, root, adopt) } }
                .onFailure { failure -> e.addSuppressed(failure); if (committed && e is Exception) throw Unfinished(e) else throw e }
            if (committed && e is IOException) return@use
            throw e
        }
        // Past the commit the import stands: what stops it here, the next start carries through.
        catching { swap.recover { adopt -> recoverKeys(ring, disk, root, adopt) } }.getOrElse { throw Unfinished(it) }
    }

    private fun readEntry(zip: ZipInputStream, limit: Int, name: String): ByteArray {
        val box = ByteArray(limit + 1)
        var size = 0
        while (size < box.size) {
            val read = zip.read(box, size, box.size - size)
            if (read < 0) return box.copyOf(size)
            size += read
        }
        throw IOException("$name too large")
    }

    class Unfinished(cause: Throwable) : IOException(cause.message, cause)

    class Busy : IOException()

    private fun isEngine(rel: String) = DataSwap.DEVICE_ONLY.any { rel == it || rel.startsWith("$it/") }

    private fun collect(disk: Disk, root: File): List<Pair<String, File>> {
        val out = mutableListOf<Pair<String, File>>()
        fun walk(dir: File, rel: String) {
            val children = disk.children(dir)
            if (children.isEmpty() && rel.isNotEmpty()) out += rel to dir
            for (c in children) {
                if (disk.isLink(c)) continue
                val r = if (rel.isEmpty()) c.name else "$rel/${c.name}"
                if (rel.isEmpty() && c.name in DataSwap.SKIPPED) continue
                if (disk.isDirectory(c)) walk(c, r) else out += r to c
            }
        }
        walk(root, "")
        return out
    }

    private fun rewriteSecrets(disk: Disk, dbFile: File, transform: (String) -> String?) {
        val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            db.beginTransaction()
            for ((table, column) in Vault.SECRET_COLUMNS) {
                val rows = db.rawQuery("SELECT guid, $column FROM $table", null).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
                }
                for ((guid, value) in rows) {
                    val v = transform(value)
                    if (v == null) {
                        db.delete(table, "guid=?", arrayOf(guid))
                    } else {
                        db.execSQL("UPDATE $table SET $column=? WHERE guid=?", arrayOf(v, guid))
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            db.close()
        }
        disk.delete(File(dbFile.path + "-wal"))
        disk.delete(File(dbFile.path + "-shm"))
    }

    private class CountingStream(input: InputStream, private val report: (Long) -> Unit) : FilterInputStream(input) {
        private var count = 0L

        override fun read(): Int = super.read().also { if (it >= 0) report(++count) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
            if (it > 0) {
                count += it
                report(count)
            }
        }
    }
}
