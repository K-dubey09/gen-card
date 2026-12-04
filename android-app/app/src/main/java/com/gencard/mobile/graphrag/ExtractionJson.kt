package com.gencard.mobile.graphrag

import org.json.JSONObject

/**
 * Pure JSON parsing for SLM knowledge extraction — deliberately FREE of any
 * engine/model dependency (no SLM engine import, no Android) so the JVM verify
 * harness can test the parsing contracts directly.
 *
 * Two response shapes are handled:
 *
 *  - SINGLE (one chunk):  {"entities":[...],"relations":[...]}
 *  - BATCHED (2 chunks):  {"extractions":[{"entities":[…],"relations":[…]},
 *                                          {"entities":[…],"relations":[…]}]}
 *
 * Lenient by design: 1.5B models wrap JSON in prose/markdown fences, drop
 * items, or answer only part of a batch — every entry point degrades to an
 * empty/partial result instead of throwing (a bad response never fails the
 * index build).
 */
object ExtractionJson {

    data class EntityOut(val name: String, val type: String, val desc: String)
    data class RelationOut(val head: String, val relation: String, val tail: String, val desc: String)
    data class Extraction(val entities: List<EntityOut>, val relations: List<RelationOut>)

    val EMPTY = Extraction(emptyList(), emptyList())

    // ── single-chunk shape ─────────────────────────────────────────────────

    /** Parse one {"entities":[…],"relations":[…]} response. */
    fun parseSingle(raw: String): Extraction {
        val json = firstJsonObject(raw) ?: return mineWithRegex(raw)
        val entities = parseEntities(json.optJSONArray("entities"))
        val relations = parseRelations(json.optJSONArray("relations"))
        if (entities.isEmpty()) return mineWithRegex(raw)
        return Extraction(entities, relations)
    }

    // ── batched shape ──────────────────────────────────────────────────────

    /**
     * Parse a {"extractions":[…]} response into exactly [n] results (one per
     * requested text, order preserved). Missing / unparseable slots come back
     * as [EMPTY]; a response without usable JSON returns null so the caller
     * can fall back to per-chunk parsing of its own raw texts.
     */
    fun parseBatch(raw: String, n: Int): List<Extraction>? {
        if (n <= 0) return emptyList()
        val json = firstJsonObject(raw) ?: return null
        val arr = json.optJSONArray("extractions")
            ?: return List(n) { EMPTY }   // valid JSON, wrong shape → nothing extracted
        val out = ArrayList<Extraction>(n)
        for (i in 0 until n) {
            val o = if (i < arr.length()) arr.optJSONObject(i) else null
            out.add(
                if (o == null) EMPTY
                else Extraction(
                    parseEntities(o.optJSONArray("entities")),
                    parseRelations(o.optJSONArray("relations"))
                )
            )
        }
        return out
    }

    // ── shared item parsing (strict caps keep SLM output tokens — and call
    //    latency — bounded) ──────────────────────────────────────────────────

    fun parseEntities(arr: org.json.JSONArray?): List<EntityOut> {
        if (arr == null) return emptyList()
        val entities = mutableListOf<EntityOut>()
        for (i in 0 until minOf(arr.length(), MAX_ENTITIES)) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "").trim().take(80)
            if (name.length < 2) continue
            entities.add(
                EntityOut(
                    name = name,
                    type = o.optString("type", "concept").trim().take(20).ifBlank { "concept" },
                    desc = o.optString("desc", "").trim().take(120)
                )
            )
        }
        return entities
    }

    fun parseRelations(arr: org.json.JSONArray?): List<RelationOut> {
        if (arr == null) return emptyList()
        val relations = mutableListOf<RelationOut>()
        for (i in 0 until minOf(arr.length(), MAX_RELATIONS)) {
            val o = arr.optJSONObject(i) ?: continue
            val head = o.optString("head", o.optString("source", "")).trim().take(80)
            val tail = o.optString("tail", o.optString("target", "")).trim().take(80)
            val rel = o.optString("relation", o.optString("type", "")).trim().take(60)
            if (head.length < 2 || tail.length < 2) continue
            relations.add(
                RelationOut(head, rel.ifBlank { "related to" }, tail,
                    o.optString("desc", "").trim().take(120))
            )
        }
        return relations
    }

    // ── helpers ────────────────────────────────────────────────────────────

    const val MAX_ENTITIES = 8
    const val MAX_RELATIONS = 6

    /** Find the outermost {...} and parse it; tolerate ``` fences and prose. */
    fun firstJsonObject(raw: String): JSONObject? {
        val s = raw.replace("```json", "```")
        val start = s.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until s.length) {
            val c = s[i]
            if (esc) { esc = false; continue }
            if (c == '\\') { esc = true; continue }
            if (c == '"') inStr = !inStr
            if (inStr) continue
            if (c == '{') depth++
            if (c == '}') {
                depth--
                if (depth == 0) {
                    val candidate = s.substring(start, i + 1)
                    return try { JSONObject(candidate) } catch (_: Exception) { null }
                }
            }
        }
        return null
    }

    /** Last-resort: pull quoted entity names out of a broken response. */
    fun mineWithRegex(raw: String): Extraction {
        val names = Regex("\"name\"\\s*:\\s*\"([^\"]{2,80})\"").findAll(raw)
            .map { it.groupValues[1].trim() }
            .distinct()
            .take(MAX_ENTITIES)
            .toList()
        return Extraction(names.map { EntityOut(it, "concept", "") }, emptyList())
    }
}
