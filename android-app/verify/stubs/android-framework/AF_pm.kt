package android.content.pm

// Framework stubs (compile-check only, NOT shipped).
object ServiceInfo {
    const val FOREGROUND_SERVICE_TYPE_DATA_SYNC = 1
    const val FOREGROUND_SERVICE_TYPE_SHORT_SERVICE = 2
}

object PackageManager {
    const val PERMISSION_GRANTED = 0
    const val PERMISSION_DENIED = -1
    fun getSelfPermission(perm: String): Int = PERMISSION_GRANTED
}
