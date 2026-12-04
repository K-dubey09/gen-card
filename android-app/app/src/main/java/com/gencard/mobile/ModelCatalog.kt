package com.gencard.mobile

import android.content.Context
import java.io.File

/**
 * Catalogue of every downloadable model bundle, with VERIFIED source URLs and
 * byte sizes (checked at build time — the downloader re-verifies at runtime).
 *
 * Lifecycle (identical to the Tesseract packs — the "local memory" rule):
 *   download ONCE into app-local storage (filesDir/<dir>/) → loaded from local
 *   storage into RAM only while a job runs → unloaded right after (and on any
 *   memory-pressure signal). Closing the app never erases a model.
 *
 * All engines stay 100% on-device; the network is used only for these one-time
 * downloads.
 */
object ModelCatalog {

    /**
     * QUANTIZATION POLICY — "quantized everywhere it exists":
     *
     *  - PP-OCRv4 / TrOCR / MiniLM ship INT8-quantized ONNX builds (they are
     *    the smallest official builds; nothing fp32 is ever downloaded).
     *  - The SLM ships q8 — Qwen2.5-1.5B-Instruct has NO official q4 LiteRT
     *    build upstream (the litert-community repo publishes f32 and q8 only),
     *    and unverified third-party re-quantizations are refused. The latency
     *    budget is kept sane by ARCHITECTURE, not by a riskier q4 blob: the
     *    GraphRAG graph is built by the deterministic SLM-free extractor in
     *    [com.gencard.mobile.graphrag.LightExtractor] (milliseconds), so the
     *    1.5B model is loaded only to ANSWER (chat replies / cards), once
     *    per turn, with retrieval already done.
     *  - Sub-int8 embeddings (a hypothetical q4 MiniLM) would measurably hurt
     *    retrieval quality for ~0 MB saved — intentionally not used.
     */
    enum class Kind {
        /** Printed-text OCR — PP-OCRv4 det+rec+cls (ONNX, ~16 MB). */
        OCR_PRINTED,
        /** Handwriting OCR — TrOCR-base-handwritten int8 (ONNX, optional). */
        OCR_HANDWRITING,
        /** Sentence embedder for GraphRAG — all-MiniLM-L6-v2 int8 (ONNX). */
        EMBEDDER,
        /** Small language model — Qwen2.5-1.5B-Instruct q8 (LiteRT .task). */
        LLM
    }

    data class BundleFile(val relPath: String, val url: String, val expectedBytes: Long)

    /** A language the bundle supports OUT OF THE BOX (dictionary/tokenizer
     *  ships inside the bundle — nothing extra to download). */
    data class IncludedLang(val label: String, val note: String)

    data class Bundle(
        val code: String,
        val kind: Kind,
        val label: String,
        val dirName: String,
        val note: String,
        val files: List<BundleFile>,
        val langs: List<IncludedLang> = emptyList()
    ) {
        val totalBytes: Long get() = files.sumOf { it.expectedBytes }
        /** True when every expected byte count is known (shown as ~size in UI). */
        val sizeKnown: Boolean get() = files.all { it.expectedBytes > 0 }
    }

    private const val HF = "https://huggingface.co"
    private const val RAPID_BASE = "$HF/SWHL/RapidOCR/resolve/main"
    private const val TROCR_BASE = "$HF/Xenova/trocr-base-handwritten/resolve/main"
    private const val MINILM_BASE = "$HF/Xenova/all-MiniLM-L6-v2/resolve/main"
    private const val LITERT_BASE = "$HF/litert-community/Qwen2.5-1.5B-Instruct/resolve/main"

    /** PP-OCRv4 mobile det + rec + angle cls + character dictionary ≈ 16.2 MB. */
    val PPOCR = Bundle(
        code = "ppocr-v4-printed",
        kind = Kind.OCR_PRINTED,
        label = "PP-OCRv4 — printed text (recommended)",
        dirName = "ppocr",
        note = "Best size/accuracy ratio for printed pages (PaddleOCR v4 mobile, ONNX). " +
            "Works for English + CJK + Latin. Replaces Tesseract for scanned pages.",
        langs = listOf(
            IncludedLang("English", "included — dictionary bundled with the model"),
            IncludedLang("Chinese (Simplified)", "included — dictionary bundled with the model")
        ),
        files = listOf(
            BundleFile("det.onnx", "$RAPID_BASE/PP-OCRv4/ch_PP-OCRv4_det_infer.onnx", 4_745_517L),
            BundleFile("rec.onnx", "$RAPID_BASE/PP-OCRv4/ch_PP-OCRv4_rec_infer.onnx", 10_857_958L),
            BundleFile("cls.onnx", "$RAPID_BASE/PP-OCRv3/ch_ppocr_mobile_v2.0_cls_train.onnx", 581_639L),
            BundleFile(
                "dict.txt",
                "https://raw.githubusercontent.com/PaddlePaddle/PaddleOCR/main/ppocr/utils/ppocr_keys_v1.txt",
                26_250L
            )
        )
    )

