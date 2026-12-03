package com.gencard.mobile.graphrag

import com.gencard.mobile.LlmEngine
import org.json.JSONArray
import org.json.JSONObject

/**
 * Knowledge-graph construction step: every chunk is sent to the local SLM
 * (Qwen2.5-1.5B) with a strict JSON contract to extract
 *   entities — {"name", "type", "desc"}
 *   relations — {"head", "relation", "tail", "desc"}
 *
 * Parsing is deliberately lenient: 1.5B models wrap JSON in prose/fences, so
 * we find the outermost object, then fall back to regex mining before giving
 * up on a chunk (a bad chunk never fails the whole index).
 */
object EntityExtractor {

    data class EntityOut(val name: String, val type: String, val desc: String)
    data class RelationOut(val head: String, val relation: String, val tail: String, val desc: String)
    data class Extraction(val entities: List<EntityOut>, val relations: List<RelationOut>)

    private const val SYSTEM =
        "You are a precise information-extraction engine. Output ONLY valid JSON, " +
            "no markdown, no explanations."

    private const val USER_TEMPLATE =
        "Extract knowledge from the TEXT below.\n" +
            "Return JSON exactly like: " +
            "{\"entities\":[{\"name\":\"\",\"type\":\"concept|term|person|place|event|method|formula|fact\",\"desc\":\"one short sentence\"}]," +
            "\"relations\":[{\"head\":\"\",\"relation\":\"\",\"tail\":\"\",\"desc\":\"one short sentence\"}]}\n" +
            "Rules: at most 10 entities and 10 relations; use names EXACTLY as written in the text; " +
            "every relation head/tail must be one of your entity names; skip trivia.\n\nTEXT:\n%s"

    fun extract(chunkText: String): Extraction {
        val user = USER_TEMPLATE.format(chunkText.take(1400))
        val raw = try {
            LlmEngine.chat(SYSTEM, user, temperature = 0.2f)
        } catch (t: Throwable) {
            return Extraction(emptyList(), emptyList())
        }
        return parse(raw)
    }

    fun parse(raw: String): Extraction {
        val json = extractJsonObject(raw) ?: return mineWithRegex(raw)
        val entities = mutableListOf<EntityOut>()
        val relations = mutableListOf<RelationOut>()
        try {
            val arr = json.optJSONArray("entities") ?: JSONArray()
            for (i in 0 until minOf(arr.length(), 12)) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim().take(80)
                if (name.length < 2) continue
                entities.add(
                    EntityOut(
                        name = name,
                        type = o.optString("type", "concept").trim().take(20).ifBlank { "concept" },
                        desc = o.optString("desc", "").trim().take(160)
                    )
                )
            }
            val rarr = json.optJSONArray("relations") ?: JSONArray()
            for (i in 0 until minOf(rarr.length(), 12)) {
                val o = rarr.optJSONObject(i) ?: continue
                val head = o.optString("head", o.optString("source", "")).trim().take(80)
                val tail = o.optString("tail", o.optString("target", "")).trim().take(80)
                val rel = o.optString("relation", o.optString("type", "")).trim().take(60)
                if (head.length < 2 || tail.length < 2) continue
                relations.add(
                    RelationOut(head, rel.ifBlank { "related to" }, tail,
                        o.optString("desc", "").trim().take(160))
                )
            }
        } catch (_: Exception) {
            // fall through to regex mining with whatever parsed
        }
        if (entities.isEmpty()) return mineWithRegex(raw)
        return Extraction(entities, relations)
    }

    /** Find the outermost {...} and parse it; tolerate ``` fences and prose. */
    private fun extractJsonObject(raw: String): JSONObject? {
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
    private fun mineWithRegex(raw: String): Extraction {
        val names = Regex("\"name\"\\s*:\\s*\"([^\"]{2,80})\"").findAll(raw)
            .map { it.groupValues[1].trim() }
            .distinct()
            .take(10)
            .toList()
        return Extraction(names.map { EntityOut(it, "concept", "") }, emptyList())
    }
}
