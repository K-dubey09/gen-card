package com.gencard.mobile

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.util.Log
import com.gencard.mobile.OcrBlock
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Printed-text OCR: PaddleOCR PP-OCRv4 (mobile) det + cls + rec, ONNX, ~16 MB
 * total — the best size/accuracy trade-off available on-device.
 *
 * Pipeline (RapidOCR-compatible, pure Android SDK — no OpenCV):
 *   page → resize ≤960 → DBNet det (prob map → connected components →
 *   padded boxes) → angle cls (0/180°) → CRNN rec (CTC greedy decode with the
 *   ppocr_keys_v1 charset) → reading-order text.
 *
 * Model lifecycle = local-storage ⇄ RAM (filesDir/ppocr/ → sessions → release).
 */
object PaddleOcrEngine {

    private const val TAG = "PaddleOcrEngine"
    private const val DET_SIDE = 960          // longest side fed to DBNet
    private const val DET_BIN_THRESH = 0.30f  // prob map → binary
    private const val DET_BOX_SCORE = 0.50f   // mean prob inside component
    private const val REC_H = 48
    private const val REC_W = 320
    private const val CLS_W = 192
    private const val MAX_BOXES = 400

    private val lock = ReentrantLock()
    private var env: OrtEnvironment? = null
    private var detSession: OrtSession? = null
    private var clsSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var dict: List<String> = emptyList()

    val isLoaded: Boolean get() = lock.withLock { detSession != null }

