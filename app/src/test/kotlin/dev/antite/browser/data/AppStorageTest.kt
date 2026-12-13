package dev.antite.browser.data

import dev.antite.browser.data.AppStorage.Group
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.CancellationException

class AppStorageTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun allInternalFilesAreCountedOnceWithoutFollowingLinks() {
        val root = tmp.newFolder("app").toPath()
        val cases = listOf(
            Triple("files/engines/gecko/lib.so", Group.ENGINE, 11),
            Triple("files/mozilla/storage/profile", Group.SITES, 13),
            Triple("files/tabs/work.ntp", Group.TABS, 17),
            Triple("files/protected-history/work/current", Group.HISTORY, 19),
            Triple("files/history/keys/work.key", Group.KEYS, 23),
            Triple("databases/antite.db-wal", Group.LIBRARY, 29),
            Triple("files/vault/1.enc", Group.VAULT, 31),
            Triple("databases/vault.db", Group.AUTOFILL, 37),
            Triple("shared_prefs/antite.xml", Group.SETTINGS, 41),
            Triple("code_cache/temp", Group.CACHE, 43),
            Triple("transfer-in/unclassified", Group.OTHER, 47),
        )
        for ((path, _, size) in cases) {
            val file = root.resolve(path)
            Files.createDirectories(file.parent)
            Files.write(file, ByteArray(size))
        }
        val external = Files.write(tmp.newFile("outside").toPath(), ByteArray(1000))
        Files.createSymbolicLink(root.resolve("external"), external)
        val usage = AppStorage.read(root)
        assertTrue(usage.complete)
        assertEquals(cases.sumOf { it.third }.toLong(), usage.total)
        for ((_, group, size) in cases) assertEquals(size.toLong(), usage.bytes.getValue(group))
    }

    @Test
    fun inventoryGroupsUploadCopiesWithoutRevealingTheirNames() {
        val root = tmp.newFolder("inventory").toPath()
        val sizes = mapOf("cache/uploads/private.pdf" to 10, "cache/uploads/other.pdf" to 7,
            "cache/uploads-vault/secret.pdf" to 5, "cache/ordinary" to 3, "files/engines/gecko/lib.so" to 2)
        for ((path, size) in sizes) {
            val file = root.resolve(path)
            Files.createDirectories(file.parent)
            Files.write(file, ByteArray(size))
        }
        val cache = AppStorage.files(root, Group.CACHE)
        assertTrue(cache.complete)
        assertEquals(mapOf("cache/uploads" to 17L, "cache/uploads-vault" to 5L, "cache/ordinary" to 3L),
            cache.files.associate { it.name to it.size })
        assertEquals(listOf(AppStorage.FileUsage("files/engines/gecko/lib.so", 2)), AppStorage.files(root, Group.ENGINE).files)
    }

    @Test
    fun aCancelledScanStops() {
        assertThrows(CancellationException::class.java) {
            AppStorage.read(tmp.root.toPath()) { throw CancellationException() }
        }
    }
}
