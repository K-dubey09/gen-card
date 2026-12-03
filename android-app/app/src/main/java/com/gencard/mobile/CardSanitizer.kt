package com.gencard.mobile

import org.json.JSONArray
import org.json.JSONObject

/**
 * Kotlin mirror of the web app's card sanitizer (src/lib/cards/schema.ts).
 * Parses what a (small!) LLM produces and enforces the exact same field
 * limits, so cards generated on-device are 100% compatible with the GenCard
 * web renderer and CardSpec palettes.
 */
object CardSanitizer {

    val CARD_COLORS = listOf(
        "emerald", "teal", "amber", "rose", "violet", "cyan", "orange", "lime"
    )

    data class Card(
        val title: String,
        val category: String,
        val explanation: String,
        val keyPoints: List<String>,
        val summary: String,
        val importance: Int,
        val color: String,
        val visualBrief: VisualBrief
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("title", title)
            .put("category", category)
            .put("explanation", explanation)
            .put("keyPoints", JSONArray(keyPoints))
            .put("summary", summary)
            .put("importance", importance)
            .put("color", color)
            .put(
                "visualBrief",
                JSONObject()
                    .put("central", visualBrief.central)
                    .put(
                        "branches",
                        JSONArray().apply {
                            visualBrief.branches.forEach {
                                put(
                                    JSONObject()
                                        .put("label", it.first)
                                        .put("children", JSONArray(it.second))
                                )
                            }
                        }
                    )
            )
    }

    data class VisualBrief(val central: String, val branches: List<Pair<String, List<String>>>)

    private val LINK_PATTERN = Regex("(?:https?://|www\\.)\\S+|[\\w.+-]+@[\\w-]+\\.[\\w.]{2,}")

    private fun clean(s: String, max: Int): String =
        stripLinks(s.replace(Regex("\\s+"), " ").trim().take(max))

    private fun stripLinks(s: String): String =
        s.replace(LINK_PATTERN, "[link removed]").replace(Regex("\\s{2,}"), " ").trim()

    private fun titleKey(title: String) =
        title.lowercase().replace(Regex("[^a-z0-9 ]"), "").replace(Regex("\\s+"), " ").trim()

    /** Parse + hard-sanitize one card object; null when unusable. */
    fun sanitize(raw: JSONObject): Card? {
        val title = clean(raw.optString("title", ""), 120).ifBlank { return null }
        val category = clean(raw.optString("category", ""), 40).ifBlank { "Concept" }
        val explanation = stripLinks(
            raw.optString("explanation", "").replace(Regex("\\s*\n\\s*"), " ").trim().take(1500)
        )
        if (explanation.isBlank()) return null

        val seen = HashSet<String>()
        val keyPoints = ArrayList<String>()
        val kp = raw.optJSONArray("keyPoints") ?: JSONArray()
        for (i in 0 until kp.length()) {
            val k = clean(kp.optString(i, ""), 120)
            if (k.length > 2 && seen.add(titleKey(k))) keyPoints.add(k)
            if (keyPoints.size >= 7) break
        }
        if (keyPoints.size < 4) {
            // repair from the explanation's sentences (same rule as the web app)
            val sentences = explanation.split(Regex("(?<=[.!?])\\s+")).filter { it.length > 12 }
            for (s in sentences) {
                if (keyPoints.size >= 5) break
                val point = clean(s, 110)
                if (seen.add(titleKey(point))) keyPoints.add(point)
            }
        }

        val summary = clean(raw.optString("summary", ""), 200)
            .ifBlank { clean(explanation.split(Regex("(?<=[.!?])\\s+")).firstOrNull() ?: "", 200) }

        val colorIn = raw.optString("color", "").lowercase()
        val color = if (colorIn in CARD_COLORS) colorIn
        else CARD_COLORS[kotlin.math.abs(title.hashCode()) % CARD_COLORS.size]

        val vb = raw.optJSONObject("visualBrief")
        val central = clean(vb?.optString("central", "") ?: "", 60).ifBlank { title }
        val branches = ArrayList<Pair<String, List<String>>>()
        val br = vb?.optJSONArray("branches") ?: JSONArray()
        for (i in 0 until minOf(br.length(), 6)) {
            val o = br.optJSONObject(i) ?: continue
            val label = clean(o.optString("label", ""), 50)
            if (label.length <= 1) continue
            val children = ArrayList<String>()
            val ch = o.optJSONArray("children") ?: JSONArray()
            for (j in 0 until ch.length()) {
                val c = clean(ch.optString(j, ""), 40)
                if (c.isNotEmpty()) children.add(c)
            }
            branches.add(label to children.take(3))
        }
        val finalBranches = if (branches.size < 3) {
            keyPoints.take(5).map { p ->
                p.split(" ").take(3).joinToString(" ") to emptyList<String>()
            }
        } else branches

        val importance = run {
            val n = when (val v = raw.opt("importance")) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull() ?: 3
                else -> 3
            }
            n.coerceIn(1, 5)
        }

        return Card(title, category, explanation, keyPoints, summary, importance, color,
            VisualBrief(central, finalBranches))
    }

    /** Parse an LLM response that should contain {"cards":[…]} — lenient. */
    fun parseCards(raw: String): List<Card> {
        val json = firstJsonObject(raw) ?: return emptyList()
        val arr = json.optJSONArray("cards") ?: return emptyList()
        val out = ArrayList<Card>()
        val seenTitles = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val card = sanitize(o) ?: continue
            if (seenTitles.add(titleKey(card.title))) out.add(card)
        }
        return out
    }

    private fun firstJsonObject(raw: String): JSONObject? {
        val s = raw.replace("```json", "```")
        val start = s.indexOf('{')
        if (start < 0) return null
        var depth = 0; var inStr = false; var esc = false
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
                    return try { JSONObject(s.substring(start, i + 1)) } catch (_: Exception) { null }
                }
            }
        }
        return null
    }
}
