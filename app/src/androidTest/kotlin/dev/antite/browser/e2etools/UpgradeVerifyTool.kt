package dev.antite.browser.e2etools

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.browser.Browser
import dev.antite.browser.MainActivity
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.Db
import dev.antite.browser.data.TabId
import dev.antite.browser.engine.EngineIndex
import dev.antite.browser.engine.EngineInstaller
import dev.antite.browser.engine.Engines
import dev.antite.browser.engine.Fetcher
import dev.antite.browser.loadNtpFrequent
import dev.antite.browser.loadNtpPins
import dev.antite.browser.migrateOldPagesLater
import dev.antite.browser.service.Downloads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI

@RunWith(AndroidJUnit4::class)
class UpgradeVerifyTool {
    @Test
    fun installTestEngine() {
        val url = InstrumentationRegistry.getArguments().getString("testIndex")
        assumeTrue(url != null)
        val index = URI(checkNotNull(url)).toURL()
        check(index.host == "localhost" && index.protocol == "http")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = Engines.store(context)
        val abi = checkNotNull(store.abi)
        val entry = EngineIndex.unsigned(index.readBytes()).engines.single()
        val installer = EngineInstaller(store.dir, Fetcher { URI(it).toURL().openStream() })
        store.activate(installer.install(entry, abi) { _, _ -> })
    }

    @Test
    fun verify() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyUpgrade") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = CategoryId("migration")
        val database = Db.get(context)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var browser: Browser
            scenario.onActivity { activity ->
                browser = activity.browser
                assertEquals("Migration test", browser.categories.byId(id)?.name)
                assertEquals("about:blank", browser.tabs.single { it.id == TabId(741) }.url)
                val protected = browser.tabs.single { it.id == TabId(742) }
                assertEquals(id, protected.category)
                assertEquals("https://migration.example/tab", protected.url)
            }
            runBlocking {
                withContext(Dispatchers.Main) {
                    val tab = checkNotNull(browser.current)
                    val category = tab.category
                    browser.loadNtpPins(tab, category)?.let { pins ->
                        browser.loadNtpFrequent(tab, category, pins)
                        browser.migrateOldPagesLater()
                    }
                }
                browser.store.awaitWrites()
                database.io {
                    assertEquals(Db.VERSION, readableDatabase.version)
                    assertTrue(oldHistory().isEmpty())
                    assertTrue(pins().isEmpty())
                    assertTrue(closed(null).isEmpty())
                    assertTrue(isBookmarked("https://migration.example/bookmark"))
                    val download = downloads("migration.txt").single()
                    assertEquals("migration.example", Downloads.source(download))
                    assertEquals(17L, Downloads.size(download))
                    assertNull(download.category)
                    assertEquals("Legacy history", browser.history.list(listOf(id), "migration.example/history", 10).single().title)
                    assertEquals("Closed tab", browser.closedTabs.list(listOf(null), "migration.example/closed").single().title)
                    assertEquals("Legacy pin", browser.ntp.pins(listOf(id.value)).single().title)
                    assertEquals(setOf("hidden.example"), browser.ntp.hidden(id.value))
                }
            }
            assertFalse(File(context.filesDir, "tabs.json").exists())
            assertTrue(File(context.filesDir, "tabs/migration.tabs").isFile)
        }
    }
}
