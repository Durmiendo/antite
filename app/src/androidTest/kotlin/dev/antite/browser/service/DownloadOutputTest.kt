package dev.antite.browser.service

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.antite.browser.data.MediaVault
import dev.antite.keys.Cipher256
import dev.antite.keys.RealDisk
import dev.antite.keys.KeyRing
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DownloadOutputTest {
    private val target = Uri.parse("content://media/external/downloads/1")
    private val bytes = byteArrayOf(1, 2, 3)

    private fun withOutput(publish: Int, remove: Boolean = true, test: (ContextWrapper, File) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("download-test", ".bin", app.cacheDir)
        try {
            val provider = object : ContentProvider() {
                override fun onCreate() = true
                override fun getType(uri: Uri): String? = null
                override fun insert(uri: Uri, values: ContentValues?) = target
                override fun openFile(uri: Uri, mode: String) = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)
                override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = publish
                override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = if (remove && file.delete()) 1 else 0
                override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                                   args: Array<out String>?, sort: String?): Cursor? = null
            }
            provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
            val resolver = ContentResolver.wrap(provider)
            val context = object : ContextWrapper(app) {
                override fun getContentResolver() = resolver
            }
            test(context, file)
        } finally {
            file.delete()
        }
    }

    private fun task() = DownloadService.Task(1L, "example.bin", "application/octet-stream", 3, null, ByteArrayInputStream(bytes))

    @Test
    fun shortResponseIsNeverPublished() = withOutput(publish = 1) { context, file ->
        val output = DownloadOutput(context) { _, uri, status ->
            assertNull(uri)
            assertEquals(DownloadService.FAILED, status)
        }
        val incomplete = DownloadService.Task(1L, "example.bin", "application/octet-stream", 4, null, bytes.inputStream())
        val result = output.finish(incomplete)
        assertFalse(file.exists())
        assertEquals(DownloadService.FAILED, result.status)
        assertEquals(DownloadOutput.Stage.LENGTH, (result.error as DownloadOutput.Failure).stage)
    }

    @Test
    fun incompleteDocumentAtChosenLocationIsRemoved() = withOutput(publish = 1) { context, file ->
        val output = DownloadOutput(context) { _, _, _ -> }
        val incomplete = DownloadService.Task(1L, "example.bin", "application/octet-stream", 4, target, bytes.inputStream())
        val result = output.finish(incomplete)
        assertFalse(file.exists())
        assertEquals(DownloadService.FAILED, result.status)
        assertEquals(DownloadOutput.Stage.LENGTH, (result.error as DownloadOutput.Failure).stage)
    }

    @Test
    fun aProviderThatKeepsAnIncompleteDocumentIsReported() = withOutput(publish = 1, remove = false) { context, file ->
        val output = DownloadOutput(context) { task, uri, status ->
            assertNull(uri)
            assertEquals(DownloadService.FAILED, status)
            assertEquals(DownloadOutput.Stage.PARTIAL_FILE.name, DownloadOutput.code(task.error))
        }
        val incomplete = DownloadService.Task(1L, "example.bin", "application/octet-stream", 4, target, bytes.inputStream())
        val result = output.finish(incomplete)
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(DownloadOutput.Stage.PARTIAL_FILE, (result.error as DownloadOutput.Failure).stage)
    }

    @Test
    fun failedPublicationRemovesThePendingFileAndRecordsFailure() = withOutput(publish = 0) { context, file ->
        val output = DownloadOutput(context) { _, uri, status ->
            assertNull(uri)
            assertEquals(DownloadService.FAILED, status)
        }
        val result = output.finish(task())
        assertFalse(file.exists())
        assertEquals(DownloadService.FAILED, result.status)
        assertEquals(DownloadOutput.Stage.PUBLISH, (result.error as DownloadOutput.Failure).stage)
    }

    @Test
    fun failedPublicationFromVaultKeepsItsEncryptedOriginal() = withOutput(publish = 0) { context, file ->
        val root = java.nio.file.Files.createTempDirectory(file.parentFile!!.toPath(), "vault-restore-test").toFile()
        try {
            val disk = RealDisk(root)
            val device = object : KeyRing.DeviceKeys {
                override fun wrap(alias: String, plain: ByteArray) = plain.copyOf()
                override fun unwrap(alias: String, blob: ByteArray) = blob.copyOf()
                override fun destroy(alias: String) = Unit
            }
            val ring = KeyRing(disk, File(root, "keys"), device, { _, _, _ -> error("device-only test") }).apply { create() }
            val vault = MediaVault(context, File(root, "vault"), ring, { it }, { Cipher256.XCHACHA }, { false }, {}, disk)
            val item = vault.reserve("example.bin", "application/octet-stream", "")
            vault.output(item).use { it.write(bytes) }

            val indexed = CountDownLatch(1)
            vault.receive(item) { indexed.countDown() }
            assertTrue(indexed.await(5, TimeUnit.SECONDS))
            val restored = CountDownLatch(1)
            var count = -1
            vault.restore(listOf(item)) {
                count = it
                restored.countDown()
            }
            assertTrue(restored.await(5, TimeUnit.SECONDS))
            assertEquals(0, count)
            assertFalse(file.exists())
            vault.reader(item).stream().use { assertArrayEquals(bytes, it.readBytes()) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedIndexUpdateKeepsThePublishedFileAndReportsItsOwnCause() = withOutput(publish = 1) { context, file ->
        val output = DownloadOutput(context) { _, _, _ -> throw IOException("test database write failed") }
        val result = output.finish(task())
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(target, result.uri)
        assertEquals(DownloadService.FAILED, result.status)
        assertEquals(DownloadOutput.Stage.INDEX, (result.error as DownloadOutput.Failure).stage)
    }
}
