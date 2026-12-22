package dev.antite.browser.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfDocument
import android.system.ErrnoException
import android.text.Spanned
import android.text.style.URLSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.browser.platform.DocumentPdf
import dev.antite.browser.platform.PickerPreview
import dev.antite.browser.platform.ReadDescriptor
import dev.antite.browser.platform.markdown
import dev.antite.browser.platform.staticHtml
import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
import dev.antite.keys.KeyRing
import dev.antite.keys.VaultFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class MediaVaultTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var dir: File
    private lateinit var keyDir: File
    private lateinit var ring: KeyRing
    private var cipher = Cipher256.AES
    private val prefix = "antite-test-mv"

    @Before
    fun setUp() {
        val base = File(context.cacheDir, "vault-test").apply { deleteRecursively() }
        dir = File(base, "vault").apply { mkdirs() }
        keyDir = File(base, "keys")
        ring = newRing().apply { create() }
    }

    @After
    fun tearDown() {
        dir.parentFile!!.deleteRecursively()
        for (d in KeyRing.DOMAINS) for (gen in 1..10) runCatching { Secure.Keystore.destroy("$prefix-$d-$gen") }
    }

    private fun newRing() = KeyRing(Secure.disk(context), keyDir, Secure.Keystore, Secure.Argon2, prefix)

    // The device key of version 1 vaults, played by a mask.
    private val legacy: (ByteArray) -> ByteArray = { b -> ByteArray(b.size) { (b[it].toInt() xor 0x5A).toByte() } }

    private fun vault(r: KeyRing = ring) = MediaVault(context, dir, r, legacy, { cipher }, { false }, {})

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!check()) {
            assertTrue(what, System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }

    private fun content(v: MediaVault, item: MediaVault.Item) = v.reader(item).stream().use { it.readBytes() }

    private fun noneHolds(text: String) {
        for (f in dir.listFiles()!!) {
            assertFalse("${f.name} holds '$text' in the open", String(f.readBytes(), Charsets.ISO_8859_1).contains(text))
        }
    }

    // A version 1 file: the key wrapped in the header, AES chunks.
    private fun v1File(name: String, plain: ByteArray) {
        val key32 = Ciphers.randomBytes(32)
        val blob = legacy(key32)
        val head = ByteBuffer.allocate(VaultFile.HEADER).put("AVLT".toByteArray()).put(1).put(1).put(blob.size.toByte()).put(blob).array()
        val chunks = maxOf(1, (plain.size + VaultFile.CHUNK - 1) / VaultFile.CHUNK)
        val body = (0 until chunks).map { i ->
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, ByteBuffer.allocate(12).putLong(i.toLong()).array()))
            c.updateAAD(ByteBuffer.allocate(14).put("AVLT".toByteArray()).put(1).putLong(i.toLong()).put(if (i == chunks - 1) 1 else 0).array())
            c.doFinal(plain, i * VaultFile.CHUNK, minOf(VaultFile.CHUNK, plain.size - i * VaultFile.CHUNK))
        }
        File(dir, name).writeBytes(body.fold(head) { a, b -> a + b })
    }

    private fun addFile(v: MediaVault, name: String, data: ByteArray): MediaVault.Item {
        val item = v.reserve(name, "application/octet-stream", "")
        v.output(item).use { it.write(data) }
        val before = v.items.size
        v.receive(item)
        waitFor("file indexed") { v.items.size == before + 1 }
        return v.items.single { it.id == item.id }
    }

    @Test
    fun documentsAreReadFromEncryptedFiles() {
        val v = vault()
        val md = addFile(v, "test.md", "# Title\n**bold**".toByteArray())
        assertEquals("Title\nbold", markdown(v.readText(md)!!).toString().trim())
        val html = staticHtml("""<a href="https://example.com/">offline</a>""") as Spanned
        assertTrue(html.getSpans(0, html.length, URLSpan::class.java).isEmpty())
        val bytes = java.io.ByteArrayOutputStream()
        val pdf = PdfDocument()
        try {
            repeat(2) { pdf.finishPage(pdf.startPage(PdfDocument.PageInfo.Builder(300, 400, it + 1).create())) }
            pdf.writeTo(bytes)
        } finally {
            pdf.close()
        }
        val item = addFile(v, "test.pdf", bytes.toByteArray())
        val preview = PickerPreview.render(context, item.pickerType(), 150, null) { v.reader(item) }
        val firstPage = BitmapFactory.decodeByteArray(preview, 0, preview.size)
        assertEquals(150, firstPage.width)
        assertEquals(200, firstPage.height)
        firstPage.recycle()
        DocumentPdf(context, v.reader(item)).use {
            assertEquals(2, it.count)
            assertEquals(600, it.page(1, 600).width)
        }
    }

    @Test
    fun pickerScalesImageAndRevokesThumbnailReads() {
        val v = vault()
        val out = java.io.ByteArrayOutputStream()
        val image = Bitmap.createBitmap(1024, 512, Bitmap.Config.ARGB_8888)
        image.compress(Bitmap.CompressFormat.PNG, 100, out)
        image.recycle()
        val item = addFile(v, "test.png", out.toByteArray())
        val jpeg = PickerPreview.render(context, item.pickerType(), 256, null) { v.reader(item) }
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(256, bitmap.width)
        assertEquals(128, bitmap.height)
        bitmap.recycle()
        var unlocked = true
        ReadDescriptor(jpeg) { unlocked }.use {
            val part = ByteArray(10)
            assertEquals(10, it.onRead(3, 10, part))
            assertArrayEquals(jpeg.copyOfRange(3, 13), part)
            unlocked = false
            assertThrows(ErrnoException::class.java) { it.onRead(0, 10, part) }
        }
        assertTrue(jpeg.all { it == 0.toByte() })
    }

    @Test
    fun descriptorSpansChunksAndRejectsReadsAfterLock() {
        val v = vault()
        val bytes = Random(31).nextBytes(VaultFile.CHUNK + 512)
        val item = addFile(v, "test.txt", bytes)
        var allowed = true
        ReadDescriptor(v.reader(item)) { allowed }.use { descriptor ->
            val copy = ByteArray(bytes.size)
            assertEquals(bytes.size, descriptor.onRead(0, copy.size, copy))
            assertArrayEquals(bytes, copy)
            allowed = false
            assertThrows(ErrnoException::class.java) { descriptor.onRead(0, 1, copy) }
        }
    }

    @Test
    fun filesFromBeforeTheEncryptionAreEncryptedInPlace() {
        val photo = Random(3).nextBytes(3 * VaultFile.CHUNK + 5)
        File(dir, "4").writeBytes(photo)
        File(dir, "index.json").writeText(
            """[{"id":4,"name":"Secret name.png","mime":"image/png","size":${photo.size},"time":1,"source":"example.com"}]""")

        val vault = vault()
        assertEquals(listOf("Secret name.png"), vault.items.map { it.name })
        waitFor("old files encrypted") { vault.pending.isEmpty() && !File(dir, "index.json").exists() }

        assertEquals(setOf("4.enc", "index.box"), dir.list()!!.toSet())
        assertArrayEquals(photo, content(vault, vault.items.single()))
        noneHolds("Secret name")

        val again = vault()
        assertEquals(vault.items, again.items)
        assertTrue(again.pending.isEmpty())
    }

    @Test
    fun anOpenFileMissingFromTheIndexIsTakenInAndEncrypted() {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) +
            Random(5).nextBytes(100)
        File(dir, "4").writeBytes(byteArrayOf(1))
        File(dir, "3").writeBytes(png)
        File(dir, "index.json").writeText("""[{"id":4,"name":"a.bin","mime":"application/octet-stream","size":1,"time":1,"source":""}]""")

        val vault = vault()
        waitFor("old files encrypted") { vault.pending.isEmpty() && !File(dir, "index.json").exists() }

        assertEquals(setOf("3.enc", "4.enc", "index.box"), dir.list()!!.toSet())
        val stray = vault.items.single { it.id == VaultFileId(3) }
        assertEquals("image/png", stray.mime)
        assertArrayEquals(png, content(vault, stray))
        assertEquals(setOf(VaultFileId(3), VaultFileId(4)), vault().items.map { it.id }.toSet())
    }

    // Version 1 to the key ring: the keys move into the index, the files keep their chunks.
    @Test
    fun aVersion1VaultMovesOverWithoutReencrypting() {
        val a = Random(11).nextBytes(2 * VaultFile.CHUNK + 9)
        val b = Random(12).nextBytes(10)
        v1File("1.enc", a)
        v1File("2.enc", b)
        val json = """{"items":[{"id":1,"name":"Secret a","mime":"x/y","size":${a.size},"time":1,"source":""},""" +
            """{"id":2,"name":"b","mime":"x/y","size":10,"time":1,"source":"","folder":3}],"folders":[{"id":3,"name":"F"}]}"""
        // The old index is a version 1 file too.
        val idx = File(dir, "index.tmp")
        v1File("index.tmp", json.toByteArray())
        idx.renameTo(File(dir, "index.enc"))
        val chunksBefore = File(dir, "1.enc").readBytes().let { it.copyOfRange(VaultFile.HEADER, it.size) }

        val vault = vault()
        waitFor("moved over") { vault.pending.isEmpty() && !File(dir, "index.enc").exists() }
        assertEquals(setOf("1.enc", "2.enc", "index.box"), dir.list()!!.toSet())
        for (n in listOf("1.enc", "2.enc")) assertEquals(2, VaultFile.head(Secure.disk(context), File(dir, n)).version)
        File(dir, "1.enc").readBytes().let { assertArrayEquals(chunksBefore, it.copyOfRange(VaultFile.HEADER, it.size)) }
        assertArrayEquals(a, content(vault, vault.items.single { it.id == VaultFileId(1) }))
        assertArrayEquals(b, content(vault, vault.items.single { it.id == VaultFileId(2) }))
        assertEquals(listOf("F"), vault.folders.map { it.name })
        noneHolds("Secret a")

        val again = vault()
        assertArrayEquals(a, content(again, again.items.single { it.id == VaultFileId(1) }))
    }

    @Test
    fun foldersAndTheirFilesSurviveARestart() {
        val vault = vault()
        var folder: MediaVault.Folder? = null
        vault.addFolder("Docs") { folder = it.getOrThrow() }
        waitFor("folder added") { folder != null }
        val item = addFile(vault, "a.bin", byteArrayOf(1, 2, 3))
        vault.move(listOf(item), folder!!.id)
        waitFor("file moved") { vault.items.single().folder == folder!!.id }

        val again = vault()
        assertEquals(listOf("Docs"), again.folders.map { it.name })
        assertEquals(folder!!.id, again.items.single().folder)

        again.delete(setOf(again.folders.single().id)) { it.getOrThrow() }
        waitFor("folder deleted") { again.folders.isEmpty() }
        assertEquals("the file stays, without a folder", null, again.items.single().folder)
        assertArrayEquals(byteArrayOf(1, 2, 3), content(again, again.items.single()))
    }

    @Test
    fun queuedMovesCannotCreateAFolderCycleAndKeepTheMixedGroupTogether() {
        val vault = vault()
        vault.addFolder("A")
        vault.addFolder("B")
        waitFor("two folders") { vault.folders.size == 2 }
        val (a, b) = vault.folders
        val item = addFile(vault, "mixed.bin", byteArrayOf(7, 8))
        val first = java.util.concurrent.atomic.AtomicReference<Result<Unit>>()
        val second = java.util.concurrent.atomic.AtomicReference<Result<Unit>>()
        vault.move(setOf(a.id, item.id), b.id, first::set)
        vault.move(setOf(b.id), a.id, second::set)
        waitFor("moves finished") { first.get() != null && second.get() != null }
        first.get().getOrThrow()
        assertEquals(VaultIndex.MoveFailure.CYCLE, (second.get().exceptionOrNull() as VaultIndex.MoveException).reason)
        val reopened = vault()
        assertEquals(listOf(b.id, a.id), reopened.path(a.id).map { it.id })
        assertEquals(b.id, reopened.items.single().folder)
    }

    @Test
    fun unreadableIndexIsNotWrittenOver() {
        File(dir, "index.box").writeBytes(Random(1).nextBytes(500))
        val before = File(dir, "index.box").readBytes()
        val vault = vault()
        var done = false
        vault.addFolder("x") { done = it.isFailure }
        waitFor("change attempted") { done }
        assertArrayEquals(before, File(dir, "index.box").readBytes())
    }

    // The deleted file's key was only in the index; every copy of the old index is sealed by a destroyed key.
    @Test
    fun aDeletedFileCannotBeReadFromOldCopies() {
        val vault = vault()
        addFile(vault, "keep", byteArrayOf(1))
        val gone = addFile(vault, "gone", Random(2).nextBytes(1000))
        val oldIndex = File(dir, "index.box").readBytes()
        val oldKeyFile = File(keyDir, "vault.json").readText()

        var deleted = false
        vault.delete(listOf(gone)) { deleted = true }
        waitFor("deleted") { deleted }
        assertFalse(File(dir, "${gone.id}.enc").exists())
        assertThrows(IOException::class.java) { Ciphers.unbox(ring.key(KeyRing.VAULT), oldIndex, "antite-vault-index".toByteArray()) }
        File(keyDir, "vault.json").writeText(oldKeyFile)
        assertThrows(Exception::class.java) { newRing().key(KeyRing.VAULT) }
    }

    @Test
    fun anotherCipherReencryptsEveryFile() {
        val vault = vault()
        val data = Random(4).nextBytes(VaultFile.CHUNK + 3)
        addFile(vault, "x", data)
        cipher = Cipher256.CASCADE
        var done = false
        vault.recrypt(Cipher256.CASCADE) { done = true }
        waitFor("re-encrypted") { done }
        val item = vault.items.single()
        assertEquals(Cipher256.CASCADE, VaultFile.head(Secure.disk(context), File(dir, "${item.id}.enc")).cipher)
        assertArrayEquals(data, content(vault, item))
        assertEquals(setOf("${item.id}.enc", "index.box"), dir.list()!!.toSet())
        assertArrayEquals(data, vault().let { content(it, it.items.single()) })
    }

    // With a password the vault closes with the key ring; a download that ends meanwhile joins at the next open.
    @Test
    fun aDownloadFinishedWhileLockedJoinsLater() {
        ring.setMode(KeyRing.Mode.PASSWORD, "pw".toByteArray(), KeyRing.KdfParams(1, 1024, 1))
        val vault = vault()
        assertTrue(vault.opened)
        val item = vault.reserve("late.bin", "application/octet-stream", "")
        val out = vault.output(item)
        vault.close()
        ring.lock()
        assertTrue(vault.items.isEmpty())
        assertThrows(KeyRing.LockedException::class.java) { vault.reserve("x", "y", "") }
        out.use { it.write(byteArrayOf(7, 8)) }
        vault.receive(item)
        Thread.sleep(300)
        assertTrue("nothing written while locked", vault.items.isEmpty())

        ring.unlock("pw".toByteArray())
        vault.open()
        waitFor("joined") { vault.items.size == 1 }
        waitFor("index saved") { File(dir, "index.box").exists() }
        Thread.sleep(300)
        assertEquals(1, vault().items.size)
        assertArrayEquals(byteArrayOf(7, 8), content(vault, vault.items.single()))
    }
}
