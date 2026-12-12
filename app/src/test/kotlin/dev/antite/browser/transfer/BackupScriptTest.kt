package dev.antite.browser.transfer

import dev.antite.browser.backupPassword
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.HistoryStore
import dev.antite.browser.data.MediaVault
import dev.antite.browser.data.Tab
import dev.antite.browser.data.TabStore
import dev.antite.browser.data.VaultFileId
import dev.antite.browser.data.VaultFolderId
import dev.antite.browser.data.VaultIndex
import dev.antite.keys.BackupCipher
import dev.antite.keys.CategoryKeys
import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
import dev.antite.keys.DeviceKeys
import dev.antite.keys.HistoryKeys
import dev.antite.keys.CoreKey
import dev.antite.keys.KeyRing
import dev.antite.keys.RealDisk
import dev.antite.keys.SyllablePhrase
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

// The script in QA.md opens what the browser writes: a backup made here the way DataTransfer makes one, with every
// cipher in use, comes out readable.
class BackupScriptTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val script = File("src/main/assets/backup/open_antite.py").absoluteFile
    private val work = CategoryId("work")

    private fun pythonReady() = try {
        ProcessBuilder("python3", "-c", "from cryptography.hazmat.primitives.kdf.argon2 import Argon2id").start().waitFor() == 0
    } catch (e: java.io.IOException) {
        false
    }

    @Test
    fun theScriptOpensABackup() {
        assumeTrue("python3 with cryptography >= 44", pythonReady())
        val root = File(tmp.root, "data").apply { mkdirs() }
        val disk = RealDisk(root)
        val history = CoreKey.random()
        val vault = CoreKey.random()
        val secrets = CoreKey.random()
        val keys = CategoryKeys(disk, File(root, "files/history/keys"), { op -> op(history) }, cipher = { Cipher256.XCHACHA })
        HistoryStore(disk, File(root, "files/history"), keys::key, { Cipher256.CASCADE }).apply {
            visit(null, "https://home.example/", "Home")

        }
        val device = object : DeviceKeys {
            override fun wrap(alias: String, plain: ByteArray) = plain
            override fun unwrap(alias: String, blob: ByteArray) = blob
            override fun destroy(alias: String) = Unit
        }
        val protection = HistoryKeys(disk, File(root, "files/" + HistoryKeys.DIRECTORY), device)
        HistoryStore(disk, File(root, "files/history"), keys::key, { Cipher256.CASCADE }, protection).apply {
            visit(work, "https://work.example/", "Work")
            title(work, "https://work.example/", "Work page")
            close()
        }
        val generation = checkNotNull(protection.current(work.value))
        val tab = Tab.create(false).apply { url = "https://tab.example/"; title = "Tab"; category = work }
        val picture = Random(1).nextBytes(3000)
        TabStore(disk, File(root, "files"), keys::key, { Cipher256.AES }).apply {
            save(listOf(tab), tab)
            flush()
            writeThumb("work", tab.id, picture)
        }
        val content = Random(2).nextBytes(150_000)
        val id = VaultFileId(77)
        val fileKey = CoreKey.random()
        val box = fileKey.wrapUnder(vault, Cipher256.XCHACHA, "antite-vault-file-$id".toByteArray())
        File(root, "files/vault").mkdirs()
        dev.antite.keys.VaultFile.writer(FileOutputStream(File(root, "files/vault/$id.enc")), Cipher256.CASCADE, fileKey).use { it.write(content) }
        val items = listOf(MediaVault.Item(id, "clip.bin", "application/octet-stream", content.size.toLong(), 1, "", VaultFolderId(5)))
        val folders = listOf(MediaVault.Folder(VaultFolderId(5), "Films"))
        File(root, "files/vault/index.box").writeBytes(Ciphers.box(Cipher256.AES, vault, VaultIndex.encode(items, folders, mapOf(id to box)), "antite-vault-index".toByteArray()))

        val phrase = SyllablePhrase.generate(12).joinToString(" ")
        val backup = File(tmp.root, "b.antite")
        BackupCipher.params = KeyRing.KdfParams(1, 1024, 2)
        val kdf = KeyRing.Kdf { p, s, params -> CoreKey.derive(p, s, params) }
        FileOutputStream(backup).use { out ->
            val sealed = BackupCipher.encrypt(out, backupPassword(phrase), kdf, Cipher256.XCHACHA, "# QA\nnotes".toByteArray())
            ZipOutputStream(sealed).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write("{\"format\":3}".toByteArray())
                root.walkTopDown().filter { it.isFile }.forEach { f ->
                    zip.putNextEntry(ZipEntry(f.relativeTo(root).path))
                    zip.write(if (f == generation.box) protection.exportBox(generation) else f.readBytes())
                }
                for ((d, k) in listOf("history" to history, "vault" to vault, "secrets" to secrets)) {
                    zip.putNextEntry(ZipEntry("keyring/$d"))
                    zip.write(sealed.sealKey(k))
                }
            }
        }

        val out = File(tmp.root, "out")
        // Typed as a person might: other case and signs between the syllables.
        val typed = phrase.uppercase().replace(' ', '-')
        val p = ProcessBuilder("python3", "-I", script.path, backup.path, out.path).redirectErrorStream(true)
            .apply { environment()["ANTITE_PASSWORD"] = typed }.start()
        val log = p.inputStream.bufferedReader().readText()
        assertEquals(log, 0, p.waitFor())
        val readable = File(out, "readable")
        assertTrue(File(readable, "history/${HistoryStore.NONE}.json").readText().contains("https://home.example/"))
        assertTrue(File(readable, "history/work.json").readText().contains("Work page"))
        assertTrue(File(readable, "tabs/work.json").readText().contains("https://tab.example/"))
        assertArrayEquals(picture, File(readable, "tabs/work/${tab.id}.jpg").readBytes())
        val restored = File(readable, "vault/Films/clip.bin")
        assertArrayEquals(content, restored.readBytes())
        if (Files.getFileStore(out.toPath()).supportsFileAttributeView("posix")) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(out.toPath()))
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(restored.toPath()))
        }
    }
}
