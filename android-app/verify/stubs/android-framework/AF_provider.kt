package android.provider

// Framework stub (compile-check only, NOT shipped).
object OpenableColumns {
    const val DISPLAY_NAME = "_display_name"
    const val SIZE = "_size"
}

object MediaStore {
    object MediaColumns {
        const val DISPLAY_NAME = "_display_name"
        const val MIME_TYPE = "mime_type"
        const val RELATIVE_PATH = "relative_path"
        const val IS_PENDING = "is_pending"
    }
    object Downloads {
        val EXTERNAL_CONTENT_URI: android.net.Uri = android.net.Uri.parse("content://downloads")
    }
}
