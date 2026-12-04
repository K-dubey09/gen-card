package com.gencard.mobile.chat

/**
 * THE INTELLIGENT OCR ROUTER — decides which local engine reads what, with
 * quality escalation. This is the brain behind the chat's file ingestion:
 *
 *   "if it's a pdf / docx / txt with text inside and PP-OCR can do it, use
 *    PP-OCR; otherwise Tesseract (auto, all downloaded languages)" —
 *    implemented as a per-page ESCALATION CHAIN with measured quality:
 *
 *   document text layer  →  direct extraction (fast, exact, no OCR)
 *   digital-document page→  text layer, else PP-OCRv4 (printed), else
 *                           Tesseract-auto, else TrOCR (handwriting)
 *   photo / scan image   →  Tesseract-auto first (language coverage),
 *                           else PP-OCRv4, else TrOCR
 *
 * ESCALATION: after the primary engine runs, its result statistics are
 * checked by [shouldEscalate]; a weak read (empty / tiny / low-confidence)
 * escalates to the next engine and [pickBest] keeps the stronger result.
 * Every block records the engine that produced it (provenance survives).
 *
 * PURE functions only — the full decision table is unit-tested on the JVM.
 */
object OcrRouter {

    /** OCR engine identifiers, matching OcrBlock.engine conventions. */
    const val PPOCR = "ppocr"
    const val TESS = "tess"
    const val TROCR = "trocr"
    const val TEXT_LAYER = "text-layer"

    /** What is actually on the device right now (queried by the caller). */
    data class EngineAvail(
        val ppocr: Boolean,
        val trocr: Boolean,
        val tessPacks: Int     // number of downloaded Tesseract language packs
    ) {
        val tess: Boolean get() = tessPacks > 0
        val anyOcr: Boolean get() = ppocr || tess || trocr
    }

    /** Result statistics of one OCR pass over one page/image. */
    data class EngineStats(
        val chars: Int,
        val meanConf: Float,   // −1 when unknown (no confidences recorded)
        val blocks: Int
    )

    // ── decision table ───────────────────────────────────────────────────────

    /**
     * Engine ORDER for one page/image. [isDocument] = true for pages of
     * pdf/docx (printed-document assumptions); false for loose images
     * (photos of pages, whiteboards, handwriting — anything goes).
     */
    fun engineChain(isDocument: Boolean, avail: EngineAvail): List<String> {
        val docOrder = listOf(PPOCR, TESS, TROCR)
        val imgOrder = listOf(TESS, PPOCR, TROCR)
        val order = if (isDocument) docOrder else imgOrder
        return order.filter {
            (it == PPOCR && avail.ppocr) ||
                (it == TESS && avail.tess) ||
                (it == TROCR && avail.trocr)
        }
    }

    /** Direct text extraction applies to these file kinds (no OCR at all). */
    fun isDirectTextKind(kind: String): Boolean = kind in setOf(
        "txt", "md", "json", "html", "csv", "log"
    )

    /** Score of an OCR pass — comparable across engines (higher = better). */
    fun resultScore(s: EngineStats): Float {
        if (s.chars == 0) return 0f
        val conf = if (s.meanConf < 0f) 0.75f else s.meanConf.coerceIn(0f, 1f)
        // diminishing returns beyond ~2000 chars: a page is "full" there
        val mass = 1f - 1f / (1f + s.chars / 800f)
        return conf * mass * (if (s.blocks <= 0) 1f else 1f)
    }

    /**
     * Should we escalate to the next engine in the chain?
     *  - nothing recognized at all,
     *  - suspiciously little text for a full page (page rendered fine but OCR
     *    found < 40 chars in ≤ 2 blocks),
     *  - or confidently bad: known confidences averaging < 0.45.
     */
    fun shouldEscalate(s: EngineStats): Boolean = when {
        s.chars == 0 -> true
        s.blocks <= 2 && s.chars < 40 -> true
        s.meanConf in 0f..0.45f && s.chars < 200 -> true
        else -> false
    }

    /** Pick the better of two engine results by score (stable, honest). */
    fun pickBest(aName: String, a: EngineStats, bName: String, b: EngineStats): String =
        if (resultScore(b) > resultScore(a)) bName else aName

    /** Human line for the parse report: which engines ran, in which order. */
    fun describeChain(chain: List<String>, used: Set<String>): String {
        if (chain.isEmpty()) return "no OCR model available"
        val ran = chain.map { e ->
            val mark = if (e in used) "✓" else "–"
            "$mark ${labelOf(e)}"
        }
        return ran.joinToString(" → ")
    }

    fun labelOf(engine: String): String = when (engine) {
        PPOCR -> "PP-OCRv4 (printed)"
        TESS -> "Tesseract auto (all languages)"
        TROCR -> "TrOCR (handwriting)"
        TEXT_LAYER -> "embedded text layer"
        else -> engine
    }

    /**
     * Actionable message when NOTHING can read the file.
     * [avail] tells the user exactly which model to download.
     */
    fun nothingAvailableMessage(isDocument: Boolean, avail: EngineAvail): String {
        return if (!avail.anyOcr) {
            "No OCR model is on the device yet. For this " +
                (if (isDocument) "document" else "image") +
                " download in the Models tab: PP-OCRv4 (~16 MB, printed) or a " +
                "Tesseract language pack (Common card) — then attach the file again."
        } else {
            "The OCR chain is empty for this input — no downloaded engine matches."
        }
    }
}
