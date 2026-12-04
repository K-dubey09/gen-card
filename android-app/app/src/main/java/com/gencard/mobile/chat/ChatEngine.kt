package com.gencard.mobile.chat

/**
 * Chat prompt engineering for Qwen2.5-1.5B (ChatML) — the pure part of the
 * chat turn: system prompt, tag-protocol contract, history digest and the
 * strict per-section character budgets that keep prompt + generation inside
 * the model's 1280-token KV window.
 *
 * Budget arithmetic (≈3.5 chars/token for multilingual Qwen tokenizer):
 *   system ≈ 730 chars, history ≤ 600, GraphRAG context ≤ 900,
 *   attachment digest ≤ 200, user ≤ 600  →  prompt ≲ 3.0k chars ≈ 860 tok,
 *   leaving ≈ 420 tokens (≈ 1.5k chars) for the reply
 *   (2 compact cards or 1 poster + prose).
 *
 * The card template deliberately OMITS visualBrief/color requirements the
 * web renderer wants: CardSanitizer derives/repairs those, so the 1.5B model
 * spends tokens on content, not on schema ceremony.
 *
 * Pure functions — unit-tested on the JVM.
 */
object ChatEngine {

    /** Hard ceiling for everything the model may read in one turn. */
    const val PROMPT_CHAR_BUDGET = 2300

    const val SYSTEM_PROMPT = """You are GenCard's offline assistant, running on the user's phone. Answer in the user's language, concise, grounded in the CONTEXT given.
Tags you may use:
<card>{"title":"<=90c","category":"<=30c","explanation":"2-4 sentences","keyPoints":["3-5 facts"],"summary":"1 sentence","importance":1-5,"color":"teal|emerald|amber|rose|violet|cyan|orange|lime"}</card>
<poster>{"title":"<=8 words","subtitle":"1 line","lines":["4-6 short lines"],"palette":"teal|emerald|amber|rose|violet|cyan|orange|lime","footer":"small credit"}</poster>
Use <card> when asked for a card or a concept deserves one (max 2 per reply). Use <poster> when asked for an image, poster, slide or visual summary (max 1 per reply). Valid JSON only inside tags; no markdown inside tags; cite pages as (p.N) when the context provides them; if the context is irrelevant just answer normally."""

    /**
     * Build the final user-turn prompt: history digest + optional GraphRAG
     * context + attachment digest + the user's message. Every section is
     * truncated to its budget so the SUM stays inside [PROMPT_CHAR_BUDGET].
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

        if (history.isNotBlank()) add(600) { "Recent conversation:\n$history" }
        if (!graphContext.isNullOrBlank()) add(900) {
            "Context from the user's indexed documents (cite as p.N):\n$graphContext"
        }
        if (!attachmentDigest.isNullOrBlank()) add(200) { "Attached document summary:\n$attachmentDigest" }
        add(600) { userText }

        return parts.joinToString("\n\n")
    }

    /**
     * The tag contract is enforced at reply-parse time (ChatTags); this
     * helper tells the caller whether the reply actually produced anything
     * renderable — used for stats and the "generating…" → done transition.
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
