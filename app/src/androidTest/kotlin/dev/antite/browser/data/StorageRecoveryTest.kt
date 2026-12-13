package dev.antite.browser.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.keys.Cipher256
import dev.antite.keys.CoreKey
import dev.antite.keys.HistoryKeys
import dev.antite.keys.deleteTree
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class StorageRecoveryTest {
    @Test
    fun deletingAContainerSurvivesReopeningTheRegistry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "container-test-${UUID.randomUUID()}"
        try {
            val prefs = Prefs(context.getSharedPreferences(name, 0)) { false }
            val containers = Containers(prefs)
            val removed = containers.add("Work")
            val other = containers.add("Other")
            containers.delete(removed)
            val reopened = Containers(prefs)
            assertTrue(reopened.deleted(removed.id))
            assertFalse(reopened.deleted(other.id))
            assertFalse(reopened.deleted(null))
            assertEquals(other.id, reopened.list.single().id)
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test
    fun damagedCategoryEntryDoesNotOverwriteTheOriginalList() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "category-test-${UUID.randomUUID()}"
        val stored = context.getSharedPreferences(name, 0)
        val contents = """[{"id":"a","name":"A"},null,{"id":"b","name":"B"}]"""
        try {
            assertTrue(stored.edit().putString(Categories.PREF, contents).commit())
            val categories = Categories(context, Prefs(stored) { false })
            assertEquals(2, categories.loadError)
            assertEquals(listOf("A", "B"), categories.list.map { it.name })
            categories.save()
            assertEquals(contents, stored.getString(Categories.PREF, null))
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test
    fun erasingHistoryRevokesItsKeystoreKeyAndPreservesMigratedTabs() = CoreKey.random().use { key ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val disk = Secure.disk(context)
        val category = CategoryId("migration-test-${UUID.randomUUID()}")
        val root = File(context.cacheDir, category.value)
        val legacy = File(root, "tabs.json")
        val protectionDir = File(root, HistoryKeys.DIRECTORY)
        val protection = HistoryKeys(disk, protectionDir, Secure.Keystore)
        val site = "https://work.example/"
        val picture = byteArrayOf(21, 22)
        val id = TabId(11)
        fun tabs() = TabStore(disk, root, { key }, { Cipher256.XCHACHA })
        val history = HistoryStore(disk, File(root, "history"), { key }, { Cipher256.XCHACHA }, protection)
        try {
            disk.mkdirs(File(root, "thumbs"))
            legacy.writeText("""{"tabs":[{"id":11,"url":"$site","category":"${category.value}"}],"selected":11}""")
            File(root, "thumbs/11.jpg").writeBytes(picture)
            assertEquals(id, tabs().load(listOf(category.value)).selected)
            assertFalse(legacy.exists())
            assertFalse(File(root, "thumbs").exists())

            history.visit(category, site, null)
            val copyDir = File(root, "copy")
            check(protectionDir.copyRecursively(copyDir))
            val copy = HistoryKeys(disk, copyDir, Secure.Keystore)
            val generation = checkNotNull(copy.current(category.value))
            copy.open(category.value, generation, key).close()
            history.erase(listOf(category))
            assertThrows(IOException::class.java) { copy.open(category.value, generation, key).close() }

            val reopened = tabs()
            assertEquals(listOf(site), reopened.load(listOf(category.value)).tabs.map { it.tab.url })
            assertArrayEquals(picture, reopened.readThumb(category.value, id))
        } finally {
            history.close()
            protection.erase(category.value)
            disk.deleteTree(root)
        }
    }
}
