package com.gencard.mobile

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.ProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The local Small Language Model: **Qwen2.5-1.5B-Instruct** (q8, LiteRT .task,
 * ~1.5 GB) running through MediaPipe's LLM Inference runtime — 100% on-device.
 *
 * LATENCY MODEL (why the model now STAYS LOADED between turns):
 *
 * The old design called [release] after every turn, so EVERY question paid
 * the full first-question bill again: ~10-30 s to map the 1.6 GB model back
 * into RAM + a full prefill of the whole prompt. The new design keeps the
 * model warm and keeps ONE native KV-cache session per conversation
 * ([LlmInferenceSession.addQueryChunk] appends to the context that is
 * already cached), so a follow-up turn:
 *
 *   - skips the model load entirely (stays in RAM ~10 idle minutes),
 *   - prefills ONLY the new user chunk (the KV cache still holds everything
 *     before it) — "perfect memory" while the window lasts,
 *   - streams tokens to the UI as they are decoded (no blocking wait).
 *
 * When a conversation outgrows the model's fixed KV window (ekv1280 → 1280
 * tokens total), the session is transparently REBUILT from a compact history
 * digest — the caller gets `rebuilt=true` and knows the memory is now the
 * digest, not the verbatim transcript.
 *
 * Lifecycle: [ensure] maps the model; [release] unmaps it — on system memory
 * pressure (App.onTrimMemory, guarded: never while a generation is running),
 * on [IDLE_RELEASE_MS] of silence (watchdog), or explicitly. Native memory,
 * not the Java heap.
 */
object LlmEngine {

    private const val TAG = "LlmEngine"

    /** Keep the 1.6 GB model warm this long between turns, then unload. */
    const val IDLE_RELEASE_MS = 10 * 60 * 1000L

    /**
     * Session token ceiling — the ekv1280 variant holds 1280 tokens TOTAL
     * (prompt + all history + reply). We stay 160 tokens under for decode
     * headroom; hitting it triggers a transparent session rebuild.
     */
    const val SESSION_TOKEN_LIMIT = 1120

    private val lock = ReentrantLock()

    private var llm: LlmInference? = null
    private var modelPath: String? = null
    private var appCtx: Context? = null

    @Volatile private var generating = false
    @Volatile private var lastUsedMs = 0L
    private val watchdogStarted = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** One warm KV session per conversation (convId → handle). */
    private class SessionHandle internal constructor(
        val session: LlmInferenceSession,
        val systemPrompt: String
    ) {
        /** Running token estimate of everything cached in this session. */
        @Volatile var estTokens: Int = 0
    }

    private val sessions = LinkedHashMap<String, SessionHandle>()

    /** Outcome of one streamed chat turn. */
    data class TurnResult(
        val text: String,
        val cancelled: Boolean,
        /** true when the KV session had to be (re)built this turn. */
        val rebuilt: Boolean
    )

    val isLoaded: Boolean get() = lock.withLock { llm != null }
    fun isGenerating(): Boolean = generating
    fun hasSession(convId: String): Boolean = lock.withLock { sessions.containsKey(convId) }

    fun modelFile(ctx: Context): File =
        File(ModelCatalog.dir(ctx, ModelCatalog.LLM), "qwen2.5-1.5b-instruct-q8.task")

