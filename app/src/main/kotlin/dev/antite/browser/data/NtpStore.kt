package dev.antite.browser.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

// What the new tab page keeps, each category's in its own sealed document (CategoryFiles "ntp"): the pins that open in
// that category (outside any category: "-") and the sites hidden from its frequent ones. A locked category shows none
// of its pins until it is opened.
class NtpStore(private val files: CategoryFiles, private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        private const val KIND = "ntp"

        internal fun checkDocument(o: JSONObject) {
            decode(o)
        }

        private fun decode(o: JSONObject): Doc {
            val a = if (o.has("pins")) o.getJSONArray("pins") else JSONArray()
            val h = if (o.has("hidden")) o.getJSONArray("hidden") else JSONArray()
            val pins = (0 until a.length()).map { i ->
                val p = a.getJSONObject(i)
                Pin(p.getLong("id"), p.getString("url"), p.optString("title").ifEmpty { null }, p.optLong("pos"))
            }
            return Doc(pins, (0 until h.length()).map { h.getString(it) }.toSet(), o.optBoolean("moved"))
        }
    }

    private data class Pin(val id: Long, val url: String, val title: String?, val pos: Long)

    private data class Doc(val pins: List<Pin>, val hidden: Set<String>, val moved: Boolean)

    internal var legacyMigrationRunning = false
    internal var legacyMigrated = false

    private val docs = HashMap<String, Doc>()
    private val ids = StoredEntryIds(now)

    private fun doc(name: String): Doc? = docs[name] ?: files.read(name, KIND)?.let { o ->
        val decoded = decode(o)
        val pins = decoded.pins.toMutableList()
        val used = pins.mapTo(HashSet()) { it.id }
        val seen = HashSet<Long>()
        pins.replaceAll { pin -> if (seen.add(pin.id)) pin else pin.copy(id = ids.next(used).also { used += it }) }
        decoded.copy(pins = pins).also { docs[name] = it }
    }

    private fun write(name: String, next: Doc) {
        if (!save(name, next)) throw IOException("start page category locked")
        docs[name] = next
    }

    private fun save(name: String, d: Doc): Boolean = files.write(name, KIND, encode(d))

    private fun encode(d: Doc): JSONObject {
        val a = JSONArray()
        d.pins.forEach { p -> a.put(JSONObject().put("id", p.id).put("url", p.url).put("pos", p.pos).apply { p.title?.let { put("title", it) } }) }
        return JSONObject().put("pins", a).put("hidden", JSONArray(d.hidden.sorted())).put("moved", d.moved)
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
    fun add(name: String, url: String, title: String) {
        val d = doc(name) ?: throw IOException("start page category locked")
        val last = d.pins.maxOfOrNull { it.pos } ?: -1L
        val pin = Pin(ids.next(d.pins.map { it.id }), url, title, last + 1)
        write(name, d.copy(pins = d.pins + pin))
    }

    @Synchronized
    fun update(names: Collection<String>, id: Long, url: String, title: String) {
        val (n, p) = owner(id, names) ?: return
        val d = docs.getValue(n)
        write(n, d.copy(pins = d.pins.map { if (it.id == p.id) p.copy(url = url, title = title) else it }))
    }

    // The pin moves into the category it opens in (null: none).
    @Synchronized
    fun setCategory(names: Collection<String>, id: Long, category: CategoryId?): Boolean {
        val (from, p) = owner(id, names) ?: return true
        val to = HistoryStore.nameOf(category)
        if (from == to) return true
        val target = doc(to) ?: throw IOException("start page category locked")
        val idInTarget = if (target.pins.any { it.id == p.id }) ids.next(target.pins.map { it.id }) else p.id
        val moved = p.copy(id = idInTarget, pos = (target.pins.maxOfOrNull { it.pos } ?: -1L) + 1)
        val source = docs.getValue(from)
        try {
            files.movePins(mapOf(to to encode(target.copy(pins = target.pins + moved)), from to encode(source.copy(pins = source.pins - p))))
        } finally {
            docs.remove(from)
            docs.remove(to)
        }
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
        val movedA = a.second.copy(pos = b.second.pos + if (a.second.pos == b.second.pos) delta else 0)
        val movedB = b.second.copy(pos = a.second.pos)
        for (name in listOf(a.first, b.first).distinct()) {
            val d = docs.getValue(name)
            write(name, d.copy(pins = d.pins.map { pin ->
                when {
                    name == a.first && pin.id == movedA.id -> movedA
                    name == b.first && pin.id == movedB.id -> movedB
                    else -> pin
                }
            }))
        }
    }

    @Synchronized
    fun delete(names: Collection<String>, id: Long) {
        val (n, p) = owner(id, names) ?: return
        val d = docs.getValue(n)
        write(n, d.copy(pins = d.pins - p))
    }

    // A category going away: its pins open outside any category from now on.
    @Synchronized
    fun release(name: String, publish: ((Map<String, JSONObject>) -> Unit)? = null) {
        if (files.key(name) == null) throw IOException("start page category locked")
        val d = doc(name) ?: throw IOException("start page category locked")
        if (d.pins.isEmpty()) {
            publish?.invoke(emptyMap())
            return
        }
        val none = doc(HistoryStore.NONE) ?: throw IOException("default start page locked")
        val pins = none.pins.toMutableList()
        for (pin in d.pins) {
            val existing = pins.firstOrNull { it.id == pin.id }
            if (existing == pin) continue
            pins += if (existing == null) pin else pin.copy(id = ids.next(pins.map { it.id }))
        }
        val target = none.copy(pins = pins)
        if (publish == null) return write(HistoryStore.NONE, target)
        try {
            publish(mapOf(HistoryStore.NONE to encode(target), name to encode(d.copy(pins = emptyList()))))
        } finally {
            docs.remove(name)
            docs.remove(HistoryStore.NONE)
        }
    }

    @Synchronized
    fun hidden(name: String): Set<String> = doc(name)?.hidden?.toSet().orEmpty()

    @Synchronized
    fun hide(name: String, host: String) {
        val d = doc(name) ?: throw IOException("start page category locked")
        if (host !in d.hidden) write(name, d.copy(hidden = d.hidden + host))
    }

    // Pins and hidden sites from before this store come in once per category, when its key can be had. True when
    // this category has them.
    @Synchronized
    fun moveOld(name: String, pins: List<Entry>, hidden: Set<String>): Boolean {
        val d = doc(name) ?: return false
        if (d.moved) return true
        val imported = d.pins.toMutableList()
        pins.forEach { e -> imported += Pin(ids.next(imported.map { it.id }), e.url ?: return@forEach, e.title, e.time) }
        val next = Doc(imported, d.hidden + hidden, moved = true)
        if (!save(name, next)) return false
        docs[name] = next
        return true
    }

    @Synchronized
    fun forget(name: String) {
        docs.remove(name)
    }

    @Synchronized
    fun close() = docs.clear()
}
