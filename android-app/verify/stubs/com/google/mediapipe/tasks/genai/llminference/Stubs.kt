package com.google.mediapipe.tasks.genai.llminference

import android.content.Context

// ── Minimal MediaPipe GenAI stubs (compile-check only, NOT shipped) ──────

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
    fun generateResponse(): String = ""
    fun close() {}
}
