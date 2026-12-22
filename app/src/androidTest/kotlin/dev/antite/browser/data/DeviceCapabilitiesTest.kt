package dev.antite.browser.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.keys.KeyCore
import java.security.KeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceCapabilitiesTest {
    @Test
    fun repeatedChecksLeaveNoTemporaryKeys() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val count = KeyCore.keyCount()
        repeat(2) {
            val results = DeviceCapabilities.check(context)
            println(results)
            assertEquals(Capability.entries.toSet(), results.keys)
            assertEquals(CheckResult.Passed, results[Capability.Wipe])
            assertEquals(CheckResult.Passed, results[Capability.Protect])
            assertTrue(results[Capability.Keystore] in setOf(
                CheckResult.Hardware, CheckResult.Software, CheckResult.Passed,
            ))
            assertFalse(results.containsValue(CheckResult.Cleanup))
            assertFalse(store.aliases().toList().any { it.startsWith("dev.antite.diagnostics.test.") })
            assertEquals(count, KeyCore.keyCount())
        }
    }
}
