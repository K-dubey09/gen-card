package android.database

// Framework stub (compile-check only, NOT shipped).
interface Cursor : java.io.Closeable {
    fun moveToFirst(): Boolean
    fun moveToNext(): Boolean
    fun isNull(columnIndex: Int): Boolean
    fun getString(columnIndex: Int): String
    fun getBlob(columnIndex: Int): ByteArray
    fun getInt(columnIndex: Int): Int
    fun getLong(columnIndex: Int): Long
    fun getColumnIndexOrThrow(columnName: String): Int
    override fun close()
}
