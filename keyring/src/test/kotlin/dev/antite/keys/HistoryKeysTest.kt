package dev.antite.keys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.io.IOException

class HistoryKeysTest {
    @Test
    fun aCutWhileReplacingHistoryKeepsOneReadableGeneration() {
        for (cut in CrashDisk.Cut.entries) {
            check((0..100).any { checkCut(cut, it) }) { "rotation did not finish for $cut" }
        }
    }

    private fun checkCut(cut: CrashDisk.Cut, step: Int): Boolean {
        val disk = CrashDisk()
        val active = mutableMapOf<String, ByteArray>()
        val device = object : DeviceKeys {
            override fun wrap(alias: String, plain: ByteArray): ByteArray {
                disk.step()
                active[alias] = plain.copyOf()
                return plain
            }

            override fun unwrap(alias: String, blob: ByteArray): ByteArray =
                active[alias] ?: throw IOException("key destroyed")

            override fun destroy(alias: String) {
                disk.step()
                active.remove(alias)
            }
        }
        val keys = HistoryKeys(disk, File("/files/history"), device)
        val cipher = Cipher256.XCHACHA
        return CoreKey.random().use { wrapping ->
            fun publish(value: Byte) = keys.publish("work", wrapping, cipher) { path, key ->
                SealedFile(disk, path, byteArrayOf()).write(key, cipher, byteArrayOf(value))
            }
            val first = publish(1)
            disk.settle()
            disk.dieAt = step
            val completed = try {
                keys.prune("work", publish(2))
                true
            } catch (_: CrashDisk.Death) {
                disk.restart(cut)
                false
            }
            val current = checkNotNull(keys.current("work"))
            keys.prune("work", current)
            keys.open("work", current, wrapping).use { key ->
                val expected = if (first.log == current.log) 1.toByte() else 2.toByte()
                assertArrayEquals(byteArrayOf(expected), SealedFile(disk, current.log, byteArrayOf()).read(key))
            }
            assertEquals(1, active.size)
            completed
        }
    }
}
