package androidx.activity.result.contract

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ActivityResultContract

// ── Real-package ActivityResultContracts stubs (compile-check only) ──────

object ActivityResultContracts {
    class OpenDocument() : ActivityResultContract<Array<String>, Uri?>() {
        override fun createIntent(context: Context, input: Array<String>): Intent = Intent()
    }
    class RequestPermission() : ActivityResultContract<String, Boolean>() {
        override fun createIntent(context: Context, input: String): Intent = Intent()
    }
}
