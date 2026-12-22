package dev.antite.browser.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest

class UpdateDownloadTest {
    @get:Rule val tmp = TemporaryFolder()
    private val bytes = "release".toByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val apk = Artifact(listOf("https://example.com/app.apk"), bytes.size.toLong(), digest)

    @Test fun secondRequestIsRejectedUntilTheFirstOneFinishes() {
        val state = UpdateState()
        assertEquals(true, state.begin())
        state.report(42)
        assertEquals(false, state.begin())
        assertEquals(42, state.progress.value)
        state.finish()
        assertEquals(true, state.begin())
    }

    @Test fun retryAfterCancellingInstallerDoesNotDownloadTwice() {
        var requests = 0
        val fetch = Fetcher { requests++; bytes.inputStream() }
        val file = tmp.newFile()
        repeat(2) { downloadVerified(fetch, apk, file) {} }
        assertEquals(1, requests)
    }

    @Test fun corruptedOrIncompleteCacheMustBeReplaced() {
        val file = tmp.newFile()
        for (bad in listOf("changed", "part")) {
            file.writeText(bad)
            assertThrows(IOException::class.java) { downloadVerified(Fetcher { throw IOException() }, apk, file) {} }
            downloadVerified(Fetcher { bytes.inputStream() }, apk, file) {}
            assertEquals("release", file.readText())
        }
    }
}
