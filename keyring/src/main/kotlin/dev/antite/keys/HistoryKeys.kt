package dev.antite.keys

import java.io.File
import java.io.IOException
import java.util.UUID

class HistoryKeys(private val disk: Disk, private val directory: File, private val device: DeviceKeys) {
    companion object {
        const val DIRECTORY = "protected-history"
        private const val CURRENT = "current"
        private val namePattern = Regex("[A-Za-z0-9_-]+")
        private val generationPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }

    class Generation internal constructor(internal val folder: File, internal val id: String) {
        val log = File(folder, "$id.log")
        val box = File(folder, "$id.key")
    }

    private fun folder(category: String): File {
        require(namePattern.matches(category))
        return File(directory, category)
    }

    fun pointer(category: String) = File(folder(category), CURRENT)
    private fun aad(category: String) = "history/$category".toByteArray()

    fun current(category: String): Generation? {
        val path = pointer(category)
        if (!disk.exists(path)) return null
        val id = String(disk.readAll(path))
        if (!generationPattern.matches(id)) throw IOException("invalid history generation")
        return Generation(folder(category), id)
    }

    fun names(): List<String> = disk.children(directory).filter { disk.isDirectory(it) }.map { it.name }

    private fun alias(generation: Generation, id: String) =
        "antite-history-${generation.folder.name}-${generation.id}-$id"

    private fun readBox(generation: Generation): Pair<String, ByteArray> {
        val bytes = disk.readAll(generation.box)
        val alias = String(bytes, 0, minOf(36, bytes.size))
        if (!generationPattern.matches(alias)) throw IOException("invalid history key box")
        return alias(generation, alias) to bytes.copyOfRange(36, bytes.size)
    }

    private fun writeBox(generation: Generation, boxed: ByteArray) {
        val id = UUID.randomUUID().toString()
        val alias = alias(generation, id)
        disk.mkdirs(generation.box.parentFile)
        disk.replace(generation.box, id.toByteArray())
        disk.replace(generation.box, id.toByteArray() + device.wrap(alias, boxed))
    }

    fun open(category: String, generation: Generation, wrapping: CoreKey): CoreKey {
        val (alias, bytes) = readBox(generation)
        return CoreKey.unwrap(wrapping, device.unwrap(alias, bytes), aad(category))
            ?: throw IOException("history key does not open")
    }

    fun publish(category: String, wrapping: CoreKey, cipher: Cipher256, writeLog: (File, CoreKey) -> Unit): Generation {
        val next = Generation(folder(category), UUID.randomUUID().toString())
        CoreKey.random().use { key ->
            writeBox(next, key.wrapUnder(wrapping, cipher, aad(category)))
            writeLog(next.log, key)
            disk.replace(pointer(category), next.id.toByteArray())
        }
        return next
    }

    fun prune(category: String, keep: Generation?) {
        for (box in disk.list(folder(category))) {
            if (box.extension != "key" || box.nameWithoutExtension == keep?.id) continue
            val retired = Generation(folder(category), box.nameWithoutExtension)
            device.destroy(readBox(retired).first)
            disk.deleteDurably(retired.log)
            disk.deleteDurably(File(retired.log.path + ".new"))
            disk.deleteDurably(box)
        }
    }

    fun erase(category: String) {
        disk.deleteDurably(pointer(category))
        prune(category, null)
        disk.deleteTree(folder(category))
    }

    fun exportBox(generation: Generation): ByteArray {
        val (alias, bytes) = readBox(generation)
        return device.unwrap(alias, bytes)
    }

    fun importBox(category: String, id: String, box: ByteArray) {
        require(generationPattern.matches(id))
        writeBox(Generation(folder(category), id), box)
    }
}
