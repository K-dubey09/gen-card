package androidx.lifecycle

// ── Minimal lifecycle stubs (compile-check only, NOT shipped) ────────────

class LiveData<T> {
    fun observe(owner: Any, observer: (T?) -> Unit) {}
}

class LifecycleCoroutineScope : kotlinx.coroutines.CoroutineScope {
    override val coroutineContext: kotlin.coroutines.CoroutineContext
        get() = kotlinx.coroutines.Dispatchers.Main
}

val android.app.Activity.lifecycleScope: LifecycleCoroutineScope
    get() = LifecycleCoroutineScope()