    fun ensure(ctx: Context) {
        lock.withLock {
            if (detSession != null) return
            val bundle = ModelCatalog.PPOCR
            if (!ModelCatalog.isComplete(ctx, bundle)) {
                throw IllegalStateException(
                    "PP-OCRv4 printed-text model not downloaded yet — get it in the Models tab (~16 MB, one-time)."
                )
            }
            val dir = ModelCatalog.dir(ctx, bundle)
            val e = OrtEnvironment.getEnvironment()
            val so = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(max(2, Runtime.getRuntime().availableProcessors() / 2))
            }
            val det = e.createSession(File(dir, "det.onnx").absolutePath, so)
            val cls = try {
                e.createSession(File(dir, "cls.onnx").absolutePath, so)
            } catch (t: Throwable) {
                Log.w(TAG, "cls model unavailable — angle correction disabled: ${t.message}")
                null
            }
            val rec = e.createSession(File(dir, "rec.onnx").absolutePath, so)
            val chars = File(dir, "dict.txt").readLines()
                .map { it.trimEnd('\r') }
            env = e; detSession = det; clsSession = cls; recSession = rec; dict = chars
            Log.i(TAG, "PP-OCRv4 loaded from local storage (dict=${dict.size} chars)")
        }
    }

    fun release(reason: String) {
        lock.withLock {
            try { detSession?.close() } catch (_: Throwable) {}
            try { clsSession?.close() } catch (_: Throwable) {}
            try { recSession?.close() } catch (_: Throwable) {}
            detSession = null; clsSession = null; recSession = null; env = null; dict = emptyList()
            Log.i(TAG, "PP-OCRv4 unloaded from RAM (reason: $reason)")
        }
    }

    /** Whole page → text in reading order. Loads the engine on demand. */
    fun recognize(ctx: Context, bitmap: Bitmap, onBox: (Int, Int) -> Unit = { _, _ -> }): String {
        ensure(ctx)
        lock.withLock { return joinBlocksAsText(recognizeBlocksLocked(bitmap, onBox)) }
    }

    /**
     * Whole page → structured blocks (text + bbox + detection confidence).
     * This is the layout-aware entry point used by the Document Knowledge
     * Representation pipeline — the plain-text path is a join over these.
     */
    fun recognizeBlocks(ctx: Context, bitmap: Bitmap, onBox: (Int, Int) -> Unit = { _, _ -> }): List<OcrBlock> {
        ensure(ctx)
        lock.withLock { return recognizeBlocksLocked(bitmap, onBox) }
    }

    private fun recognizeBlocksLocked(bitmap: Bitmap, onBox: (Int, Int) -> Unit): List<OcrBlock> {
        val e = env ?: throw IllegalStateException("PP-OCRv4 not loaded")
        val boxes = detect(e, bitmap)
        if (boxes.isEmpty()) return emptyList()

        // Reading order: group into rows by vertical overlap, sort each row left→right.
        val sorted = boxes.sortedBy { it.cy }
        val rows = mutableListOf<MutableList<Box>>()
        for (b in sorted) {
            val row = rows.lastOrNull { row ->
                val last = row.last()
                val overlap = min(last.ymax, b.ymax) - max(last.ymin, b.ymin)
                overlap > 0.4f * min(last.height, b.height)
            }
            if (row != null) row.add(b) else rows.add(mutableListOf(b))
        }
        val ordered = rows.flatMap { it.sortedBy { x -> x.xmin } }

        val out = mutableListOf<OcrBlock>()
        ordered.forEachIndexed { i, box ->
            onBox(i + 1, ordered.size)
            val crop = cropRect(bitmap, box) ?: return@forEachIndexed
            try {
                val oriented = correctAngle(e, crop)
                val line = recognizeLine(e, oriented)
                if (line.isNotBlank()) {
                    out.add(
                        OcrBlock(
                            page = 0, text = line,
                            xmin = box.xmin, ymin = box.ymin,
                            xmax = box.xmax, ymax = box.ymax,
                            confidence = box.score, engine = "ppocr"
                        )
                    )
                }
            } finally {
                crop.recycle()
            }
        }
        return out
    }

    // ── detection (DBNet) ──────────────────────────────────────────────────

    private data class Box(
        val xmin: Float, val ymin: Float, val xmax: Float, val ymax: Float,
        val score: Float
    ) {
        val width get() = xmax - xmin
        val height get() = ymax - ymin
        val cy get() = (ymin + ymax) / 2f
    }

    private fun detect(e: OrtEnvironment, page: Bitmap): List<Box> {
        val det = detSession ?: throw IllegalStateException("det session missing")
        // Resize keeping aspect, dims rounded to /32, longest side ≤ 960.
        var w = page.width; var h = page.height
        val longSide = max(w, h)
        var ratio = 1f
        if (longSide > DET_SIDE) ratio = DET_SIDE.toFloat() / longSide
        var rw = max(32, (w * ratio / 32).roundToInt() * 32)
        var rh = max(32, (h * ratio / 32).roundToInt() * 32)
        rw = min(rw, 1280); rh = min(rh, 1280)

        val scaled = if (rw != w || rh != h) {
            Bitmap.createScaledBitmap(page, rw, rh, true)
        } else page
        val px = IntArray(rw * rh)
        scaled.getPixels(px, 0, rw, 0, 0, rw, rh)
        if (scaled !== page) scaled.recycle()

        // BGR + ImageNet mean/std (matches RapidOCR preprocessing for these exports).
        val data = FloatArray(3 * rw * rh)
        val n = rw * rh
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (i in 0 until n) {
            val p = px[i]
            val b = (Color.blue(p)) / 255f
            val g = (Color.green(p)) / 255f
            val r = (Color.red(p)) / 255f
            data[i] = (b - mean[0]) / std[0]
            data[n + i] = (g - mean[1]) / std[1]
            data[2 * n + i] = (r - mean[2]) / std[2]
        }

        val inputName = det.inputNames.first()
        val tensor = OnnxTensor.createTensor(
            e, FloatBuffer.wrap(data), longArrayOf(1, 3, rh.toLong(), rw.toLong())
        )
        val result = det.run(mapOf(inputName to tensor))
        tensor.close()
        val prob = try {
            result.get(0) as OnnxTensor
        } catch (t: Throwable) {
            result.close(); throw t
        }
        val shape = prob.info.shape // [1,1,H,W]
        val ph = shape[2].toInt(); val pw = shape[3].toInt()
        val fb = prob.floatBuffer.duplicate()
        val map = FloatArray(ph * pw)
        for (i in 0 until ph * pw) map[i] = fb.get(i)
        result.close()

        // Binarize + connected components (4-neighbour BFS).
        val bin = BooleanArray(ph * pw)
        for (i in map.indices) bin[i] = map[i] > DET_BIN_THRESH
        val visited = BooleanArray(ph * pw)
        val stack = IntArray(ph * pw)
        val boxes = mutableListOf<Box>()
        for (i in bin.indices) {
            if (!bin[i] || visited[i]) continue
            if (boxes.size >= MAX_BOXES) break
            var sp = 0; stack[sp++] = i; visited[i] = true
            var minX = pw; var maxX = 0; var minY = ph; var maxY = 0; var count = 0; var score = 0f
            while (sp > 0) {
                val idx = stack[--sp]
                val y = idx / pw; val x = idx % pw
                count++; score += map[idx]
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
                if (x > 0 && bin[idx - 1] && !visited[idx - 1]) { visited[idx - 1] = true; stack[sp++] = idx - 1 }
                if (x < pw - 1 && bin[idx + 1] && !visited[idx + 1]) { visited[idx + 1] = true; stack[sp++] = idx + 1 }
                if (y > 0 && bin[idx - pw] && !visited[idx - pw]) { visited[idx - pw] = true; stack[sp++] = idx - pw }
                if (y < ph - 1 && bin[idx + pw] && !visited[idx + pw]) { visited[idx + pw] = true; stack[sp++] = idx + pw }
            }
            if (count < 8) continue
            val avg = score / count
            if (avg < DET_BOX_SCORE) continue
            // map det-space (pw×ph == rw×rh in our pipeline) back to page coords
            val sx = w.toFloat() / rw
            val sy = h.toFloat() / rh
            val pad = 2f
            boxes.add(
                Box(
                    (minX - pad) * sx, (minY - pad) * sy,
                    (maxX + 1 + pad) * sx, (maxY + 1 + pad) * sy,
                    avg
                )
            )
        }
        return boxes
    }

    private fun cropRect(page: Bitmap, b: Box): Bitmap? {
        val x0 = b.xmin.roundToInt().coerceIn(0, page.width - 1)
        val y0 = b.ymin.roundToInt().coerceIn(0, page.height - 1)
        val cw = (b.width.roundToInt()).coerceIn(4, page.width - x0)
        val ch = (b.height.roundToInt()).coerceIn(4, page.height - y0)
        if (cw < 4 || ch < 4) return null
        return Bitmap.createBitmap(page, x0, y0, cw, ch)
    }

    // ── angle classification (0/180°) ──────────────────────────────────────

    private fun correctAngle(e: OrtEnvironment, crop: Bitmap): Bitmap {
        val cls = clsSession ?: return crop
        if (crop.height > crop.width) return crop // vertical strips: keep as-is
        val src = resizeTo(crop, REC_H, CLS_W)
        val data = chwNorm(src, 0.5f, 0.5f)
        src.recycle()
        val inputName = cls.inputNames.first()
        val t = OnnxTensor.createTensor(
            e, FloatBuffer.wrap(data), longArrayOf(1, 3, REC_H.toLong(), CLS_W.toLong())
        )
        val res = cls.run(mapOf(inputName to t))
        t.close()
        return try {
            val out = res.get(0) as OnnxTensor
            val shape = out.info.shape
            if (shape.size >= 2 && shape[1] >= 2) {
                val fb = out.floatBuffer.duplicate()
                val p180 = fb.get(1)
                if (p180 > 0.9f) rotate180(crop) else crop
            } else crop
        } catch (_: Throwable) {
            crop
        } finally {
            res.close()
        }
    }

    private fun rotate180(bmp: Bitmap): Bitmap {
        val m = Matrix()
        m.postRotate(180f)
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
        bmp.recycle()
        return out
    }

    // ── recognition (CRNN + CTC) ───────────────────────────────────────────

    private fun recognizeLine(e: OrtEnvironment, crop: Bitmap): String {
        val rec = recSession ?: throw IllegalStateException("rec session missing")
        val dict = dict
        if (dict.isEmpty()) throw IllegalStateException("rec charset (dict.txt) missing")

        val w = if (crop.width <= REC_W * REC_H / max(1, crop.height)) {
            REC_W
        } else {
            min(REC_W, (crop.width.toFloat() * REC_H / crop.height).roundToInt())
        }
        val resized = resizeTo(crop, REC_H, w)
        val data = FloatArray(3 * REC_H * REC_W)
        chwNormInto(resized, 0.5f, 0.5f, data, REC_W)
        resized.recycle()

        val inputName = rec.inputNames.first()
        val t = OnnxTensor.createTensor(
            e, FloatBuffer.wrap(data), longArrayOf(1, 3, REC_H.toLong(), REC_W.toLong())
        )
        val res = rec.run(mapOf(inputName to t))
        t.close()
        try {
            val out = res.get(0) as OnnxTensor
            val shape = out.info.shape // [1, T, C]
            val timeSteps = shape[1].toInt()
            val classes = shape[2].toInt()
            val fb = out.floatBuffer.duplicate()
            val sb = StringBuilder()
            var prev = -1
            for (ts in 0 until timeSteps) {
                var best = 0; var bestVal = -Float.MAX_VALUE
                val base = ts * classes
                for (c in 0 until classes) {
                    val v = fb.get(base + c)
                    if (v > bestVal) { bestVal = v; best = c }
                }
                if (best != prev && best != 0) { // 0 = CTC blank
                    val ch = dict.getOrNull(best - 1) ?: ""
                    if (ch.isNotEmpty()) sb.append(ch)
                }
                prev = best
            }
            return sb.toString().trim()
        } finally {
            res.close()
        }
    }

    // ── small helpers ──────────────────────────────────────────────────────

    private fun resizeTo(src: Bitmap, h: Int, w: Int): Bitmap =
        Bitmap.createScaledBitmap(src, max(1, w), h, true)

    /** CHW (BGR), (x/255 - mean)/std. */
    private fun chwNorm(src: Bitmap, mean: Float, std: Float): FloatArray {
        val out = FloatArray(3 * src.height * src.width)
        chwNormInto(src, mean, std, out, src.width)
        return out
    }

    private fun chwNormInto(src: Bitmap, mean: Float, std: Float, out: FloatArray, w: Int) {
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val n = w * h
        for (i in 0 until n) {
            val p = px[i]
            out[i] = ((Color.blue(p)) / 255f - mean) / std
            out[n + i] = ((Color.green(p)) / 255f - mean) / std
            out[2 * n + i] = ((Color.red(p)) / 255f - mean) / std
        }
    }
}
