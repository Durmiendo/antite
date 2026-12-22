package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
import dev.antite.keys.CoreKey
import dev.antite.keys.FaultDisk
import dev.antite.keys.RealDisk
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class TabMigrationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun unknownCommitPreservesRecoveryFiles() {
        val dir = folder.newFolder()
        val marker = File(dir, ".tabs-commit")
        val staged = File(dir, "work.tabs.next")
        val disk = RealDisk(dir)
        for (invalid in listOf(byteArrayOf(), byteArrayOf(3), byteArrayOf(2, 1))) {
            marker.writeBytes(invalid)
            staged.writeBytes(ByteArray(64))
            assertThrows(IOException::class.java) {
                TabWrites.recoverFiles(disk, dir, boxes = TabBoxes(disk, dir))
            }
            assertArrayEquals(invalid, marker.readBytes())
            assertTrue(staged.exists())
            assertFalse(File(dir, "work.tabs").exists())
        }
    }

    private fun snapshot(key: CoreKey) = Ciphers.box(Cipher256.AES, key,
        """{"tabs":[{"id":7,"url":"https://example.com/"}],"selected":7}""".encodeToByteArray(),
        "tabs/-".encodeToByteArray())

    @Test
    fun interruptedMigrationCanBeRepeated() {
        CoreKey.random().use { key ->
            val box = snapshot(key)
            fun migrate(at: Int): Int {
                val dir = folder.newFolder()
                val legacy = File(dir, "-.tabs")
                legacy.writeBytes(box)
                val disk = RealDisk(dir)
                val fault = FaultDisk(disk).apply {
                    failure = FaultDisk.Failure.FULL
                    this.at = at
                }
                val first = TabBoxes(fault, dir)
                if (at < 0) first.load("-", key)
                else assertThrows(IOException::class.java) { first.load("-", key) }
                assertEquals(0, fault.handles)
                repeat(2) {
                    val boxes = TabBoxes(disk, dir)
                    val loaded = checkNotNull(boxes.load("-", key))
                    assertEquals(TabId(7), loaded.tabs.single().tab.id)
                    assertEquals(TabId(7), loaded.selected)
                    assertArrayEquals(box, boxes.read("-"))
                    assertFalse(legacy.exists())
                }
                return fault.trace.size
            }
            repeat(migrate(-1)) { migrate(it) }
        }
    }

    @Test
    fun wrongKeyCategoryAndTruncationPreserveData() {
        val dir = folder.newFolder()
        val boxes = TabBoxes(RealDisk(dir), dir)
        CoreKey.random().use { key ->
            val box = snapshot(key)
            boxes.write(mapOf("-" to SealedTabs.fromBox(box), "work" to SealedTabs.fromBox(box)))
            CoreKey.random().use { wrong ->
                assertThrows(IOException::class.java) { boxes.load("-", wrong) }
            }
            assertThrows(IOException::class.java) { boxes.load("work", key) }
            assertArrayEquals(box, boxes.read("work"))
            assertEquals(TabId(7), boxes.load("-", key)?.selected)
            val file = File(dir, TabBoxes.FILE)
            val truncated = file.readBytes().copyOf(32)
            file.writeBytes(truncated)
            assertThrows(IOException::class.java) { boxes.load("-", key) }
            assertThrows(IOException::class.java) { boxes.write(mapOf("-" to SealedTabs.fromBox(box))) }
            assertArrayEquals(truncated, file.readBytes())
        }
    }
}
