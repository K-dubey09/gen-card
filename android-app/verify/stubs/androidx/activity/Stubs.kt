package androidx.activity

import android.app.Activity
import android.net.Uri

// ── Minimal activity-result stubs (compile-check only, NOT shipped) ──────

open class ComponentActivity : Activity() {
    fun <I, O> registerForActivityResult(
        contract: ActivityResultContract<I, O>,
        callback: (O) -> Unit
    ): ActivityResultLauncher<I> = ActivityResultLauncher()

    public override fun setContentView(layoutResID: Int) {}
}

abstract class ActivityResultContract<I, O> {
    abstract fun createIntent(context: android.content.Context, input: I): android.content.Intent
}

class ActivityResultLauncher<I> {
    fun launch(input: I) {}
}
