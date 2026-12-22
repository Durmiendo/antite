package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
import dev.antite.keys.CoreKey
import dev.antite.keys.Disk
import dev.antite.keys.SealedFile
import dev.antite.keys.deleteDurably
import dev.antite.keys.renameDurably
import dev.antite.keys.readAll
import dev.antite.keys.replace
import dev.antite.operations.Stages
import dev.antite.operations.saveTabs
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
    private val boxes: TabBoxes? = null,
    private val stages: () -> Stages = { Stages() },
) {
    class Snapshot(val name: String, val ids: Set<TabId>, val rows: List<JSONObject>)

    private val unsaved = HashMap<String, ByteArray>()

    @Synchronized
    fun pending() = unsaved.isNotEmpty()

    @Synchronized
    fun retain(snapshots: List<Snapshot>, selected: TabId?) {
        for (snapshot in if (released.isEmpty()) snapshots else redirect(snapshots, released)) {
            val key = keyOrNull(snapshot.name) ?: continue
            unsaved[snapshot.name] = seal(snapshot, key, selected)
        }
    }

    fun retained(name: String, key: CoreKey) = unsaved[name]?.let { Ciphers.unbox(key, it, aad(name)) }

    private val released = HashSet<String>()
    private val stored = HashMap<String, Set<TabId>>()
    private var prepared: List<Snapshot>? = null
    private var recovered = false

    @Synchronized
    fun <T> read(block: () -> T): T? {
        val plan = stages()
        try {
            plan.step("RecoverTabs") { recover() }
        } catch (e: IOException) {
            warn("interrupted tab save could not be recovered", e)
            return null
        }
        return plan.step("ReadTabs", block)
    }

    fun remember(name: String, ids: Set<TabId>) {
        stored[name] = ids
    }

    fun absent(name: String): Boolean = try {
        boxes?.read(name) == null
    } catch (e: IOException) {
        warn("cannot check tab database", e)
        false
    }

    fun publishBox(name: String, box: ByteArray) {
        disk.mkdirs(dir)
        if (boxes == null) disk.replace(file(name), box)
        else boxes.write(mapOf(name to SealedTabs.fromBox(box)))
    }

    fun forget(name: String) {
        boxes?.remove(name)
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
            val plan = stages()
            plan.step("RecoverTabs") { recover() }
            val moving = if (removal == null) released else released + removal.name
            val snapshots = if (moving.isEmpty()) jobs else redirect(jobs, moving)
            val destinations = if (moving.isEmpty()) targets else targets.mapValues { (_, n) -> if (n in moving) HistoryStore.NONE else n }
            val keys = snapshots.mapNotNull { snapshot -> keyOrNull(snapshot.name)?.let { snapshot.name to it } }.toMap()
            if (!keys.keys.containsAll(required)) throw IOException("tab category unavailable during save")
            val moves = stored.flatMap { (source, ids) -> ids.mapNotNull { id ->
                destinations[id]?.takeIf { it != source }?.let { source to it }
            } }
            if (boxes != null && destinations.values.any { it !in keys }) {
                throw IOException("tab destination unavailable")
            }
            if (moves.any { (source, target) -> source !in keys || target !in keys }) {
                throw IOException("tab category key unavailable during move")
            }
            if (boxes != null && removal == null) {
                val writable = snapshots.filter { it.name in keys }
                saveTabs(plan,
                    prepare = { writable },
                    stage = { rows -> rows.associate { row ->
                        row.name to SealedTabs.fromBox(seal(row, keys.getValue(row.name), selected))
                    } },
                    publish = { batch ->
                        boxes.write(batch)
                        for (row in writable) {
                            unsaved.remove(row.name)
                            remember(row.name, row.ids)
                        }
                        writable
                    },
                    cleanup = { it.forEach(cleanup) },
                )
                return true
            }
            if (moves.isEmpty() && removal == null) {
                var saved = true
                for (snapshot in snapshots) {
                    val key = keys[snapshot.name] ?: continue
                    try {
                        saveTabs(plan,
                            prepare = { snapshot },
                            stage = { seal(it, key, selected) },
                            publish = { boxed ->
                                publishBox(snapshot.name, boxed)
                                unsaved.remove(snapshot.name)
                                remember(snapshot.name, snapshot.ids)
                                snapshot
                            },
                            cleanup = cleanup,
                        )
                    } catch (e: IOException) {
                        warn("tabs of ${snapshot.name} not written", e)
                        saved = false
                    }
                }
                return saved
            }
            fun publish(pins: Map<String, JSONObject>) {
                for ((name, json) in pins) {
                    val file = SealedFile(disk, File(dir, name + PINS), "ntp/$name".toByteArray())
                    file.write(keys.getValue(name), cipher(), json.toString().toByteArray())
                }
                if (removal != null && !removal.allowed()) throw IOException("category locked during removal")
                disk.replace(File(dir, COMMIT), byteArrayOf(if (boxes == null) 1 else 2))
                if (removal != null) released += removal.name
                recover()
            }
            saveTabs(plan,
                prepare = { snapshots.filter { it.name in keys } },
                stage = { writable ->
                    prepared = writable
                    for (snapshot in writable) write(snapshot, keys.getValue(snapshot.name), selected, staged(snapshot.name))
                    writable
                },
                publish = { writable ->
                    if (removal == null) publish(emptyMap()) else removal.pins.release(removal.name, ::publish)
                    writable
                },
                cleanup = { writable ->
                    for (snapshot in writable) {
                        try {
                            cleanup(snapshot)
                        } catch (e: IOException) {
                            if (removal == null) throw e
                            warn("obsolete thumbnails not removed", e)
                        }
                    }
                },
            )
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

    private fun seal(snapshot: Snapshot, key: CoreKey, selected: TabId?): ByteArray {
        val plain = encode(snapshot, selected)
        return try {
            Ciphers.box(cipher(), key, plain, aad(snapshot.name))
        } finally {
            plain.fill(0)
        }
    }

    private fun write(snapshot: Snapshot, key: CoreKey, selected: TabId?, path: File) {
        disk.mkdirs(dir)
        disk.replace(path, seal(snapshot, key, selected))
    }

    private fun recover() {
        if (recovered && prepared == null) return
        val commit = disk.exists(File(dir, COMMIT))
        recoverFiles(disk, dir, commit, boxes)
        if (commit) prepared?.forEach {
            unsaved.remove(it.name)
            remember(it.name, it.ids)
        }
        prepared = null
        recovered = true
    }

    companion object {
        private const val COMMIT = ".tabs-commit"
        private const val STAGED = ".tabs.next"
        private const val PINS = ".ntp.next"

        fun pendingPins(disk: Disk, dir: File, name: String) =
            disk.exists(File(dir, name + PINS)) && disk.exists(File(dir, COMMIT))

        fun recoverFiles(disk: Disk, dir: File, commit: Boolean = disk.exists(File(dir, COMMIT)), boxes: TabBoxes? = null) {
            if (!disk.exists(dir)) return
            val files = disk.list(dir)
            val staged = files.filter { it.name.endsWith(STAGED) }
            val inDatabase = commit && when (disk.readAll(File(dir, COMMIT)).singleOrNull()?.toInt()) {
                1 -> false
                2 -> boxes != null
                else -> throw IOException("invalid tab commit marker")
            }
            if (inDatabase) {
                val batch = staged.associate {
                    val name = it.name.removeSuffix(STAGED)
                    val value = disk.readAll(it)
                    if (CategoryId.parse(name) == null || value.size < 41) throw IOException("invalid staged snapshot")
                    name to SealedTabs.fromBox(value)
                }
                checkNotNull(boxes).write(batch)
            }
            for (path in files) {
                when {
                    path.name.endsWith("$STAGED.tmp") || path.name.endsWith("$PINS.tmp") -> disk.deleteDurably(path)
                    inDatabase && path.name.endsWith(STAGED) -> disk.deleteDurably(path)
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
