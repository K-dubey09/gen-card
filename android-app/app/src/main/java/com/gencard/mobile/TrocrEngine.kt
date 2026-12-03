package com.gencard.mobile

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import org.json.JSONObject
import com.gencard.mobile.OcrBlock
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min

/**
 * Handwriting OCR: Microsoft TrOCR-base-handwritten, int8-quantized ONNX
 * (transformers.js export: encoder_model_quantized + decoder_model_merged_quantized).
 *
 * Model lifecycle = local-storage ⇄ RAM, like every other engine:
 *   filesDir/trocr/  →  [ensure()]  →  RAM sessions  →  [release()]
 *
 * Pipeline: page → line segmentation (horizontal ink projection) → per line:
 *   resize 384×384 → encoder → greedy decoder with KV cache → BPE decode.
 */
object TrocrEngine {

    private const val TAG = "TrocrEngine"
    private const val IMG = 384
    private const val MAX_NEW_TOKENS = 96

    private val lock = ReentrantLock()
    private var env: OrtEnvironment? = null
    private var encSession: OrtSession? = null
    private var decSession: OrtSession? = null
    private var tokenizer: BpeTokenizer? = null
    private var heads = 12
    private var headDim = 64

    val isLoaded: Boolean get() = lock.withLock { encSession != null }

