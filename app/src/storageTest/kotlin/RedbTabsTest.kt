package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
import dev.antite.keys.CoreKey
import dev.antite.keys.KeyRing
import dev.antite.keys.RealDisk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RedbTabsTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = File(folder.root, "tabs")
    private val disk by lazy { RealDisk(folder.root) }
    private val names = listOf("-", "work")
    private val warnings = ArrayList<String>()
    private var locked = false

    private fun store(key: CoreKey, redb: Boolean = true) = TabStore(disk, folder.root, {
        if (locked && it == "work") throw KeyRing.LockedException()
        key
    }, { Cipher256.XCHACHA }, redb = redb, warn = { m, _ -> warnings.add(m) })

    @Test
    fun migrationAndMoving() = runBlocking {
        CoreKey.random().use { key ->
            val home = Tab(TabId(10), false).apply { url = "https://example.com/visible" }
            val work = Tab(TabId(11), false).apply {
                category = CategoryId("work")
                url = "https://example.com/private"
                state = "synthetic-secret"
            }
            val old = store(key, false)
            old.load(names)
            assertTrue(old.save(listOf(home, work), work).await())
            val source = File(dir, "work.tabs")
            val original = source.readBytes()
            locked = true
            val tabs = store(key)
            assertEquals(home.id, tabs.load(names).tabs.single().tab.id)
            assertArrayEquals(original, source.readBytes())
            assertFalse(File(dir, "-.tabs").exists())
            locked = false
            val restored = tabs.load(names)
            assertEquals(work.id, restored.selected)
            assertEquals(work.state, restored.tabs.single().tab.state)
            assertFalse(source.exists())
            val boxes = TabBoxes(disk, dir)
            assertArrayEquals(original, boxes.export()["work"])
            source.writeBytes(original)
            assertEquals(2, store(key).load(names).tabs.size)
            assertFalse(source.exists())
            work.category = null
            assertTrue(tabs.save(listOf(home, work, Tab(TabId(12), true)), work).await())
            val next = store(key)
            assertEquals(listOf(home.id, work.id), next.load(names).tabs.map { it.tab.id })
            assertTrue(next.recrypt(names))
            assertTrue(warnings.toString(), warnings.isEmpty())
            val bytes = File(dir, TabBoxes.FILE).readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(bytes.contains("example.com"))
            assertFalse(bytes.contains("synthetic-secret"))
        }
    }

    @Test
    fun removalPublishesPinsAndTabsTogether() = runBlocking {
        CoreKey.random().use { key ->
            val pins = NtpStore(CategoryFiles(disk, folder.root, { key }, { Cipher256.XCHACHA }))
            pins.add("work", "https://example.com/", "Keep")
            val tab = Tab(TabId(10), false).apply { category = CategoryId("work") }
            val tabs = store(key)
            tabs.load(names)
            assertTrue(tabs.save(listOf(tab), tab).await())
            suspend fun remove(allowed: Boolean) = tabs.save(listOf(tab), tab, required = names.toSet(),
                removal = TabStore.Removal("work", pins) { allowed }).await()
            assertFalse(remove(false))
            assertEquals("work", store(key).load(names).tabs.single().tab.category?.value)
            assertEquals("Keep", pins.pins(listOf("work")).single().title)
            assertTrue(remove(true))
            tabs.forget("work")
            tabs.awaitWrites()
            assertNull(store(key).load(names).tabs.single().tab.category)
            assertEquals("Keep", pins.pins(listOf("-")).single().title)
            assertNull(TabBoxes(disk, dir).read("work"))
        }
    }

    @Test
    fun measureSnapshotRoundTrips() = runBlocking {
        CoreKey.random().use { key ->
            val tabs = List(32) { index -> Tab(TabId(index + 1L), false).apply {
                url = "https://example.com/$index"
                if (index % 2 == 1) category = CategoryId("work")
            } }
            for (redb in listOf(false, true)) {
                val writer = store(key, redb)
                writer.load(names)
                val samples = LongArray(12)
                for (i in -3 until samples.size) {
                    val start = System.nanoTime()
                    assertTrue(writer.save(tabs, tabs.first()).await())
                    assertEquals(32, store(key, redb).load(names).tabs.size)
                    if (i >= 0) samples[i] = System.nanoTime() - start
                }
                samples.sort()
                println("Tab snapshot redb=$redb median us=${(samples[5] + samples[6]) / 2000}")
            }
        }
    }

    @Test
    fun conflictLeavesBothVersionsIntact() {
        CoreKey.random().use { key ->
            val json = """{"tabs":[{"id":7}]}""".encodeToByteArray()
            fun seal() = Ciphers.box(Cipher256.AES, key, json, "tabs/-".encodeToByteArray())
            val box = seal()
            val old = seal()
            val boxes = TabBoxes(disk, dir)
            boxes.write(mapOf("-" to SealedTabs.fromBox(box)))
            val legacy = File(dir, "-.tabs")
            legacy.writeBytes(old)
            val store = store(key)
            assertTrue(store.load(names).tabs.isEmpty())
            assertFalse(store.isLoaded("-"))
            assertArrayEquals(old, legacy.readBytes())
            assertArrayEquals(box, boxes.read("-"))
            assertThrows(IOException::class.java) { boxes.export() }
        }
    }

    @Test
    fun committedMoveAndUnreadableDatabase() {
        CoreKey.random().use { key ->
            dir.mkdirs()
            fun stage(name: String, rows: String) {
                val json = """{"tabs":$rows}""".encodeToByteArray()
                File(dir, "$name.tabs.next").writeBytes(Ciphers.box(Cipher256.AES, key, json, "tabs/$name".encodeToByteArray()))
            }
            stage("-", "[]")
            stage("work", """[{"id":13,"category":"work"}]""")
            File(dir, ".tabs-commit").writeBytes(byteArrayOf(2))
            assertEquals(TabId(13), store(key).load(names).tabs.single().tab.id)
            assertFalse(File(dir, ".tabs-commit").exists())
            assertEquals(names.toSet(), TabBoxes(disk, dir).export().keys)
            val database = File(dir, TabBoxes.FILE)
            assertTrue(database.renameTo(File(dir, "missing")))
            val broken = store(key)
            assertTrue(broken.load(names).tabs.isEmpty())
            assertFalse(broken.isLoaded("work"))
            val newTab = Tab(TabId(21), false)
            assertFalse(runBlocking { broken.save(listOf(newTab), newTab).await() })
            assertFalse(database.exists())
            assertTrue(warnings.isNotEmpty())
            assertThrows(IOException::class.java) { TabBoxes(disk, dir).export() }
        }
    }
}
