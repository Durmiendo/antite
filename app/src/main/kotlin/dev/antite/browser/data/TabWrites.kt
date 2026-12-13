package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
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

    private val unsaved = HashMap<String, ByteArray>()

    @Synchronized
    fun pending() = unsaved.isNotEmpty()

    @Synchronized
    fun retain(snapshots: List<Snapshot>, selected: TabId?) {
        for (snapshot in if (released.isEmpty()) snapshots else redirect(snapshots, released)) {
            val key = keyOrNull(snapshot.name) ?: continue
            unsaved[snapshot.name] = Ciphers.box(cipher(), key, encode(snapshot, selected), aad(snapshot.name))
        }
    }

    fun retained(name: String, key: CoreKey) = unsaved[name]?.let { Ciphers.unbox(key, it, aad(name)) }

    private val released = HashSet<String>()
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
        released.remove(name)
        stored.remove(name)
        unsaved.remove(name)
    }

    @Synchronized
    fun save(
        jobs: List<Snapshot>, targets: Map<TabId, String>, selected: TabId?, required: Set<String> = emptySet(),
        removal: TabStore.Removal? = null, cleanup: (Snapshot) -> Unit,
    ): Boolean {
        try {
            recover()
            val moving = if (removal == null) released else released + removal.name
            val snapshots = if (moving.isEmpty()) jobs else redirect(jobs, moving)
            val destinations = if (moving.isEmpty()) targets else targets.mapValues { (_, n) -> if (n in moving) HistoryStore.NONE else n }
            val keys = snapshots.mapNotNull { snapshot -> keyOrNull(snapshot.name)?.let { snapshot.name to it } }.toMap()
            if (!keys.keys.containsAll(required)) throw IOException("tab category unavailable during save")
            val moves = stored.flatMap { (source, ids) -> ids.mapNotNull { id ->
                destinations[id]?.takeIf { it != source }?.let { source to it }
            } }
            if (moves.isEmpty() && removal == null) {
                var saved = true
                for (snapshot in snapshots) {
                    val key = keys[snapshot.name] ?: continue
                    try {
                        write(snapshot, key, selected, file(snapshot.name))
                        unsaved.remove(snapshot.name)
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
            fun publish(pins: Map<String, JSONObject>) {
                for ((name, json) in pins) {
                    val file = SealedFile(disk, File(dir, name + PINS), "ntp/$name".toByteArray())
                    file.write(keys.getValue(name), cipher(), json.toString().toByteArray())
                }
                if (removal != null && !removal.allowed()) throw IOException("category locked during removal")
                disk.replace(File(dir, COMMIT), byteArrayOf(1))
                if (removal != null) released += removal.name
                recover()
            }
            if (removal == null) publish(emptyMap()) else {
                removal.pins.release(removal.name, ::publish)
            }
            writable.forEach { snapshot ->
                try {
                    cleanup(snapshot)
                } catch (e: IOException) {
                    if (removal == null) throw e
                    warn("obsolete thumbnails not removed", e)
                }
            }
            return true
        } catch (e: IOException) {
            warn("tab changes could not be saved", e)
            return false
        }
    }

    // A save already queued when the removal commits still contains the original category.
    private fun redirect(jobs: List<Snapshot>, names: Set<String>): List<Snapshot> {
        val sources = jobs.filter { it.name in names && it.rows.isNotEmpty() }
        if (sources.isEmpty()) return jobs
        if (jobs.none { it.name == HistoryStore.NONE }) throw IOException("default tabs unavailable")
        val moved = sources.flatMap { it.rows }.map { JSONObject(it.toString()).apply { remove("category") } }
        return jobs.map { job ->
            when (job.name) {
                in names -> Snapshot(job.name, emptySet(), emptyList())
                HistoryStore.NONE -> Snapshot(job.name, job.ids + sources.flatMap { it.ids }, job.rows + moved)
                else -> job
            }
        }
    }

    private fun aad(name: String) = "tabs/$name".toByteArray()

    private fun encode(snapshot: Snapshot, selected: TabId?): ByteArray {
        val arr = JSONArray(snapshot.rows)
        val json = JSONObject().put("tabs", arr).put("selected", selected?.takeIf { it in snapshot.ids }?.value ?: 0L)
        return json.toString().toByteArray()
    }

    private fun write(snapshot: Snapshot, key: CoreKey, selected: TabId?, path: File) {
        disk.mkdirs(dir)
        SealedFile(disk, path, aad(snapshot.name)).write(key, cipher(), encode(snapshot, selected))
    }

    private fun recover() {
        if (recovered && prepared == null) return
        val commit = disk.exists(File(dir, COMMIT))
        if (commit) prepared?.forEach {
            unsaved.remove(it.name)
            remember(it.name, it.ids)
        }
        recoverFiles(disk, dir, commit)
        prepared = null
        recovered = true
    }

    companion object {
        private const val COMMIT = ".tabs-commit"
        private const val STAGED = ".tabs.next"
        private const val PINS = ".ntp.next"

        fun pendingPins(disk: Disk, dir: File, name: String) =
            disk.exists(File(dir, name + PINS)) && disk.exists(File(dir, COMMIT))

        fun recoverFiles(disk: Disk, dir: File, commit: Boolean = disk.exists(File(dir, COMMIT))) {
            if (!disk.exists(dir)) return
            for (path in disk.list(dir)) {
                when {
                    path.name.endsWith("$STAGED.tmp") || path.name.endsWith("$PINS.tmp") -> disk.deleteDurably(path)
                    path.name.endsWith(STAGED) || path.name.endsWith(PINS) -> {
                        if (commit) disk.renameDurably(path, File(dir, path.name.removeSuffix(".next")))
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