    fun ensure(ctx: Context) {
        lock.withLock {
            if (encSession != null) return
            val bundle = ModelCatalog.TROCR
            if (!ModelCatalog.isComplete(ctx, bundle)) {
                throw IllegalStateException(
                    "Handwriting OCR model not downloaded yet — get it in the Models tab (~340 MB, one-time)."
                )
            }
            val e = OrtEnvironment.getEnvironment()
            val dir = ModelCatalog.dir(ctx, bundle)
            val so = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(max(2, Runtime.getRuntime().availableProcessors() / 2))
            }
            val enc = e.createSession(java.io.File(dir, "encoder.onnx").absolutePath, so)
            val dec = e.createSession(java.io.File(dir, "decoder.onnx").absolutePath, so)
            val tok = BpeTokenizer.load(java.io.File(dir, "tokenizer.json"))
            val cfg = try { JSONObject(java.io.File(dir, "config.json").readText()) } catch (_: Exception) { JSONObject() }
            heads = cfg.optInt("decoder_attention_heads", 12)
            val dModel = cfg.optInt("d_model", cfg.optInt("hidden_size", 768))
            headDim = dModel / heads
            val startId = cfg.optInt("decoder_start_token_id", tok.bosId)
            val eosId = cfg.optInt("eos_token_id", tok.eosId)
            env = e; encSession = enc; decSession = dec; tokenizer = tok
            startToken = startId; endToken = eosId
            Log.i(TAG, "TrOCR loaded from local storage (heads=$heads, headDim=$headDim)")
        }
    }

    private var startToken: Int = 0
    private var endToken: Int = 2

    fun release(reason: String) {
        lock.withLock {
            try { encSession?.close() } catch (_: Throwable) {}
            try { decSession?.close() } catch (_: Throwable) {}
            encSession = null; decSession = null; tokenizer = null; env = null
            Log.i(TAG, "TrOCR unloaded from RAM (reason: $reason)")
        }
    }

    /** Whole page → text (lines joined by \n). Loads the engine on demand. */
    fun recognize(ctx: Context, bitmap: Bitmap, onLine: (Int, Int) -> Unit = { _, _ -> }): String {
        ensure(ctx)
        lock.withLock {
            val out = StringBuilder()
            recognizeBlocksLocked(bitmap, onLine).forEach { b ->
                if (out.isNotEmpty()) out.append('\n')
                out.append(b.text)
            }
            return out.toString()
        }
    }

    /**
     * Whole page → structured line blocks WITH their y-bounds on the page
     * (TrOCR runs line-by-line, so every block's evidence region is exact).
     * Layout-aware entry point for the Document Knowledge Representation.
     */
    fun recognizeBlocks(ctx: Context, bitmap: Bitmap, onLine: (Int, Int) -> Unit = { _, _ -> }): List<OcrBlock> {
        ensure(ctx)
        lock.withLock { return recognizeBlocksLocked(bitmap, onLine) }
    }

    private fun recognizeBlocksLocked(bitmap: Bitmap, onLine: (Int, Int) -> Unit): List<OcrBlock> {
        val out = mutableListOf<OcrBlock>()
        val lines = splitLinesWithBounds(bitmap)
        lines.forEachIndexed { i, (y0, y1, line) ->
            onLine(i + 1, lines.size)
            val text = try {
                ocrLine(line)
            } catch (t: Throwable) {
                Log.w(TAG, "line ${i + 1} failed: ${t.message}")
                ""
            }
            if (text.isNotBlank()) {
                out.add(
                    OcrBlock(
                        page = 0, text = text,
                        xmin = 0f, ymin = y0.toFloat(),
                        xmax = bitmap.width.toFloat(), ymax = y1.toFloat(),
                        confidence = -1f, engine = "trocr"
                    )
                )
            }
            line.recycle()
        }
        return out
    }

    // ── per-line recognition ───────────────────────────────────────────────

    private fun ocrLine(line: Bitmap): String {
        val e = env ?: throw IllegalStateException("TrOCR not loaded")
        val enc = encSession ?: throw IllegalStateException("TrOCR not loaded")
        val dec = decSession ?: throw IllegalStateException("TrOCR not loaded")
        val tok = tokenizer ?: throw IllegalStateException("TrOCR not loaded")

        val pixels = preprocess(line)
        val pixelValues = OnnxTensor.createTensor(
            e, FloatBuffer.wrap(pixels), longArrayOf(1, 3, IMG.toLong(), IMG.toLong())
        )
        val encOut = enc.run(mapOf(firstInputName(enc) to pixelValues))
        pixelValues.close()
        val hiddenShape = (encOut.get(0) as OnnxTensor).info.shape.map { it.toLong() }.toLongArray()
        val hiddenFb = (encOut.get(0) as OnnxTensor).floatBuffer.duplicate()
        val nHidden = (hiddenShape[1] * hiddenShape[2]).toInt()
        val hiddenBuf = FloatBuffer.allocate(nHidden)
        for (i in 0 until nHidden) hiddenBuf.put(hiddenFb.get(i))
        hiddenBuf.rewind()
        encOut.close()
        val encHidden = OnnxTensor.createTensor(e, hiddenBuf, hiddenShape)

        try {
            val pastInputs = dec.inputNames.filter { it.startsWith("past_key_values.") }.sorted()
            if (pastInputs.isEmpty()) throw IllegalStateException("decoder has no past_key_values inputs")
            val wantsMask = dec.inputNames.any { it.contains("encoder_attention_mask") }

            // Owned (copied) KV tensors survive Result.close(); cross-attention
            // pasts are constant across decode steps → computed once, reused.
            val owned = mutableListOf<OnnxTensor>()
            // Step 0 must still supply the (zero-length) past graph inputs.
            val emptySelf = selfPastInputs(dec).associate { name ->
                name to OnnxTensor.createTensor(
                    e, FloatBuffer.allocate(0),
                    longArrayOf(1, heads.toLong(), 0, headDim.toLong())
                )
            }
            owned.addAll(emptySelf.values)
            var pastSelf: Map<String, OnnxTensor> = emptySelf
            var pastCross = emptyMap<String, OnnxTensor>()
            try {
                val generated = mutableListOf<Int>()
                var nextToken = startToken
                for (step in 0 until MAX_NEW_TOKENS) {
                    val inputs = HashMap<String, OnnxTensor>()
                    inputs["input_ids"] = OnnxTensor.createTensor(
                        e, LongBuffer.wrap(longArrayOf(nextToken.toLong())), longArrayOf(1, 1)
                    )
                    inputs["encoder_hidden_states"] = encHidden
                    if (wantsMask) {
                        val mask = FloatBuffer.allocate(hiddenShape[1].toInt())
                        for (i in 0 until hiddenShape[1].toInt()) mask.put(1f)
                        mask.rewind()
                        inputs["encoder_attention_mask"] = OnnxTensor.createTensor(
                            e, mask, longArrayOf(hiddenShape[1])
                        )
                    }
                    inputs.putAll(pastSelf)
                    inputs.putAll(pastCross)

                    val out = dec.run(inputs)
                    val bestId: Int
                    val newSelf: Map<String, OnnxTensor>
                    val newCross: Map<String, OnnxTensor>
                    try {
                        bestId = argmax(out.get(0) as OnnxTensor)
                        val pairs = harvestPresent(out, dec.inputNames)
                        newSelf = pairs.first; newCross = pairs.second
                    } finally {
                        out.close() // frees session-owned outputs; we copied ours
                    }
                    owned.addAll(newSelf.values); owned.addAll(newCross.values)
                    pastSelf.values.forEach { try { it.close() } catch (_: Throwable) {} }
                    pastSelf = newSelf
                    if (pastCross.isEmpty()) pastCross = newCross
                    else newCross.values.forEach { try { it.close() } catch (_: Throwable) {} }

                    if (bestId == endToken) break
                    if (bestId != tok.bosId) generated.add(bestId)
                    nextToken = bestId
                }
                return tok.decode(generated.toIntArray())
            } finally {
                pastSelf.values.forEach { try { it.close() } catch (_: Throwable) {} }
                pastCross.values.forEach { try { it.close() } catch (_: Throwable) {} }
                owned.forEach { try { it.close() } catch (_: Throwable) {} }
                encHidden.close()
            }
        } finally {
            // encHidden closed above; nothing else to free here.
        }
    }

    /** argmax over the last logit row of [1, 1, vocab]. */
    private fun argmax(logits: OnnxTensor): Int {
        val shape = logits.info.shape
        val vocab = shape[2].toInt()
        val fb = logits.floatBuffer.duplicate()
        val lastOffset = ((shape[0] * shape[1] - 1).toInt()) * vocab
        var bestId = 0; var bestVal = -Float.MAX_VALUE
        for (v in 0 until vocab) {
            val x = fb.get(lastOffset + v)
            if (x > bestVal) { bestVal = x; bestId = v }
        }
        return bestId
    }

    /**
     * Extract present.* KV tensors from a decoder result as OWNED copies
     * (Result.close() would otherwise free them), mapped onto the decoder's
     * past_key_values.* input names. Cross-attention ("*.encoder.*") is split
     * from self-attention ("*.decoder.*").
     */
    private fun harvestPresent(
        out: OrtSession.Result,
        decInputs: Set<String>
    ): Pair<Map<String, OnnxTensor>, Map<String, OnnxTensor>> {
        val e = env ?: throw IllegalStateException("TrOCR not loaded")
        val outNames = mutableListOf<String>()
        for (entry in out) outNames.add(entry.key)
        val outputs = outNames.filterNot { it.equals("logits", true) }.sorted()
        val selfOut = outputs.filter { ".decoder." in it }
        val crossOut = outputs.filter { ".encoder." in it }
        val selfIn = decInputs.filter { it.startsWith("past_key_values.") && ".decoder." in it }.sorted()
        val crossIn = decInputs.filter { it.startsWith("past_key_values.") && ".encoder." in it }.sorted()

        fun mapTo(outNames: List<String>, inNames: List<String>): Map<String, OnnxTensor> {
            val map = HashMap<String, OnnxTensor>()
            val positional = outNames.size == inNames.size
            for (o in outNames) {
                val ov = out.get(o) as OnnxTensor
                val shape = ov.info.shape.map { it.toLong() }.toLongArray()
                val fb = ov.floatBuffer.duplicate()
                val n = (shape.fold(1L) { a, b -> a * b }).toInt()
                val buf = FloatBuffer.allocate(n)
                for (i in 0 until n) buf.put(fb.get(i))
                buf.rewind()
                val copy = OnnxTensor.createTensor(e, buf, shape)
                // suffix match: "0.decoder.key" after the first dot
                val suffix = o.substringAfter('.')
                val target = inNames.firstOrNull { it.substringAfter('.') == suffix }
                    ?: (if (positional) inNames[outNames.indexOf(o)] else null)
                if (target == null) throw IllegalStateException("cannot map present tensor '$o'")
                map[target] = copy
            }
            return map
        }

        val s = mapTo(selfOut, selfIn)
        val c = if (crossOut.isEmpty()) emptyMap() else mapTo(crossOut, crossIn)
        if (s.size < selfIn.size) {
            throw IllegalStateException(
                "KV self-attention mapping incomplete: ${s.size}/${selfIn.size}"
            )
        }
        return s to c
    }

    private fun firstInputName(session: OrtSession): String = session.inputNames.first()

    private fun selfPastInputs(dec: OrtSession): List<String> =
        dec.inputNames
            .filter { it.startsWith("past_key_values.") && ".decoder." in it }
            .sorted()

    // ── preprocessing ──────────────────────────────────────────────────────

    /** Squash to 384×384 (official TrOCR preprocessing), white-stretch, normalize. */
    private fun preprocess(src: Bitmap): FloatArray {
        val sq = Bitmap.createScaledBitmap(src, IMG, IMG, true)
        val px = IntArray(IMG * IMG)
        sq.getPixels(px, 0, IMG, 0, 0, IMG, IMG)
        sq.recycle()

        // Light contrast stretch so the background lands near white.
        var lo = 255; var hi = 0
        val lum = IntArray(IMG * IMG)
        for (i in px.indices) {
            val p = px[i]
            val l = ((Color.red(p) * 77 + Color.green(p) * 151 + Color.blue(p) * 28) shr 8)
            lum[i] = l
            if (l < lo) lo = l
            if (l > hi) hi = l
        }
        val range = max(1, hi - lo)

        val out = FloatArray(3 * IMG * IMG)
        var o = 0
        for (i in px.indices) {
            val stretched = ((lum[i] - lo) * 255f / range).coerceIn(0f, 255f)
            // TrOCR normalize: (x/255 - 0.5) / 0.5
            val v = (stretched / 255f - 0.5f) * 2f
            out[o] = v                 // R
            out[IMG * IMG + o] = v     // G
            out[2 * IMG * IMG + o] = v // B
            o++
        }
        return out
    }

    // ── line segmentation (horizontal ink projection) ─────────────────────

    fun splitLinesWithBounds(page: Bitmap, maxLines: Int = 40): List<Triple<Int, Int, Bitmap>> {
        val w = page.width; val h = page.height
        val scale = if (max(w, h) > 1600) 1600f / max(w, h) else 1f
        val sw = max(1, (w * scale).toInt())
        val sh = max(1, (h * scale).toInt())
        val small = if (scale < 1f) Bitmap.createScaledBitmap(page, sw, sh, true) else page
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== page) small.recycle()

        val lum = IntArray(sw * sh)
        for (i in px.indices) {
            val p = px[i]
            lum[i] = (Color.red(p) * 77 + Color.green(p) * 151 + Color.blue(p) * 28) shr 8
        }
        // Otsu threshold for ink/background.
        val hist = IntArray(256)
        for (l in lum) hist[l.coerceIn(0, 255)]++
        val total = lum.size
        var sum = 0L; for (i in 0..255) sum += i.toLong() * hist[i]
        var sumB = 0L; var wB = 0; var best = 0.0; var thr = 128
        for (t in 0..255) {
            wB += hist[t]; if (wB == 0) continue
            val wF = total - wB; if (wF == 0) break
            sumB += t.toLong() * hist[t]
            val mB = sumB.toDouble() / wB
            val mF = (sum - sumB).toDouble() / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; thr = t }
        }

        // Row ink profile → runs of inked rows → merge close runs → segments.
        val rowInk = IntArray(sh)
        for (y in 0 until sh) {
            var c = 0
            val row = y * sw
            for (x in 0 until sw) if (lum[row + x] < thr) c++
            rowInk[y] = c
        }
        val inkThresh = max(1, (sw * 0.01f).toInt())
        val segments = mutableListOf<Pair<Int, Int>>() // y ranges (inclusive)
        var start = -1
        for (y in 0 until sh) {
            if (rowInk[y] >= inkThresh && start < 0) start = y
            if (rowInk[y] < inkThresh && start >= 0) { segments.add(start to y - 1); start = -1 }
        }
        if (start >= 0) segments.add(start to sh - 1)

        // Merge runs separated by small gaps (<1.2% of height).
        val merged = mutableListOf<Pair<Int, Int>>()
        val gap = max(3, (sh * 0.012f).toInt())
        for (seg in segments) {
            val last = merged.lastOrNull()
            if (last != null && seg.first - last.second <= gap) {
                merged[merged.size - 1] = last.first to seg.second
            } else merged.add(seg)
        }

        // Split over-tall segments (> 2.4× median height).
        val heights = merged.map { it.second - it.first + 1 }.sorted()
        val median = heights.getOrNull(heights.size / 2) ?: (sh / 8)
        val split = mutableListOf<Pair<Int, Int>>()
        for (seg in merged) {
            val hh = seg.second - seg.first + 1
            if (hh > median * 2.4f && hh > 60) {
                val parts = (hh / (median * 1.5f)).toInt().coerceIn(2, 6)
                val step = hh / parts
                for (i in 0 until parts) {
                    val a = seg.first + i * step
                    split.add(a to min(seg.second, a + step - 1))
                }
            } else split.add(seg)
        }

        // Crop back from the full-resolution page with a small vertical pad.
        return split.take(maxLines).mapNotNull { (a, b) ->
            val pad = max(2, ((b - a) * 0.18f).toInt())
            val y0 = ((a - pad).coerceAtLeast(0) / scale).toInt()
            val y1 = (((b + pad).coerceAtMost(sh - 1) + 1) / scale).toInt()
            val lineH = (y1 - y0).coerceIn(8, page.height)
            if (lineH < 8) return@mapNotNull null
            Triple(
                y0.coerceIn(0, page.height - 1),
                (y0 + lineH).coerceAtMost(page.height),
                Bitmap.createBitmap(page, 0, y0.coerceIn(0, page.height - 1), page.width, lineH)
            )
        }
    }

    /** Plain crops (no bounds) — kept for callers that only need the bitmaps. */
    fun splitLines(page: Bitmap, maxLines: Int = 40): List<Bitmap> =
        splitLinesWithBounds(page, maxLines).map { it.third }
}
