package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.CrashDisk
import dev.antite.keys.Disk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class NtpMigrationTest {
    @Test
    fun retryAfterFailedMoveDoesNotDuplicateThePin() = CoreKey.random().use { key ->
        val disk = CrashDisk()
        val root = File("/app/files")
        val files = CategoryFiles(disk, root, { key }, { Cipher256.XCHACHA })
        val pins = NtpStore(files)
        pins.add("work", "https://example.com/", "Keep")
        val id = pins.pins(listOf("work")).single().id
        val block = File(root, "tabs/work.ntp.move.tmp")
        disk.mkdirs(block)
        assertThrows(IOException::class.java) { pins.setCategory(listOf("work"), id, null) }
        assertTrue(pins.pins(listOf("-")).isEmpty())
        disk.delete(block)
        assertTrue(pins.setCategory(listOf("work"), id, null))
        assertEquals(id, NtpStore(files).pins(listOf("-", "work")).single().id)
    }

    @Test
    fun migrationCanBeRetriedAfterFailingToWrite() = CoreKey.random().use { key ->
        val backing = CrashDisk()
        var fail = true
        val disk = object : Disk by backing {
            override fun rename(from: File, to: File) {
                if (fail && to.extension == "ntp") throw IOException("test write error")
                backing.rename(from, to)
            }
        }
        val name = HistoryStore.NONE
        val files = CategoryFiles(disk, File("/app/files"), { key }, { Cipher256.XCHACHA })
        val entry = Entry(1, "https://example.com/", "Example", 1, null)
        val hidden = setOf("example.org")
        val store = NtpStore(files) { 100 }
        assertThrows(IOException::class.java) { store.moveOld(name, listOf(entry), hidden) }
        assertTrue(store.pins(listOf(name)).isEmpty())
        assertTrue(store.hidden(name).isEmpty())

        fail = false
        assertTrue(store.moveOld(name, listOf(entry), hidden))
        val reopened = NtpStore(files)
        assertTrue(reopened.moveOld(name, listOf(entry), hidden))
        assertEquals(listOf(entry.url), reopened.pins(listOf(name)).map { it.url })
        assertEquals(hidden, reopened.hidden(name))
    }

    @Test
    fun failedDeletionStaysFailedAfterTheNextSuccessfulWrite() = CoreKey.random().use { key ->
        val disk = CrashDisk()
        val root = File("/app/files")
        val category = HistoryStore.NONE
        val files = CategoryFiles(disk, root, { key }, { Cipher256.XCHACHA })
        val store = NtpStore(files) { 100 }
        store.add(category, "https://example.com/", "Keep")
        val blocker = File(root, "tabs/-.ntp.tmp")
        disk.mkdirs(blocker)
        val pin = store.pins(listOf(category)).single()
        assertThrows(IOException::class.java) { store.delete(listOf(category), pin.id) }
        assertEquals(listOf(pin), store.pins(listOf(category)))
        disk.delete(blocker)
        store.add(category, "https://example.org/", "Other")
        assertEquals(listOf("Keep", "Other"), NtpStore(files).pins(listOf(category)).map { it.title })
    }

    @Test
    fun releaseRequiresAnAccessibleSourceEvenWhenItsPinsAreCached() = CoreKey.random().use { key ->
        val disk = CrashDisk()
        var locked = false
        val files = CategoryFiles(disk, File("/app/files"), {
            if (it == "work" && locked) throw dev.antite.keys.KeyRing.LockedException()
            key
        }, { Cipher256.XCHACHA })
        val store = NtpStore(files) { 100 }
        store.add("work", "https://example.com/", "Keep")
        assertEquals(1, store.pins(listOf("work")).size)
        locked = true
        assertThrows(IOException::class.java) { store.release("work") }
        assertTrue(store.pins(listOf(HistoryStore.NONE)).isEmpty())
        locked = false
        store.release("work")
        store.release("work")
        assertEquals(listOf("Keep"), NtpStore(files).pins(listOf(HistoryStore.NONE)).map { it.title })
    }
}
