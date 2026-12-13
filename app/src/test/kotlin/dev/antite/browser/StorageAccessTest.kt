package dev.antite.browser

import dev.antite.keys.KeyMode
import org.junit.Assert.assertEquals
import org.junit.Test

class StorageAccessTest {
    private fun attempt(mode: KeyMode, stop: String = ""): List<String> {
        val steps = mutableListOf<String>()
        fun check(step: String, next: () -> Unit) {
            steps += step
            if (step != stop) next()
        }
        confirmStorageAccess(mode, { check("password", it) }, { check("device", it) }) { steps += "open" }
        return steps
    }

    @Test
    fun usesTheSelectedKeyModeOnEveryRequest() {
        assertEquals(listOf("device", "open"), attempt(KeyMode.DEVICE))
        assertEquals(listOf("password", "open"), attempt(KeyMode.PASSWORD))
        assertEquals(listOf("password", "device", "open"), attempt(KeyMode.BOTH))
        assertEquals(listOf("password"), attempt(KeyMode.BOTH, "password"))
        assertEquals(listOf("password", "device"), attempt(KeyMode.BOTH, "device"))
    }
}
