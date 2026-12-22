package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.deleteDurably
import dev.antite.keys.readAll
import dev.antite.keys.renameDurably
import dev.antite.keys.replace
import java.io.File
import java.io.IOException

internal object RedbBridge {
    init {
        val path = System.getProperty("antite.keycore")
        if (path == null) System.loadLibrary("keycore") else System.load(path)
    }

    @JvmStatic external fun call(path: String, request: ByteArray): ByteArray?
}

internal class TabBoxes(private val disk: Disk, private val dir: File) {
    companion object {
        const val FILE = "sessions.redb"
        private val lock = Any()
    }

    private val file = File(dir, FILE)
    private val creating = File(dir, "$FILE.new")
    private val marker = File(dir, "$FILE.active")

    private fun database(target: File) = RedbTabs { request ->
        if (disk.isLink(target)) throw IOException("tab database is a link")
        RedbBridge.call(target.absolutePath, request) ?: throw IOException("tab database operation failed")
    }

    private fun active(): Boolean {
        if (disk.exists(file)) return true
        if (disk.exists(marker)) throw IOException("missing tab database")
        return false
    }

    fun read(name: String): ByteArray? = synchronized(lock) {
        if (active()) database(file).read(name)?.bytes else null
    }

    fun write(rows: Map<String, SealedTabs>) = synchronized(lock) {
        if (rows.isEmpty()) return@synchronized
        disk.mkdirs(dir)
        if (!active()) {
            disk.deleteDurably(creating)
            database(creating).write(rows)
            disk.renameDurably(creating, file)
        } else database(file).write(rows)
        if (!disk.exists(marker)) disk.replace(marker, byteArrayOf(1))
    }

    fun remove(name: String) = synchronized(lock) {
        if (active()) database(file).remove(name)
    }

    fun load(name: String, key: CoreKey): TabStore.Loaded? = synchronized(lock) {
        val legacy = File(dir, "$name.tabs")
        val previous = if (disk.exists(legacy)) disk.readAll(legacy) else null
        val current = read(name)
        if (current != null && previous != null && !previous.contentEquals(current)) {
            throw IOException("conflicting tab snapshots")
        }
        val box = current ?: previous ?: return@synchronized null
        val plain = Ciphers.unbox(key, box, "tabs/$name".encodeToByteArray())
        val result = try {
            TabSnapshot.decode(plain)
        } finally {
            plain.fill(0)
        }
        if (result.tabs.any { HistoryStore.nameOf(it.tab.category) != name }) throw IOException("foreign tab category")
        if (previous != null) {
            if (current == null) write(mapOf(name to SealedTabs.fromBox(previous)))
            if (!previous.contentEquals(read(name))) throw IOException("tab migration verification failed")
            if (!disk.exists(marker)) disk.replace(marker, byteArrayOf(1))
            disk.deleteDurably(legacy)
        }
        result
    }

    fun recrypt(name: String, key: CoreKey, cipher: Cipher256) = synchronized(lock) {
        val box = read(name) ?: return@synchronized
        if (Ciphers.boxCipher(box) == cipher) return@synchronized
        val aad = "tabs/$name".encodeToByteArray()
        val plain = Ciphers.unbox(key, box, aad)
        try {
            write(mapOf(name to SealedTabs.fromBox(Ciphers.box(cipher, key, plain, aad))))
        } finally {
            plain.fill(0)
        }
    }

    fun export(): Map<String, ByteArray> = synchronized(lock) {
        val snapshots = linkedMapOf<String, ByteArray>()
        if (active()) {
            val db = database(file)
            for (name in db.names()) {
                snapshots[name] = db.read(name)?.bytes ?: throw IOException("tab snapshot missing")
            }
        }
        for (old in disk.list(dir)) {
            if (old.extension != "tabs") continue
            val name = old.nameWithoutExtension
            if (CategoryId.parse(name) == null) throw IOException("invalid tab category")
            val box = disk.readAll(old)
            val current = snapshots.put(name, box)
            if (current != null && !box.contentEquals(current)) throw IOException("conflicting tab snapshots")
        }
        snapshots
    }
}
