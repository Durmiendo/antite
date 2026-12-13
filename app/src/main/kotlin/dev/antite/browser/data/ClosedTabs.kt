package dev.antite.browser.data

import org.json.JSONArray
import org.json.JSONObject

// Recently closed tabs, each category's in its own sealed document (CategoryFiles "closed"), the last 50 of each. A
// category whose key is locked lists nothing and records nothing. Lists are read once and kept until close().
class ClosedTabs(
    private val files: CategoryFiles,
    private val deleted: (ContainerId?) -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        private const val KIND = "closed"
        private const val KEEP = 50

        internal fun decode(name: String, o: JSONObject): MutableList<Closed> {
            val a = if (o.has("closed")) o.getJSONArray("closed") else JSONArray()
            val category = CategoryId.parse(name.takeIf { it != HistoryStore.NONE })
            return (0 until a.length()).map { i ->
                val c = a.getJSONObject(i)
                Closed(c.getLong("id"), c.getString("url"), c.optString("title").ifEmpty { null },
                    if (c.has("state")) c.getString("state") else null, c.optLong("at"), category, ContainerId.parse(c.optString("container")))
            }.toMutableList()
        }
    }

    class Closed(
        val id: Long, val url: String, val title: String?, val state: String?, val at: Long, val category: CategoryId?,
        val container: ContainerId? = null,
    )

    private class Document(val items: MutableList<Closed>, val legacyImported: Boolean)

    private val documents = HashMap<String, Document>()
    private val ids = StoredEntryIds(now)

    private fun document(name: String): Document? = documents[name] ?: files.read(name, KIND)?.let { o ->
        val items = decode(name, o)
        val used = items.mapTo(HashSet()) { it.id }
        val seen = HashSet<Long>()
        items.replaceAll { row ->
            if (seen.add(row.id)) row else {
                val id = ids.next(used)
                used += id
                Closed(id, row.url, row.title, row.state, row.at, row.category, row.container)
            }
        }
        Document(items, o.optBoolean("legacyImported")).also { documents[name] = it }
    }

    private fun list(name: String) = document(name)?.items

    private fun write(name: String, doc: Document): Boolean {
        val a = JSONArray()
        doc.items.forEach { c ->
            a.put(JSONObject().put("id", c.id).put("url", c.url).put("at", c.at).apply {
                c.title?.let { put("title", it) }
                c.state?.let { put("state", it) }
                c.container?.let { put("container", it.value) }
            })
        }
        return files.write(name, KIND, JSONObject().put("closed", a).apply {
            if (doc.legacyImported) put("legacyImported", true)
        })
    }

    @Synchronized
    fun add(category: CategoryId?, url: String, title: String?, state: String?, container: ContainerId? = null) {
        if (deleted(container)) return
        val name = HistoryStore.nameOf(category)
        val current = document(name) ?: return
        val l = current.items.toMutableList()
        l.add(0, Closed(ids.next(l.map { it.id }), url, title, state, now(), category, container))
        while (l.size > KEEP) l.removeAt(l.size - 1)
        publish(name, Document(l, current.legacyImported))
    }

    private fun publish(name: String, next: Document) {
        if (!write(name, next)) throw java.io.IOException("closed tabs category locked")
        documents[name] = next
    }

    // Entries of these categories, newest first.
    @Synchronized
    fun list(categories: Collection<CategoryId?>, filter: String?): List<Entry> =
        categories.map(HistoryStore::nameOf).distinct().flatMap { list(it).orEmpty() }
            .filterNot { deleted(it.container) }
            .filter { c -> filter.isNullOrEmpty() || c.url.contains(filter, true) || c.title?.contains(filter, true) == true }
            .sortedByDescending { it.at }.take(KEEP)
            .map { Entry(it.id, it.url, it.title, it.at, null, it.category) }

    // The closed tab taken off its list, to be opened again.
    @Synchronized
    fun take(id: Long): Closed? {
        for ((name, doc) in documents) {
            val l = doc.items
            val c = l.firstOrNull { it.id == id } ?: continue
            publish(name, Document(l.toMutableList().apply { remove(c) }, doc.legacyImported))
            return c
        }
        return null
    }

    @Synchronized
    fun find(id: Long, category: CategoryId?): Closed? =
        list(HistoryStore.nameOf(category))?.firstOrNull { it.id == id && !deleted(it.container) }

    @Synchronized
    fun take(id: Long, category: CategoryId?): Closed? {
        val name = HistoryStore.nameOf(category)
        val current = document(name) ?: return null
        val item = current.items.firstOrNull { it.id == id } ?: return null
        val next = Document(current.items.toMutableList().apply { remove(item) }, current.legacyImported)
        publish(name, next)
        return item
    }

    @Synchronized
    fun clear(categories: Collection<CategoryId?>) {
        for (name in categories.map(HistoryStore::nameOf).distinct()) {
            val current = document(name) ?: continue
            publish(name, Document(mutableListOf(), current.legacyImported))
        }
    }

    @Synchronized
    fun clearAll() {
        try {
            files.dropKind(KIND)
        } finally {
            documents.clear()
        }
    }

    // Tabs closed before this store, from the database: into the tabs outside any category.
    @Synchronized
    fun import(old: List<Entry>): Boolean {
        val name = HistoryStore.NONE
        val doc = document(name) ?: return false
        if (doc.legacyImported || old.isEmpty()) return true
        val l = doc.items.toMutableList()
        val unmatched = doc.items.toMutableList()
        for (row in old) {
            val url = row.url ?: continue
            val title = row.title?.ifEmpty { null }
            val match = unmatched.indexOfFirst { item ->
                item.url == url && item.title == title && item.state == row.extra && item.at == row.time
            }
            if (match >= 0) unmatched.removeAt(match)
            else l.add(Closed(ids.next(l.map { it.id }), url, title, row.extra, row.time, null))
        }
        l.sortByDescending { it.at }
        while (l.size > KEEP) l.removeAt(l.size - 1)
        val migrated = Document(l, legacyImported = true)
        if (!write(name, migrated)) return false
        documents[name] = migrated
        return true
    }

    @Synchronized
    fun forget(name: String) {
        documents.remove(name)
    }

    // Read again, with their keys, on the next use.
    @Synchronized
    fun close() = documents.clear()
}
