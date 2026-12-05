package dev.antite.browser

import dev.antite.keys.BackupCipher
import dev.antite.keys.CoreKey
import dev.antite.keys.KeyRing
import dev.antite.keys.WrongPasswordException
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class BackupPasswordCheckTest {
    private fun derive(password: ByteArray, salt: ByteArray): CoreKey =
        CoreKey.import(MessageDigest.getInstance("SHA-512").digest(password + salt))

    private fun check(password: String, correct: Boolean) {
        val out = ByteArrayOutputStream()
        BackupCipher.encrypt(out, "right".toCharArray(), KeyRing.Kdf { bytes, salt, _ -> derive(bytes, salt) }).use { it.write(42) }
        var derived: CoreKey? = null
        val kdf = KeyRing.Kdf { bytes, salt, _ -> derive(bytes, salt).also { derived = it } }
        val input = ByteArrayInputStream(out.toByteArray())
        try {
            if (correct) checkBackupPassword(input, password.toCharArray(), kdf)
            else assertThrows(WrongPasswordException::class.java) { checkBackupPassword(input, password.toCharArray(), kdf) }
            assertTrue("The derived backup key is still open", checkNotNull(derived).closed)
        } finally {
            derived?.close()
        }
    }

    @Test
    fun releasesTheKeyAfterACorrectPassword() = check("right", true)

    @Test
    fun releasesTheKeyAfterAWrongPassword() = check("wrong", false)
}
