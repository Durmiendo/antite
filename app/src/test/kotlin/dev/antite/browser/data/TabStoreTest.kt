package dev.antite.browser.data

import dev.antite.keys.CategoryKeys
import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.CrashDisk
import dev.antite.keys.CrashDevice
import dev.antite.keys.Crashes
import dev.antite.keys.HistoryKeys
import dev.antite.keys.KeyRing
import dev.antite.keys.RealDisk
import dev.antite.keys.SealedFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TabStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val warnings = ArrayList<String>()
    private val domain = CoreKey.random()
    private val work = CategoryId("work")
    private val keys by lazy { CategoryKeys(RealDisk(tmp.root), File(tmp.root, "history/keys"), { op -> op(domain) }, cipher = { Cipher256.AES }) }
    // Names whose key cannot be had, as a locked category or a key ring waiting for its password.
    private val locked = HashSet<String>()

    private val device = object : TabStore.Device {
        override fun seal(plain: ByteArray) = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        override fun open(box: ByteArray) = seal(box)
    }

    private fun store() = TabStore(RealDisk(tmp.root), tmp.root, { n -> if (n in locked) throw KeyRing.LockedException() else keys.key(n) },
        { Cipher256.XCHACHA }, device) { m, _ -> warnings += m }

    private val all = listOf(HistoryStore.NONE, "work")

    private fun onDisk(): String = tmp.root.walkTopDown().filter { it.isFile }.joinToString("\n") { String(it.readBytes(), Charsets.ISO_8859_1) }

    @Test
    fun failedLockSaveRestoresLatestStateOnlyWithTheKey() = kotlinx.coroutines.runBlocking {
        val s = store()
        val t = Tab.create(false).apply { category = work; url = "https://example.com/old" }
        s.load(all)
        assertTrue(s.save(listOf(t), t).await())
        val blocked = File(tmp.root, "tabs/work.tabs.tmp")
        assertTrue(blocked.mkdir())
        t.url = "https://example.com/new"
        assertFalse(s.save(listOf(t), t, forLock = true).await())
        assertTrue(s.pending())
        s.unload()
        locked += "work"
        assertTrue(s.load(all).tabs.isEmpty())
        locked.clear()
        assertTrue(blocked.delete())
        val latest = s.load(all).tabs.single().tab
        assertEquals(t.url, latest.url)
        assertTrue(s.save(listOf(latest), latest).await())
        assertFalse(s.pending())
        assertEquals(t.url, store().load(all).tabs.single().tab.url)
    }

    @Test
    fun tabsComeBackAsTheyWereAndNothingIsInTheOpen() {
        val a = Tab.create(false).apply {
            url = "https://a.example/"; title = "A"; state = "{s}"; desktop = true; category = work; container = ContainerId("c1"); lastUsed = 5
        }
        val b = Tab.create(false).apply { url = "https://b.example/" }
        val secret = Tab.create(true).apply { url = "https://private.example/" }
        store().apply { save(listOf(a, secret, b), b); flush() }
        assertFalse(onDisk().contains("example"))
        val loaded = store().load(all)
        assertEquals(listOf(a.id, b.id), loaded.tabs.map { it.tab.id })
        assertEquals(listOf(0, 2), loaded.tabs.map { it.pos })
        assertEquals(b.id, loaded.selected)
        val back = loaded.tabs[0].tab
        assertEquals(listOf("https://a.example/", "A", "{s}", true, work, ContainerId("c1"), 5L),
            listOf(back.url, back.title, back.state, back.desktop, back.category, back.container, back.lastUsed))
    }

    @Test
    fun anIncognitoTabIsNeverTheSelectedOneOnDisk() {
        val n = Tab.create(false)
        val i = Tab.create(true)
        store().apply { save(listOf(n, i), i); flush() }
        assertNull(store().load(all).selected)
    }

    // A category whose key is not there is neither read nor written over: its tabs wait for the key.
    @Test
    fun aLockedCategoryIsLeftAsItIs() {
        val w = Tab.create(false).apply { url = "https://work.example/"; category = work }
        store().apply { load(all); save(listOf(w), w); flush() }
        locked += "work"
        val s = store()
        assertTrue(s.load(all).tabs.isEmpty())
        s.save(emptyList(), null)
        s.flush()
        locked.clear()
        assertEquals(listOf(w.id), s.load(all).tabs.map { it.tab.id })
    }

    @Test
    fun picturesAreSealedAndBoundToTheirTab() {
        val s = store()
        val t = Tab.create(false)
        s.writeThumb(HistoryStore.NONE, t.id, byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), s.readThumb(HistoryStore.NONE, t.id))
        val other = Tab.create(false)
        File(tmp.root, "tabs/-/${t.id}.thumb").copyTo(File(tmp.root, "tabs/-/${other.id}.thumb"))
        assertNull(s.readThumb(HistoryStore.NONE, other.id))
    }

    // The old file in the open moves category by category, with its pictures; it goes when the last tab has moved.
    @Test
    fun theOldFileMovesUnderTheKeysAndThenGoes() {
        File(tmp.root, "tabs.json").writeText("""{"tabs":[{"id":11,"url":"https://home.example/"},
            {"id":12,"url":"https://work.example/","category":"work"}],"selected":12}""")
        File(tmp.root, "thumbs").mkdirs()
        File(tmp.root, "thumbs/11.jpg").writeBytes(byteArrayOf(7))
        File(tmp.root, "thumbs/12.jpg").writeBytes(byteArrayOf(8))
        locked += "work"
        val s = store()
        assertEquals(listOf(TabId(11)), s.load(all).tabs.map { it.tab.id })
        s.dropOldThumbs(listOf("work"))
        assertArrayEquals(byteArrayOf(7), s.readThumb(HistoryStore.NONE, TabId(11)))
        assertFalse(File(tmp.root, "thumbs/11.jpg").exists())
        assertFalse(File(tmp.root, "thumbs/12.jpg").exists())
        assertTrue(File(tmp.root, "tabs.json").exists())
        locked.clear()
        val more = s.load(all)
        assertEquals(listOf(TabId(12)), more.tabs.map { it.tab.id })
        assertEquals(TabId(12), more.selected)
        assertFalse(File(tmp.root, "tabs.json").exists())
        assertFalse(onDisk().contains("example"))
    }

    @Test
    fun migrationRemovesThePlainFileAfterRestart() {
        val old = File(tmp.root, "tabs.json").apply {
            writeText("""{"tabs":[{"id":11,"url":"https://home.example/"},
                {"id":12,"url":"https://work.example/","category":"work"}]}""")
        }
        locked += "work"
        assertEquals(listOf(TabId(11)), store().load(all).tabs.map { it.tab.id })
        assertTrue(old.exists())
        keys.lock()
        locked.clear()

        assertEquals(listOf(TabId(11), TabId(12)), store().load(all).tabs.map { it.tab.id })
        assertFalse("Plain tabs.json remains after both categories were migrated", old.exists())
    }

    @Test
    fun migrationRecoversFromEveryCut() = CoreKey.random().use { key ->
        val root = File("/app/files")
        val legacy = File(root, "tabs.json")
        val homeThumb = byteArrayOf(21, 22)
        val workThumb = byteArrayOf(31, 32)
        fun open(disk: CrashDisk) = TabStore(disk, root, { key }, { Cipher256.XCHACHA }, warn = { _, _ -> })
        Crashes.everywhere(
            setup = { disk ->
                disk.write(legacy, """{"tabs":[{"id":11,"url":"https://home.example/"},
                    {"id":12,"url":"https://work.example/","category":"work"}],"selected":12}""".encodeToByteArray())
                disk.write(File(root, "thumbs/11.jpg"), homeThumb)
                disk.write(File(root, "thumbs/12.jpg"), workThumb)
            },
            action = { disk, _ -> open(disk).load(all) },
            check = { disk, _, _, where ->
                repeat(2) {
                    val store = open(disk)
                    val restored = store.load(all)
                    assertEquals(where, listOf(TabId(11), TabId(12)), restored.tabs.map { it.tab.id })
                    assertEquals(where, TabId(12), restored.selected)
                    assertArrayEquals(where, homeThumb, store.readThumb(HistoryStore.NONE, TabId(11)))
                    assertArrayEquals(where, workThumb, store.readThumb(work.value, TabId(12)))
                    assertFalse(where, disk.exists(legacy))
                    assertFalse(where, disk.exists(File(root, "tabs.json.tmp")))
                    assertFalse(where, disk.exists(File(root, "thumbs")))
                }
            },
        )
    }

    @Test
    fun aMigrationConflictKeepsBothCopiesAndOpensOtherCategories() {
        val old = File(tmp.root, "tabs.json").apply {
            writeText("""{"tabs":[{"id":11,"url":"https://old.example/"},
                {"id":12,"url":"https://work.example/","category":"work"}]}""")
        }
        val currentUrl = "https://current.example/"
        val disk = RealDisk(tmp.root)
        val encrypted = File(tmp.root, "tabs/-.tabs")
        SealedFile(disk, encrypted, "tabs/-".encodeToByteArray()).write(keys.key(HistoryStore.NONE),
            Cipher256.XCHACHA, """{"tabs":[{"id":11,"url":"$currentUrl"}]}""".encodeToByteArray())
        val before = encrypted.readBytes()
        val restored = store().load(all)

        assertEquals(listOf(currentUrl, "https://work.example/"), restored.tabs.map { it.tab.url })
        assertArrayEquals(before, encrypted.readBytes())
        assertTrue(old.readText().contains("https://old.example/"))
        assertTrue(warnings.any { it.contains("conflict") })
    }

    @Test
    fun anOrphanedPlainThumbnailGoesWhileAnotherCategoryIsLocked() {
        val old = File(tmp.root, "tabs.json").apply {
            writeText("""{"tabs":[{"id":12,"url":"https://work.example/","category":"work"}]}""")
        }
        val thumbs = File(tmp.root, "thumbs").apply { mkdirs() }
        val orphan = File(thumbs, "11.jpg").apply { writeBytes(byteArrayOf(21, 22)) }
        val pending = File(thumbs, "12.jpg").apply { writeBytes(byteArrayOf(31, 32)) }
        locked += work.value
        store().load(all)
        assertFalse(orphan.exists())
        assertTrue(pending.exists())
        assertTrue(old.exists())
    }

    @Test
    fun clearingProtectedHistoryAfterAnyCutKeepsOtherCategoryData() = CoreKey.random().use { key ->
        val root = File("/app/files")
        val keysDir = File(root, HistoryKeys.DIRECTORY)
        val historyDir = File(root, "history")
        val site = "https://work.example/"
        val otherSite = "https://home.example/"
        val picture = byteArrayOf(1, 2, 3)
        val id = TabId(12)
        fun history(disk: CrashDisk, device: CrashDevice) =
            HistoryStore(disk, historyDir, { key }, { Cipher256.XCHACHA }, HistoryKeys(disk, keysDir, device))
        fun tabs(disk: CrashDisk) = TabStore(disk, root, { key }, { Cipher256.XCHACHA }, warn = { _, _ -> })
        fun ntp(disk: CrashDisk) = NtpStore(CategoryFiles(disk, root, { key }, { Cipher256.XCHACHA }))
        Crashes.everywhere(
            setup = { disk ->
                val device = CrashDevice(disk)
                history(disk, device).apply {
                    visit(work, site, null)
                    visit(null, otherSite, null)
                    close()
                }
                val tab = Tab(id, false).apply { url = site; category = work }
                tabs(disk).apply {
                    save(listOf(tab), tab)
                    flush()
                    writeThumb(work.value, id, picture)
                }
                ntp(disk).add(work.value, site, "Work")
                device to device.keys.keys.first { it.startsWith("antite-history-work-") }
            },
            action = { disk, (device, _) -> history(disk, device).erase(listOf(work)) },
            check = { disk, (device, retired), finished, where ->
                history(disk, device).apply {
                    val remaining = list(listOf(work), null, 10).map { it.url }
                    assertTrue(where, remaining.isEmpty() || remaining == listOf(site))
                    if (finished) assertTrue(where, remaining.isEmpty())
                    assertEquals(where, remaining.isNotEmpty(), retired in device.keys)
                    assertEquals(where, listOf(otherSite), list(listOf(null), null, 10).map { it.url })
                    close()
                }
                tabs(disk).apply {
                    assertEquals(where, listOf(id), load(all).tabs.map { it.tab.id })
                    assertArrayEquals(where, picture, readThumb(work.value, id))
                }
                assertEquals(where, listOf(site), ntp(disk).pins(listOf(work.value)).map { it.url })
                device.keys.values.forEach(CoreKey::close)
            },
        )
    }

    @Test
    fun clearingHistoryPreservesTabsAndTheirPreviews() {
        val disk = RealDisk(tmp.root)
        val historyDir = File(tmp.root, "history")
        val history = HistoryStore(disk, historyDir, keys::key, { Cipher256.XCHACHA })
        val tab = Tab.create(false).apply { url = "https://work.example/"; category = work }
        val picture = byteArrayOf(1, 2, 3)
        store().apply {
            save(listOf(tab), tab)
            flush()
            writeThumb(work.value, tab.id, picture)
        }
        history.visit(work, tab.url, tab.title)
        assertEquals(1, history.list(listOf(work), null, 10).size)
        val log = File(historyDir, "work.log")
        val bad = File(historyDir, "work.log.bad")
        val pending = File(historyDir, "work.log.new")
        log.copyTo(bad)
        log.copyTo(pending)

        history.erase(listOf(work))

        assertFalse(log.exists())
        assertFalse(bad.exists())
        assertFalse(pending.exists())
        assertTrue(history.list(listOf(work), null, 10).isEmpty())
        val reopened = store()
        assertEquals(listOf(tab.id), reopened.load(all).tabs.map { it.tab.id })
        assertArrayEquals(picture, reopened.readThumb(work.value, tab.id))
    }

    @Test
    fun anUnreadableFileIsKeptAside() {
        File(tmp.root, "tabs").mkdirs()
        File(tmp.root, "tabs/-.tabs").writeBytes(byteArrayOf(2, 9, 9, 9))
        val s = store()
        assertTrue(s.load(all).tabs.isEmpty())
        assertEquals(1, warnings.size)
        s.save(listOf(Tab.create(false)), null)
        s.flush()
        assertArrayEquals(byteArrayOf(2, 9, 9, 9), File(tmp.root, "tabs/-.tabs.bad").readBytes())
    }

    @Test
    fun theLastTabIsKeptApartOnlyWhenAskedFor() {
        val t = Tab.create(false).apply { url = "https://last.example/" }
        store().apply { save(listOf(t), t, TabStore.Keep.This(t)); flush() }
        assertEquals("https://last.example/", store().loadLast()?.url)
        // Saved with no tab in memory after a lock: the one on the disk stays.
        store().apply { save(emptyList(), null, TabStore.Keep.Same); flush() }
        assertEquals("https://last.example/", store().loadLast()?.url)
        store().apply { save(listOf(t), t, TabStore.Keep.None); flush() }
        assertNull(store().loadLast())
    }

    @Test
    fun theLastLockedCategoryCanBeRestoredWithoutOpeningItsTabs() {
        val tab = Tab.create(false).apply { category = work; url = "https://work.example/" }
        store().apply { save(listOf(tab), tab, lockedCategory = work); flush() }
        locked += work.value
        val reopened = store()
        assertTrue(reopened.load(all).tabs.isEmpty())
        assertEquals(work, reopened.loadLastCategory())
        assertFalse(File(tmp.root, "tabs/last-category").readText().contains(work.value))
        reopened.apply { save(emptyList(), null); flush() }
        assertNull(store().loadLastCategory())
    }
}
