package dev.antite.browser.data

import dev.antite.keys.CategoryKeys
import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.KeyRing
import dev.antite.keys.RealDisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// Closed tabs and the new tab page's pins and hidden sites: under the keys of their categories, nothing in the open,
// a locked category neither read nor written.
class SealedPagesTest {
    @Test
    fun failedClearPreservesCacheAndDisk() {
        val store = ClosedTabs(files())
        store.add(work, "https://example.com/", null, null)
        assertTrue(File(tmp.root, "tabs/work.closed.tmp").mkdir())
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { store.clear(listOf(work)) }
        assertEquals(1, store.list(listOf(work), null).size)
        assertEquals(store.list(listOf(work), null), ClosedTabs(files()).list(listOf(work), null))
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private val domain = CoreKey.random()
    private val work = CategoryId("work")
    private val keys by lazy { CategoryKeys(RealDisk(tmp.root), File(tmp.root, "history/keys"), { op -> op(domain) }, cipher = { Cipher256.AES }) }
    private val locked = HashSet<String>()
    private var clock = 1_000L

    private fun files() = CategoryFiles(RealDisk(tmp.root), tmp.root, { n -> if (n in locked) throw KeyRing.LockedException() else keys.key(n) }, { Cipher256.XCHACHA })

    private fun onDisk(): String = File(tmp.root, "tabs").walkTopDown().filter { it.isFile }.joinToString("\n") { String(it.readBytes(), Charsets.ISO_8859_1) }

    @Test
    fun closedTabRetainsItsContainerAfterRestart() {
        val container = ContainerId("work-profile")
        ClosedTabs(files()).add(work, "https://example.com/", null, null, container)
        val reopened = ClosedTabs(files())
        val row = reopened.list(listOf(work), null).single()
        val deleted = ClosedTabs(files(), deleted = { it == container })
        assertTrue(deleted.list(listOf(work), null).isEmpty())
        assertNull(deleted.find(row.id, work))
        assertEquals(container, reopened.take(row.id, work)?.container)
    }

    @Test
    fun closedTabsStayInTheirCategory() {
        ClosedTabs(files()) { clock++ }.apply {
            add(null, "https://home.example/", "Home", "{h}")
            add(work, "https://work.example/", "Work", null)
        }
        assertFalse(onDisk().contains("example"))
        val c = ClosedTabs(files()) { clock++ }
        assertEquals(listOf("https://home.example/"), c.list(listOf(null), null).map { it.url })
        assertEquals(listOf("https://work.example/", "https://home.example/"), c.list(listOf(null, work), null).map { it.url })
        val id = c.list(listOf(work), null).single().id
        val back = c.take(id)!!
        assertEquals(work, back.category)
        assertTrue(ClosedTabs(files()).list(listOf(work), null).isEmpty())
    }

    @Test
    fun aLockedCategoryRecordsNothingAndKeepsItsList() {
        ClosedTabs(files()) { clock++ }.add(work, "https://work.example/", "Work", null)
        locked += "work"
        val c = ClosedTabs(files()) { clock++ }
        c.add(work, "https://other.example/", "Other", null)
        c.clear(listOf(work))
        assertTrue(c.list(listOf(work), null).isEmpty())
        locked.clear()
        assertEquals(listOf("https://work.example/"), ClosedTabs(files()).list(listOf(work), null).map { it.url })
    }

    @Test
    fun clearingAllClosedTabsIncludesLockedCategories() {
        val closed = ClosedTabs(files())
        closed.add(work, "https://work.example/", "Work", null)
        closed.close()
        locked += "work"
        closed.clearAll()
        locked.clear()
        assertTrue(ClosedTabs(files()).list(listOf(work), null).isEmpty())
    }

    @Test
    fun closedTabsAndPinsKeepDistinctIdsWithTheSameClockAfterRestart() {
        ClosedTabs(files()) { 1000 }.add(work, "https://example.com/", null, null)
        val closed = ClosedTabs(files()) { 1000 }
        closed.add(work, "https://example.org/", null, null)
        assertEquals(2, closed.list(listOf(work), null).map { it.id }.toSet().size)

        NtpStore(files()) { 1000 }.add("work", "https://example.com/", "First")
        val pins = NtpStore(files()) { 1000 }
        pins.add("work", "https://example.org/", "Second")
        assertEquals(2, pins.pins(listOf("work")).map { it.id }.toSet().size)
    }

    @Test
    fun eachCategoryHasItsOwnPinsAndOrder() {
        val names = listOf(HistoryStore.NONE, "work")
        val s = NtpStore(files()) { clock++ }
        s.add(HistoryStore.NONE, "https://a.example/", "A")
        s.add(HistoryStore.NONE, "https://b.example/", "B")
        s.add("work", "https://work.example/", "Work")
        val b = s.pins(listOf(HistoryStore.NONE))[1]
        assertTrue(s.setCategory(listOf(HistoryStore.NONE), b.id, work))
        s.move(listOf("work"), b.id, -1)
        s.hide("work", "noisy.example")
        assertFalse(onDisk().contains("example"))
        val again = NtpStore(files())
        assertEquals(listOf("https://b.example/", "https://work.example/"), again.pins(listOf("work")).map { it.url })
        assertEquals(listOf("https://a.example/"), again.pins(listOf(HistoryStore.NONE)).map { it.url })
        assertEquals(setOf("noisy.example"), again.hidden("work"))
        assertTrue(again.hidden(HistoryStore.NONE).isEmpty())
        locked += "work"
        assertEquals(listOf("https://a.example/"), NtpStore(files()).pins(names).map { it.url })
    }

    @Test
    fun aDeletedCategoryHandsItsPinsToNone() {
        val names = listOf(HistoryStore.NONE, "work")
        val s = NtpStore(files()) { clock++ }
        s.add(HistoryStore.NONE, "https://a.example/", "A")
        s.setCategory(names, s.pins(names).single().id, work)
        s.release("work")
        assertEquals(listOf(null), NtpStore(files()).pins(listOf(HistoryStore.NONE)).map { it.extra })
    }

    @Test
    fun oldPinsMoveOncePerCategory() {
        val s = NtpStore(files()) { clock++ }
        val old = listOf(Entry(1, "https://old.example/", "Old", 0, null))
        assertTrue(s.moveOld(HistoryStore.NONE, old, setOf("hidden.example")))
        assertTrue(s.moveOld(HistoryStore.NONE, old, setOf("hidden.example")))
        locked += "work"
        assertFalse(s.moveOld("work", emptyList(), setOf("hidden.example")))
        assertEquals(1, NtpStore(files()).pins(listOf(HistoryStore.NONE)).size)
    }

    @Test
    fun piecesAreBoundToTheirNameAndNothingIsLeftByDropKind() {
        val f = files()
        val id = f.newId()
        assertTrue(f.writePiece("work", "icons", id, byteArrayOf(1, 2)))
        assertEquals(listOf<Byte>(1, 2), f.readPiece("work", "icons", id)?.toList())
        File(tmp.root, "tabs/work/icons/$id").copyTo(File(tmp.root, "tabs/work/icons/other"))
        assertNull(f.readPiece("work", "icons", "other"))
        f.write("work", "icons", org.json.JSONObject().put("work.example", 1))
        f.dropKind("icons")
        assertFalse(File(tmp.root, "tabs/work.icons").exists())
        assertFalse(File(tmp.root, "tabs/work/icons").exists())
    }
}
