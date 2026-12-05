package dev.antite.browser.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import dev.antite.browser.lang.catching
import dev.antite.browser.lang.decodedOrNull
import dev.antite.keys.Cipher256
import dev.antite.keys.SealedFile
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.deleteDurably
import dev.antite.keys.deleteTree
import dev.antite.keys.readAll
import dev.antite.keys.replace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

// The tabs of each category under the category's key, the same key as its history: files/tabs/<name>.tabs holds the
// list, files/tabs/<name>/<id>.thumb the pictures, with "-" for tabs outside any category. A category is read only
// while its key can be had, and only a category read is written, so a locked one is never overwritten by an empty
// list. The last tab shown, when the caller asks for it, sits apart in files/tabs/last.tab under a device key that
// needs no password: it is what can be shown before the password is typed.
class TabStore(
    private val disk: Disk,
    filesDir: File,
    private val keyOf: (name: String) -> CoreKey,
    private val cipher: () -> Cipher256,
    private val device: Device? = null,
    private val warn: (String, Throwable?) -> Unit = { m, e -> Log.w("Antite", m, e) },
) {
    interface Device {
        fun seal(plain: ByteArray): ByteArray
        fun open(box: ByteArray): ByteArray
    }

    class Placed(val pos: Int, val tab: Tab)

    data class Loaded(val tabs: List<Placed>, val selected: TabId?)

    private val dir = File(filesDir, "tabs")
    private val lastFile = File(dir, "last.tab")
    // Before this store: every tab in the open, in one file, and the pictures as plain JPEG.
    private val oldFile = File(filesDir, "tabs.json")
    private val oldThumbs = File(filesDir, "thumbs")
    private var old: List<Placed>? = null
    private var oldSelected: TabId? = null

    // Names read into memory in this process: only these are written. Main thread.
    private val loaded = HashSet<String>()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + io)

    private fun file(name: String) = File(dir, "$name.tabs")
    private fun thumbDir(name: String) = File(dir, name)
    private fun thumbFile(name: String, id: TabId) = File(thumbDir(name), "$id.thumb")
    private fun aad(name: String) = "tabs/$name".toByteArray()
    private fun thumbAad(name: String, id: TabId) = "thumb/$name/$id".toByteArray()

    private fun keyOrNull(name: String): CoreKey? = try {
        keyOf(name)
    } catch (e: IOException) {
        null
    }

    fun isLoaded(name: String) = name in loaded

    // Emptied by a lock: nothing read stays counted, every category is read again before it is written.
    var emptied = false

    fun unload() {
        loaded.clear()
        emptied = true
    }

    // The tabs of those names whose key can be had now and that were not read yet.
    fun load(names: Collection<String>): Loaded {
        emptied = false
        val out = ArrayList<Placed>()
        var selected: TabId? = null
        for (name in names.distinct()) {
            if (name in loaded) continue
            val key = keyOrNull(name) ?: continue
            val f = file(name)
            if (disk.exists(f)) {
                catching {
                    val o = JSONObject(String(SealedFile(disk, f, aad(name)).read(key)))
                    val restored = parse(o.getJSONArray("tabs"))
                    out += restored
                    o.optLong("selected").takeIf { it != 0L }?.let { selected = selected ?: TabId(it) }
                    restored
                }.onSuccess { restored ->
                    val previous = old ?: readOld().also { old = it }
                    val mine = previous.filter { HistoryStore.nameOf(it.tab.category) == name }
                    if (mine.isNotEmpty()) {
                        val byId = restored.associateBy { it.tab.id }
                        if (mine.any { p -> byId[p.tab.id]?.let { json(it.tab, it.pos).toString() } != json(p.tab, p.pos).toString() })
                            throw IOException("conflicting tab migration for $name")
                        finishOld(name, previous, mine)
                    }
                }.onFailure { e ->
                    // Kept aside, so the next save does not overwrite the only copy of the tabs.
                    disk.rename(f, File(f.path + ".bad"))
                    warn("tabs of $name unreadable, kept as ${f.name}.bad", e)
                }
            } else {
                val moved = takeOld(name, key)
                out += moved
                if (oldSelected != null && moved.any { it.tab.id == oldSelected }) selected = selected ?: oldSelected
            }
            loaded += name
        }
        return Loaded(out.sortedBy { it.pos }, selected)
    }

    // Tabs of the old file that belong to name, with their pictures sealed under its key; the old file goes once
    // every tab in it has moved.
    private fun takeOld(name: String, key: CoreKey): List<Placed> {
        val all = old ?: readOld().also { old = it }
        val mine = all.filter { HistoryStore.nameOf(it.tab.category) == name }
        for (p in mine) {
            val jpg = File(oldThumbs, "${p.tab.id}.jpg")
            if (!disk.exists(jpg)) continue
            writeThumbNow(name, key, p.tab.id, disk.readAll(jpg))
        }
        if (mine.isNotEmpty()) {
            writeNow(name, key, mine.map { it.tab }, mine.map { it.pos }, oldSelected)
            finishOld(name, all, mine)
        }
        return mine
    }

    private fun finishOld(name: String, all: List<Placed>, mine: List<Placed>) {
        val remaining = all.filter { HistoryStore.nameOf(it.tab.category) != name }
        if (remaining.isEmpty()) {
            disk.deleteDurably(oldFile)
            disk.deleteTree(oldThumbs)
        } else {
            val arr = JSONArray()
            remaining.forEach { arr.put(json(it.tab, it.pos)) }
            disk.replace(oldFile, JSONObject().put("tabs", arr).put("selected", oldSelected?.value ?: 0L).toString().toByteArray())
            mine.forEach { disk.deleteDurably(File(oldThumbs, "${it.tab.id}.jpg")) }
        }
        old = remaining
    }

    private fun readOld(): List<Placed> {
        if (!disk.exists(oldFile)) return emptyList()
        return catching {
            val root = JSONObject(String(disk.readAll(oldFile)))
            oldSelected = root.optLong("selected").takeIf { it != 0L }?.let(::TabId)
            val arr = root.getJSONArray("tabs")
            (0 until arr.length()).map { i -> arr.getJSONObject(i).let { Placed(it.optInt("pos", i), tabOf(it)) } }
        }.getOrElse { e ->
            disk.rename(oldFile, File(oldFile.path + ".bad"))
            warn("tabs.json unreadable, kept as tabs.json.bad, starting fresh", e)
            emptyList()
        }
    }

    private fun hasOld(name: String) = (old ?: readOld().also { old = it }).any { HistoryStore.nameOf(it.tab.category) == name }

    // Old pictures of tabs that cannot move now (their category is locked) are not kept in the open until it opens.
    fun dropOldThumbs(names: Collection<String>) {
        val all = old ?: readOld().also { old = it }
        all.filter { HistoryStore.nameOf(it.tab.category) in names }.forEach { disk.deleteDurably(File(oldThumbs, "${it.tab.id}.jpg")) }
    }

    private fun parse(arr: JSONArray) = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        Placed(o.optInt("pos", i), tabOf(o))
    }

    private fun tabOf(o: JSONObject) = Tab(TabId(o.getLong("id")), false).apply {
        url = o.optString("url")
        title = o.optString("title")
        state = if (o.has("state")) o.getString("state") else null
        desktop = o.optBoolean("desktop")
        category = CategoryId.parse(o.optString("category"))
        container = ContainerId.parse(o.optString("container"))
        lastUsed = o.optLong("lastUsed")
    }

    private fun json(t: Tab, pos: Int) = JSONObject().apply {
        put("id", t.id.value)
        put("pos", pos)
        put("url", t.url)
        put("title", t.title)
        t.state?.let { put("state", it) }
        put("desktop", t.desktop)
        t.category?.let { put("category", it.value) }
        t.container?.let { put("container", it.value) }
        put("lastUsed", t.lastUsed)
    }

    private fun writeNow(name: String, key: CoreKey, tabs: List<Tab>, pos: List<Int>, selected: TabId?) {
        val arr = JSONArray()
        tabs.forEachIndexed { i, t -> arr.put(json(t, pos[i])) }
        val o = JSONObject().put("tabs", arr).put("selected", selected?.takeIf { s -> tabs.any { it.id == s } }?.value ?: 0L)
        disk.mkdirs(dir)
        SealedFile(disk, file(name), aad(name)).write(key, cipher(), o.toString().toByteArray())
    }

    // Every category read is written whole; one not read yet is written only when it has no file, as a new one. last
    // is the tab kept under the device key: Keep.None drops it, Keep.Same leaves the one on the disk (no tab to put
    // there now, as after a lock emptied memory).
    sealed interface Keep {
        object None : Keep
        object Same : Keep
        class This(val tab: Tab) : Keep
    }

    fun save(tabs: List<Tab>, selected: Tab?, last: Keep = Keep.None) {
        val byName = LinkedHashMap<String, MutableList<Pair<Int, Tab>>>()
        tabs.forEachIndexed { i, t -> if (!t.incognito) byName.getOrPut(HistoryStore.nameOf(t.category)) { ArrayList() } += i to t }
        for (name in byName.keys) if (name !in loaded && !disk.exists(file(name)) && !hasOld(name) && keyOrNull(name) != null) loaded += name
        val jobs = loaded.map { name ->
            val mine = byName[name].orEmpty()
            Triple(name, mine, mine.map { (pos, t) -> json(t, pos) })
        }
        val sel = selected?.takeIf { !it.incognito }?.id
        val lastJson = when (last) {
            is Keep.This -> if (last.tab.incognito) null else json(last.tab, tabs.indexOf(last.tab))
            else -> null
        }
        scope.launch {
            for ((name, mine, objs) in jobs) {
                val key = keyOrNull(name) ?: continue
                try {
                    val arr = JSONArray().also { a -> objs.forEach(a::put) }
                    val o = JSONObject().put("tabs", arr).put("selected", sel?.takeIf { s -> mine.any { it.second.id == s } }?.value ?: 0L)
                    disk.mkdirs(dir)
                    SealedFile(disk, file(name), aad(name)).write(key, cipher(), o.toString().toByteArray())
                    dropStrayThumbs(name, mine.map { it.second.id.toString() }.toSet())
                } catch (e: IOException) {
                    warn("tabs of $name not written", e)
                }
            }
            if (last != Keep.Same) writeLast(lastJson)
        }
    }

    private fun dropStrayThumbs(name: String, ids: Set<String>) {
        val d = thumbDir(name)
        if (!disk.exists(d)) return
        for (f in disk.list(d)) if (f.name.removeSuffix(".thumb") !in ids) disk.deleteDurably(f)
    }

    private fun writeLast(o: JSONObject?) {
        val d = device
        catching {
            if (o == null || d == null) {
                if (disk.exists(lastFile)) disk.deleteDurably(lastFile)
            } else {
                disk.mkdirs(dir)
                disk.replace(lastFile, d.seal(o.toString().toByteArray()))
            }
        }.onFailure { warn("last tab not written", it) }
    }

    // The tab kept under the device key, or null; one that does not open (a backup from another phone) goes.
    fun loadLast(): Tab? {
        val d = device ?: return null
        if (!disk.exists(lastFile)) return null
        return catching { tabOf(JSONObject(String(d.open(disk.readAll(lastFile))))) }.getOrElse { e ->
            warn("last tab unreadable", e)
            disk.deleteDurably(lastFile)
            null
        }
    }

    private fun writeThumbNow(name: String, key: CoreKey, id: TabId, jpeg: ByteArray) {
        disk.mkdirs(thumbDir(name))
        SealedFile(disk, thumbFile(name, id), thumbAad(name, id)).write(key, cipher(), jpeg)
    }

    fun writeThumb(name: String, id: TabId, jpeg: ByteArray) {
        val key = keyOrNull(name) ?: return
        writeThumbNow(name, key, id, jpeg)
    }

    fun readThumb(name: String, id: TabId): ByteArray? {
        val f = thumbFile(name, id)
        if (!disk.exists(f)) return null
        val key = keyOrNull(name) ?: return null
        return try {
            SealedFile(disk, f, thumbAad(name, id)).read(key)
        } catch (e: IOException) {
            disk.deleteDurably(f)
            null
        }
    }

    fun saveThumb(t: Tab) {
        val b = t.thumb ?: return
        if (t.incognito) return
        val name = HistoryStore.nameOf(t.category)
        scope.launch {
            try {
                val jpeg = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                writeThumb(name, t.id, jpeg)
            } catch (e: IOException) {
                warn("thumb write failed", e)
            }
        }
    }

    fun loadThumb(t: Tab) {
        if (t.incognito || t.thumb != null || t.thumbRequested) return
        t.thumbRequested = true
        val name = HistoryStore.nameOf(t.category)
        scope.launch {
            val bytes = readThumb(name, t.id)
            val b = bytes?.let { decodedOrNull { BitmapFactory.decodeByteArray(it, 0, it.size) } }
            if (b != null) withContext(Dispatchers.Main) { if (t.thumb == null) t.thumb = b } else t.thumbRequested = false
        }
    }

    fun deleteThumb(t: Tab) {
        val f = thumbFile(HistoryStore.nameOf(t.category), t.id)
        scope.launch { disk.deleteDurably(f) }
    }

    // The category is gone: its list, its pictures and every other document of it (CategoryFiles) go; its key goes
    // with the category's key.
    fun forget(name: String) {
        loaded -= name
        scope.launch {
            if (disk.exists(dir)) disk.list(dir).filter { it.name.startsWith("$name.") }.forEach { disk.deleteDurably(it) }
            disk.deleteTree(thumbDir(name))
        }
    }

    // Every file of a category read, sealed with another cipher than the current one, sealed again.
    fun recrypt() {
        val names = loaded.toList()
        val target = cipher()
        runBlocking(io) {
            for (name in names) {
                val key = keyOrNull(name) ?: continue
                val f = file(name)
                if (disk.exists(f)) {
                    SealedFile(disk, f, aad(name)).recrypt(key, target)
                }
                val d = thumbDir(name)
                if (!disk.exists(d)) continue
                for (t in disk.list(d)) {
                    val id = t.name.removeSuffix(".thumb").toLongOrNull()?.let(::TabId) ?: continue
                    SealedFile(disk, t, thumbAad(name, id)).recrypt(key, target)
                }
            }
        }
    }

    fun flush() = runBlocking { withContext(io) {} }
}
