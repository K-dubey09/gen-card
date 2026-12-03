package com.gencard.mobile.dkr

import org.json.JSONArray
import org.json.JSONObject

/**
 * Document Knowledge Representation (DKR) — Gen-Card's document-intelligence
 * intermediate form. It deliberately keeps BOTH layers the product spec
 * calls for:
 *
 *  1. THE ORIGINAL DOCUMENT REPRESENTATION — [visual]: every recognized text
 *     unit with its page, bounding box, reading-order index, OCR confidence
 *     and the engine that produced it. Nothing here is interpreted; it is
 *     evidence, preserved verbatim.
 *
 *  2. THE RECONSTRUCTED KNOWLEDGE REPRESENTATION — [documentContext] +
 *     [elements] + [relationships] + [outline]: the structure and meaning
 *     reconstructed FROM that evidence (headings, paragraphs, lists, tables,
 *     equations, figure regions, captions; local/section/document context;
 *     typed relations between elements).
 *
 * Neither layer replaces the other. Every element points back to the visual
 * blocks ([KElement.blockIds]) it was built from, and every relationship
 * carries a [Provenance] plus the [KRelation.evidence] it rests on — so an
 * incorrect association can be traced to the exact layer that introduced it
 * and fixed there, without retraining or breaking OCR.
 *
 * Context must not be invented to fill gaps: missing structure stays null /
 * "unknown", and INFERRED relationships must quote their supporting text.
 */
enum class Provenance {
    /** Read directly off the document (regex match, adjacency, bbox geometry). */
    EXTRACTED,

    /** Deterministic rule of the structure analyzer (e.g. heading by box height). */
    HEURISTIC,

    /** Judged by the local SLM — must quote its supporting evidence. */
    INFERRED
}

/** Page-space rectangle. */
data class BBox(val xmin: Float, val ymin: Float, val xmax: Float, val ymax: Float) {
    val width: Float get() = xmax - xmin
    val height: Float get() = ymax - ymin
    fun contains(other: BBox): Boolean =
        other.xmin >= xmin - 2 && other.xmax <= xmax + 2 &&
            other.ymin >= ymin - 2 && other.ymax <= ymax + 2
}

// ── layer 1: the original document representation ────────────────────────

data class VisualBlock(
    val id: String,
    val text: String,
    val bbox: BBox?,
    val readingOrder: Int,
    val confidence: Float,
    val engine: String
)

data class PageVisual(val page: Int, val blocks: List<VisualBlock>)

// ── layer 2: the reconstructed knowledge representation ──────────────────

data class DocMeta(
    val name: String,
    val sourceKind: String,
    val createdAtMs: Long,
    val pageCount: Int,
    val engines: List<String>
)

/** Context levels: element-level lives in [KElement], this is document-level. */
data class DocumentContext(
    val title: String?,
    val subject: String?,
    val chapter: String?,
    val section: String?,
    val pageCount: Int,
    /** Which context fields were inferred by the SLM rather than read from structure. */
    val inferredFields: List<String> = emptyList()
)

data class OutlineEntry(val id: String, val title: String, val level: Int, val page: Int)

/**
 * One reconstructed element of the document.
 *
 * @param type   FORM dimension: heading | paragraph | list | table | equation |
 *               figure | caption | footnote
 * @param role   INTENT dimension: definition | conceptual_explanation |
 *               process_explanation | evidence | example | summary | warning |
 *               result | comparison | enumeration | structured_data |
 *               math_relation | visual | unknown
 * @param blockIds  evidence pointers into the visual layer
 */
data class KElement(
    val id: String,
    val type: String,
    val role: String,
    val content: String,
    val page: Int,
    val bbox: BBox?,
    val level: Int?,
    val sectionPath: List<String>,
    val readingOrder: Int,
    val localContext: String,
    val blockIds: List<String>,
    val confidence: Float,
    val provenance: Provenance,
    val roleProvenance: Provenance = provenance
)

data class KRelation(
    val source: String,
    val target: String,
    val relation: String,       // describes | references | defines_scope | labels |
    // explains_and_illustrates | continues | depends_on | …
    val evidence: String,
    val provenance: Provenance,
    val confidence: Float
)

