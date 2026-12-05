package dev.antite.browser.data

import org.json.JSONArray
import org.json.JSONObject

// What the new tab page keeps, each category's in its own sealed document (CategoryFiles "ntp"): the pins that open in
// that category (outside any category: "-") and the sites hidden from its frequent ones. A locked category shows none
// of its pins until it is opened. Pins keep one order across categories.
class NtpStore(private val files: CategoryFiles, private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        private const val KIND = "ntp"
    }

    private class Pin(val id: Long, var url: String, var title: String?, var pos: Long)

    private class Doc(val pins: MutableList<Pin>, val hidden: MutableSet<String>, var moved: Boolean)

    private val docs = HashMap<String, Doc>()
    private var nextId = 0L

    private fun doc(name: String): Doc? = docs[name] ?: files.read(name, KIND)?.let { o ->
        val a = o.optJSONArray("pins") ?: JSONArray()
        val h = o.optJSONArray("hidden") ?: JSONArray()
        Doc((0 until a.length()).map { i ->
            val p = a.getJSONObject(i)
            Pin(p.getLong("id"), p.getString("url"), p.optString("title").ifEmpty { null }, p.optLong("pos"))
        }.toMutableList(), (0 until h.length()).map { h.getString(it) }.toMutableSet(), o.optBoolean("moved")).also { docs[name] = it }
    }

    private fun write(name: String) {
        val d = docs[name] ?: return
        val a = JSONArray()
        d.pins.forEach { p -> a.put(JSONObject().put("id", p.id).put("url", p.url).put("pos", p.pos).apply { p.title?.let { put("title", it) } }) }
        files.write(name, KIND, JSONObject().put("pins", a).put("hidden", JSONArray(d.hidden.sorted())).put("moved", d.moved))
    }

    private fun id(): Long {
        val t = now()
        nextId = if (t > nextId) t else nextId + 1
        return nextId
    }

    private fun owner(id: Long, names: Collection<String>): Pair<String, Pin>? {
        for (n in names) doc(n)?.pins?.firstOrNull { it.id == id }?.let { return n to it }
        return null
    }

    // Pins of these categories in their order; extra is the category the pin opens in.
    @Synchronized
    fun pins(names: Collection<String>): List<Entry> = names.distinct().flatMap { n ->
        doc(n)?.pins.orEmpty().map { Entry(it.id, it.url, it.title, it.pos, n.takeIf { it != HistoryStore.NONE }) }
    }.sortedBy { it.time }

    @Synchronized
    fun add(names: Collection<String>, url: String, title: String) {
        val d = doc(HistoryStore.NONE) ?: return
        val last = names.distinct().flatMap { doc(it)?.pins.orEmpty() }.maxOfOrNull { it.pos } ?: -1L
        d.pins += Pin(id(), url, title, last + 1)
        write(HistoryStore.NONE)
    }

    @Synchronized
    fun update(names: Collection<String>, id: Long, url: String, title: String) {
        val (n, p) = owner(id, names) ?: return
        p.url = url
        p.title = title
        write(n)
    }

    // The pin moved into the category it is to open in (null: none); false when that category is locked.
    @Synchronized
    fun setCategory(names: Collection<String>, id: Long, category: CategoryId?): Boolean {
        val (from, p) = owner(id, names) ?: return true
        val to = HistoryStore.nameOf(category)
        if (from == to) return true
        val target = doc(to) ?: return false
        target.pins += p
        write(to)
        docs[from]?.pins?.remove(p)
        write(from)
        return true
    }

    // One step left or right among the pins shown.
    @Synchronized
    fun move(names: Collection<String>, id: Long, delta: Int) {
        val shown = names.distinct().flatMap { n -> doc(n)?.pins.orEmpty().map { n to it } }.sortedBy { it.second.pos }
        val i = shown.indexOfFirst { it.second.id == id }
        val j = i + delta
        if (i < 0 || j !in shown.indices) return
        val a = shown[i]
        val b = shown[j]
        val pos = a.second.pos
        a.second.pos = b.second.pos
        b.second.pos = pos
        if (a.second.pos == b.second.pos) a.second.pos += delta
        write(a.first)
        if (b.first != a.first) write(b.first)
    }

    @Synchronized
    fun delete(names: Collection<String>, id: Long) {
        val (n, p) = owner(id, names) ?: return
        docs[n]?.pins?.remove(p)
        write(n)
    }

    // A category going away: its pins open outside any category from now on.
    @Synchronized
    fun release(name: String) {
        val d = doc(name) ?: return
        val none = doc(HistoryStore.NONE) ?: return
        none.pins += d.pins
        write(HistoryStore.NONE)
        docs.remove(name)
    }

    @Synchronized
    fun hidden(name: String): Set<String> = doc(name)?.hidden?.toSet().orEmpty()

    @Synchronized
    fun hide(name: String, host: String) {
        val d = doc(name) ?: return
        if (d.hidden.add(host)) write(name)
    }

    // Pins and hidden sites from before this store come in once per category, when its key can be had. True when
    // this category has them.
    @Synchronized
    fun moveOld(name: String, pins: List<Entry>, hidden: Set<String>): Boolean {
        val d = doc(name) ?: return false
        if (d.moved) return true
        pins.forEach { e -> d.pins += Pin(id(), e.url ?: return@forEach, e.title, e.time) }
        d.hidden += hidden
        d.moved = true
        write(name)
        return true
    }

    @Synchronized
    fun forget(name: String) {
        docs.remove(name)
    }

    @Synchronized
    fun close() = docs.clear()
}
