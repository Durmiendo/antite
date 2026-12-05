package dev.antite.browser.data

import org.json.JSONArray
import org.json.JSONObject

// Recently closed tabs, each category's in its own sealed document (CategoryFiles "closed"), the last 50 of each. A
// category whose key is locked lists nothing and records nothing. Lists are read once and kept until close().
class ClosedTabs(private val files: CategoryFiles, private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        private const val KIND = "closed"
        private const val KEEP = 50
    }

    class Closed(val id: Long, val url: String, val title: String?, val state: String?, val at: Long, val category: CategoryId?)

    private val lists = HashMap<String, MutableList<Closed>>()
    private var nextId = 0L

    private fun list(name: String): MutableList<Closed>? = lists[name] ?: files.read(name, KIND)?.let { o ->
        val a = o.optJSONArray("closed") ?: JSONArray()
        val category = CategoryId.parse(name.takeIf { it != HistoryStore.NONE })
        (0 until a.length()).map { i ->
            val c = a.getJSONObject(i)
            Closed(c.getLong("id"), c.getString("url"), c.optString("title").ifEmpty { null },
                if (c.has("state")) c.getString("state") else null, c.optLong("at"), category)
        }.toMutableList().also { lists[name] = it }
    }

    private fun write(name: String) {
        val l = lists[name] ?: return
        val a = JSONArray()
        l.forEach { c ->
            a.put(JSONObject().put("id", c.id).put("url", c.url).put("at", c.at).apply {
                c.title?.let { put("title", it) }
                c.state?.let { put("state", it) }
            })
        }
        files.write(name, KIND, JSONObject().put("closed", a))
    }

    private fun id(): Long {
        val t = now()
        nextId = if (t > nextId) t else nextId + 1
        return nextId
    }

    @Synchronized
    fun add(category: CategoryId?, url: String, title: String?, state: String?) {
        val name = HistoryStore.nameOf(category)
        val l = list(name) ?: return
        l.add(0, Closed(id(), url, title, state, now(), category))
        while (l.size > KEEP) l.removeAt(l.size - 1)
        write(name)
    }

    // Entries of these categories, newest first; extra is the category's name.
    @Synchronized
    fun list(categories: Collection<CategoryId?>, filter: String?): List<Entry> =
        categories.map(HistoryStore::nameOf).distinct().flatMap { list(it).orEmpty() }
            .filter { c -> filter.isNullOrEmpty() || c.url.contains(filter, true) || c.title?.contains(filter, true) == true }
            .sortedByDescending { it.at }.take(KEEP)
            .map { Entry(it.id, it.url, it.title, it.at, HistoryStore.nameOf(it.category)) }

    // The closed tab taken off its list, to be opened again.
    @Synchronized
    fun take(id: Long): Closed? {
        for ((name, l) in lists) {
            val c = l.firstOrNull { it.id == id } ?: continue
            l.remove(c)
            write(name)
            return c
        }
        return null
    }

    @Synchronized
    fun clear(categories: Collection<CategoryId?>) {
        for (name in categories.map(HistoryStore::nameOf).distinct()) {
            val l = list(name) ?: continue
            l.clear()
            write(name)
        }
    }

    // Tabs closed before this store, from the database: into the tabs outside any category.
    @Synchronized
    fun import(old: List<Entry>): Boolean {
        val l = list(HistoryStore.NONE) ?: return false
        old.forEach { e -> l.add(Closed(id(), e.url ?: return@forEach, e.title, e.extra, e.time, null)) }
        l.sortByDescending { it.at }
        while (l.size > KEEP) l.removeAt(l.size - 1)
        write(HistoryStore.NONE)
        return true
    }

    @Synchronized
    fun forget(name: String) {
        lists.remove(name)
    }

    // Read again, with their keys, on the next use.
    @Synchronized
    fun close() = lists.clear()
}
