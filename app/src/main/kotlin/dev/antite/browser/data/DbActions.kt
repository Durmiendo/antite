package dev.antite.browser.data

import android.database.sqlite.SQLiteDatabase
import dev.antite.operations.DatabaseActions
import dev.antite.operations.runDatabase

internal fun <R> Db.read(name: String, query: SQLiteDatabase.() -> R): R =
    DbActions(this, false, query, null).runDatabase(name)

internal fun <R> Db.write(name: String, finish: ((R) -> Unit)? = null, change: SQLiteDatabase.() -> R): R =
    DbActions(this, true, change, finish).runDatabase(name)

private class DbActions<R>(
    private val helper: Db,
    private val write: Boolean,
    private val work: SQLiteDatabase.() -> R,
    private val afterCommit: ((R) -> Unit)?,
) : DatabaseActions<SQLiteDatabase, R> {
    private var transaction: SQLiteDatabase? = null

    override fun open(): SQLiteDatabase {
        if (!write) return helper.readableDatabase
        val db = helper.writableDatabase
        check(!db.inTransaction())
        db.beginTransactionNonExclusive()
        transaction = db
        return db
    }

    override fun perform(database: SQLiteDatabase): R = database.work()

    override fun publish(result: R): R {
        transaction?.let {
            it.setTransactionSuccessful()
            transaction = null
            it.endTransaction()
        }
        return result
    }

    override fun finish(result: R): R {
        afterCommit?.invoke(result)
        return result
    }

    override fun rollbackIfActive() {
        transaction?.endTransaction()
    }
}
