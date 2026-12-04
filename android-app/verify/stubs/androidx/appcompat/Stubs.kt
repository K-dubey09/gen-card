package androidx.appcompat.app

import android.view.View

// ── Minimal appcompat stubs (compile-check only, NOT shipped) ────────────

open class AppCompatActivity : androidx.activity.ComponentActivity() {
    public override fun setContentView(layoutResID: Int) {}
    @Suppress("UNCHECKED_CAST")
    public override fun <T : View> findViewById(id: Int): T = throw NotImplementedError()
}
