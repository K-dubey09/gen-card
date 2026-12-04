package com.google.mediapipe.tasks.genai.llminference

import android.content.Context
import java.util.concurrent.Executor

// ── Minimal MediaPipe GenAI stubs (compile-check only, NOT shipped) ──────
// Mirrors the REAL tasks-genai 0.10.24 API surface that LlmEngine.kt uses
// (verified by reflecting the actual AAR): persistent KV sessions via
// addQueryChunk, streamed generation via generateResponseAsync(ProgressListener),
// cooperative cancellation via cancelGenerateResponseAsync, budget checks via
// sizeInTokens.

fun interface ProgressListener<T> {
    fun run(partial: T, done: Boolean)
}

/** Stand-in for com.google.common.util.concurrent.ListenableFuture<String>. */
class StubListenableFuture {
    fun addListener(r: Runnable, e: Executor) {}
    fun get(): String = ""
}

class LlmInference private constructor() {
    enum class Backend { CPU, GPU }

    class LlmInferenceOptions private constructor() {
        class Builder {
            fun setModelPath(path: String): Builder = this
            fun setMaxTokens(n: Int): Builder = this
            fun setMaxTopK(n: Int): Builder = this
            fun setPreferredBackend(backend: Backend): Builder = this
            fun build(): LlmInferenceOptions = LlmInferenceOptions()
        }
        companion object {
            fun builder(): Builder = Builder()
        }
    }

    companion object {
        fun createFromOptions(ctx: Context, options: LlmInferenceOptions): LlmInference = LlmInference()
    }

    fun close() {}
}

class LlmInferenceSession private constructor() {
    class LlmInferenceSessionOptions private constructor() {
        class Builder {
            fun setTemperature(t: Float): Builder = this
            fun setTopK(k: Int): Builder = this
            fun build(): LlmInferenceSessionOptions = LlmInferenceSessionOptions()
        }
        companion object {
            fun builder(): Builder = Builder()
        }
    }

    companion object {
        fun createFromOptions(llm: LlmInference, options: LlmInferenceSessionOptions): LlmInferenceSession =
            LlmInferenceSession()
    }

    fun addQueryChunk(text: String) {}
    fun sizeInTokens(text: String): Int = text.length / 4
    fun generateResponse(): String = ""
    fun generateResponseAsync(listener: ProgressListener<String>): StubListenableFuture =
        StubListenableFuture()
    fun cancelGenerateResponseAsync() {}
    fun close() {}
}
