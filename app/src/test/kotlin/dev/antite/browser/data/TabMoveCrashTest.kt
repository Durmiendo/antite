package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.CrashDisk
import dev.antite.keys.Crashes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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
}
