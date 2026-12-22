package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.CrashDisk
import dev.antite.keys.Crashes
import dev.antite.operations.Boundary
import dev.antite.operations.Stages
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class TabMoveCrashTest {
    private val root = File("/app/files")
    private val dir = File(root, "tabs")
    private val names = listOf("-", "work")
    private val id = TabId(1)
    private val other = TabId(2)

    private fun snapshot(name: String, tab: TabId): TabWrites.Snapshot {
        val row = JSONObject().put("id", tab.value).put("url", "https://example.com/")
        if (name != "-") row.put("category", name)
        return TabWrites.Snapshot(name, setOf(tab), listOf(row))
    }

    private fun writer(disk: CrashDisk, key: CoreKey) = TabWrites(disk, dir, { key }, { Cipher256.XCHACHA }, { _, _ -> })

    @Test
    fun categoryReleasePublishesPinsAndTabsTogether() = CoreKey.random().use { key ->
        fun pins(disk: CrashDisk) = NtpStore(CategoryFiles(disk, root, { key }, { Cipher256.XCHACHA }))
        Crashes.everywhere(
            setup = { disk ->
                pins(disk).add("work", "https://example.com/", "Keep")
                assertTrue(writer(disk, key).save(listOf(snapshot("work", id)), mapOf(id to "work"), id) {})
            },
            action = { disk, _ ->
                val writer = writer(disk, key)
                writer.remember("work", setOf(id))
                val jobs = listOf(snapshot("work", id), TabWrites.Snapshot("-", emptySet(), emptyList()))
                assertTrue(writer.save(jobs, mapOf(id to "work"), id, names.toSet(), TabStore.Removal("work", pins(disk)) { true }) {})
            },
            check = { disk, _, finished, where ->
                val loaded = TabStore(disk, root, { key }, { Cipher256.XCHACHA }, warn = { m, e -> throw AssertionError(m, e) }).load(names)
                val category = HistoryStore.nameOf(loaded.tabs.single().tab.category)
                assertEquals(where, listOf("Keep"), pins(disk).pins(listOf(category)).map { it.title })
                assertEquals(where, 1, pins(disk).pins(names).size)
                if (finished) assertEquals(where, "-", category)
            },
        )
    }

    @Test
    fun failedPinWriteAndLockDuringRemovalKeepBothDocumentsInTheirCategory() = CoreKey.random().use { key ->
        val disk = CrashDisk()
        val files = CategoryFiles(disk, root, { key }, { Cipher256.XCHACHA })
        val pins = NtpStore(files)
        pins.add("work", "https://example.com/", "Keep")
        val writer = writer(disk, key)
        val jobs = listOf(snapshot("work", id), TabWrites.Snapshot("-", emptySet(), emptyList()))
        val targets = mapOf(id to "work")
        assertTrue(writer.save(jobs, targets, id) {})
        val blocker = File(dir, "-.ntp.next.tmp")
        disk.mkdirs(blocker)
        assertFalse(writer.save(jobs, targets, id, names.toSet(), TabStore.Removal("work", pins) { true }) {})
        disk.delete(blocker)
        assertFalse(writer.save(jobs, targets, id, names.toSet(), TabStore.Removal("work", pins) { false }) {})
        val loaded = TabStore(disk, root, { key }, { Cipher256.XCHACHA }).load(names)
        assertEquals(CategoryId("work"), loaded.tabs.single().tab.category)
        assertTrue(pins.pins(listOf("-")).isEmpty())
        assertEquals("Keep", pins.pins(listOf("work")).single().title)
    }

    @Test
    fun ordinaryWriteReportsFailureAndKeepsThePreviousSnapshot() = CoreKey.random().use { key ->
        val disk = CrashDisk()
        val writer = writer(disk, key)
        assertTrue(writer.save(listOf(snapshot("-", id)), mapOf(id to "-"), id) {})
        disk.mkdirs(File(dir, "-.tabs.tmp"))
        assertFalse(writer.save(listOf(snapshot("-", other)), mapOf(other to "-"), other) {})
        val store = TabStore(disk, root, { key }, { Cipher256.XCHACHA }, warn = { m, e -> throw AssertionError(m, e) })
        assertEquals(id, store.load(listOf("-")).tabs.single().tab.id)
    }

    @Test
    fun exchangingTabsKeepsBothOrNeitherMoveAtEveryInterruption() = CoreKey.random().use { key ->
        val before = mapOf(id to "-", other to "work")
        val after = mapOf(id to "work", other to "-")
        Crashes.everywhere(
            setup = { disk ->
                assertTrue(writer(disk, key).save(listOf(snapshot("-", id), snapshot("work", other)), before, id) {})
            },
            action = { disk, _ ->
                writer(disk, key).apply {
                    remember("-", setOf(id))
                    remember("work", setOf(other))
                    save(listOf(snapshot("-", other), snapshot("work", id)), after, id) {}
                }
            },
            check = { disk, _, finished, where ->
                val loaded = TabStore(disk, root, { key }, { Cipher256.XCHACHA }, warn = { m, e -> throw AssertionError(m, e) }).load(names)
                assertEquals(where, 2, loaded.tabs.size)
                val categories = loaded.tabs.associate { it.tab.id to HistoryStore.nameOf(it.tab.category) }
                assertTrue(where, categories == after || !finished && categories == before)
                assertFalse(where, disk.exists(File(dir, ".tabs-commit")))
            },
        )
    }

    @Test
    fun aFailedDestinationWriteLeavesTheSourceAndCanBeRetried() = CoreKey.random().use { key ->
        val disk = CrashDisk()
        val before = mapOf(id to "-", other to "work")
        val after = mapOf(id to "work", other to "-")
        val writer = writer(disk, key)
        assertTrue(writer.save(listOf(snapshot("-", id), snapshot("work", other)), before, id) {})
        val blocked = File(dir, "work.tabs.next.tmp")
        disk.mkdirs(blocked)
        assertFalse(writer.save(listOf(snapshot("-", other), snapshot("work", id)), after, id) {})
        disk.delete(blocked)
        val source = TabStore(disk, root, { key }, { Cipher256.XCHACHA }, warn = { m, e -> throw AssertionError(m, e) }).load(names)
        assertEquals(before, source.tabs.associate { it.tab.id to HistoryStore.nameOf(it.tab.category) })
        assertTrue(writer.save(listOf(snapshot("-", other), snapshot("work", id)), after, id) {})
        val destination = TabStore(disk, root, { key }, { Cipher256.XCHACHA }, warn = { m, e -> throw AssertionError(m, e) }).load(names)
        assertEquals(after, destination.tabs.associate { it.tab.id to HistoryStore.nameOf(it.tab.category) })
    }

    @Test
    fun interruptedPlanReopensAtPublicationBoundary() = CoreKey.random().use { key ->
        for (move in listOf(false, true)) {
            val trace = mutableListOf<Pair<String, Boundary>>()
            fun run(cut: Int): TabId {
                val disk = CrashDisk()
                val initial = listOf(snapshot("-", id), snapshot("work", other))
                val before = mapOf(id to "-", other to "work")
                assertTrue(writer(disk, key).save(initial, before, id) {})
                var index = 0
                val writer = TabWrites(disk, dir, { key }, { Cipher256.XCHACHA }, { _, _ -> }) {
                    Stages(probe = { path, edge ->
                        if (cut < 0) trace.add(path.last() to edge)
                        if (index++ == cut) throw IOException("cut")
                    })
                }
                writer.remember("-", setOf(id))
                writer.remember("work", setOf(other))
                val result = if (move) {
                    writer.save(listOf(snapshot("-", other), snapshot("work", id)), mapOf(id to "work", other to "-"), id) {}
                } else {
                    writer.save(listOf(snapshot("-", TabId(3))), mapOf(TabId(3) to "-"), null) {}
                }
                assertEquals(cut < 0, result)
                val loaded = TabStore(disk, root, { key }, { Cipher256.XCHACHA }).load(names)
                assertEquals(2, loaded.tabs.size)
                assertEquals(2, loaded.tabs.map { it.tab.id }.distinct().size)
                assertFalse(disk.exists(File(dir, ".tabs-commit")))
                return loaded.tabs.single { it.tab.category == null }.tab.id
            }
            val replacement = if (move) other else TabId(3)
            assertEquals(replacement, run(-1))
            val commit = trace.indexOf("publish" to Boundary.After)
            assertTrue(commit > 0)
            for (cut in trace.indices) {
                assertEquals(trace[cut].toString(), if (cut < commit) id else replacement, run(cut))
            }
        }
    }
}
