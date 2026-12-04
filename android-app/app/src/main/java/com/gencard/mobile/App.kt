package com.gencard.mobile

import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import com.gencard.mobile.graphrag.Embedder
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

/**
 * Application bootstrap.
 *
 * Initialises PDFBox, notification channels and the model/output folders, and
 * hooks system memory pressure: whenever Android asks the process to trim
 * memory, EVERY model (OCR engines, embedder, SLM) is unloaded from RAM. They
 * stay safe on local storage (filesDir/…) and are re-loaded from there on the
 * next job — never re-downloaded.
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(applicationContext)
        Notifications.ensureChannels(this)
        ModelStore.ensureDirs(this)
        ModelCatalog.dir(this, ModelCatalog.PPOCR).mkdirs()
        ModelCatalog.dir(this, ModelCatalog.TROCR).mkdirs()
        ModelCatalog.dir(this, ModelCatalog.EMBEDDER).mkdirs()
        ModelCatalog.dir(this, ModelCatalog.LLM).mkdirs()
        Outputs.ensureDirs(this)
        HistoryStore.ensure(this)
        com.gencard.mobile.graphrag.GraphStore.dbPath(this) // ensure the graph db folder exists
        // Keep the SLM warm between turns: registers the app context and
        // starts the idle watchdog (auto-unload after 10 quiet minutes).
        LlmEngine.attach(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            OcrEngine.release("system memory pressure (level $level)")
            Embedder.release("system memory pressure (level $level)")
            // The SLM is the single most expensive thing to re-load (~10-30 s),
            // and with it resident the system asks to trim often — only give it
            // up under REAL pressure (critical/complete), never mid-generation
            // (LlmEngine.release refuses while generating).
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                LlmEngine.release("system memory pressure (level $level)")
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        OcrEngine.release("onLowMemory")
        Embedder.release("onLowMemory")
        LlmEngine.release("onLowMemory")
    }

    companion object {
        private const val TAG = "GenCardApp"
    }
}
