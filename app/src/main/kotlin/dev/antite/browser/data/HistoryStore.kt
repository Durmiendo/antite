package dev.antite.browser.data

import dev.antite.browser.data.HistoryIndex.Event
import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.EncryptedLog
import dev.antite.keys.HistoryKeys
import dev.antite.keys.KeyRing
import dev.antite.keys.deleteDurably
import dev.antite.keys.renameDurably
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import java.io.File

// The history of each category in its own encrypted log, files/history/<name>.log, with "-" for tabs outside any
// category. A log is read once, into its index; every change is appended, and the log is written again when the
// events far outnumber the pages.
@OptIn(ExperimentalSerializationApi::class)
class HistoryStore(
    private val disk: Disk,
    private val dir: File,
    private val keyOf: (name: String) -> CoreKey,
    private val cipher: () -> Cipher256,
    private val keys: HistoryKeys? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val NONE = "-"

        fun nameOf(category: CategoryId?) = category?.value ?: NONE

        internal fun decode(b: ByteArray): Event? = ProtoBuf.decodeFromByteArray<Rec>(b).let { r ->
            when (r.kind) {
                1 -> Event.Visit(r.url, r.title, r.at)
                2 -> Event.Title(r.url, r.title ?: "")
                3 -> Event.Delete(r.url)
                5 -> Event.Page(r.url, r.title, r.visits, r.at)
                else -> null
            }
        }
    }

    @Serializable
    private class Rec(
        @ProtoNumber(1) val kind: Int,
        @ProtoNumber(2) val url: String = "",
        @ProtoNumber(3) val title: String? = null,
        @ProtoNumber(4) val at: Long = 0,
        @ProtoNumber(5) val visits: Int = 0,
    )

    private class Book(val log: EncryptedLog, val index: HistoryIndex, val key: CoreKey? = null)

    private val books = HashMap<String, Book>()

    private fun encode(e: Event): ByteArray = ProtoBuf.encodeToByteArray(when (e) {
        is Event.Visit -> Rec(1, e.url, e.title, e.at)
        is Event.Title -> Rec(2, e.url, e.title)
        is Event.Delete -> Rec(3, e.url)
        is Event.Page -> Rec(5, e.url, e.title, e.last, e.visits)
    })

    private fun file(name: String) = File(dir, "$name.log")

    private fun book(name: String): Book = books.getOrPut(name) {
        val key = keyOf(name)
        keys?.let { return@getOrPut openProtected(name, key, it) }
        var log = EncryptedLog(disk, file(name), key, cipher)
        val records = try {
            log.read()
        } catch (e: EncryptedLog.DamagedException) {
            // Put aside rather than lost or stuck: the category's history starts again.
            disk.renameDurably(file(name), File(file(name).path + ".bad"))
            log = EncryptedLog(disk, file(name), key, cipher)
            log.read()
        }
        val index = HistoryIndex(now)
        records.forEach { r -> decode(r)?.let(index::apply) }
        Book(log, index)
    }

    private fun openProtected(name: String, wrapping: CoreKey, keys: HistoryKeys): Book {
        val current = keys.current(name)
        keys.prune(name, current)
        val generation = current ?: run {
            val old = file(name)
            val records = if (disk.exists(old)) EncryptedLog(disk, old, wrapping, cipher).read() else emptyList()
            keys.publish(name, wrapping, cipher()) { path, key ->
                EncryptedLog(disk, path, key, cipher).apply { read(); appendAll(records) }
            }
        }
        val key = keys.open(name, generation, wrapping)
        var retained = false
        try {
            if (!disk.exists(generation.log)) throw java.io.IOException("history log missing")
            val log = EncryptedLog(disk, generation.log, key, cipher)
            val index = HistoryIndex(now)
            log.read().forEach { decode(it)?.let(index::apply) }
            disk.deleteDurably(file(name))
            retained = true
            return Book(log, index, key)
        } finally {
            if (!retained) key.close()
        }
    }

    private fun eraseLegacy(name: String) {
        val log = file(name)
        disk.deleteDurably(log)
        disk.deleteDurably(File(log.path + ".bad"))
        disk.deleteDurably(File(log.path + ".new"))
    }

    private fun names(): Set<String> =
        disk.list(dir).filter { it.extension == "log" }.map { it.nameWithoutExtension }.toSet() + keys?.names().orEmpty()

    private fun write(name: String, e: Event) {
        val b = book(name)
        b.log.append(encode(e))
        b.index.apply(e)
        if (b.index.worthCompacting) {
            b.log.rewrite(b.index.snapshot().map(::encode))
            b.index.compacted()
        }
    }

    // Every log with a record sealed in another cipher than the current one written again, all in the current one.
    @Synchronized
    fun recrypt(): Boolean {
        val target = cipher()
        var complete = true
        for (name in names()) {
            val b = try {
                book(name)
            } catch (e: KeyRing.LockedException) {
                complete = false
                continue
            }
            if (b.log.ciphers.all { it == target }) continue
            b.log.rewrite(b.index.snapshot().map(::encode))
            b.index.compacted()
        }
        return complete
    }

    // Whether any log read so far holds a record in another cipher than the current one.
    @Synchronized
    fun needsRecrypt(): Boolean {
        val target = cipher()
        return names().any { name -> book(name).log.ciphers.any { it != target } }
    }

    @Synchronized
    fun visit(category: CategoryId?, url: String, title: String?) = write(nameOf(category), Event.Visit(url, title, now()))

    @Synchronized
    fun title(category: CategoryId?, url: String, title: String) {
        if (title.isNotEmpty()) write(nameOf(category), Event.Title(url, title))
    }

    @Synchronized
    fun visited(category: CategoryId?, urls: List<String>) = book(nameOf(category)).index.visited(urls)

    // Entries of several categories together, newest first.
    @Synchronized
    fun list(categories: Collection<CategoryId?>, filter: String?, limit: Int): List<Entry> =
        categories.distinct().flatMap { category -> book(nameOf(category)).index.list(filter, limit).map { it.copy(category = category) } }
            .sortedByDescending { it.time }.take(limit)

    @Synchronized
    fun delete(e: Entry) {
        val url = e.url ?: return
        val name = nameOf(e.category)
        val protected = keys ?: return write(name, Event.Delete(url))
        val working = book(name)
        val next = HistoryIndex(now)
        working.index.snapshot().forEach(next::apply)
        next.apply(Event.Delete(url))
        val wrapping = keyOf(name)
        val published = protected.publish(name, wrapping, cipher()) { path, key ->
            EncryptedLog(disk, path, key, cipher).apply { read(); appendAll(next.snapshot().map(::encode)) }
        }
        books.remove(name)?.key?.close()
        protected.prune(name, published)
    }

    @Synchronized
    fun suggest(category: CategoryId?, text: String, limit: Int) = book(nameOf(category)).index.suggest(text, limit)

    @Synchronized
    fun frequent(category: CategoryId?, skipHosts: Set<String>, limit: Int) = book(nameOf(category)).index.frequent(skipHosts, limit)

    // Pages from before this store, added where the category has not got them yet.
    @Synchronized
    fun import(category: CategoryId?, pages: List<Event.Page>) {
        val b = book(nameOf(category))
        val fresh = pages.filter { !b.index.has(it.url) }
        b.log.appendAll(fresh.map(::encode))
        fresh.forEach(b.index::apply)
    }

    @Synchronized
    fun erase(categories: Collection<CategoryId?>) {
        for (category in categories) {
            val name = nameOf(category)
            books.remove(name)?.key?.close()
            eraseLegacy(name)
            keys?.erase(name)
        }
    }

    // Logs stay on the disk; they are read again, with their keys, on next use. The keys are the category keys,
    // closed by their owner.
    @Synchronized
    fun close() {
        books.values.forEach { it.key?.close() }
        books.clear()
    }
}
