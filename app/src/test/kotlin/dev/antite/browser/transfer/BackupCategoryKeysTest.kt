package dev.antite.browser.transfer

import dev.antite.keys.CrashDisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException

class BackupCategoryKeysTest {
    private val root = File("/app")
    private val directory = File(root, "files/history/keys")
    private val disk = CrashDisk()

    private fun record(name: String, mode: Int, generation: Int = 1, file: String = "data.json") {
        disk.write(File(directory, "locked-$name/$file"), """{"mode":$mode,"gen":$generation}""".encodeToByteArray())
    }

    @Test
    fun acceptsPasswordCategoryAndIgnoresIncompleteOrSupersededRings() {
        record("password", mode = 2)
        record("open", mode = 1)
        disk.write(File(directory, "category-open.key"), byteArrayOf(1))
        disk.mkdirs(File(directory, "locked-empty"))
        assertEquals(setOf("password"), BackupCategoryKeys(disk, root) { error("unexpected device key request") }.check())
    }

    @Test
    fun usesCommittedModeAndRejectsAnUnavailableDeviceKey() {
        record("work", mode = 2)
        record("work", mode = 3, generation = 2, file = "data.mode.json")
        assertEquals(setOf("work"), BackupCategoryKeys(disk, root) { error("uncommitted device key") }.check())

        disk.write(File(directory, "locked-work/mode.commit"), byteArrayOf(1))
        val alias = "antite-category-work-data-2"
        assertEquals(setOf("work"), BackupCategoryKeys(disk, root) { it == alias }.check())
        assertThrows(IOException::class.java) { BackupCategoryKeys(disk, root) { false }.check() }
    }
}
