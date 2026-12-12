package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.SealedFile
import dev.antite.keys.deleteDurably
import dev.antite.keys.renameDurably
import dev.antite.keys.replace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal class TabWrites(
    private val disk: Disk,
    private val dir: File,
    private val keyOrNull: (String) -> CoreKey?,
    private val cipher: () -> Cipher256,
    private val warn: (String, Throwable?) -> Unit,
) {
    class Snapshot(val name: String, val ids: Set<TabId>, val rows: List<JSONObject>)

    private val stored = HashMap<String, Set<TabId>>()
    private var prepared: List<Snapshot>? = null
    private var recovered = false

    @Synchronized
    fun <T> read(block: () -> T): T? {
        try {
            recover()
        } catch (e: IOException) {
            warn("interrupted tab save could not be recovered", e)
            return null
        }
        return block()
    }

    fun remember(name: String, ids: Set<TabId>) {
        stored[name] = ids
    }

    fun forget(name: String) {
        stored.remove(name)
    }

    @Synchronized
    fun save(snapshots: List<Snapshot>, destinations: Map<TabId, String>, selected: TabId?, required: Set<String> = emptySet(), cleanup: (Snapshot) -> Unit): Boolean {
        try {
            recover()
            val keys = snapshots.mapNotNull { snapshot -> keyOrNull(snapshot.name)?.let { snapshot.name to it } }.toMap()
            if (!keys.keys.containsAll(required)) throw IOException("tab category unavailable during save")
            val moves = stored.flatMap { (source, ids) -> ids.mapNotNull { id ->
                destinations[id]?.takeIf { it != source }?.let { source to it }
            } }
            if (moves.isEmpty()) {
                var saved = true
                for (snapshot in snapshots) {
                    val key = keys[snapshot.name] ?: continue
                    try {
                        write(snapshot, key, selected, file(snapshot.name))
                        remember(snapshot.name, snapshot.ids)
                        cleanup(snapshot)
                    } catch (e: IOException) {
                        warn("tabs of ${snapshot.name} not written", e)
                        saved = false
                    }
                }
                return saved
            }
            if (moves.any { (source, target) -> source !in keys || target !in keys }) throw IOException("tab category key unavailable during move")
            val writable = snapshots.filter { it.name in keys }
            prepared = writable
            for (snapshot in writable) write(snapshot, keys.getValue(snapshot.name), selected, staged(snapshot.name))
            disk.replace(File(dir, COMMIT), byteArrayOf(1))
            recover()
            writable.forEach(cleanup)
            return true
        } catch (e: IOException) {
            warn("tab changes could not be saved", e)
            return false
        }
    }

    private fun write(snapshot: Snapshot, key: CoreKey, selected: TabId?, path: File) {
        val arr = JSONArray(snapshot.rows)
        val json = JSONObject().put("tabs", arr).put("selected", selected?.takeIf { it in snapshot.ids }?.value ?: 0L)
        disk.mkdirs(dir)
        SealedFile(disk, path, "tabs/${snapshot.name}".toByteArray()).write(key, cipher(), json.toString().toByteArray())
    }

    private fun recover() {
        if (recovered && prepared == null) return
        val commit = disk.exists(File(dir, COMMIT))
        if (commit) prepared?.forEach { remember(it.name, it.ids) }
        recoverFiles(disk, dir, commit)
        prepared = null
        recovered = true
    }

    companion object {
        private const val COMMIT = ".tabs-commit"
        private const val STAGED = ".tabs.next"

        fun recoverFiles(disk: Disk, dir: File, commit: Boolean = disk.exists(File(dir, COMMIT))) {
            if (!disk.exists(dir)) return
            for (path in disk.list(dir)) {
                when {
                    path.name.endsWith("$STAGED.tmp") -> disk.deleteDurably(path)
                    path.name.endsWith(STAGED) -> {
                        if (commit) disk.renameDurably(path, File(dir, path.name.removeSuffix(STAGED) + ".tabs"))
                        else disk.deleteDurably(path)
                    }
                }
            }
            if (commit) disk.deleteDurably(File(dir, COMMIT))
            disk.deleteDurably(File(dir, "$COMMIT.tmp"))
        }
    }

    private fun file(name: String) = File(dir, "$name.tabs")
    private fun staged(name: String) = File(dir, name + STAGED)
}
