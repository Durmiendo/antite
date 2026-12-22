package dev.antite.browser.transfer

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.browser.data.TabStore
import dev.antite.browser.data.TabBoxes
import dev.antite.browser.data.SecretBox
import dev.antite.browser.data.HistoryStore
import dev.antite.browser.data.Secure
import dev.antite.browser.data.Vault
import dev.antite.keys.BackupCipher
import dev.antite.keys.Cipher256
import dev.antite.keys.Ciphers
import dev.antite.keys.CategoryKeys
import dev.antite.keys.Disk
import dev.antite.keys.CoreKey
import dev.antite.keys.HistoryKeys
import dev.antite.keys.KeyRing
import dev.antite.keys.VaultFile
import dev.antite.keys.WrongPasswordException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class DataTransferTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: File
    private lateinit var src: File
    private lateinit var dst: File
    private val cookies = Random(7).nextBytes(3 * BackupCipher.CHUNK + 123)
    private val tabs = """{"tabs":[{"id":1,"url":"https://example.com/"}],"selected":1}"""
    // Each side has its own key ring where the app keeps it, with Keystore aliases of the tests' own.
    private lateinit var srcRing: KeyRing
    private lateinit var dstRing: KeyRing

    @Before
    fun setUp() {
        BackupCipher.params = KeyRing.KdfParams(1, 64, 1)
        base = File(context.cacheDir, "transfer-test").apply { deleteRecursively(); mkdirs() }
        src = File(base, "src")
        dst = File(base, "dst")
        write(src, "files/tabs.json", tabs.toByteArray())
        write(src, "files/mozilla/x.default/cookies.sqlite", cookies)
        write(src, "shared_prefs/antite.xml", "<map/>".toByteArray())
        File(src, "files/empty").mkdirs()
        write(src, "cache/junk", "junk".toByteArray())
        srcRing = KeyRing(Secure.disk(context), File(src, "files/keys"), Secure.Keystore, Secure.Argon2, "antite-test-src").apply { create() }
        dstRing = KeyRing(Secure.disk(context), File(dst, "files/keys"), Secure.Keystore, Secure.Argon2, "antite-test-dst").apply { create() }
        vault(File(src, "databases/vault.db"))
        write(dst, "files/old.txt", "old".toByteArray())
        write(dst, "cache/stale", "stale".toByteArray())
    }

    @After
    fun tearDown() {
        base.deleteRecursively()
        for (prefix in listOf("antite-test-src", "antite-test-dst")) for (d in KeyRing.DOMAINS) for (gen in 1..5) {
            runCatching { Secure.Keystore.destroy("$prefix-$d-$gen") }
        }
    }

    private fun seal(plain: String) = SecretBox.seal(srcRing.key(KeyRing.SECRETS), Cipher256.AES, plain)

    private fun write(root: File, rel: String, bytes: ByteArray) {
        File(root, rel).apply { parentFile!!.mkdirs() }.writeBytes(bytes)
    }

    private fun vault(file: File) {
        file.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            vaultSchema(db)
            login(db, seal("pw-alice"))
            db.execSQL("INSERT INTO addresses (guid, data, used) VALUES ('h', ?, 0)", arrayOf(seal("{\"name\":\"Ivan\"}")))
            db.execSQL("INSERT INTO cards (guid, number, last4, used) VALUES ('c', ?, '1111', 0)", arrayOf(seal("4111111111111111")))
        }
    }

    private fun vaultSchema(db: SQLiteDatabase) {
        Vault.get(context).onCreate(db)
        db.version = Vault.VERSION
    }

    private fun login(db: SQLiteDatabase, password: String) {
        db.execSQL("INSERT INTO logins (guid, origin, host, username, password, created, used) " +
            "VALUES ('a', 'https://example.com', 'example.com', 'alice', ?, 0, 0)", arrayOf(password))
    }

    private fun column(file: File, table: String, column: String): Map<String, String> =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT guid, $column FROM $table", null).use { c ->
                buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
            }
        }

    private fun export(password: String): ByteArray {
        val out = ByteArrayOutputStream()
        DataTransfer.export(context, src, out, password.toCharArray(), srcRing) {}
        return out.toByteArray()
    }

    private fun import(backup: ByteArray, password: String) =
        DataTransfer.import(context, dst, ByteArrayInputStream(backup), backup.size.toLong(), password.toCharArray(), dstRing) {}

    @Test
    fun cancellingSecondCategoryLeavesCurrentProfile() {
        val names = setOf("test-transfer-one", "test-transfer-two")
        val labels = names.associateBy { "Label $it" }
        val rows = org.json.JSONArray()
        for ((label, id) in labels) rows.put(org.json.JSONObject().put("id", id).put("name", label))
        write(src, "shared_prefs/antite.xml", """<map><string name="tabCategories">$rows</string></map>""".toByteArray())
        for (name in names) {
            val ring = Secure.categoryRing(context, name, File(src, "files/history/keys/locked-$name"))
            ring.create(KeyRing.Mode.PASSWORD, name.toByteArray())
            ring.lock()
        }
        val backup = export("secret")
        val asked = mutableListOf<String>()
        val error = assertThrows(java.io.IOException::class.java) {
            DataTransfer.import(context, dst, ByteArrayInputStream(backup), backup.size.toLong(),
                "secret".toCharArray(), dstRing, unlock = { name, ring ->
                    asked += name
                    if (asked.size == 2) throw java.io.IOException("cancelled")
                    ring.unlock(labels.getValue(name).toByteArray())
                }) {}
        }
        assertEquals("cancelled", error.message)
        assertEquals(labels.keys, asked.toSet())
        assertEquals("old", File(dst, "files/old.txt").readText())
        assertFalse(File(dst, "transfer.commit").exists())
        assertFalse(File(dst, "transfer-in").exists())
    }

    @Test
    fun importWithAMissingCategoryDeviceKeyLeavesTheCurrentProfile() {
        val category = "test-transfer-missing-device-key"
        val prefix = Secure.categoryKeyPrefix(category)
        val domain = dev.antite.keys.CategoryKeys.DATA
        val dir = File(src, "files/history/keys/locked-$category")
        val key = "$prefix-$domain-1"
        try {
            KeyRing(Secure.disk(context), dir, Secure.Keystore, Secure.Argon2, prefix,
                domains = listOf(domain), first = listOf(domain)).apply { create(); lock() }
            val backup = export("secret")
            Secure.Keystore.destroy(key)

            val error = org.junit.Assert.assertThrows(java.io.IOException::class.java) { import(backup, "secret") }
            assertTrue(error.message.orEmpty().contains(category))
            assertEquals("old", File(dst, "files/old.txt").readText())
            assertFalse(File(dst, "transfer.commit").exists())
            assertFalse(File(dst, "transfer-in").exists())
        } finally {
            Secure.Keystore.destroy(key)
        }
    }

    @Test
    fun migrationDuringBackupKeepsTheSealedSnapshot() {
        val disk = Secure.disk(context)
        val dir = File(src, "files/tabs")
        val keys = CategoryKeys(disk, File(src, "files/history/keys"),
            { action -> srcRing.withKey(KeyRing.HISTORY, action) }, { Cipher256.AES })
        try {
            val old = TabStore(disk, File(src, "files"), keys::key, { Cipher256.AES })
            assertEquals(1, old.load(listOf("-")).tabs.size)
            val legacy = File(dir, "-.tabs")
            val original = legacy.readBytes()
            val during = object : Disk by disk {
                override fun children(dir: File): List<File> {
                    if (dir == src && legacy.exists()) TabBoxes(disk, legacy.parentFile!!).load("-", keys.key("-"))
                    return disk.children(dir)
                }
            }
            val out = ByteArrayOutputStream()
            DataTransfer.export(context, src, out, "secret".toCharArray(), srcRing, during) {}
            assertFalse(legacy.exists())
            import(out.toByteArray(), "secret")
            assertArrayEquals(original, File(dst, "files/tabs/-.tabs").readBytes())
        } finally {
            keys.lock()
        }
    }

    @Test
    fun saveWhileStreamingArchiveKeepsOriginalSnapshot() {
        val disk = Secure.disk(context)
        val keys = CategoryKeys(disk, File(src, "files/history/keys"),
            { action -> srcRing.withKey(KeyRing.HISTORY, action) }, { Cipher256.AES })
        try {
            val store = TabStore(disk, File(src, "files"), keys::key, { Cipher256.AES }, redb = true)
            val tab = store.load(listOf("-")).tabs.single().tab
            val boxes = TabBoxes(disk, File(src, "files/tabs"))
            val original = boxes.export().getValue("-")
            val out = ByteArrayOutputStream()
            var saved = false
            DataTransfer.export(context, src, out, "secret".toCharArray(), srcRing) {
                if (!saved) {
                    tab.url = "https://example.com/after"
                    saved = kotlinx.coroutines.runBlocking { store.save(listOf(tab), tab).await() }
                    assertTrue(saved)
                }
            }
            assertTrue(saved)
            assertFalse(original.contentEquals(boxes.read("-")))
            import(out.toByteArray(), "secret")
            assertArrayEquals(original, File(dst, "files/tabs/-.tabs").readBytes())
        } finally {
            keys.lock()
        }
    }

    @Test
    fun redbSnapshotTravelsAsSealedCategoryFile() {
        val disk = Secure.disk(context)
        fun restore(root: File, ring: KeyRing) {
            val keys = CategoryKeys(disk, File(root, "files/history/keys"),
                { action -> ring.withKey(KeyRing.HISTORY, action) }, { Cipher256.AES })
            try {
                val store = TabStore(disk, File(root, "files"), keys::key, { Cipher256.AES }, redb = true)
                assertEquals("https://example.com/", store.load(listOf("-")).tabs.single().tab.url)
            } finally {
                keys.lock()
            }
        }
        restore(src, srcRing)
        val box = TabBoxes(disk, File(src, "files/tabs")).export().getValue("-")
        import(export("secret"), "secret")
        assertFalse(File(dst, "files/tabs/sessions.redb").exists())
        assertArrayEquals(box, File(dst, "files/tabs/-.tabs").readBytes())
        restore(dst, dstRing)
        assertFalse(File(dst, "files/tabs/-.tabs").exists())
    }

    @Test
    fun roundTripRestoresEverything() {
        import(export("secret"), "secret")

        assertEquals(tabs, File(dst, "files/tabs.json").readText())
        assertArrayEquals(cookies, File(dst, "files/mozilla/x.default/cookies.sqlite").readBytes())
        assertEquals("<map/>", File(dst, "shared_prefs/antite.xml").readText())
        assertTrue(File(dst, "files/empty").isDirectory)
        assertFalse("cache is not exported", File(dst, "cache/junk").exists())
        assertFalse("stale cache is cleared", File(dst, "cache/stale").exists())
        assertFalse("old data is replaced", File(dst, "files/old.txt").exists())
        assertFalse(File(dst, "transfer-in").exists())

        // The secrets stay sealed as they were; this side now has the same data keys, under its own device key.
        val v = File(dst, "databases/vault.db")
        val logins = column(v, "logins", "password")
        assertEquals(column(File(src, "databases/vault.db"), "logins", "password"), logins)
        val k = dstRing.key(KeyRing.SECRETS)
        assertEquals("pw-alice", SecretBox.open(k, logins.getValue("a")))
        assertEquals("{\"name\":\"Ivan\"}", SecretBox.open(k, column(v, "addresses", "data").getValue("h")))
        assertEquals("4111111111111111", SecretBox.open(k, column(v, "cards", "number").getValue("c")))
        for (d in KeyRing.DOMAINS) assertArrayEquals(srcRing.key(d).print(), dstRing.key(d).print())
        assertTrue("the key files of this side stay its own", File(dst, "files/keys/vault.json").readText().contains("\"gen\":2"))
        assertFalse(File(dst, "keyring").exists())
    }

    // A backup from before the key ring: no data keys inside, the secrets in the open.
    @Test
    fun oldBackupGetsItsSecretsSealedHere() {
        val db = File(base, "old-vault.db")
        SQLiteDatabase.openOrCreateDatabase(db, null).use {
            vaultSchema(it)
            login(it, "pw-alice")
        }
        val out = ByteArrayOutputStream()
        ZipOutputStream(BackupCipher.encrypt(out, "secret".toCharArray(), Secure.Argon2)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(("{\"format\":1,\"package\":\"${context.packageName}\"}").toByteArray())
            zip.putNextEntry(ZipEntry("databases/vault.db"))
            zip.write(db.readBytes())
            zip.closeEntry()
        }
        val before = dstRing.key(KeyRing.SECRETS).print()
        import(out.toByteArray(), "secret")
        val stored = column(File(dst, "databases/vault.db"), "logins", "password").getValue("a")
        assertNotEquals("pw-alice", stored)
        assertEquals("pw-alice", SecretBox.open(dstRing.key(KeyRing.SECRETS), stored))
        assertArrayEquals("this side keeps its own keys", before, dstRing.key(KeyRing.SECRETS).print())
    }

    @Test
    fun rawAndBoxedLegacyRingKeysAreImported() {
        for (format in 1..2) {
            val raw = Random(format).nextBytes(Cipher256.KEY)
            CoreKey.import(raw.copyOf()).use { key ->
                val out = ByteArrayOutputStream()
                val writer = BackupCipher.encrypt(out, "secret".toCharArray(), Secure.Argon2)
                val carriedKey = if (format == 1) raw else writer.sealKey(key)
                ZipOutputStream(writer).use { zip ->
                    zip.putNextEntry(ZipEntry("manifest.json"))
                    zip.write("""{"format":$format,"package":"${context.packageName}"}""".toByteArray())
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("keyring/${KeyRing.SECRETS}"))
                    zip.write(carriedKey)
                    zip.closeEntry()
                }
                import(out.toByteArray(), "secret")
                assertArrayEquals("format $format", key.print(), dstRing.key(KeyRing.SECRETS).print())
            }
        }
    }

    @Test
    fun secureStorageFileSurvivesTheTransfer() {
        val photo = Random(9).nextBytes(2 * VaultFile.CHUNK + 77)
        val key = Ciphers.randomBytes(Cipher256.KEY)
        File(src, "files/vault").mkdirs()
        VaultFile.writer(File(src, "files/vault/7.enc").outputStream(), Cipher256.XCHACHA, CoreKey.import(key.copyOf())).use { it.write(photo) }
        import(export("secret"), "secret")
        val moved = File(dst, "files/vault/7.enc")
        assertArrayEquals(File(src, "files/vault/7.enc").readBytes(), moved.readBytes())
        assertArrayEquals(photo, VaultFile.Reader(Secure.disk(context), moved, CoreKey.import(key.copyOf())).stream().use { it.readBytes() })
    }

    @Test
    fun engineIsNeitherExportedNorReplaced() {
        write(src, "files/engines/old-engine/ready", byteArrayOf())
        write(dst, "files/engines/current/ready", byteArrayOf())
        write(dst, "files/engines/active", "current".toByteArray())
        import(export("secret"), "secret")
        assertFalse(File(dst, "files/engines/old-engine").exists())
        assertTrue(File(dst, "files/engines/current/ready").exists())
        assertEquals("current", File(dst, "files/engines/active").readText())
        assertEquals(tabs, File(dst, "files/tabs.json").readText())
    }

    @Test
    fun updateSourcesAndDebugInstallAreNotImported() {
        val source = "<map><string name=\"updateSource\">other</string><boolean name=\"debugInstall\" value=\"true\" /></map>"
        write(src, "shared_prefs/engines.xml", source.toByteArray())
        write(src, "shared_prefs/engines.xml.bak", source.toByteArray())
        write(src, "shared_prefs/antite.xml", "<map><boolean name=\"homeButton\" value=\"true\" /></map>".toByteArray())
        write(dst, "shared_prefs/engines.xml", "<map><string name=\"updateSource\">builtin</string></map>".toByteArray())
        import(export("secret"), "secret")
        assertEquals("<map><string name=\"updateSource\">builtin</string></map>",
            File(dst, "shared_prefs/engines.xml").readText())
        assertFalse(File(dst, "shared_prefs/engines.xml.bak").exists())
        assertTrue(File(dst, "shared_prefs/antite.xml").readText().contains("homeButton"))
    }

    @Test
    fun importRejectsAnAlternateSpellingOfAnEntryPath() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(BackupCipher.encrypt(out, "secret".toCharArray(), Secure.Argon2)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"format":3,"package":"${context.packageName}"}""".toByteArray())
            zip.putNextEntry(ZipEntry("files/./sample.txt"))
            zip.write("sample".toByteArray())
        }
        assertThrows(java.io.IOException::class.java) { import(out.toByteArray(), "secret") }
        assertEquals("old", File(dst, "files/old.txt").readText())
        assertFalse(File(dst, "files/sample.txt").exists())
    }

    @Test
    fun backupWithNewerDatabaseChangesNothing() {
        File(src, "databases").mkdirs()
        SQLiteDatabase.openOrCreateDatabase(File(src, "databases/antite.db"), null).use { it.version = 99 }
        val backup = export("secret")
        assertThrows(java.io.IOException::class.java) { import(backup, "secret") }
        assertEquals("old", File(dst, "files/old.txt").readText())
        assertFalse(File(dst, "files/tabs.json").exists())
    }

    @Test
    fun currentBackupWithoutItsKeysKeepsTheExistingProfile() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(BackupCipher.encrypt(out, "secret".toCharArray(), Secure.Argon2)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"format":3,"package":"${context.packageName}"}""".toByteArray())
            zip.closeEntry()
        }
        assertThrows(java.io.IOException::class.java) { import(out.toByteArray(), "secret") }
        assertEquals("old", File(dst, "files/old.txt").readText())
    }

    @Test
    fun corruptEncryptedSecretsAreDetectedBeforeReplacingTheProfile() {
        val source = File(src, "databases/vault.db")
        SQLiteDatabase.openDatabase(source.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("UPDATE logins SET password = 'AAAA'")
        }
        assertThrows(java.io.IOException::class.java) { import(export("secret"), "secret") }
        assertEquals("old", File(dst, "files/old.txt").readText())
        assertFalse(File(dst, "databases/vault.db").exists())
    }

    @Test
    fun databaseWithTheRightVersionButWrongSchemaIsRejected() {
        val file = File(src, "databases/antite.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { it.version = dev.antite.browser.data.Db.VERSION }
        assertThrows(java.io.IOException::class.java) { import(export("secret"), "secret") }
        assertEquals("old", File(dst, "files/old.txt").readText())
    }

    @Test
    fun protectedHistoryOpensAfterTransferToANewRing() {
        val disk = Secure.disk(context)
        fun history(root: File, ring: KeyRing, protection: HistoryKeys): HistoryStore {
            val dir = File(root, "files/history")
            val categories = CategoryKeys(disk, File(dir, "keys"), { ring.withKey(KeyRing.HISTORY, it) }, { Cipher256.XCHACHA })
            return HistoryStore(disk, dir, categories::key, { Cipher256.XCHACHA }, protection)
        }
        val source = HistoryKeys(disk, File(src, "files/${HistoryKeys.DIRECTORY}"), Secure.Keystore)
        val target = HistoryKeys(disk, File(dst, "files/${HistoryKeys.DIRECTORY}"), Secure.Keystore)
        val url = "https://example.com/"
        try {
            val before = history(src, srcRing, source)
            before.visit(null, url, "Test")
            before.close()
            import(export("secret"), "secret")
            val after = history(dst, dstRing, target)
            assertEquals(listOf(url), after.list(listOf(null), null, 10).map { it.url })
            after.close()
        } finally {
            source.erase(HistoryStore.NONE)
            target.erase(HistoryStore.NONE)
        }
    }

    @Test
    fun exportLeavesSourceUntouched() {
        val before = column(File(src, "databases/vault.db"), "logins", "password")
        export("secret")
        assertEquals(before, column(File(src, "databases/vault.db"), "logins", "password"))
        assertFalse(File(src, "transfer-out").exists())
    }

    @Test
    fun wrongPasswordChangesNothing() {
        val backup = export("secret")
        assertThrows(WrongPasswordException::class.java) { import(backup, "nope") }
        assertEquals("old", File(dst, "files/old.txt").readText())
        assertFalse(File(dst, "files/tabs.json").exists())
        assertFalse(File(dst, "transfer-in").exists())
    }

    @Test
    fun damagedFileChangesNothing() {
        val backup = export("secret")
        backup[backup.size - 100] = (backup[backup.size - 100].toInt() xor 1).toByte()
        assertThrows(WrongPasswordException::class.java) { import(backup, "secret") }
        assertEquals("old", File(dst, "files/old.txt").readText())
        assertFalse(File(dst, "files/tabs.json").exists())
    }

    // Keys never leave the core: the same key seals a fixed text into the same bytes.
    private fun CoreKey.print() = Ciphers.seal(Cipher256.XCHACHA, this, ByteArray(24), "key print".toByteArray(), ByteArray(16))
}
