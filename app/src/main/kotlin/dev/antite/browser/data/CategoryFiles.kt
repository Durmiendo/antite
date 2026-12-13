package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
import dev.antite.keys.KeyRing
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.deleteDurably
import dev.antite.keys.SealedFile
import dev.antite.keys.renameDurably
import dev.antite.keys.replace
import org.json.JSONObject
import java.io.File
import java.io.IOException

// What else a category keeps next to its tabs, under the same key (TabStore): files/tabs/<name>.<kind> holds one
// sealed JSON document of that kind (closed tabs, pins, site icons), files/tabs/<name>/<kind>/<id> sealed pieces of it.
// Ids of pieces are random, so their names tell nothing of what is in them.
class CategoryFiles(
    private val disk: Disk,
    filesDir: File,
    private val keyOf: (name: String) -> CoreKey,
    private val cipher: () -> Cipher256,
) {
    private val dir = File(filesDir, "tabs")

    companion object {
        private const val PENDING = ".ntp.move"
        private const val COMMIT = ".pins-commit"

        internal fun recoverPins(disk: Disk, dir: File) {
            val marker = File(dir, COMMIT)
            if (!disk.exists(marker)) return
            for (file in disk.list(dir)) {
                if (file.name.endsWith(PENDING)) disk.renameDurably(file, File(dir, file.name.removeSuffix(".move")))
            }
            disk.deleteDurably(marker)
        }
    }

    @Synchronized
    internal fun movePins(docs: Map<String, JSONObject>) {
        recoverPins(disk, dir)
        for (f in disk.list(dir)) if (f.name.endsWith(PENDING)) disk.deleteDurably(f)
        for ((name, doc) in docs) {
            val k = key(name) ?: throw IOException("start page category locked")
            file(name, "ntp")
            SealedFile(disk, File(dir, name + PENDING), aad(name, "ntp")).write(k, cipher(), doc.toString().toByteArray())
        }
        disk.replace(File(dir, COMMIT), byteArrayOf(1))
        recoverPins(disk, dir)
    }

    @Synchronized
    private fun file(name: String, kind: String): File {
        if (kind == "ntp" && TabWrites.pendingPins(disk, dir, name)) {
            throw IOException("category removal needs recovery")
        }
        if (kind == "ntp") recoverPins(disk, dir)
        return File(dir, "$name.$kind")
    }

    private fun pieceDir(name: String, kind: String) = File(File(dir, name), kind)
    private fun aad(name: String, kind: String) = "$kind/$name".toByteArray()

    // The category's key, or null while it is locked (a locked category, a key ring waiting for its password).
    fun key(name: String): CoreKey? = try {
        keyOf(name)
    } catch (e: KeyRing.LockedException) {
        null
    }

    // The document, an empty one when there is none yet, or null while the key cannot be had.
    fun read(name: String, kind: String): JSONObject? {
        val k = key(name) ?: return null
        val f = file(name, kind)
        if (!disk.exists(f)) return JSONObject()
        return JSONObject(String(SealedFile(disk, f, aad(name, kind)).read(k)))
    }

    // False while the key cannot be had: nothing is written.
    fun write(name: String, kind: String, o: JSONObject): Boolean {
        val k = key(name) ?: return false
        SealedFile(disk, file(name, kind), aad(name, kind)).write(k, cipher(), o.toString().toByteArray())
        return true
    }

    fun newId(): String = Ciphers.randomBytes(12).joinToString("") { "%02x".format(it) }

    fun readPiece(name: String, kind: String, id: String): ByteArray? {
        val f = File(pieceDir(name, kind), id)
        if (!disk.exists(f)) return null
        val k = key(name) ?: return null
        return try {
            SealedFile(disk, f, aad(name, "$kind/$id")).read(k)
        } catch (e: IOException) {
            null
        }
    }

    fun writePiece(name: String, kind: String, id: String, bytes: ByteArray): Boolean {
        val k = key(name) ?: return false
        val d = pieceDir(name, kind)
        SealedFile(disk, File(d, id), aad(name, "$kind/$id")).write(k, cipher(), bytes)
        return true
    }

    fun deletePiece(name: String, kind: String, id: String) = disk.deleteDurably(File(pieceDir(name, kind), id))

    fun pieces(name: String, kind: String): List<String> = pieceDir(name, kind).let { d -> if (disk.exists(d)) disk.list(d).map { it.name } else emptyList() }

    // Every document and piece of this kind, of every category: what a whole erase takes.
    fun dropKind(kind: String) {
        if (!disk.exists(dir)) return
        for (f in disk.list(dir)) if (f.name.endsWith(".$kind")) disk.deleteDurably(f)
        for (c in disk.children(dir)) if (disk.isDirectory(c)) pieceDir(c.name, kind).takeIf { disk.exists(it) }?.let { p ->
            disk.list(p).forEach { disk.deleteDurably(it) }
            disk.deleteDurably(p)
        }
    }

    // Documents of every kind sealed with another cipher than the current one, sealed again; pieces too.
    fun recrypt(names: Collection<String>, kinds: Collection<String>): Boolean {
        val target = cipher()
        var complete = true
        for (name in names) {
            val k = key(name)
            if (k == null) {
                if (kinds.any { disk.exists(file(name, it)) || pieces(name, it).isNotEmpty() }) complete = false
                continue
            }
            for (kind in kinds) {
                val f = file(name, kind)
                if (disk.exists(f)) SealedFile(disk, f, aad(name, kind)).recrypt(k, target)
                for (id in pieces(name, kind)) {
                    val p = File(pieceDir(name, kind), id)
                    SealedFile(disk, p, aad(name, "$kind/$id")).recrypt(k, target)
                }
            }
        }
        return complete
    }
}
