package dev.antite.browser.data

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DbMigrationTest {
    @Test
    fun eachLegacySchemaPreservesItsRows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (oldVersion in 1 until Db.VERSION) {
            SQLiteDatabase.create(null).use { database ->
                database.execSQL("CREATE TABLE history (id INTEGER PRIMARY KEY, url TEXT UNIQUE NOT NULL, title TEXT, visited INTEGER NOT NULL)")
                database.execSQL("CREATE TABLE downloads (id INTEGER PRIMARY KEY, name TEXT NOT NULL, uri TEXT, mime TEXT, created INTEGER NOT NULL, status TEXT NOT NULL)")
                database.execSQL("INSERT INTO history VALUES (23, 'https://migration.example/history', 'History', 100)")
                database.execSQL("INSERT INTO downloads VALUES (42, 'legacy.txt', NULL, 'text/plain', 100, 'done')")
                if (oldVersion >= 2) {
                    database.execSQL("ALTER TABLE history ADD COLUMN visits INTEGER NOT NULL DEFAULT 1")
                    database.execSQL("UPDATE history SET visits = 4")
                    database.execSQL("CREATE TABLE pins (id INTEGER PRIMARY KEY, url TEXT NOT NULL, title TEXT, pos INTEGER NOT NULL)")
                    database.execSQL("INSERT INTO pins VALUES (51, 'https://migration.example/pin', 'Pin', 0)")
                }
                if (oldVersion >= 3) {
                    database.execSQL("ALTER TABLE downloads ADD COLUMN source TEXT")
                    database.execSQL("ALTER TABLE downloads ADD COLUMN size INTEGER")
                    database.execSQL("UPDATE downloads SET source = 'migration.example', size = 17")
                }
                if (oldVersion >= 4) {
                    database.execSQL("ALTER TABLE pins ADD COLUMN category TEXT")
                    database.execSQL("UPDATE pins SET category = 'migration'")
                }

                if (oldVersion >= 5) {
                    database.execSQL("ALTER TABLE downloads ADD COLUMN category TEXT")
                    database.execSQL("UPDATE downloads SET category = 'migration'")
                }

                Db.get(context).onUpgrade(database, oldVersion, Db.VERSION)

                database.rawQuery("SELECT url, visits FROM history WHERE id = 23", null).use {
                    check(it.moveToFirst())
                    assertEquals("https://migration.example/history", it.getString(0))
                    assertEquals(if (oldVersion >= 2) 4 else 1, it.getInt(1))
                }
                database.rawQuery("SELECT name, source, size, category FROM downloads WHERE id = 42", null).use {
                    check(it.moveToFirst())
                    assertEquals("legacy.txt", it.getString(0))
                    assertEquals(if (oldVersion >= 3) "migration.example" else null, it.getString(1))
                    assertEquals(if (oldVersion >= 3) "17" else null, it.getString(2))
                    assertEquals(if (oldVersion >= 5) "migration" else null, it.getString(3))
                }
                database.execSQL("DELETE FROM downloads WHERE id = 42")
                database.execSQL("INSERT INTO downloads(name, created, status) VALUES ('new.txt', 100, 'loading')")
                database.rawQuery("SELECT id, failure FROM downloads", null).use {
                    check(it.moveToFirst())
                    assertEquals(43L, it.getLong(0))
                    assertNull(it.getString(1))
                }
                database.rawQuery("SELECT url, category FROM pins", null).use {
                    assertEquals(oldVersion >= 2, it.moveToFirst())
                    if (oldVersion >= 2) {
                        assertEquals("https://migration.example/pin", it.getString(0))
                        assertEquals(if (oldVersion >= 4) "migration" else null, it.getString(1))
                    }
                }
            }
        }
    }
}
