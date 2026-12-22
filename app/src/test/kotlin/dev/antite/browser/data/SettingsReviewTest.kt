package dev.antite.browser.data

import dev.antite.browser.testing.MapPrefs
import dev.antite.keys.KeyCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsReviewTest {
    private val storage = MapPrefs()
    private val prefs = Prefs(storage) { false }
    private val new = ReviewGroup.New
    private val changes = ReviewGroup.Recommendations
    private val wrap = ReviewToggle.Wrap
    private val https = ReviewToggle.Https

    @Test
    fun optInAndSkippedVersions() {
        assertTrue(SettingsReview.items(prefs, new, true).isEmpty())
        SettingsReview.enable(prefs, new, true)
        assertTrue(SettingsReview.items(prefs, new, true).isEmpty())
        prefs.edit { putInt(new.since, 18) }
        assertEquals(wrap, SettingsReview.items(prefs, new, true).single().toggle)
        assertTrue(SettingsReview.items(prefs, changes, true).isEmpty())
    }

    @Test
    fun independentDecisions() {
        val fresh = SettingsReview.items(prefs, new, false)
        val revised = SettingsReview.items(prefs, changes, false)
        assertFalse(SettingsReview.finish(prefs, new, fresh, emptyMap()))
        assertFalse(storage.contains(wrap.key))
        assertTrue(SettingsReview.items(prefs, new, false).isEmpty())
        assertEquals(revised, SettingsReview.items(prefs, changes, false))
        assertTrue(SettingsReview.finish(prefs, changes, revised, mapOf(https to true, wrap to false)))
        assertTrue(storage.getBoolean(https.key, false))
        assertFalse(storage.contains(wrap.key))
        assertTrue(SettingsReview.items(prefs, changes, false).isEmpty())
    }

    @Test
    fun explicitChoicesRemainUntouched() {
        prefs.edit { putBoolean(wrap.key, false); putBoolean(https.key, true) }
        assertTrue(SettingsReview.items(prefs, new, false).isEmpty())
        assertTrue(SettingsReview.items(prefs, changes, false).isEmpty())
        assertFalse(prefs.bool(wrap.key, true))
        assertTrue(prefs.bool(https.key, false))
    }

    @Test
    fun memoryChecksAreIndependent() {
        val partial = DeviceCapabilities.memory(5)
        assertEquals(CheckResult.Passed, partial[Capability.Lock])
        assertEquals(CheckResult.Failed, partial[Capability.Dump])
        assertEquals(CheckResult.Passed, partial[Capability.Wipe])
        assertEquals(CheckResult.Failed, partial[Capability.Protect])
        assertTrue(DeviceCapabilities.memory(-1).values.all { it == CheckResult.Unknown })
    }

    @Test
    fun nativeProbeDoesNotCreateKeys() {
        val count = KeyCore.keyCount()
        repeat(2) { assertEquals(15, KeyCore.probeMemory()) }
        assertEquals(count, KeyCore.keyCount())
    }
}
