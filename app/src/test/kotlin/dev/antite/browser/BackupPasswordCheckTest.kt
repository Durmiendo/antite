package dev.antite.browser

import dev.antite.keys.BackupCipher
import dev.antite.keys.CoreKey
import dev.antite.keys.KeyRing
import dev.antite.keys.WrongPasswordException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.security.MessageDigest

class BackupPasswordCheckTest {
    private fun derive(password: ByteArray, salt: ByteArray): CoreKey =
        CoreKey.import(MessageDigest.getInstance("SHA-512").digest(password + salt))

    @Test
    fun acceptsLiteralAndNormalizedSyllables() {
        val phrase = dev.antite.keys.SyllablePhrase.generate(12)
        val typed = phrase.joinToString("-").uppercase()
        val kdf = KeyRing.Kdf { bytes, salt, _ -> derive(bytes, salt) }
        for (original in listOf(typed, phrase.joinToString(" "))) {
            val out = ByteArrayOutputStream()
            BackupCipher.encrypt(out, original.toCharArray(), kdf).use { it.write(42) }
            var attempts = 0
            val accepted = verifiedPassword(typed, kdf) { attempts++; ByteArrayInputStream(out.toByteArray()) }
            assertTrue(original.toCharArray().contentEquals(accepted))
            org.junit.Assert.assertEquals(if (original == typed) 1 else 2, attempts)
        }
    }

    private fun backup(): ByteArray {
        val out = ByteArrayOutputStream()
        BackupCipher.encrypt(out, "right".toCharArray(), KeyRing.Kdf { bytes, salt, _ -> derive(bytes, salt) }).use { it.write(42) }
        return out.toByteArray()
    }

    private fun check(password: String, data: ByteArray, failure: Class<out Throwable>? = null,
                      interrupted: Boolean = false, expectKey: Boolean = true) {
        var derived: CoreKey? = null
        val kdf = KeyRing.Kdf { bytes, salt, _ -> derive(bytes, salt).also { derived = it } }
        var closed = false
        val input = object : FilterInputStream(ByteArrayInputStream(data)) {
            private fun checkRead() {
                if (interrupted && derived != null) throw CancellationException("reading the backup cancelled")
            }

            override fun read(): Int {
                checkRead()
                return super.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                checkRead()
                return super.read(b, off, len)
            }

            override fun close() {
                closed = true
                super.close()
            }
        }
        try {
            val verify = { checkBackupPassword(input, password.toCharArray(), kdf) }
            if (failure == null) verify() else assertThrows(failure) { verify() }
            assertTrue("The backup stream is still open", closed)
            if (expectKey) assertTrue("The derived backup key is still open", checkNotNull(derived).closed)
            else assertNull(derived)
        } finally {
            derived?.close()
        }
    }

    @Test
    fun releasesTheKeyAfterACorrectPassword() = check("right", backup())

    @Test
    fun releasesTheKeyAfterAWrongPassword() = check("wrong", backup(), WrongPasswordException::class.java)

    @Test
    fun closesTheSourceBeforeDerivingAKeyWhenTheHeaderIsInvalid() =
        check("right", byteArrayOf(1, 2), IOException::class.java, expectKey = false)

    @Test
    fun releasesTheKeyAfterADamagedChunk() {
        val data = backup()
        data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
        check("right", data, WrongPasswordException::class.java)
    }

    @Test
    fun releasesTheKeyAfterATruncatedChunk() {
        val data = backup()
        check("right", data.copyOf(data.size - 1), WrongPasswordException::class.java)
    }

    @Test
    fun releasesTheKeyAfterCancellationDuringRead() =
        check("right", backup(), CancellationException::class.java, interrupted = true)
}
