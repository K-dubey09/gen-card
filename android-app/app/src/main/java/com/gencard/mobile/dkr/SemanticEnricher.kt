package com.gencard.mobile.dkr

import android.content.Context
import android.util.Log
import com.gencard.mobile.LlmEngine
import org.json.JSONArray
import org.json.JSONObject

/**
 * SEMANTIC ENRICHMENT — the layer that adds MEANING on top of structure,
 * without ever overwriting the evidence.
 *
 * Two strictly separated mechanisms:
 *
 *  1. [heuristicRelations] — deterministic, evidence-anchored relations that
 *     need no model: caption↔figure adjacency, in-text "see Figure 4.2"
 *     references, heading defines-scope, labels inside a figure region.
 *     Provenance: EXTRACTED (pattern or geometry matched) / HEURISTIC.
 *
 *  2. [enrichWithLlm] — OPTIONAL local-SLM refinement of roles/relations.
 *     Hard honesty rule from the spec: every INFERRED relation must quote
 *     its supporting text (evidenceQuote) and the quote must exist verbatim
 *     in the source element — otherwise the relation is DROPPED, never
 *     guessed. SLM roles replace "unknown" only.
 *
 * A wrong association can therefore always be traced to the layer that
 * introduced it (provenance) and corrected there.
 */
object SemanticEnricher {

    private const val TAG = "SemanticEnricher"

    private val REF_RX = Regex("(?i)((figure|fig\\.|table|diagram)\\s*(\\d+(\\.\\d+)?))")

    /** Number inside a caption, e.g. "4.2" from "Figure 4.2 — Overview …". */
    private val CAPTION_NUM_RX =
        Regex("(?i)^(figure|fig\\.?|table|diagram|chart|illustration|图|图表)\\s*#?\\s*(\\d+(\\.\\d+)?)")

    private val ALLOWED_ROLES = setOf(
        "definition", "conceptual_explanation", "process_explanation",
        "evidence", "example", "summary", "warning", "result",
        "comparison", "process_illustration", "unknown"
    )

    // ── 1. deterministic relations ────────────────────────────────────────

    fun heuristicRelations(elements: List<KElement>): List<KRelation> {
        val out = mutableListOf<KRelation>()
        val figures = elements.filter { it.type == "figure" && it.bbox != null }
        val captions = elements.filter { it.type == "caption" }

        // caption ↔ figure: nearest figure region on the same page
        for (c in captions) {
            val cb = c.bbox ?: continue
            val target = figures.filter { it.page == c.page && it.bbox != null }
                .minByOrNull { f ->
                    val fb = f.bbox!!
                    if (fb.ymax <= cb.ymin) cb.ymin - fb.ymax          // caption below figure
                    else if (cb.ymax <= fb.ymin) fb.ymin - cb.ymax     // caption above figure
                    else Float.MAX_VALUE
                } ?: continue
            val fb = target.bbox!!
            val dist = if (fb.ymax <= cb.ymin) cb.ymin - fb.ymax else fb.ymin - cb.ymax
            if (dist < 2.5f * maxOf(cb.height, 24f)) {
                out.add(
                    KRelation(
                        source = c.id, target = target.id, relation = "describes",
                        evidence = "caption \"${c.content.take(80)}\" sits ${if (fb.ymax <= cb.ymin) "below" else "above"} " +
                            "the figure region on page ${c.page}",
                        provenance = Provenance.EXTRACTED, confidence = 0.9f
                    )
                )
            }
        }

        // in-text references: "…as shown in Figure 4.2…" → the caption
        for (p in elements.filter { it.type == "paragraph" || it.type == "list" }) {
            for (m in REF_RX.findAll(p.content)) {
                val word = m.groupValues[2].lowercase()
                    .removeSuffix(".")
                val num = m.groupValues[3]
                val caption = captions.firstOrNull { c ->
                    val cm = CAPTION_NUM_RX.find(c.content)
                    cm != null && cm.groupValues[1].lowercase().removeSuffix(".") == word &&
                        cm.groupValues[2] == num
                } ?: continue
                out.add(
                    KRelation(
                        source = p.id, target = caption.id, relation = "references",
                        evidence = "text cites \"${m.groupValues[1]}\"",
                        provenance = Provenance.EXTRACTED, confidence = 0.95f
                    )
                )
            }
        }

        // heading → first element of its section: defines the scope
        for ((i, h) in elements.withIndex()) {
            if (h.type != "heading") continue
            val first = elements.drop(i + 1).firstOrNull { it.type != "heading" } ?: continue
            if (first.sectionPath.isNotEmpty() && first.sectionPath.last() == h.content) {
                out.add(
                    KRelation(
                        source = h.id, target = first.id, relation = "defines_scope",
                        evidence = "\"${h.content.take(60)}\" is the section heading directly above",
                        provenance = Provenance.HEURISTIC, confidence = 0.8f
                    )
                )
            }
        }

        // labels: very short text element inside a figure region
        for (f in figures) {
            val fb = f.bbox ?: continue
            for (e in elements) {
                if (e.type != "paragraph" || e.bbox == null || e.page != f.page) continue
                if (e.content.split(Regex("\\s+")).size > 6) continue
                if (fb.contains(e.bbox)) {
                    out.add(
                        KRelation(
                            source = e.id, target = f.id, relation = "labels",
                            evidence = "short text \"${e.content.take(40)}\" lies inside the figure region",
                            provenance = Provenance.EXTRACTED, confidence = 0.7f
                        )
                    )
                }
            }
        }

        return out.distinctBy { it.source to it.target to it.relation }
    }

    // ── 2. optional SLM refinement (evidence-verified) ────────────────────

