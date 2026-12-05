package dev.antite.browser.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class EngineUpdatesTest {
    @Test
    fun indexReadUsesOnlyStreamMethodsAvailableOnAndroid11() {
        val bytes = byteArrayOf(1, 2, 3)
        val input = object : ByteArrayInputStream(bytes) {
            override fun readNBytes(len: Int): ByteArray = throw NoSuchMethodError("Android API 30 InputStream.readNBytes")

            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 1))
        }
        assertArrayEquals(bytes, EngineUpdates.readLimited(input, 3))
    }

    @Test
    fun indexUpToTheLimitIsRead() {
        val bytes = ByteArray(100) { it.toByte() }
        assertArrayEquals(bytes, EngineUpdates.readLimited(ByteArrayInputStream(bytes), 100))
    }

    @Test
    fun largerAnswerIsRefused() {
        assertThrows(IOException::class.java) { EngineUpdates.readLimited(ByteArrayInputStream(ByteArray(101)), 100) }
    }
}
