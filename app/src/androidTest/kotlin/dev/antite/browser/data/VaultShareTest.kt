package dev.antite.browser.data

import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.browser.Uploads
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import kotlin.random.Random

// A file shared from the storage reads back whole through its link, decrypted on the way, and the link is dead once
// the storage locks. Runs on the app's own storage (a test device), and takes its file out again.
@RunWith(AndroidJUnit4::class)
class VaultShareTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!check()) {
            assertTrue(what, System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }

    @Test
    fun abandonedUploadCopyIsErased() = runBlocking {
        val file = File(context.cacheDir, "uploads-vault/test-abandoned/copy.txt")
        file.parentFile!!.mkdirs()
        file.writeText("test data")
        Uploads.wipe(context).join()
        assertFalse(file.exists())
    }

    @Test
    fun aSharedFileReadsBackAndDiesWithTheLock() {
        val vault = MediaVault.get(context)
        waitFor("the storage opens") { vault.opened }
        val data = Random(21).nextBytes(2 * 1024 * 1024)
        val item = vault.reserve("share-test-${System.nanoTime()}.bin", "application/octet-stream", "")
        vault.output(item).use { it.write(data) }
        vault.receive(item, data.size.toLong())
        waitFor("the file joins the storage") { vault.items.any { it.id == item.id } }
        val stored = vault.items.first { it.id == item.id }
        try {
            val uri = VaultShare.uris(context, listOf(stored)).single()
            assertArrayEquals(data, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            context.contentResolver.query(uri, null, null, null, null)!!.use { c ->
                c.moveToFirst()
                assertEquals(stored.name, c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
                assertEquals(data.size.toLong(), c.getLong(c.getColumnIndexOrThrow(OpenableColumns.SIZE)))
            }
            context.contentResolver.openFileDescriptor(uri, "r")!!.let { fd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                    assertEquals(data[0].toInt() and 0xff, input.read())
                    VaultShare.revokeAll(context)
                    val remaining = try {
                        input.readBytes().size
                    } catch (e: java.io.IOException) {
                        0
                    }
                    assertTrue("the open link kept sending data after lock", remaining < data.size - 1)
                }
            }
            val dead = runCatching { context.contentResolver.openInputStream(uri)!!.use { it.readBytes() } }.exceptionOrNull()
            assertTrue("the link still opens: $dead", dead is FileNotFoundException)
        } finally {
            var gone = false
            vault.delete(listOf(stored)) { gone = true }
            waitFor("the file leaves the storage") { gone }
        }
    }
}