    /** App.onCreate — remember the app context and start the idle watchdog. */
    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
        if (watchdogStarted.compareAndSet(false, true)) {
            scope.launch {
                while (true) {
                    delay(30_000)
                    try {
                        if (isLoaded && !generating &&
                            System.currentTimeMillis() - lastUsedMs > IDLE_RELEASE_MS
                        ) {
                            release("idle ${IDLE_RELEASE_MS / 60_000} min")
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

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
            lastUsedMs = System.currentTimeMillis()
            Log.i(TAG, "SLM loaded from local storage: $path")
        }
    }

    fun release(reason: String) {
        lock.withLock {
            if (generating) {
                // never kill the model under a live generation — the watchdog
                // retries on its next tick
                Log.i(TAG, "release deferred — generation in progress ($reason)")
                return
            }
            closeSessionsLocked()
            try { llm?.close() } catch (_: Throwable) {}
            llm = null; modelPath = null
            Log.i(TAG, "SLM unloaded from RAM (reason: $reason)")
        }
    }

    private fun closeSessionsLocked() {
        for ((_, h) in sessions) {
            try { h.session.close() } catch (_: Throwable) {}
        }
        sessions.clear()
    }

    /** Forget one conversation's KV session (chat deleted / new chat). */
    fun dropSession(convId: String) {
        lock.withLock {
            sessions.remove(convId)?.let {
                try { it.session.close() } catch (_: Throwable) {}
            }
        }
    }

    /** Estimated token count of [text] against [session] (falls back to ~4 chars/token). */
    private fun estTok(session: LlmInferenceSession?, text: String): Int {
        if (text.isEmpty()) return 0
        return try {
            session?.sizeInTokens(text) ?: (text.length / 4)
        } catch (_: Throwable) {
            text.length / 4
        }
    }

    /**
     * ONE streamed chat turn against the conversation's persistent KV session.
     *
     * @param convId       conversation id — sessions are keyed per conversation
     * @param systemPrompt ChatML system prompt (injected on session build)
     * @param userChunk    the FULLY FRAMED user turn
     *                     ("<|im_start|>user\n…<|im_end|>\n<|im_start|>assistant\n")
     * @param digestChunk  optional framed compact-history chunk — used ONLY when
     *                     the session is being (re)built, so the model still
     *                     "remembers" the conversation in condensed form
     * @param onDelta      called on the decoder thread with each new text delta
     * @param shouldCancel cooperative cancel probe (polled every batch)
     */
    suspend fun chatTurnStreaming(
        ctx: Context,
        convId: String,
        systemPrompt: String,
        userChunk: String,
        digestChunk: String? = null,
        onDelta: (String) -> Unit,
        shouldCancel: () -> Boolean = { false }
    ): TurnResult {
        ensure(ctx)
        val llm0 = llm ?: throw IllegalStateException("SLM not loaded")

        // ── session acquire / budget check / build ─────────────────────────
        var rebuilt = false
        val handle: SessionHandle = lock.withLock {
            val existing = sessions[convId]
            val need = estTok(existing?.session, userChunk)
            if (existing != null && existing.estTokens + need > SESSION_TOKEN_LIMIT) {
                // out of KV window → rebuild from the compact digest
                try { existing.session.close() } catch (_: Throwable) {}
                sessions.remove(convId)
                rebuilt = true
            } else if (existing == null) {
                rebuilt = true
            }
            val h = sessions[convId] ?: run {
                val s = LlmInferenceSession.createFromOptions(
                    llm0,
                    LlmInferenceSession.LlmInferenceSessionOptions.builder()
                        .setTemperature(0.5f)
                        .setTopK(40)
                        .build()
                )
                val nh = SessionHandle(s, systemPrompt)
                val sysChunk = "<|im_start|>system\n$systemPrompt<|im_end|>\n"
                s.addQueryChunk(sysChunk)
                nh.estTokens += estTok(s, sysChunk)
                if (!digestChunk.isNullOrBlank()) {
                    s.addQueryChunk(digestChunk)
                    nh.estTokens += estTok(s, digestChunk)
                }
                sessions[convId] = nh
                nh
            }
            h.session.addQueryChunk(userChunk)
            h.estTokens += estTok(h.session, userChunk)
            h
        }

        // ── streamed generation (NOT holding the lock) ──────────────────────
        generating = true
        try {
            val sb = StringBuilder()
            var cancelled = false
            val completion = CompletableDeferred<String>()

            val listener = ProgressListener<String> { partial, _ ->
                // MediaPipe hands us the text generated SO FAR (cumulative);
                // be robust and also accept delta-shaped partials.
                if (partial != null) {
                    if (partial.length > sb.length && partial.startsWith(sb.toString())) {
                        val delta = partial.substring(sb.length)
                        sb.append(delta)
                        try { onDelta(delta) } catch (_: Throwable) {}
                    } else if (partial.isNotEmpty() && sb.isEmpty()) {
                        sb.append(partial)
                        try { onDelta(partial) } catch (_: Throwable) {}
                    } else if (partial.length > sb.length) {
                        // delta-shaped callback: append as-is
                        sb.append(partial)
                        try { onDelta(partial) } catch (_: Throwable) {}
                    }
                }
            }

            val fut = handle.session.generateResponseAsync(listener)
            fut.addListener(
                Runnable {
                    completion.complete(
                        try { fut.get() } catch (t: Throwable) {
                            Log.w(TAG, "generation future failed: ${t.message}")
                            ""
                        }
                    )
                },
                Executor { it.run() }
            )

            // cooperative cancel — poll the probe and kill the native decode
            val watcher = scope.launch {
                while (!completion.isCompleted) {
                    if (shouldCancel()) {
                        cancelled = true
                        try { handle.session.cancelGenerateResponseAsync() } catch (_: Throwable) {}
                        // the future completes (possibly exceptionally) after cancel;
                        // keep waiting for it instead of racing ahead
                    }
                    delay(150)
                }
            }

            val full = try {
                val done = completion.await()
                if (done.length > sb.length) done else sb.toString()
            } catch (_: Throwable) {
                cancelled = true
                sb.toString()
            }
            watcher.cancel()

            // the reply tokens are now part of the session KV cache
            handle.estTokens += estTok(handle.session, full) + 1
            lastUsedMs = System.currentTimeMillis()
            if (cancelled) {
                // the KV cache now holds a truncated reply with no <|im_end|>
                // terminator — the cleanest state for the NEXT turn is a fresh
                // session rebuilt from the compact digest
                lock.withLock {
                    sessions.remove(convId)?.let {
                        try { it.session.close() } catch (_: Throwable) {}
                    }
                }
                Log.i(TAG, "chat turn cancelled mid-stream (${sb.length} chars kept); session reset")
            }
            return TurnResult(full, cancelled, rebuilt)
        } finally {
            generating = false
        }
    }

    /**
     * One-shot ChatML completion (used by card generation and DKR
     * enrichment). Every call gets a fresh engine-level session, so prompts
     * are independent — the conversation KV sessions above are untouched.
     */
    fun chat(
        system: String,
        user: String,
        temperature: Float = 0.35f
    ): String {
        ensure(requireNotNull(appCtx) { "LlmEngine.attach(app) must run first" })
        val ctxLlm = llm ?: throw IllegalStateException("SLM not loaded")
        lastUsedMs = System.currentTimeMillis()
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
            return session.generateResponse()
        } finally {
            try { session.close() } catch (_: Throwable) {}
        }
    }
}
