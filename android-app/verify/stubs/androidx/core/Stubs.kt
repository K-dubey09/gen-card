package androidx.core.content

import android.content.Context

// ── Minimal core stubs (compile-check only, NOT shipped) ─────────────────

object ContextCompat {
    fun getColor(ctx: Context, resId: Int): Int = 0
    fun checkSelfPermission(ctx: Context, permission: String): Int = 0
}

object FileProvider {
    fun getUriForFile(ctx: Context, authority: String, file: java.io.File): android.net.Uri =
        android.net.Uri.parse("content://stub")
}
