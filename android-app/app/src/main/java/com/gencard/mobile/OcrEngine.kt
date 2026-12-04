package com.gencard.mobile

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * Deterministic multi-language init tag for Tesseract AUTO mode: "eng" first
 * (best Latin baseline / digit shaping), every other downloaded pack after it
 * in sorted order. Tesseract then picks the best-matching language PER WORD
 * against ALL of them, so a document mixing scripts (e.g. English + Hindi +
 * Bengali) is read in one pass — no manual language pick.
 * Pure function so it is unit-testable without an Android device.
 */
fun buildTessLangTag(codes: List<String>): String =
    (listOf("eng").filter { it in codes } + codes.filter { it != "eng" }.sorted())
        .joinToString("+")

/**
 * OCR facade with a USER CHOICE of engine:
 *
 *  - [Engine.PPOCR]   — PP-OCRv4 det+rec+cls, ~16 MB, best printed-text
 *                       size/accuracy (default for scanned pages).
 *  - [Engine.TROCR]   — TrOCR-base-handwritten int8, ~340 MB, the only proven
 *                       on-device handwriting model (optional download).
 *  - [Engine.TESS]    — Tesseract AUTO: EVERY downloaded language pack is
 *                       loaded together in one pass (eng first, rest sorted).
 *                       The user never picks a language — the engine reads
 *                       whatever the document contains, mixed scripts included.
 *
 * Every engine follows the same local-storage ⇄ RAM lifecycle: the model is
 * loaded from app-local storage when a job starts and unloaded right after
 * (also on memory pressure via App.onTrimMemory). Nothing stays resident.
 */
object OcrEngine {

    enum class Engine(val id: String, val label: String) {
        PPOCR("ppocr", "PP-OCRv4 — printed text (16 MB)"),
        TROCR("trocr", "TrOCR — handwriting (340 MB)"),
        TESS("tess", "Tesseract — auto (all downloaded languages)")
    }

    /** Tag meaning "resolve at load time from every downloaded pack". */
    const val AUTO_TAG = "auto"

    private var tess: TessBaseAPI? = null
    private var loadedTag: String? = null
    private val lock = Any()

    val isLoaded: Boolean
        get() = synchronized(lock) { tess != null }

    val loadedLanguages: String?
        get() = synchronized(lock) { loadedTag }

    /** Human-readable name for the engine string recorded in OcrBlocks. */
    private fun engineTag(isAuto: Boolean, langs: String): String =
        if (isAuto) "tess-auto[$langs]" else "tess[$langs]"

    /** Resolved multi-language tag for display (does NOT load the model). */
    fun resolvedTessTag(ctx: Context): String? {
        val codes = ModelStore.downloadedCodes(ctx)
        if (codes.isEmpty()) return null
        return buildTessLangTag(codes)
    }

    // ── Tesseract (AUTO by default, explicit tag supported) ────────────────

