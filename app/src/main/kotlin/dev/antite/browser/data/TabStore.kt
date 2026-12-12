package dev.antite.browser.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import dev.antite.browser.lang.catching
import dev.antite.browser.lang.decodedOrNull
import dev.antite.keys.SealedFile
import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.deleteDurably
import dev.antite.keys.deleteTree
import dev.antite.keys.readAll
import dev.antite.keys.renameDurably
import dev.antite.keys.replace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
    private val filesDir: File,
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
    private val writes = TabWrites(disk, dir, ::keyOrNull, cipher, warn)
    private val lastFile = File(dir, "last.tab")
    private val lastCategoryFile = File(dir, "last-category")
    // Before this store: every tab in the open, in one file, and the pictures as plain JPEG.
    private val oldFile = File(filesDir, "tabs.json")
    private val badOldFile = File(filesDir, "tabs.json.bad")
    private val pendingOldFile = File(filesDir, "tabs.json.tmp")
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
    internal var onSaveFailure: () -> Unit = {}

    fun unload() {
        loaded.clear()
        emptied = true
    }

    // The tabs of those names whose key can be had now and that were not read yet.
    fun load(names: Collection<String>): Loaded = writes.read { loadAvailable(names) } ?: Loaded(emptyList(), null)

    private fun loadAvailable(names: Collection<String>): Loaded {
        emptied = false
        val out = ArrayList<Placed>()
        var selected: TabId? = null
        for (name in names.distinct()) {
            if (name in loaded) continue
            val key = keyOrNull(name) ?: continue
            val f = file(name)
            val sealed = if (disk.exists(f)) {
                catching {
                    val o = JSONObject(String(SealedFile(disk, f, aad(name)).read(key)))
                    Loaded(parse(o.getJSONArray("tabs")), o.optLong("selected").takeIf { it != 0L }?.let(::TabId))
                }.onFailure { e ->
                    disk.renameDurably(f, File(f.path + ".bad"))
                    warn("tabs of $name unreadable, kept as ${f.name}.bad", e)
                }.getOrNull()
            } else null
            val placed = if (sealed != null) {
                selected = selected ?: sealed.selected
                resumeOld(name, sealed.tabs)
                sealed.tabs
            } else {
                val moved = takeOld(name, key)
                if (oldSelected != null && moved.any { it.tab.id == oldSelected }) selected = selected ?: oldSelected
                moved
            }
            out += placed
            writes.remember(name, placed.mapTo(HashSet()) { it.tab.id })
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
            finishOld(all, mine)
        }
        return mine
    }

    private fun resumeOld(name: String, restored: List<Placed>) {
        val all = old ?: readOld().also { old = it }
        val mine = all.filter { HistoryStore.nameOf(it.tab.category) == name }
        if (mine.isEmpty()) return
        val byId = restored.associateBy { it.tab.id }
        if (mine.any { p -> byId[p.tab.id]?.let { json(it.tab, it.pos).toString() } != json(p.tab, p.pos).toString() }) {
            warn("conflicting tab migration for $name", null)
            return
        }
        // A killed process may have renamed the sealed list without syncing the directory.
        disk.syncFolder(dir)
        finishOld(all, mine)
    }

    private fun finishOld(all: List<Placed>, mine: List<Placed>) {
        val remaining = all - mine.toSet()
        if (remaining.isEmpty()) {
            disk.deleteTree(oldThumbs)
            disk.deleteDurably(oldFile)
        } else {
            mine.forEach { disk.deleteDurably(File(oldThumbs, "${it.tab.id}.jpg")) }
            val arr = JSONArray()
            remaining.forEach { arr.put(json(it.tab, it.pos)) }
            disk.replace(oldFile, JSONObject().put("tabs", arr).put("selected", oldSelected?.value ?: 0L).toString().toByteArray())
        }
        old = remaining
    }

    private fun readOld(): List<Placed> {
        disk.deleteDurably(pendingOldFile)
        if (!disk.exists(oldFile)) {
            if (!disk.exists(badOldFile) && disk.exists(oldThumbs)) {
                disk.syncFolder(filesDir)
                disk.deleteTree(oldThumbs)
            }
            return emptyList()
        }
        return catching {
            val root = JSONObject(String(disk.readAll(oldFile)))
            oldSelected = root.optLong("selected").takeIf { it != 0L }?.let(::TabId)
            parse(root.getJSONArray("tabs"))
        }.onFailure { e ->
            disk.renameDurably(oldFile, badOldFile)
            warn("tabs.json unreadable, kept as tabs.json.bad, starting fresh", e)
        }.onSuccess { tabs ->
            if (tabs.isEmpty()) finishOld(tabs, emptyList()) else {
                val names = tabs.map { "${it.tab.id}.jpg" }.toSet()
                val orphaned = disk.list(oldThumbs).filter { it.extension == "jpg" && it.name !in names }
                if (orphaned.isNotEmpty()) disk.syncFolder(filesDir)
                orphaned.forEach(disk::deleteDurably)
            }
        }.getOrDefault(emptyList())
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
        restoredFrom = o.optLong("restoredFrom").takeIf { o.has("restoredFrom") }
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
        t.restoredFrom?.let { put("restoredFrom", it) }
    }

    private fun writeNow(name: String, key: CoreKey, tabs: List<Tab>, pos: List<Int>, selected: TabId?) {
        val arr = JSONArray()
        tabs.forEachIndexed { i, t -> arr.put(json(t, pos[i])) }
        val o = JSONObject().put("tabs", arr).put("selected", selected?.takeIf { s -> tabs.any { it.id == s } }?.value ?: 0L)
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

    fun save(tabs: List<Tab>, selected: Tab?, last: Keep = Keep.None, lockedCategory: CategoryId? = null,
             required: Set<String> = emptySet()): Deferred<Boolean> {
        val byName = LinkedHashMap<String, MutableList<Pair<Int, Tab>>>()
        tabs.forEachIndexed { i, t -> if (!t.incognito) byName.getOrPut(HistoryStore.nameOf(t.category)) { ArrayList() } += i to t }
        for (name in byName.keys + required) if (name !in loaded && !disk.exists(file(name)) && !hasOld(name) && keyOrNull(name) != null) loaded += name
        val jobs = loaded.map { name ->
            val mine = byName[name].orEmpty()
            TabWrites.Snapshot(name, mine.mapTo(HashSet()) { it.second.id }, mine.map { (pos, t) -> json(t, pos) })
        }
        val destinations = byName.flatMap { (name, members) -> members.map { it.second.id to name } }.toMap()
        val sel = selected?.takeIf { !it.incognito }?.id
        val lastJson = when (last) {
            is Keep.This -> if (last.tab.incognito) null else json(last.tab, tabs.indexOf(last.tab))
            else -> null
        }
        return scope.async {
            val saved = writes.save(jobs, destinations, sel, required) { snapshot ->
                dropStrayThumbs(snapshot.name, snapshot.ids.mapTo(HashSet()) { it.toString() })
            }
            val lastSaved = last == Keep.Same || writeLast(lastJson)
            val categorySaved = writeDeviceFile(lastCategoryFile, lockedCategory?.value?.encodeToByteArray())
            (saved && lastSaved && categorySaved).also { if (!it && required.isEmpty()) onSaveFailure() }
        }
    }

    private fun dropStrayThumbs(name: String, ids: Set<String>) {
        val d = thumbDir(name)
        if (!disk.exists(d)) return
        for (f in disk.list(d)) if (f.name.removeSuffix(".thumb") !in ids) disk.deleteDurably(f)
    }

    private fun writeLast(o: JSONObject?) = writeDeviceFile(lastFile, o?.toString()?.encodeToByteArray())

    private fun writeDeviceFile(file: File, bytes: ByteArray?): Boolean {
        val d = device
        return catching {
            if (bytes == null || d == null) {
                if (disk.exists(file)) disk.deleteDurably(file)
            } else {
                disk.mkdirs(dir)
                disk.replace(file, d.seal(bytes))
            }
        }.onFailure { warn("${file.name} not written", it) }.isSuccess
    }
    fun loadLastCategory(): CategoryId? {
        val d = device ?: return null
        if (!disk.exists(lastCategoryFile)) return null
        return catching { CategoryId.parse(d.open(disk.readAll(lastCategoryFile)).decodeToString()) }
            .onFailure { warn("last category unreadable", it) }.getOrNull()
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

    internal suspend fun loadThumb(category: CategoryId?, id: TabId): Bitmap? = withContext(io) {
        val bytes = readThumb(HistoryStore.nameOf(category), id)
        bytes?.let { decodedOrNull { BitmapFactory.decodeByteArray(it, 0, it.size) } }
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
            writes.read {
                if (disk.exists(dir)) disk.list(dir).filter { it.name.startsWith("$name.") }.forEach { disk.deleteDurably(it) }
                disk.deleteTree(thumbDir(name))
                writes.forget(name)
            }
        }
    }

    // Every file of a category read, sealed with another cipher than the current one, sealed again.
    fun recrypt() {
        val names = loaded.toList()
        val target = cipher()
        runBlocking(io) {
            writes.read {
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
    }
    suspend fun awaitWrites() = withContext(io) {}
    fun flush() = runBlocking { awaitWrites() }
}
