package dev.antite.browser.data

import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.RealDisk
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClosedMigrationCutTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun restartAfterSealingBeforeDeletingTheLegacyRow() {
        CoreKey.random().use { key ->
            fun files() = CategoryFiles(RealDisk(tmp.root), tmp.root, { key }, { Cipher256.XCHACHA })
            val row = Entry(42, "https://migration.example/closed", "Closed tab", 100, null)
            assertTrue(ClosedTabs(files()) { 1000 }.import(listOf(row)))

            val restarted = ClosedTabs(files()) { 1001 }
            assertTrue(restarted.import(listOf(row)))
            assertEquals(1, restarted.list(listOf(null), null).size)

            restarted.add(null, "https://new.example/", "New tab", null)
            val savedAgain = ClosedTabs(files()) { 1002 }
            assertTrue(savedAgain.import(listOf(row)))
            assertEquals(listOf("https://new.example/", row.url), savedAgain.list(listOf(null), null).map { it.url })
        }
    }

    @Test
    fun oldDocumentWithoutTheMarkerReusesEachMatchingEntryOnce() {
        CoreKey.random().use { key ->
            val files = CategoryFiles(RealDisk(tmp.root), tmp.root, { key }, { Cipher256.XCHACHA })
            assertTrue(files.write(HistoryStore.NONE, "closed", JSONObject("""
                {"closed":[{"id":100,"url":"https://migration.example/closed","title":"Closed tab","state":"state","at":50}]}
            """.trimIndent())))
            val row = Entry(42, "https://migration.example/closed", "Closed tab", 50, "state")
            val closed = ClosedTabs(files) { 101 }

            assertTrue(closed.import(listOf(row, row.copy(id = 43))))
            assertEquals(listOf(100L, 101L), closed.list(listOf(null), null).map { it.id })
        }
    }
}