data class Dkr(
    val schemaVersion: Int,
    val document: DocMeta,
    val visual: List<PageVisual>,
    val documentContext: DocumentContext,
    val elements: List<KElement>,
    val relationships: List<KRelation>,
    val outline: List<OutlineEntry>
) {
    fun elementById(id: String): KElement? = elements.firstOrNull { it.id == id }

    // ── JSON (schema mirrors the product spec's example naming) ──────────

    fun toJson(pretty: Boolean = true): JSONObject {
        val root = JSONObject()
        root.put("schema_version", schemaVersion)
        root.put(
            "document",
            JSONObject()
                .put("name", document.name)
                .put("source_kind", document.sourceKind)
                .put("created_at", document.createdAtMs)
                .put("page_count", document.pageCount)
                .put("engines", JSONArray(document.engines))
        )
        root.put(
            "document_context",
            JSONObject()
                .put("title", documentContext.title ?: JSONObject.NULL)
                .put("subject", documentContext.subject ?: JSONObject.NULL)
                .put("chapter", documentContext.chapter ?: JSONObject.NULL)
                .put("section", documentContext.section ?: JSONObject.NULL)
                .put("page_count", documentContext.pageCount)
                .put("inferred_fields", JSONArray(documentContext.inferredFields))
        )
        root.put(
            "outline",
            JSONArray().apply {
                outline.forEach {
                    put(
                        JSONObject()
                            .put("id", it.id)
                            .put("title", it.title)
                            .put("level", it.level)
                            .put("page", it.page)
                    )
                }
            }
        )
        root.put(
            "elements",
            JSONArray().apply {
                elements.forEach { e ->
                    put(
                        JSONObject()
                            .put("id", e.id)
                            .put("type", e.type)
                            .put("role", e.role)
                            .put("content", e.content)
                            .put("page", e.page)
                            .put("bbox", e.bbox.toJson())
                            .put("level", e.level ?: JSONObject.NULL)
                            .put("section_path", JSONArray(e.sectionPath))
                            .put("reading_order", e.readingOrder)
                            .put("local_context", e.localContext)
                            .put("evidence_block_ids", JSONArray(e.blockIds))
                            .put("confidence", e.confidence)
                            .put("provenance", e.provenance.name)
                            .put("role_provenance", e.roleProvenance.name)
                    )
                }
            }
        )
        root.put(
            "relationships",
            JSONArray().apply {
                relationships.forEach { r ->
                    put(
                        JSONObject()
                            .put("source", r.source)
                            .put("target", r.target)
                            .put("relation", r.relation)
                            .put("evidence", r.evidence)
                            .put("provenance", r.provenance.name)
                            .put("confidence", r.confidence)
                    )
                }
            }
        )
        root.put(
            "visual",
            JSONObject().put(
                "pages",
                JSONArray().apply {
                    visual.forEach { p ->
                        put(
                            JSONObject()
                                .put("page", p.page)
                                .put(
                                    "blocks",
                                    JSONArray().apply {
                                        p.blocks.forEach { b ->
                                            put(
                                                JSONObject()
                                                    .put("id", b.id)
                                                    .put("text", b.text)
                                                    .put("bbox", b.bbox.toJson())
                                                    .put("reading_order", b.readingOrder)
                                                    .put("confidence", b.confidence)
                                                    .put("engine", b.engine)
                                            )
                                        }
                                    }
                                )
                        )
                    }
                }
            )
        )
        return root
    }

    fun toJsonString(pretty: Boolean = true): String =
        if (pretty) toJson(pretty).toString(2) else toJson(pretty).toString()

    companion object {
        private fun BBox?.toJson(): JSONArray =
            if (this == null) JSONArray()
                .put(JSONObject.NULL).put(JSONObject.NULL)
                .put(JSONObject.NULL).put(JSONObject.NULL)
            else JSONArray().put(xmin.toDouble()).put(ymin.toDouble())
                .put(xmax.toDouble()).put(ymax.toDouble())

        /** Extracts the first balanced JSON object/array substring — SLM output is
         *  often wrapped in prose or code fences, so parsing must be lenient. */
        fun firstJsonBlock(raw: String): String? {
            val text = raw.replace("```json", "").replace("```", "").trim()
            val objStart = text.indexOf('{')
            val arrStart = text.indexOf('[')
            val start = when {
                objStart < 0 && arrStart < 0 -> return null
                objStart < 0 -> arrStart
                arrStart < 0 -> objStart
                else -> minOf(objStart, arrStart)
            }
            val open = text[start]
            val close = if (open == '{') '}' else ']'
            var depth = 0
            var inString = false
            var escape = false
            for (i in start until text.length) {
                val c = text[i]
                if (escape) { escape = false; continue }
                if (inString) {
                    when (c) {
                        '\\' -> escape = true
                        '"' -> inString = false
                    }
                    continue
                }
                when {
                    c == '"' -> inString = true
                    c == open -> depth++
                    c == close -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
            return null
        }
    }
}
