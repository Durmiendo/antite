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
}
