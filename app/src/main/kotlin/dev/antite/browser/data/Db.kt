package dev.antite.browser.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class Entry(val id: Long, val url: String?, val title: String?, val time: Long, val extra: String?, val category: CategoryId? = null)

data class Site(val host: String, val url: String, val title: String?)

class Db internal constructor(context: Context, name: String? = "antite.db") : SQLiteOpenHelper(context, name, null, VERSION) {
    companion object {
        const val VERSION = 6

        @Volatile
        private var instance: Db? = null

        fun get(context: Context): Db =
            instance ?: synchronized(this) { instance ?: Db(context.applicationContext).also { instance = it } }

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    }

    init {
        setWriteAheadLoggingEnabled(true)
    }

    suspend fun <T> io(block: Db.() -> T): T = withContext(dispatcher) { block() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE history (id INTEGER PRIMARY KEY, url TEXT UNIQUE NOT NULL, title TEXT, visited INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX history_visited ON history(visited)")
        db.execSQL("CREATE TABLE bookmarks (id INTEGER PRIMARY KEY, url TEXT UNIQUE NOT NULL, title TEXT, created INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE downloads (id INTEGER PRIMARY KEY, name TEXT NOT NULL, uri TEXT, mime TEXT, created INTEGER NOT NULL, status TEXT NOT NULL)")
        db.execSQL("CREATE TABLE closed (id INTEGER PRIMARY KEY, url TEXT NOT NULL, title TEXT, state TEXT, closed INTEGER NOT NULL)")
        onUpgrade(db, 1, VERSION)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldV: Int, newV: Int) {
        if (oldV < 2) {
            db.execSQL("ALTER TABLE history ADD COLUMN visits INTEGER NOT NULL DEFAULT 1")
            db.execSQL("CREATE TABLE pins (id INTEGER PRIMARY KEY, url TEXT NOT NULL, title TEXT, pos INTEGER NOT NULL)")
        }
        if (oldV < 3) {
            db.execSQL("ALTER TABLE downloads ADD COLUMN source TEXT")
            db.execSQL("ALTER TABLE downloads ADD COLUMN size INTEGER")
        }
        if (oldV < 4) db.execSQL("ALTER TABLE pins ADD COLUMN category TEXT")
        if (oldV < 5) db.execSQL("ALTER TABLE downloads ADD COLUMN category TEXT")
        if (oldV < 6) {
            db.execSQL("ALTER TABLE downloads RENAME TO downloads_old")
            db.execSQL("CREATE TABLE downloads (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, uri TEXT, mime TEXT, created INTEGER NOT NULL, status TEXT NOT NULL, source TEXT, size INTEGER, category TEXT, failure TEXT)")
            val columns = "id, name, uri, mime, created, status, source, size, category"
            db.execSQL("INSERT INTO downloads ($columns) SELECT $columns FROM downloads_old")
            db.execSQL("DROP TABLE downloads_old")
        }
    }

    private fun Cursor.entries(): List<Entry> = use {
        buildList {
            while (moveToNext()) add(Entry(getLong(0), getString(1), getString(2), getLong(3), getString(4),
                if (columnCount > 5) CategoryId.parse(getString(5)) else null))
        }
    }

    // Only read to move the pins into their categories' sealed stores (Entry.extra: the category id).
    fun pins(): List<Entry> = read("pins") {
        rawQuery("SELECT id, url, title, pos, category FROM pins ORDER BY pos", null).entries()
    }

    fun deletePin(id: Long) = write<Unit>("deletePin") {
        delete("pins", "id=?", arrayOf(id.toString()))
    }

    fun bookmarkSuggestions(text: String, limit: Int): List<Entry> = read("bookmarkSuggestions") {
        val f = "%$text%"
        rawQuery(
            "SELECT id, url, title, created, 'b' FROM bookmarks WHERE url LIKE ? OR title LIKE ? LIMIT ?",
            arrayOf(f, f, limit.toString()),
        ).entries()
    }

    // The history table of the time before the encrypted history, for moving it over.
    fun oldHistory(): List<HistoryIndex.Event.Page> = read("oldHistory") {
        rawQuery("SELECT url, title, visits, visited FROM history", null).use { c ->
            buildList { while (c.moveToNext()) add(HistoryIndex.Event.Page(c.getString(0), c.getString(1), c.getInt(2), c.getLong(3))) }
        }
    }

    // Emptied, and the file rewritten, so the addresses do not linger in its free pages.
    fun dropOldHistory() {
        write("dropOldHistory", { vacuum() }) { delete("history", null, null) }
    }

    fun clearLegacyBrowsingData() {
        write("clearLegacyBrowsingData", { changed -> if (changed) vacuum() }) {
            val history = delete("history", null, null)
            val closed = delete("closed", null, null)
            history > 0 || closed > 0
        }
    }

    fun isBookmarked(url: String): Boolean = read("isBookmarked") {
        rawQuery("SELECT 1 FROM bookmarks WHERE url=?", arrayOf(url)).use { it.moveToFirst() }
    }

    fun addBookmark(url: String, title: String) = write<Unit>("addBookmark") {
        insertWithOnConflict("bookmarks", null, ContentValues().apply {
            put("url", url)
            put("title", title)
            put("created", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun removeBookmark(url: String) = write<Unit>("removeBookmark") {
        delete("bookmarks", "url=?", arrayOf(url))
    }

    fun deleteBookmark(id: Long) = write<Unit>("deleteBookmark") {
        delete("bookmarks", "id=?", arrayOf(id.toString()))
    }

    fun renameBookmark(id: Long, title: String) = write<Unit>("renameBookmark") {
        update("bookmarks", ContentValues().apply { put("title", title) }, "id=?", arrayOf(id.toString()))
    }

    fun bookmarks(filter: String?): List<Entry> =
        query("bookmarks", "SELECT id, url, title, created, NULL FROM bookmarks", "created", filter, 5000)

    fun addDownload(name: String, mime: String, source: String, category: CategoryId? = null): Long = write("addDownload") {
        insertOrThrow("downloads", null, ContentValues().apply {
            put("name", name)
            put("mime", mime)
            put("source", source)
            put("created", System.currentTimeMillis())
            put("status", "loading")
            put("category", category?.value)
        })
    }

    fun finishDownload(id: Long, uri: String?, status: String, size: Long, failure: String? = null) = write<Unit>("finishDownload") {
        update("downloads", ContentValues().apply {
            put("uri", uri)
            put("status", status)
            put("size", size)
            put("failure", failure)
        }, "id=?", arrayOf(id.toString()))
    }

    // Downloads cut off by a killed process stay "loading" forever otherwise.
    fun failStaleDownloads(active: Set<Long>) = write<Unit>("failStaleDownloads") {
        val keep = if (active.isEmpty()) "" else " AND id NOT IN (${active.joinToString(",")})"
        execSQL("UPDATE downloads SET status='failed' WHERE status='loading'$keep")
    }

    fun downloads(filter: String?): List<Entry> = query("downloads",
        "SELECT id, uri, name, created, status || '|' || IFNULL(mime,'') || '|' || IFNULL(source,'') || '|' || IFNULL(size,-1) || '|' || IFNULL(failure,''), category FROM downloads", "created", filter, 1000,
    )

    fun clearDownloads(categories: Set<CategoryId>, known: Set<CategoryId>? = null) = write<Unit>("clearDownloads") {
        val ids = categories.map { it.value }.toTypedArray()
        val allowed = if (ids.isEmpty()) "" else " OR category IN (${ids.joinToString(",") { "?" }})"
        val unknown = when {
            known == null -> ""
            known.isEmpty() -> " OR 1"
            else -> " OR category NOT IN (${known.joinToString(",") { "?" }})"
        }
        delete("downloads", "category IS NULL$allowed$unknown", ids + known.orEmpty().map { it.value })
    }

    fun deleteDownload(id: Long) = write<Unit>("deleteDownload") {
        delete("downloads", "id=?", arrayOf(id.toString()))
    }

    fun closed(filter: String?): List<Entry> =
        query("closed", "SELECT id, url, title, closed, state FROM closed", "closed", filter, 50)

    fun clearClosed() = write("clearClosed") { delete("closed", null, null) }

    // The file rewritten, so what was deleted does not linger in its free pages.
    fun vacuum() = writableDatabase.execSQL("VACUUM")

    private fun query(name: String, base: String, order: String, filter: String?, limit: Int): List<Entry> = read(name) {
        var sql = base
        var args: Array<String>? = null
        if (!filter.isNullOrEmpty()) {
            val downloads = base.contains("FROM downloads")
            val col = if (downloads) "name" else "title"
            val urlCol = if (downloads) "uri" else "url"
            sql += " WHERE $col LIKE ? OR $urlCol LIKE ?"
            args = arrayOf("%$filter%", "%$filter%")
        }
        sql += " ORDER BY $order DESC LIMIT $limit"
        rawQuery(sql, args).entries()
    }
}
