package dev.antite.browser.e2etools

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.browser.Browser
import dev.antite.browser.MainActivity
import dev.antite.browser.UiDialog
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.Db
import dev.antite.browser.unlockCategory
import dev.antite.keys.KeyMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LockedHistoryCutTool {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = Db.get(context)
    private val category = CategoryId("migration")

    @Test
    fun prepare() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("legacyHistoryFixture") == "true")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val browser = activity.browser
                val item = checkNotNull(browser.categories.byId(category))
                browser.categoryKeys.setLock(category.value, KeyMode.PASSWORD, "migration-test".toByteArray())
                item.locked = true
                browser.categories.save()
                browser.prefs.edit { remove("historyMoved") }
            }
            runBlocking {
                database.io {
                    writableDatabase.execSQL("INSERT INTO history (url, title, visited) VALUES ('https://migration.example/pending', 'Pending', ?)",
                        arrayOf(System.currentTimeMillis()))
                }
            }
        }
    }

    @Test
    fun importsLegacyHistoryWhenItsCategoryOpens() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("legacyHistoryFixture") == "true")
        val opened = CountDownLatch(1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var browser: Browser
            runBlocking { database.io { assertTrue(oldHistory().any { it.url.endsWith("/pending") }) } }
            scenario.onActivity { activity ->
                browser = activity.browser
                val item = checkNotNull(browser.categories.byId(category))
                assertTrue(browser.categoryLocked(category))
                browser.unlockCategory(item) { opened.countDown() }
                browser.dialogs.filterIsInstance<UiDialog.Password>().last().onSubmit("migration-test".toCharArray(), {})
            }
            assertTrue(opened.await(10, TimeUnit.SECONDS))
            runBlocking {
                database.io {
                    assertTrue("the old history row survived after its category opened", oldHistory().none { it.url.endsWith("/pending") })
                    assertEquals("Pending", browser.history.list(listOf(category), "migration.example/pending", 10).single().title)
                }
            }
        }
    }
}
