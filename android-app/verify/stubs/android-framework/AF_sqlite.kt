package android.database.sqlite

import android.content.ContentValues
import android.content.Context
import android.database.Cursor

// Framework stubs (compile-check only, NOT shipped).
class SQLiteDatabase private constructor() {
    class CursorFactory

    fun execSQL(sql: String) {}
    fun execSQL(sql: String, args: Array<out Any?>) {}
    fun insert(table: String, nullColumnHack: String?, values: ContentValues?): Long = 1
    fun update(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<out String>?): Int = 1
    fun delete(table: String, whereClause: String?, whereArgs: Array<out String>?): Int = 1
    fun query(
        table: String?, columns: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, groupBy: String?, having: String?,
        orderBy: String?, limit: String? = null
    ): Cursor = StubCursor()

    fun rawQuery(sql: String, selectionArgs: Array<out String>?): Cursor = StubCursor()
    fun beginTransaction() {}
    fun endTransaction() {}
    fun setTransactionSuccessful() {}
    fun inTransaction(): Boolean = false
    fun close() {}

    companion object {
        const val CONFLICT_REPLACE = 5
        val SHARED = SQLiteDatabase()
    }
}

class StubCursor : Cursor {
    override fun moveToFirst(): Boolean = true
    override fun moveToNext(): Boolean = false
    override fun isNull(columnIndex: Int): Boolean = true
    override fun getString(columnIndex: Int): String = ""
    override fun getBlob(columnIndex: Int): ByteArray = ByteArray(0)
    override fun getInt(columnIndex: Int): Int = 0
    override fun getLong(columnIndex: Int): Long = 0
    override fun getColumnIndexOrThrow(columnName: String): Int = 0
    override fun close() {}
}

abstract class SQLiteOpenHelper(
    context: Context?,
    name: String?,
    factory: SQLiteDatabase.CursorFactory?,
    version: Int
) {
    val readableDatabase: SQLiteDatabase get() = SQLiteDatabase.SHARED
    val writableDatabase: SQLiteDatabase get() = SQLiteDatabase.SHARED

    abstract fun onCreate(db: SQLiteDatabase)
    abstract fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int)

    fun close() {}
}
