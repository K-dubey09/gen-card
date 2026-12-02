package com.gencard.mobile

import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

/**
 * Application bootstrap.
 *
 * Initialises PDFBox, notification channels and the model/output folders, and
 * hooks system memory pressure: whenever Android asks the process to trim
 * memory, the OCR model is unloaded from RAM. It stays safe on local storage
 * (filesDir/tessdata) and is re-loaded from there on the next job — it is
 * never re-downloaded.
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(applicationContext)
        Notifications.ensureChannels(this)
        ModelStore.ensureDirs(this)
        Outputs.ensureDirs(this)
        HistoryStore.ensure(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            OcrEngine.release("system memory pressure (level $level)")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        OcrEngine.release("onLowMemory")
    }

    companion object {
        private const val TAG = "GenCardApp"
    }
}
