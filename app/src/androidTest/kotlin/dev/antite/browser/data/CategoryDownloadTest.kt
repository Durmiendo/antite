package dev.antite.browser.data

import android.content.ContentUris
import android.os.Environment
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.browser.MainActivity
import dev.antite.browser.UiDialog
import dev.antite.browser.closeCategory
import dev.antite.browser.engine.Engines
import dev.antite.browser.l10n.T
import dev.antite.browser.service.DownloadService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CategoryDownloadTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun downloadsUsesItsRelativeSubfolder() {
        val name = "category-${UUID.randomUUID()}.txt"
        val folder = "${Environment.DIRECTORY_DOWNLOADS}/antite-test/books/"
        val data = "category download".toByteArray()
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val resolver = context.contentResolver
        val task = DownloadService.Task(-4321, name, "text/plain", data.size.toLong(), null, data.inputStream(), relativePath = folder)
        assertEquals(DownloadService.DONE, DownloadService.runHere(context, task))
        val uri = resolver.query(collection, arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.RELATIVE_PATH),
            "${MediaStore.Downloads.DISPLAY_NAME}=?", arrayOf(name), null)!!.use { cursor ->
            check(cursor.moveToFirst())
            assertEquals(folder, cursor.getString(1))
            ContentUris.withAppendedId(collection, cursor.getLong(0))
        }
        try {
            assertArrayEquals(data, resolver.openInputStream(uri)!!.use { it.readBytes() })
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test
    fun vaultUsesNestedSubfolders() = runBlocking {
        val vault = MediaVault.get(context)
        val prefix = "category-${UUID.randomUUID()}"
        val path = checkNotNull(DownloadSubfolder.parse("$prefix/manga"))
        val stored = vault.reserveDownload("test.txt", "text/plain", "", path)
        try {
            assertEquals(path.parts, vault.path(stored.folder).map { it.name })
            vault.output(stored).use { it.write(1) }
            assertEquals(1, vault.reader(stored).stream().use { it.read() })
        } finally {
            vault.discard(stored)
            vault.folders.firstOrNull { it.name == prefix && it.parent == null }?.let { vault.delete(setOf(it.id)) {} }
        }
    }

    @Test
    fun closingCategoryAppliesItsModeToAnActiveTransfer() {
        assumeTrue("requires a locally installed engine", Engines.store(context).active() != null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            CategoryCloseMode.entries.forEach { mode ->
                val category = TabCategory(CategoryId(UUID.randomUUID().toString()), "Transfer test", 0, null, locked = true)
                    .apply { closeMode = mode }
                val body = WaitingBody()
                val finished = CountDownLatch(1)
                var result: String? = null
                val task = DownloadService.job("Transfer test", body, category.id) {
                    body.use { it.read() }
                    it.report(0, -1)
                }
                task.onDone = { status, _ ->
                    result = status
                    finished.countDown()
                }
                try {
                    scenario.onActivity { activity ->
                        activity.browser.categories.list.add(category)
                        activity.browser.locks.openCategory(category.id)
                        DownloadService.enqueue(activity, task)
                    }
                    assertTrue(body.started.await(10, TimeUnit.SECONDS))
                    scenario.onActivity { activity ->
                        val browser = activity.browser
                        browser.closeCategory(category)
                        assertTrue(browser.categoryLocked(category.id))
                        assertTrue(task.confidential)
                        assertEquals(mode == CategoryCloseMode.STRICT, task.cancelled)
                        val status = browser.dialogs.filterIsInstance<UiDialog.Message>().firstOrNull { it.title == T.categoryCloseMode }
                        assertEquals(mode == CategoryCloseMode.EXPLICIT, status != null)
                        status?.buttons?.single()?.action?.invoke()
                        if (status != null) browser.dialogs.remove(status)
                    }
                    if (mode == CategoryCloseMode.QUIET) body.close()
                    assertTrue(finished.await(10, TimeUnit.SECONDS))
                    assertEquals(if (mode == CategoryCloseMode.QUIET) DownloadService.DONE else DownloadService.CANCELLED, result)
                } finally {
                    DownloadService.cancel(task.id)
                    body.close()
                    scenario.onActivity { it.browser.categories.list.remove(category) }
                }
            }
        }
    }

    private class WaitingBody : InputStream() {
        val started = CountDownLatch(1)
        private val released = CountDownLatch(1)

        override fun read(): Int {
            started.countDown()
            if (!released.await(10, TimeUnit.SECONDS)) throw IOException("transfer did not finish")
            return -1
        }

        override fun close() = released.countDown()
    }
}
