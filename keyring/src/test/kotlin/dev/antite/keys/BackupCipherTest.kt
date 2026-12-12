package dev.antite.keys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.random.Random

class BackupCipherTest {
    private val asked = ArrayList<KeyRing.KdfParams>()
    private lateinit var kdf: KeyRing.Kdf

    @Before
    fun fastKdf() {
        kdf = KeyRing.Kdf { password, salt, params ->
            asked += params
            CoreKey.import(MessageDigest.getInstance("SHA-512").digest(password + salt + params.toString().toByteArray()))
        }
        BackupCipher.params = KeyRing.KdfParams(2, 64, 1)
    }

    private fun seal(plain: ByteArray, password: String): ByteArray {
        val out = ByteArrayOutputStream()
        BackupCipher.encrypt(out, password.toCharArray(), kdf).use { it.write(plain) }
        return out.toByteArray()
    }

    private fun open(sealed: ByteArray, password: String): ByteArray =
        BackupCipher.decrypt(ByteArrayInputStream(sealed), password.toCharArray(), kdf).use { it.readBytes() }

    @Test
    fun roundTripsAcrossChunkBoundaries() {
        for (size in listOf(0, 1, BackupCipher.CHUNK - 1, BackupCipher.CHUNK, BackupCipher.CHUNK + 1, 3 * BackupCipher.CHUNK + 7)) {
            val plain = Random(size).nextBytes(size)
            assertArrayEquals("size $size", plain, open(seal(plain, "пароль"), "пароль"))
        }
    }

    // The text in the open before the header (how to open the file without the browser) is passed over, short or long.
    @Test
    fun aTextBeforeTheHeaderIsPassedOver() {
        val plain = Random(3).nextBytes(5000)
        for (text in listOf("x", "short", "# How to open\n" + "q".repeat(70_000))) {
            val out = ByteArrayOutputStream()
            BackupCipher.encrypt(out, "pw".toCharArray(), kdf, preamble = text.toByteArray()).use { it.write(plain) }
            assertArrayEquals(text, plain, open(out.toByteArray(), "pw"))
        }
    }

    @Test
    fun wrongPasswordIsRejected() {
        val sealed = seal(Random(1).nextBytes(5000), "right")
        assertThrows(WrongPasswordException::class.java) { open(sealed, "wrong") }
    }

    @Test
    fun truncationAtChunkBoundaryIsRejected() {
        val sealed = seal(Random(2).nextBytes(2 * BackupCipher.CHUNK + 10), "p")
        val header = 42
        val firstChunk = 4 + BackupCipher.CHUNK + 16
        assertThrows(WrongPasswordException::class.java) { open(sealed.copyOf(header + firstChunk), "p") }
        assertThrows(WrongPasswordException::class.java) { open(sealed.copyOf(sealed.size - 1), "p") }
    }

    @Test
    fun corruptedByteIsRejected() {
        val sealed = seal(Random(3).nextBytes(10_000), "p")
        sealed[sealed.size / 2] = (sealed[sealed.size / 2].toInt() xor 1).toByte()
        assertThrows(WrongPasswordException::class.java) { open(sealed, "p") }
    }

    @Test
    fun trailingGarbageIsRejected() {
        val sealed = seal(Random(4).nextBytes(100), "p")
        assertThrows(WrongPasswordException::class.java) { open(sealed + byteArrayOf(0), "p") }
    }

    @Test
    fun foreignFileIsRejected() {
        assertThrows(IOException::class.java) { open("PK\u0003\u0004 not a backup at all".toByteArray(), "p") }
    }

    @Test
    fun hugeWorkIsRefusedBeforeDerivingTheKey() {
        for ((offset, value) in listOf(10 to 1000, 14 to 4 * 1024 * 1024, 14 to 0)) {
            val sealed = seal(byteArrayOf(1, 2, 3), "p")
            ByteBuffer.wrap(sealed).putInt(offset, value)
            asked.clear()
            val e = assertThrows(IOException::class.java) { open(sealed, "p") }
            assertEquals("bad header", e.message)
            assertTrue(asked.isEmpty())
        }
    }

    @Test
    fun keyComesFromTheParametersInTheFile() {
        val sealed = seal(byteArrayOf(5, 6), "p")
        BackupCipher.params = KeyRing.KdfParams(3, 128, 2)
        asked.clear()
        assertArrayEquals(byteArrayOf(5, 6), open(sealed, "p"))
        assertEquals(listOf(KeyRing.KdfParams(2, 64, 1)), asked)
    }

    @Test
    fun newFilesAreVersion3InXChaChaByDefault() {
        val sealed = seal(byteArrayOf(), "p")
        assertEquals(3, sealed[8].toInt())
        assertEquals(Cipher256.XCHACHA.id, sealed[9].toInt())
    }

    @Test
    fun everyCipherRoundTrips() {
        val plain = ByteArray(BackupCipher.CHUNK + 5) { (it % 241).toByte() }
        for (c in Cipher256.entries) {
            val out = ByteArrayOutputStream()
            BackupCipher.encrypt(out, "pw".toCharArray(), kdf, c).use { it.write(plain) }
            val sealed = out.toByteArray()
            assertEquals(c.id, sealed[9].toInt())
            assertArrayEquals(c.name, plain, open(sealed, "pw"))
        }
    }

    // The cipher byte is under the tag: another cipher named in the header does not open the file.
    @Test
    fun swappedCipherIsRejected() {
        val out = ByteArrayOutputStream()
        BackupCipher.encrypt(out, "pw".toCharArray(), kdf, Cipher256.CASCADE).use { it.write(byteArrayOf(1, 2, 3)) }
        for (other in listOf(Cipher256.AES, Cipher256.XCHACHA)) {
            val sealed = out.toByteArray().also { it[9] = other.id.toByte() }
            assertThrows(WrongPasswordException::class.java) { open(sealed, "pw") }
        }
    }

    // Written by build 16 (PBKDF2, 1000 rounds); old backups must still open.
    @Test
    fun version1BackupStillOpens() {
        val v1 = "414e54495445424b01000003e86013061dfd8431ed43a2546b34d52874d07ebf4c91150abc000000200884c4466c44c2dcdeab8dd0fc12e6d0daa0e58cf308f832d9c4b90662f6a1dc".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals("version 1 backup", String(open(v1, "old")))
        assertThrows(WrongPasswordException::class.java) { open(v1, "new") }
    }

    @Test
    fun version2BackupStillOpens() {
        val hex = "414e54495445424b02000000020000004001000102030405060708090a0b0c0d0e0f1011121314151617" +
            "0000002096259cf5fca5eaff6a19c1bdd13fd7faed711a644ebb098a5fc8ee6d21db7262"
        val fixture = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals("version 2 backup", String(open(fixture, "old")))
        assertEquals(listOf(KeyRing.KdfParams(2, 64, 1)), asked)
        assertThrows(WrongPasswordException::class.java) { open(fixture, "new") }
    }
}
