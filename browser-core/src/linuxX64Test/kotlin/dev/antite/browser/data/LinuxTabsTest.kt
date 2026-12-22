package dev.antite.browser.data

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.cinterop.toKString

class LinuxTabsTest {
    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    @Test
    fun roundTrip() {
        val path = checkNotNull(kotlinx.cinterop.memScoped {
            val directory = platform.posix.getenv("ANTITE_TEST_DIR")
            directory?.let { it.toKString() }
        }) + "/sessions.redb"
        val first = linuxRedbTabs(path)
        val a = SealedTabs.fromBox(ByteArray(64) { it.toByte() })
        val b = SealedTabs.fromBox(ByteArray(89) { (it + 1).toByte() })
        first.write(mapOf("-" to a, "work" to b))
        val next = linuxRedbTabs(path)
        assertEquals(setOf("-", "work"), next.names().toSet())
        assertContentEquals(a.bytes, next.read("-")!!.bytes)
        assertContentEquals(b.bytes, next.read("work")!!.bytes)
        next.remove("work")
        assertNull(first.read("work"))
    }
}
