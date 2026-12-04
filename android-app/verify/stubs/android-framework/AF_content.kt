package android.content

import android.content.res.Resources
import android.database.Cursor
import android.net.Uri
import java.io.File
import java.io.InputStream

// Framework stubs (compile-check only, NOT shipped).
open class Context {
    open val filesDir: File = File("/tmp/files")
    open val cacheDir: File = File("/tmp/cache")
    open val packageName: String = "com.gencard.mobile"
    open val resources: Resources = Resources()
    open val contentResolver: ContentResolver = ContentResolver()
    open val applicationContext: Context get() = this

    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        InMemorySharedPreferences()

    open fun getSystemService(name: String): Any? = null
    open fun startActivity(intent: Intent) {}
    open fun getExternalFilesDir(type: String?): File? = File("/tmp/files")

    companion object {
        const val NOTIFICATION_SERVICE = "notification"
        const val MODE_PRIVATE = 0
        const val MODE_WORLD_READABLE = 1
    }
}

interface SharedPreferences {
    fun getString(key: String, defValue: String?): String?
    fun edit(): Editor

    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun remove(key: String): Editor
        fun clear(): Editor
        fun apply()
        fun commit(): Boolean
    }
}

class InMemorySharedPreferences : SharedPreferences {
    private val map = HashMap<String, String>()
    private val editor = InMemoryEditor(map)
    override fun getString(key: String, defValue: String?): String? = map[key] ?: defValue
    override fun edit(): SharedPreferences.Editor = editor

    private class InMemoryEditor(val store: HashMap<String, String>) : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor =
            apply { if (value != null) store[key] = value else store.remove(key) }

        override fun remove(key: String): SharedPreferences.Editor = apply { store.remove(key) }
        override fun clear(): SharedPreferences.Editor = apply { store.clear() }
        override fun apply() {}
        override fun commit(): Boolean = true
    }
}

open class ContentResolver {
    open fun openInputStream(uri: Uri): InputStream? = null
    open fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    open fun insert(uri: Uri, values: ContentValues): Uri? = null
    open fun takePersistableUriPermission(uri: Uri, modeFlags: Int) {}
    open fun openFileDescriptor(uri: Uri, mode: String): android.os.ParcelFileDescriptor? = null
    open fun openOutputStream(uri: Uri): java.io.OutputStream? = java.io.ByteArrayOutputStream()
    open fun update(uri: Uri, values: ContentValues, selection: String?, args: Array<out String>?): Int = 1
    open fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 1
}

interface ComponentCallbacks2 {
    companion object {
        const val TRIM_MEMORY_COMPLETE = 80
        const val TRIM_MEMORY_RUNNING_LOW = 15
        const val TRIM_MEMORY_RUNNING_CRITICAL = 10
    }
}

class ContentValues {
    fun put(key: String, value: Any?) {}
}

open class Intent {
    constructor()
    constructor(action: String)
    constructor(ctx: Context, cls: Class<*>)

    companion object {
        const val ACTION_VIEW = "android.intent.action.VIEW"
        const val ACTION_SEND = "android.intent.action.SEND"
        const val FLAG_GRANT_READ_URI_PERMISSION = 1
        const val FLAG_GRANT_WRITE_URI_PERMISSION = 2
        const val FLAG_ACTIVITY_NEW_TASK = 0x10000000
    }

    fun setDataAndType(uri: Uri?, mime: String?): Intent = this
    fun addFlags(flags: Int): Intent = this
    fun putExtra(key: String, value: String?): Intent = this
    fun putExtra(key: String, value: Boolean): Intent = this
    fun getStringExtra(key: String): String? = null
    fun getBooleanExtra(key: String, def: Boolean): Boolean = def
    fun putParcelableArrayListExtra(key: String, list: java.util.ArrayList<out android.os.Parcelable>?) = this
}
