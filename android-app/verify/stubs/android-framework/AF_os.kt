package android.os

// Framework stubs (compile-check only, NOT shipped).
object Build {
    object VERSION { const val SDK_INT = 33 }
    object VERSION_CODES {
        const val O = 26
        const val P = 28
        const val Q = 29
        const val R = 30
        const val S = 31
        const val TIRAMISU = 33
    }
}

class Bundle {
    fun getString(key: String): String? = null
    fun putString(key: String, value: String?) {}
}

class Looper private constructor() {
    companion object { fun getMainLooper(): Looper = Looper() }
}

class Handler(looper: Looper) {
    fun post(r: Runnable): Boolean = true
    fun postDelayed(r: Runnable, delayMs: Long): Boolean = true
    fun removeCallbacks(r: Runnable) {}
}

object Environment {
    const val DIRECTORY_DOWNLOADS = "Download"
    fun getExternalStoragePublicDirectory(type: String): java.io.File = java.io.File("/tmp")
}

class ParcelFileDescriptor private constructor() {
    fun close() {}
    companion object { fun dup(fd: Int): ParcelFileDescriptor = ParcelFileDescriptor() }
}
