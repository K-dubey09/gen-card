package com.gencard.mobile.graphrag

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.gencard.mobile.ModelCatalog
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.sqrt

/**
 * On-device sentence embeddings: **all-MiniLM-L6-v2 int8** (ONNX, ~23 MB,
 * 384-dim, mean-pooled + L2-normalised) — the embedder that turns chunks and
 * entities into vectors for GraphRAG.
 *
 * Why this model: at 23 MB int8 it is ~17× smaller than bge-small while
 * keeping > 95% of its retrieval quality on typical study material, and it
 * runs in a few ms per sentence on a phone CPU.
 *
 * Vectors are stored as float32 blobs in the local SQLite graph store
 * (the "vector db" of this project) — see [GraphStore].
 */
object Embedder {

    private const val TAG = "Embedder"
    private const val MAX_LEN = 256
    private const val BATCH = 8

    private val lock = ReentrantLock()
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var tokenizer: WordPieceTokenizer? = null

    val isLoaded: Boolean get() = lock.withLock { session != null }

    fun ensure(ctx: Context) {
        lock.withLock {
            if (session != null) return
            val bundle = ModelCatalog.EMBEDDER
            if (!ModelCatalog.isComplete(ctx, bundle)) {
                throw IllegalStateException(
                    "MiniLM embedder not downloaded yet — get it in the Models tab (~23 MB, one-time)."
                )
            }
            val dir = ModelCatalog.dir(ctx, bundle)
            val e = OrtEnvironment.getEnvironment()
            val so = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(maxOf(2, Runtime.getRuntime().availableProcessors() / 2))
            }
            val s = e.createSession(File(dir, "model.onnx").absolutePath, so)
            val tok = WordPieceTokenizer.load(File(dir, "tokenizer.json"))
            env = e; session = s; tokenizer = tok
            Log.i(TAG, "MiniLM embedder loaded from local storage (vocab=${tok.vocabSize})")
        }
    }

    fun release(reason: String) {
        lock.withLock {
            try { session?.close() } catch (_: Throwable) {}
            session = null; tokenizer = null; env = null
            Log.i(TAG, "MiniLM embedder unloaded from RAM (reason: $reason)")
        }
    }

    /** Dimension of the embedding space (384 for MiniLM-L6). */
    const val DIM = 384

    /** Embed a list of texts (mean pooling + L2 norm). Order is preserved. */
    fun embed(texts: List<String>): Array<FloatArray> {
        val e = env ?: throw IllegalStateException("embedder not loaded")
        val s = session ?: throw IllegalStateException("embedder not loaded")
        val tok = tokenizer ?: throw IllegalStateException("embedder not loaded")

        val out = arrayOfNulls<FloatArray>(texts.size)
        var i = 0
        while (i < texts.size) {
            val batchTexts = texts.subList(i, minOf(texts.size, i + BATCH))
            val encoded = batchTexts.map { tok.encode(it, MAX_LEN) }
            val maxL = encoded.maxOf { it.size }
            val b = encoded.size
            val ids = LongArray(b * maxL)
            val mask = LongArray(b * maxL)
            for (row in 0 until b) {
                for (col in 0 until maxL) {
                    val idx = row * maxL + col
                    if (col < encoded[row].size) { ids[idx] = encoded[row][col].toLong(); mask[idx] = 1 }
                }
            }
            val idsT = OnnxTensor.createTensor(e, LongBuffer.wrap(ids), longArrayOf(b.toLong(), maxL.toLong()))
            val maskT = OnnxTensor.createTensor(e, LongBuffer.wrap(mask), longArrayOf(b.toLong(), maxL.toLong()))
            val inputs = HashMap<String, OnnxTensor>()
            val wantsTypeIds = s.inputNames.any { it.contains("token_type_ids") }
            if (wantsTypeIds) {
                val types = LongArray(b * maxL) // all zeros for single-sentence inputs
                inputs["token_type_ids"] = OnnxTensor.createTensor(
                    e, LongBuffer.wrap(types), longArrayOf(b.toLong(), maxL.toLong())
                )
            }
            inputs["input_ids"] = idsT
            inputs["attention_mask"] = maskT

            val res = s.run(inputs)
            try {
                val tensor = res.get(0) as OnnxTensor
                val shape = tensor.info.shape // [b, L, 384] or [b, 384]
                val fb = tensor.floatBuffer.duplicate()
                if (shape.size == 3) {
                    val L = shape[1].toInt(); val d = shape[2].toInt()
                    for (row in 0 until b) {
                        val vec = FloatArray(d)
                        var sum = 0f; var maskSum = 0f
                        for (t in 0 until L) {
                            val m = mask[row * maxL + t].toFloat()
                            for (k in 0 until d) {
                                val v = fb.get(row * L * d + t * d + k) * m
                                vec[k] += v; sum += v * v
                            }
                            maskSum += m
                        }
                        val norm = sqrt(sum).coerceAtLeast(1e-8f)
                        for (k in 0 until d) vec[k] /= norm
                        out[i + row] = vec
                    }
                } else {
                    // pre-pooled export: [b, 384]
                    val d = shape[1].toInt()
                    for (row in 0 until b) {
                        val vec = FloatArray(d)
                        var sum = 0f
                        for (k in 0 until d) { vec[k] = fb.get(row * d + k); sum += vec[k] * vec[k] }
                        val norm = sqrt(sum).coerceAtLeast(1e-8f)
                        for (k in 0 until d) vec[k] /= norm
                        out[i + row] = vec
                    }
                }
            } finally {
                res.close(); idsT.close(); maskT.close()
                inputs["token_type_ids"]?.close()
            }
            i += BATCH
        }
        @Suppress("UNCHECKED_CAST")
        return out as Array<FloatArray>
    }

    fun embedOne(text: String): FloatArray = embed(listOf(text))[0]

    // ── vector helpers (the "vector db" math) ──────────────────────────────

    fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        val n = minOf(a.size, b.size)
        for (i in 0 until n) dot += a[i] * b[i]
        return dot // both are L2-normalised → dot == cosine
    }

    /** float[] → compact little-endian blob for SQLite storage. */
    fun toBlob(v: FloatArray): ByteArray {
        val bb = java.nio.ByteBuffer.allocate(v.size * 4)
        bb.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (x in v) bb.putFloat(x)
        return bb.array()
    }

    fun fromBlob(blob: ByteArray): FloatArray {
        val bb = java.nio.ByteBuffer.wrap(blob)
        bb.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(blob.size / 4)
        for (i in out.indices) out[i] = bb.float
        return out
    }
}