    /** TrOCR-base-handwritten, int8-quantized ONNX encoder+decoder ≈ 340 MB. Optional download. */
    val TROCR = Bundle(
        code = "trocr-handwriting",
        kind = Kind.OCR_HANDWRITING,
        label = "TrOCR-base-handwritten int8 — handwriting",
        dirName = "trocr",
        note = "The only proven ONNX handwriting model (Microsoft TrOCR, int8-quantized " +
            "transformers.js build). Large — download only if you read handwritten notes.",
        langs = listOf(
            IncludedLang("English", "included — tokenizer bundled with the model")
        ),
        files = listOf(
            BundleFile("encoder.onnx", "$TROCR_BASE/onnx/encoder_model_quantized.onnx", 88_082_928L),
            BundleFile("decoder.onnx", "$TROCR_BASE/onnx/decoder_model_merged_quantized.onnx", 249_597_124L),
            BundleFile("tokenizer.json", "$TROCR_BASE/tokenizer.json", 2_108_614L),
            BundleFile("config.json", "$TROCR_BASE/config.json", 4_536L)
        )
    )

    /** all-MiniLM-L6-v2 int8 — 384-dim sentence embeddings for the GraphRAG index. */
    val EMBEDDER = Bundle(
        code = "minilm-embedder",
        kind = Kind.EMBEDDER,
        label = "MiniLM-L6 embedder int8 — GraphRAG",
        dirName = "embedder",
        note = "Tiny sentence-embedding model (384-dim). Required to build/query a " +
            "GraphRAG index of a document.",
        langs = listOf(
            IncludedLang("English", "included — tokenizer bundled; best embedding quality")
        ),
        files = listOf(
            // NOTE: byte counts are VERIFIED against the live source and are
            // self-healing — if HuggingFace re-publishes a file with a different
            // size, the downloader accepts the server-verified size and stores
            // it as a runtime override (ModelStore.bundleSizeOverride), so a
            // stale constant can never brick the card again (this is exactly
            // what happened to model.onnx: the file changed by 1,400 bytes).
            BundleFile("model.onnx", "$MINILM_BASE/onnx/model_quantized.onnx", 22_972_370L),
            BundleFile("tokenizer.json", "$MINILM_BASE/tokenizer.json", 711_661L)
        )
    )

    /** Qwen2.5-1.5B-Instruct q8 .task — the ~1.5B SLM that drives GraphRAG + card generation. */
    val LLM = Bundle(
        code = "qwen2.5-1.5b-instruct-q8",
        kind = Kind.LLM,
        label = "Qwen2.5-1.5B-Instruct (SLM)",
        dirName = "llm",
        note = "The local small language model (~1.5B params, q8, LiteRT .task): answers " +
            "chat turns and writes study cards. NOT used to build GraphRAG — the " +
            "knowledge graph is constructed by the built-in deterministic extractor, " +
            "so indexing never loads this model.",
        langs = listOf(
            IncludedLang("100+ languages", "included — multilingual tokenizer bundled " +
                "(English, Hindi, Bengali, Chinese, Arabic, European languages…)")
        ),
        files = listOf(
            BundleFile(
                "qwen2.5-1.5b-instruct-q8.task",
                "$LITERT_BASE/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                1_597_913_616L
            )
        )
    )

    val BUNDLES: List<Bundle> = listOf(PPOCR, TROCR, EMBEDDER, LLM)

    fun byCode(code: String): Bundle? = BUNDLES.firstOrNull { it.code == code }

    fun dir(ctx: Context, bundle: Bundle): File = File(ctx.filesDir, bundle.dirName)

    fun fileFor(ctx: Context, bundle: Bundle, f: BundleFile): File =
        File(dir(ctx, bundle), f.relPath)

    /**
     * The size this file is EXPECTED to have right now: a runtime override
     * learned from the live server (see [ModelStore.bundleSizeOverride]) wins
     * over the build-time catalog constant, so upstream size drift self-heals.
     */
    fun effectiveBytes(ctx: Context, bundle: Bundle, f: BundleFile): Long =
        ModelStore.bundleSizeOverride(ctx, bundle.code, f.relPath).takeIf { it > 0 }
            ?: f.expectedBytes

    /** Complete = every file present with the expected size (± tolerance) when known. */
    fun isComplete(ctx: Context, bundle: Bundle): Boolean =
        bundle.files.all { f ->
            val file = fileFor(ctx, bundle, f)
            if (!file.exists()) return@all false
            val expected = effectiveBytes(ctx, bundle, f)
            if (expected > 0) file.length() == expected else file.length() > 512_000L
        }

    fun storedBytes(ctx: Context, bundle: Bundle): Long =
        bundle.files.sumOf { fileFor(ctx, bundle, it).takeIf { x -> x.exists() }?.length() ?: 0L }

    fun sizeMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1) String.format("%.1f MB", mb) else "${bytes / 1024} KB"
    }
}
