package com.gencard.mobile

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The local Small Language Model: **Qwen2.5-1.5B-Instruct** (q8, LiteRT .task,
 * ~1.5 GB) running through MediaPipe's LLM Inference runtime — 100% on-device.
 *
 * Why ~1.5B: it is the largest class of model that still gives useful
 * structured output (JSON entity/relation extraction, community summaries,
 * card generation) at phone speeds (≈ 3-8 tok/s CPU, ≈ 10-20 tok/s GPU) while
 * fitting in ~2 GB RAM together with OCR/embedding sessions.
 *
 * Lifecycle: the .task file under filesDir/llm/ is loaded into RAM by [ensure]
 * and released by [release] (also from App.onTrimMemory). Native memory, not
 * the Java heap.
 */
object LlmEngine {

    private const val TAG = "LlmEngine"
    private val lock = ReentrantLock()

    private var llm: LlmInference? = null
    private var modelPath: String? = null

    val isLoaded: Boolean get() = lock.withLock { llm != null }

    fun modelFile(ctx: Context): File =
        File(ModelCatalog.dir(ctx, ModelCatalog.LLM), "qwen2.5-1.5b-instruct-q8.task")

    fun ensure(ctx: Context) {
        lock.withLock {
            if (llm != null) return
            val bundle = ModelCatalog.LLM
            if (!ModelCatalog.isComplete(ctx, bundle)) {
                throw IllegalStateException(
                    "The local SLM is not downloaded yet — get Qwen2.5-1.5B-Instruct " +
                        "in the Models tab (~1.5 GB, one-time download)."
                )
            }
            val path = modelFile(ctx).absolutePath
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(path)
                // ekv1280 model variant → keep the max sequence inside the KV cache.
                .setMaxTokens(1280)
                .setMaxTopK(64)
                .build()
            llm = try {
                LlmInference.createFromOptions(ctx, options)
            } catch (t: Throwable) {
                Log.w(TAG, "GPU/backend init failed, retrying default backend: ${t.message}")
                LlmInference.createFromOptions(
                    ctx,
                    LlmInference.LlmInferenceOptions.builder()
                        .setModelPath(path)
                        .setMaxTokens(1280)
                        .setMaxTopK(64)
                        .setPreferredBackend(LlmInference.Backend.CPU)
                        .build()
                )
            }
            modelPath = path
            Log.i(TAG, "SLM loaded from local storage: $path")
        }
    }

    fun release(reason: String) {
        lock.withLock {
            try { llm?.close() } catch (_: Throwable) {}
            llm = null; modelPath = null
            Log.i(TAG, "SLM unloaded from RAM (reason: $reason)")
        }
    }

    /**
     * One-shot ChatML completion. Every call gets a fresh session, so prompts
     * are independent — ideal for the per-chunk GraphRAG extraction loop.
     */
    fun chat(
        system: String,
        user: String,
        temperature: Float = 0.35f
    ): String {
        val ctxLlm = llm ?: throw IllegalStateException("SLM not loaded")
        val session = LlmInferenceSession.createFromOptions(
            ctxLlm,
            LlmInferenceSession.LlmInferenceSessionOptions.builder()
                .setTemperature(temperature)
                .setTopK(40)
                .build()
        )
        try {
            session.addQueryChunk(
                "<|im_start|>system\n$system<|im_end|>\n" +
                    "<|im_start|>user\n$user<|im_end|>\n" +
                    "<|im_start|>assistant\n"
            )
            // generateResponse() is synchronous in tasks-genai 0.10.x sessions.
            return session.generateResponse()
        } finally {
            try { session.close() } catch (_: Throwable) {}
        }
    }
}