    /**
     * Loads the local SLM (throws if not downloaded — caller decides whether
     * to skip), then: (a) one document-level call for subject/chapter/themes;
     * (b) batched element-role calls. INFERRED relations are kept only when
     * their evidence quote really appears in the source text.
     */
    fun enrichWithLlm(
        ctx: Context,
        dkr: Dkr,
        maxCalls: Int = 6,
        onProgress: ((String) -> Unit)? = null
    ): Dkr {
        LlmEngine.ensure(ctx)
        var result = dkr

        // (a) document-level context
        try {
            onProgress?.invoke("understanding document (SLM)")
            val outlineText = dkr.outline.take(20)
                .joinToString("\n") { "${it.level}: ${it.title}" }
                .ifBlank { "(no headings detected)" }
            val sample = dkr.elements.filter { it.type == "paragraph" }
                .take(2).joinToString("\n") { it.content.take(300) }
            val sys = "You understand document structure. Answer with STRICT JSON only."
            val user = """
                Document outline:
                $outlineText

                Opening text:
                $sample

                Return JSON exactly:
                {"subject":"<school/university subject, ≤40 chars>","chapter":"<chapter if visible else null>"}
            """.trimIndent()
            val raw = LlmEngine.chat(sys, user, temperature = 0.2f)
            val obj = JSONObject(Dkr.firstJsonBlock(raw) ?: "{}")
            val subject = obj.optString("subject").takeIf {
                it.isNotBlank() && it != "null"
            }?.take(60)
            val chapter = obj.optString("chapter").takeIf {
                it.isNotBlank() && it != "null"
            }?.take(80)
            val fields = mutableListOf<String>()
            if (subject != null && dkr.documentContext.subject == null) fields.add("subject")
            if (chapter != null && dkr.documentContext.chapter == null) fields.add("chapter")
            if (fields.isNotEmpty()) {
                result = result.copy(
                    documentContext = result.documentContext.copy(
                        subject = result.documentContext.subject ?: subject,
                        chapter = result.documentContext.chapter ?: chapter,
                        inferredFields = fields
                    )
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "doc-level enrichment skipped: ${t.message}")
        }

        // (b) element roles + relations, batched
        val candidates = result.elements
            .filter { it.type == "paragraph" && it.content.length >= 120 && it.role == "unknown" }
            .sortedByDescending { it.content.length }
            .take((maxCalls - 1).coerceAtLeast(0) * 6)
        val roleUpdates = HashMap<String, Pair<String, Provenance>>() // id → (role, prov)
        val newRelations = mutableListOf<KRelation>()

        var calls = 0
        var i = 0
        while (i < candidates.size && calls < maxCalls - 1) {
            val batch = candidates.subList(i, minOf(i + 6, candidates.size))
            i += 6
            calls++
            try {
                onProgress?.invoke("classifying content (SLM) — call $calls/$maxCalls")
                val listing = batch.joinToString("\n\n") { e ->
                    "${e.id} (page ${e.page}): ${e.content.take(320)}"
                }
                val sys = "You classify document content. Answer with STRICT JSON only."
                val user = """
                    For each element below decide its ROLE and, when it clearly
                    explains/depends on/contradicts ANOTHER element, add a relation
                    with the exact supporting quote from ITS OWN text.

                    Elements:
                    $listing

                    Allowed roles: definition, conceptual_explanation, process_explanation,
                    evidence, example, summary, warning, result, comparison, unknown.

                    Return JSON exactly:
                    {"items":[{"id":"<id>","role":"<role>","relations":[{"target":"<other id>","relation":"explains|depends_on|contradicts|gives_example","evidenceQuote":"<verbatim quote from THIS element's text>"}]}]}
                """.trimIndent()
                val raw = LlmEngine.chat(sys, user, temperature = 0.25f)
                val obj = JSONObject(Dkr.firstJsonBlock(raw) ?: "{}")
                val items = obj.optJSONArray("items") ?: continue
                for (k in 0 until items.length()) {
                    val it_ = items.optJSONObject(k) ?: continue
                    val id = it_.optString("id")
                    val src = result.elementById(id) ?: continue
                    val role = it_.optString("role").takeIf { r -> r in ALLOWED_ROLES }
                    if (role != null && role != "unknown") {
                        roleUpdates[id] = role to Provenance.INFERRED
                    }
                    val rels = it_.optJSONArray("relations")
                    if (rels != null) {
                        for (j in 0 until rels.length()) {
                            val r = rels.optJSONObject(j) ?: continue
                            val target = r.optString("target")
                            val relation = r.optString("relation").ifBlank { "relates_to" }
                            val quote = r.optString("evidenceQuote")
                            if (target.isBlank() || quote.isBlank()) continue
                            if (!normalized(src.content).contains(normalized(quote))) continue // honesty gate
                            newRelations.add(
                                KRelation(
                                    source = id, target = target, relation = relation,
                                    evidence = "quote: \"$quote\"",
                                    provenance = Provenance.INFERRED, confidence = 0.6f
                                )
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "role batch $calls failed: ${t.message}")
            }
        }

        if (roleUpdates.isEmpty() && newRelations.isEmpty()) return result

        return result.copy(
            elements = result.elements.map { e ->
                val up = roleUpdates[e.id]
                if (up != null) e.copy(role = up.first, roleProvenance = up.second) else e
            },
            relationships = result.relationships + newRelations
        )
    }

    /** Whitespace/case-normalized comparison so quoted evidence matches robustly. */
    private fun normalized(s: String): String =
        s.lowercase().replace(Regex("\\s+"), " ").trim()
}
