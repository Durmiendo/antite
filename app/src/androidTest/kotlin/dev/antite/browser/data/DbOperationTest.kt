package dev.antite.browser.data

import android.database.sqlite.SQLiteConstraintException
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.Executors

class DbOperationTest {
    @Test
    fun interruptedCleanupAndConcurrentWrites() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Db(context, null).use { db ->
            val sql = db.writableDatabase
            sql.execSQL("INSERT INTO history(url, visited) VALUES ('https://example.com', 1)")
            sql.execSQL("INSERT INTO closed(url, closed) VALUES ('https://example.com', 1)")
            sql.execSQL("CREATE TRIGGER cut BEFORE DELETE ON closed BEGIN SELECT RAISE(ABORT, 'cut'); END")
            try {
                db.clearLegacyBrowsingData()
                error("Expected failure")
            } catch (e: SQLiteConstraintException) {
                check("cut" in e.message.orEmpty())
            }
            assertEquals(1, db.oldHistory().size)
            assertEquals(1, db.closed(null).size)
            sql.execSQL("DROP TRIGGER cut")
            db.clearLegacyBrowsingData()
            assertEquals(0, db.oldHistory().size)
            assertEquals(0, db.closed(null).size)
            val pool = Executors.newFixedThreadPool(4)
            try {
                val ids = (1..32).map {
                    pool.submit<Long> {
                        db.addBookmark("https://example.com", "Example")
                        db.addDownload("file-$it", "text/plain", "example.com")
                    }
                }.map { it.get() }
                assertEquals(32, ids.toSet().size)
                assertEquals(32, db.downloads(null).size)
                assertEquals(1, db.bookmarks(null).size)
            } finally {
                pool.shutdownNow()
            }
        }
    }
}
