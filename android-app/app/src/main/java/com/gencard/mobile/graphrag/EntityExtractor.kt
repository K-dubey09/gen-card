package com.gencard.mobile.graphrag

import com.gencard.mobile.LlmEngine

// Top-level aliases (nested/local type aliases are not supported by kotlinc 1.9):
// the extraction model types live in [ExtractionJson]; this file re-exports them
// under their historic names so call sites keep reading naturally.
typealias EntityOut = ExtractionJson.EntityOut
typealias RelationOut = ExtractionJson.RelationOut
typealias Extraction = ExtractionJson.Extraction

/**
 * Knowledge-graph construction step: chunk text is sent to the local SLM
 * (Qwen2.5-1.5B) with a strict JSON contract to extract
 *   entities — {"name", "type", "desc"}
 *   relations — {"head", "relation", "tail", "desc"}
 *
 * SPEED (the old build made ONE SLM call per chunk — a 41-chunk document
 * spent ~40 sequential model calls and minutes of wall time here):
 *
 *  - [extractBatch] packs TWO chunks per call ([BATCH_SIZE]), chosen so the
 *    prompt + bounded JSON answer still fit the ekv1280 KV cache — roughly
 *    HALVES the call count for the same coverage;
 *  - the per-text caps in the prompt (≤5 entities, ≤3 relations, short
 *    descriptions) cut the DECODED output tokens — on a phone the decode is
 *    the dominant cost, so shorter answers are proportionally faster;
 *  - one unparseable batch degrades to regex mining of that batch only —
 *    a bad response never fails the whole index.
 *
 * Parsing is deliberately lenient (see [ExtractionJson]): the 1.5B model
 * wraps JSON in prose/fences, so we find the outermost object, then fall
 * back to regex mining before giving up.
 */
object EntityExtractor {

    /** Chunks per SLM call — 2 × 900 chars + bounded JSON ≈ 1150 ekv tokens. */
    const val BATCH_SIZE = 2

    /** Characters of chunk text per prompt slot (KV-cache budget). */
    private const val TEXT_BUDGET = 900

    private const val SYSTEM =
        "You are a precise information-extraction engine. Output ONLY valid JSON, " +
            "no markdown, no explanations."

    private const val SINGLE_TEMPLATE =
        "Extract knowledge from the TEXT below.\n" +
            "Return JSON exactly like: " +
            "{\"entities\":[{\"name\":\"\",\"type\":\"concept|term|person|place|event|method|formula|fact\",\"desc\":\"one short sentence\"}]," +
            "\"relations\":[{\"head\":\"\",\"relation\":\"\",\"tail\":\"\",\"desc\":\"one short sentence\"}]}\n" +
            "Rules: at most 8 entities and 6 relations; use names EXACTLY as written in the text; " +
            "every relation head/tail must be one of your entity names; skip trivia.\n\nTEXT:\n%s"

    private const val BATCH_TEMPLATE =
        "Extract knowledge from %d SHORT TEXTS below.\n" +
            "Return JSON exactly like: " +
            "{\"extractions\":[{\"entities\":[{\"name\":\"\",\"type\":\"concept|term|person|place|event|method|formula|fact\",\"desc\":\"≤10 words\"}]," +
            "\"relations\":[{\"head\":\"\",\"relation\":\"\",\"tail\":\"\",\"desc\":\"≤10 words\"}]}]}\n" +
            "The array must have exactly %d items, in the same order as the texts. " +
            "Rules: at most 5 entities and 3 relations PER TEXT; use names EXACTLY as written; " +
            "every relation head/tail must be one of that text's entity names; skip trivia; no prose.\n\n" +
            "%s"

    /** One chunk → one extraction (legacy single-chunk path, still used on fallback). */
    fun extract(chunkText: String): Extraction {
        val user = SINGLE_TEMPLATE.format(chunkText.take(1400))
        val raw = try {
            LlmEngine.chat(SYSTEM, user, temperature = 0.2f)
        } catch (t: Throwable) {
            return ExtractionJson.EMPTY
        }
        return ExtractionJson.parseSingle(raw)
    }

    /**
     * Batched extraction: [texts] (one per chunk, order matters) → one
     * extraction per text. Calls are grouped in pairs; progress is reported
     * per completed batch so a 41-chunk document now shows ~21 steps instead
     * of 41 slow ones.
     */
    fun extractBatch(
        texts: List<String>,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): List<Extraction> {
        if (texts.isEmpty()) return emptyList()
        val out = ArrayList<Extraction>(texts.size)
        val batches = (texts.size + BATCH_SIZE - 1) / BATCH_SIZE
        var done = 0
        var i = 0
        while (i < texts.size) {
            val group = texts.subList(i, minOf(i + BATCH_SIZE, texts.size))
            out.addAll(extractGroup(group))
            i += BATCH_SIZE
            done++
            onProgress?.invoke(done, batches)
        }
        return out
    }

    /** One SLM call for 1-2 texts, with the strict "exactly N items" contract. */
    private fun extractGroup(group: List<String>): List<Extraction> {
        val listing = group.mapIndexed { idx, t ->
            "[T${idx + 1}] ${t.take(budgetFor(t))}"
        }.joinToString("\n\n")
        val user = BATCH_TEMPLATE.format(group.size, group.size, listing)
        val raw = try {
            LlmEngine.chat(SYSTEM, user, temperature = 0.2f)
        } catch (t: Throwable) {
            // prompt overflow (dense non-Latin scripts) or engine hiccup —
            // fall back to the proven single-chunk calls for this group only
            return group.map { text ->
                try {
                    ExtractionJson.parseSingle(
                        LlmEngine.chat(SYSTEM, SINGLE_TEMPLATE.format(text.take(1400)), temperature = 0.2f)
                    )
                } catch (_: Throwable) {
                    ExtractionJson.EMPTY
                }
            }
        }
        val parsed = ExtractionJson.parseBatch(raw, group.size)
        if (parsed != null) return parsed
        // No usable JSON at all — degrade to regex mining of the raw answer,
        // attributed to the first slot (entities are name-deduped upstream).
        val mined = ExtractionJson.mineWithRegex(raw)
        return listOf(mined) + List(group.size - 1) { ExtractionJson.EMPTY }
    }

    /**
     * Adaptive per-slot text budget: CJK / Devanagari / Arabic scripts
     * tokenize at ~3× the density of English, so a document in those scripts
     * gets halved per-text budgets to keep the batch inside the ekv1280 KV
     * cache (the old single-chunk path silently had the same overflow risk).
     */
    private fun budgetFor(text: String): Int {
        if (text.isEmpty()) return TEXT_BUDGET
        val nonLatin = text.count { it.code > 127 }
        return if (nonLatin > text.length / 5) TEXT_BUDGET / 2 else TEXT_BUDGET
    }
}