    /**
     * Load language pack(s) from local storage into RAM (idempotent).
     *
     * [AUTO_TAG] resolves to EVERY downloaded pack ([buildTessLangTag]).
     * If the combined init fails (a rare corrupt pack, low memory), it
     * degrades gracefully: first to eng-only when eng is present, then to
     * the first alphabetical pack — OCR keeps working instead of dying.
     */
    fun ensureTess(ctx: Context, tag: String) {
        synchronized(lock) {
            val resolved = if (tag == AUTO_TAG) {
                val codes = ModelStore.downloadedCodes(ctx)
                if (codes.isEmpty()) throw IllegalStateException(
                    "No Tesseract language pack downloaded — get one in the Models tab (Common card)."
                )
                buildTessLangTag(codes)
            } else tag

            if (tess != null && loadedTag == resolved) return
            if (tess != null && loadedTag != resolved) release("switching language pack")

            val dataParent: File = ctx.filesDir // contains tessdata/
            val api = TessBaseAPI()
            var ok = try {
                api.init(dataParent.absolutePath, resolved)
            } catch (t: Throwable) {
                Log.e(TAG, "init('$resolved') threw", t)
                false
            }

            // Graceful degradation — a single bad pack must not kill OCR.
            if (!ok && resolved.contains("+")) {
                Log.w(TAG, "combined init '$resolved' failed — degrading to a single pack")
                try { api.recycle() } catch (_: Throwable) {}
                val fallback = ModelStore.downloadedCodes(ctx).let { codes ->
                    codes.firstOrNull { it == "eng" } ?: codes.minOrNull() ?: ""
                }
                if (fallback.isNotEmpty()) {
                    val api2 = TessBaseAPI()
                    ok = try {
                        api2.init(dataParent.absolutePath, fallback)
                    } catch (t: Throwable) {
                        Log.e(TAG, "fallback init('$fallback') threw", t)
                        false
                    }
                    if (ok) {
                        Log.w(TAG, "Tesseract degraded to '$fallback' only")
                        tess = api2
                        loadedTag = fallback
                        return
                    }
                    try { api2.recycle() } catch (_: Throwable) {}
                }
            }

            if (!ok) {
                try { api.recycle() } catch (_: Throwable) {}
                throw IllegalStateException(
                    "Could not initialise OCR model '$resolved'. " +
                        "Download the language pack(s) first (Models tab)."
                )
            }
            tess = api
            loadedTag = resolved
            Log.i(TAG, "Tesseract model '$resolved' loaded from local storage into RAM")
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

    /**
     * Tesseract with LAYOUT: one block per recognized text line, with the
     * line's bounding box and mean word confidence. Falls back to a single
     * whole-page block when the result iterator is unavailable. The engine
     * string records the exact language set used, so every downstream DKR
     * consumer can trace which packs produced the text.
     */
    fun recognizeTessBlocks(ctx: Context, bitmap: Bitmap, tag: String): List<OcrBlock> {
        ensureTess(ctx, tag)
        val engineStr = engineTag(
            isAuto = tag == AUTO_TAG,
            langs = synchronized(lock) { loadedTag ?: tag }
        )
        synchronized(lock) {
            val api = tess ?: throw IllegalStateException("OCR engine not loaded")
            api.setImage(bitmap)
            val text = api.getUTF8Text() ?: ""
            val iterator = try { api.getResultIterator() } catch (_: Throwable) { null }
            if (iterator == null || text.isBlank()) {
                return listOf(
                    OcrBlock(0, text.trim(), null, null, null, null, -1f, engineStr)
                )
            }
            val out = mutableListOf<OcrBlock>()
            try {
                val lvl = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
                iterator.begin()
                do {
                    val line = iterator.getUTF8Text(lvl)?.trim() ?: ""
                    if (line.isEmpty()) continue
                    val rect = iterator.getBoundingRect(lvl)
                    val conf = iterator.confidence(lvl) // 0..100
                    out.add(
                        OcrBlock(
                            page = 0, text = line,
                            xmin = rect.left.toFloat(), ymin = rect.top.toFloat(),
                            xmax = rect.right.toFloat(), ymax = rect.bottom.toFloat(),
                            confidence = if (conf in 0f..100f) conf / 100f else -1f,
                            engine = engineStr
                        )
                    )
                } while (iterator.next(lvl))
            } finally {
                try { iterator.delete() } catch (_: Throwable) {}
            }
            return if (out.isEmpty()) listOf(
                OcrBlock(0, text.trim(), null, null, null, null, -1f, engineStr)
            )
            else out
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
        tessLang: String = AUTO_TAG,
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

    /**
     * Structured recognition: same engines, but returns [OcrBlock]s with the
     * page's visual evidence (text + bbox + confidence) instead of plain text.
     * This is the entry point of the Document Knowledge Representation
     * pipeline; the plain-text path above is a join over these blocks.
     */
    fun recognizeBlocks(
        ctx: Context,
        bitmap: Bitmap,
        page: Int,
        engine: Engine,
        tessLang: String = AUTO_TAG,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): List<OcrBlock> = when (engine) {
        Engine.PPOCR -> PaddleOcrEngine.recognizeBlocks(ctx, bitmap, onProgress).map { it.copy(page = page) }
        Engine.TROCR -> TrocrEngine.recognizeBlocks(ctx, bitmap, onProgress).map { it.copy(page = page) }
        Engine.TESS -> recognizeTessBlocks(ctx, bitmap, tessLang).map { it.copy(page = page) }
    }

    private const val TAG = "OcrEngine"
}
