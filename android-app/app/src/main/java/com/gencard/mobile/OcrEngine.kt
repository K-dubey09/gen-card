package com.gencard.mobile

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * OCR facade with a USER CHOICE of engine:
 *
 *  - [Engine.PPOCR]   — PP-OCRv4 det+rec+cls, ~16 MB, best printed-text
 *                       size/accuracy (default for scanned pages).
 *  - [Engine.TROCR]   — TrOCR-base-handwritten int8, ~340 MB, the only proven
 *                       on-device handwriting model (optional download).
 *  - [Engine.TESS]    — Tesseract LSTM language packs (20 languages, ~1-15 MB
 *                       each) — kept for non-CJK printed languages.
 *
 * Every engine follows the same local-storage ⇄ RAM lifecycle: the model is
 * loaded from app-local storage when a job starts and unloaded right after
 * (also on memory pressure via App.onTrimMemory). Nothing stays resident.
 */
object OcrEngine {

    enum class Engine(val id: String, val label: String) {
        PPOCR("ppocr", "PP-OCRv4 — printed text (16 MB)"),
        TROCR("trocr", "TrOCR — handwriting (340 MB)"),
        TESS("tess", "Tesseract — language packs")
    }

    private var tess: TessBaseAPI? = null
    private var loadedTag: String? = null
    private val lock = Any()

    val isLoaded: Boolean
        get() = synchronized(lock) { tess != null }

    val loadedLanguages: String?
        get() = synchronized(lock) { loadedTag }

    // ── Tesseract (legacy path, unchanged behaviour) ────────────────────────

    /** Load the given language pack(s) from local storage into RAM (idempotent). */
    fun ensureTess(ctx: Context, tag: String) {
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
            Log.i(TAG, "Tesseract model '$tag' loaded from local storage into RAM")
        }
    }

    fun recognizeTess(ctx: Context, bitmap: Bitmap, tag: String): String {
        ensureTess(ctx, tag)
        synchronized(lock) {
            val api = tess ?: throw IllegalStateException("OCR engine not loaded")
            api.setImage(bitmap)
            return api.getUTF8Text() ?: ""
        }
    }

    // ── unified dispatch ────────────────────────────────────────────────────

    /**
     * Recognise a bitmap with the chosen engine.
     * @param onProgress optional (done, total) callback — TrOCR reports per line,
     *                   PP-OCR per text box, Tesseract reports (1,1).
     */
    fun recognize(
        ctx: Context,
        bitmap: Bitmap,
        engine: Engine,
        tessLang: String = "eng",
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): String = when (engine) {
        Engine.PPOCR -> PaddleOcrEngine.recognize(ctx, bitmap, onProgress)
        Engine.TROCR -> TrocrEngine.recognize(ctx, bitmap, onProgress)
        Engine.TESS -> recognizeTess(ctx, bitmap, tessLang)
    }

    /** Unload EVERY engine's model from RAM. Model files stay on local storage. */
    fun release(reason: String) {
        synchronized(lock) {
            val t = tess ?: null
            tess = null
            loadedTag = null
            try {
                t?.recycle()
            } catch (e: Exception) {
                Log.w(TAG, "tesseract recycle failed: ${e.message}")
            }
        }
        PaddleOcrEngine.release(reason)
        TrocrEngine.release(reason)
        Log.i(TAG, "OCR models unloaded from RAM (reason: $reason)")
    }

    private const val TAG = "OcrEngine"
}
