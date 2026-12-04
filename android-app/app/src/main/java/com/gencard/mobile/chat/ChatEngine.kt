package com.gencard.mobile.chat

/**
 * Chat prompt engineering for Qwen2.5-1.5B (ChatML) — the pure part of the
 * chat turn: system prompt, tag-protocol contract, history digest, ChatML
 * turn framing and the strict per-section character budgets that keep every
 * turn inside the model's 1280-token KV window.
 *
 * Budget arithmetic (≈3.5 chars/token for multilingual Qwen tokenizer):
 *
 *   FIRST turn of a session (KV built fresh):
 *     system ≈ 640 chars ≈ 180 tok, prompt ≤ 2000 chars ≈ 570 tok
 *     → ≈ 750 tok consumed, ≈ 530 tok left for the reply (≈ 1.9k chars —
 *       2 compact cards + prose, or 1 poster + prose).
 *
 *   FOLLOW-UP turns (warm KV session — LlmEngine already holds the system
 *   prompt and the whole conversation): only [turnChunk] is prefilled
 *   (≤ 2000 chars ≈ 570 tok) — this is why a follow-up answer STARTS in
 *   ~1 s instead of repeating the first-question latency.
 *
 * The card template deliberately OMITS visualBrief/color requirements the
 * web renderer wants: CardSanitizer derives/repairs those, so the 1.5B model
 * spends tokens on content, not on schema ceremony.
 *
 * Pure functions — unit-tested on the JVM.
 */
object ChatEngine {

    /** Hard ceiling for everything the model may read in one turn. */
    const val PROMPT_CHAR_BUDGET = 2000

    /**
     * Reply head-room, enforced by budget arithmetic + a hard stop: the
     * system prompt demands SHORT bodies so 2 cards + prose fit in ~530 tok.
     */
    const val REPLY_TOKEN_TARGET = 530

    const val SYSTEM_PROMPT = """You are GenCard's offline assistant on the user's phone. Answer in the user's language, concise, grounded in the CONTEXT given.
Tags (always CLOSE every tag with its </card> or </poster> on its own line):
<card>{"title":"<=80c","category":"<=30c","explanation":"2 short sentences","keyPoints":["3-4 facts"],"summary":"1 sentence","importance":1-5}</card>
<poster>{"title":"<=8 words","subtitle":"1 line","lines":["4-5 short lines"],"palette":"teal|emerald|amber|rose|violet|cyan|orange|lime","footer":"credit"}</poster>
Rules: valid JSON only inside tags, no markdown inside tags; at most 2 cards or 1 poster per reply; ALWAYS write 1-2 sentences of prose before the first tag and after the last tag; cite pages as (p.N) when the context has them; keep the whole reply under 300 words."""

    // ── ChatML framing ──────────────────────────────────────────────────────

    /** The system chunk — first thing ever added to a fresh session. */
    fun systemChunk(system: String): String =
        "<|im_start|>system\n$system<|im_end|>\n"

    /** A framed user turn; the trailing assistant header opens the decode. */
    fun turnChunk(prompt: String): String =
        "<|im_start|>user\n$prompt<|im_end|>\n<|im_start|>assistant\n"

    /**
     * Compact-memory chunk — added when a session is (re)built mid-conversation
     * so the model keeps a condensed memory of everything before.
     */
    fun digestChunk(history: String): String =
        "<|im_start|>system\nMemory of the conversation so far:\n$history<|im_end|>\n"

    /**
     * Build the final user-turn prompt: history digest + optional GraphRAG
     * context + attachment digest + the user's message. Every section is
     * truncated to its budget so the SUM stays inside [PROMPT_CHAR_BUDGET].
     * (history is passed ONLY on the first turn of a KV session or after a
     * rebuild — warm sessions already hold the conversation.)
     */
    fun buildTurnPrompt(
        history: String,
        graphContext: String?,
        attachmentDigest: String?,
        userText: String
    ): String {
        val parts = ArrayList<String>()
        var used = 0

        fun add(budget: Int, content: () -> String): Boolean {
            if (used >= PROMPT_CHAR_BUDGET) return false
            val c = content().trim()
            if (c.isEmpty()) return false
            val room = minOf(budget, PROMPT_CHAR_BUDGET - used)
            val t = c.take(room)
            parts.add(t)
            // +3 = the "\n\n" join separator + safety, so the FINAL joined
            // prompt can never exceed PROMPT_CHAR_BUDGET
            used += t.length + 3
            return true
        }

        if (history.isNotBlank()) add(500) { "Recent conversation:\n$history" }
        if (!graphContext.isNullOrBlank()) add(700) {
            "Context from the user's indexed documents (cite as p.N):\n$graphContext"
        }
        if (!attachmentDigest.isNullOrBlank()) add(200) { "Attached document summary:\n$attachmentDigest" }
        add(600) { userText }

        return parts.joinToString("\n\n")
    }

    /**
     * The tag contract is enforced at reply-parse time (ChatTags + the
     * StreamHarness); this helper tells the caller whether the reply actually
     * produced anything renderable — used for stats and notifications.
     */
    fun hasRenderableTags(raw: String): Boolean =
        raw.contains("<card", ignoreCase = true) ||
            raw.contains("<poster", ignoreCase = true) ||
            raw.contains("\"cards\"", ignoreCase = true)

    /**
     * A short digest of what a document contains (goes into the prompt when
     * the user references an attachment without a GraphRAG question).
     */
    fun attachmentDigestOf(att: ChatModels.AttachmentRef, firstChars: String): String =
        buildString {
            append("${att.kind.uppercase()} \"${att.name}\" — ")
            append("${att.pages} page(s)/part(s), ${att.chars} chars")
            if (att.images > 0) append(", $att.images embedded image(s) OCR'd")
            if (att.engines.isNotEmpty()) append(" · read via ${att.engines.joinToString(", ")}")
            if (att.indexed) append(" · indexed for GraphRAG")
            append("\n")
            append(firstChars.take(220))
        }
}
