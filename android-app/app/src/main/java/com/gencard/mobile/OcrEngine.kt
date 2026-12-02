package com.gencard.mobile

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * On-demand OCR engine around Tesseract (Tesseract4Android).
 *
 * Local-storage ↔ RAM lifecycle (per requirement):
 *
 *      local storage (filesDir/tessdata/<lang>.traineddata)  — persistent, "local memory"
 *                    │  load: TessBaseAPI.init() when a job needs it
 *                    ▼
 *                RAM (model in memory)                  ← only while working
 *                    │  unload: recycle() when the job ends, or when
 *                    │  Android signals memory pressure (App.onTrimMemory)
 *                    ▼
 *      local storage (untouched — instant reload next time, no re-download)
 *
 * The engine is a process-wide singleton guarded by a lock: concurrent jobs
 * queue instead of double-loading the model.
 */
object OcrEngine {

    private var tess: TessBaseAPI? = null
    private var loadedTag: String? = null
    private val lock = Any()

    val isLoaded: Boolean
        get() = synchronized(lock) { tess != null }

    val loadedLanguages: String?
        get() = synchronized(lock) { loadedTag }

    /** Load the given language pack(s) from local storage into RAM (idempotent). */
    fun ensure(ctx: Context, tag: String) {
        synchronized(lock) {
            if (tess != null && loadedTag == tag) return
            if (tess != null && loadedTag != tag) release("switching language pack")
            val dataParent: File = ctx.filesDir // contains tessdata/
            val api = TessBaseAPI()
            val ok = try {
                api.init(dataParent.absolutePath, tag)
            } catch (t: Throwable) {
                Log.e(TAG, "init('$tag') threw", t)
                false
            }
            if (!ok) {
                try { api.recycle() } catch (_: Throwable) {}
                throw IllegalStateException(
                    "Could not initialise OCR model '$tag'. " +
                        "Download the language pack(s) first (Models tab)."
                )
            }
            tess = api
            loadedTag = tag
            Log.i(TAG, "OCR model '$tag' loaded from local storage into RAM")
        }
    }

    /** Recognise a bitmap. Loads the model on demand; caller decides when to unload. */
    fun recognize(ctx: Context, bitmap: Bitmap, tag: String): String {
        ensure(ctx, tag)
        synchronized(lock) {
            val api = tess ?: throw IllegalStateException("OCR engine not loaded")
            api.setImage(bitmap)
            return api.getUTF8Text() ?: ""
        }
    }

    /** Unload the model from RAM. Safe to call any time; model stays on disk. */
    fun release(reason: String) {
        synchronized(lock) {
            val t = tess ?: return
            tess = null
            loadedTag = null
            try {
                t.recycle()
            } catch (e: Exception) {
                Log.w(TAG, "recycle failed: ${e.message}")
            }
            Log.i(TAG, "OCR model unloaded from RAM (reason: $reason)")
        }
    }

    private const val TAG = "OcrEngine"
}
