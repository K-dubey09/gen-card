package com.gencard.mobile.chat

import com.gencard.mobile.CardSanitizer
import org.json.JSONArray
import org.json.JSONObject

/**
 * The chat TAG PROTOCOL — how a 1.5B SLM "generates with tags" and the chat
 * renders those generations INSIDE the conversation.
 *
 * The model is instructed (see [ChatEngine]) to answer with a mix of:
 *   - plain prose,
 *   - `<card>{ "title": … }</card>`     → one study card, rendered natively,
 *   - `<poster>{ "title": … }</poster>` → an image spec rendered to PNG by
 *     the on-device HTML renderer (the phone draws it; the SLM never has to
 *     produce fragile full-HTML).
 *
 * Parsing is LENIENT on purpose — small models:
 *   - forget to close tags → the StreamHarness closes at end-of-stream and
 *     SALVAGES the JSON (balanced-brace completion) — a card cut off by the
 *     token budget still renders instead of dumping raw JSON in the chat,
 *   - split tags across token boundaries → the streaming state machine
 *     reassembles them ("<ca" + "rd>{…}"),
 *   - wrap tags in markdown fences / prose → we scan for the tags anywhere,
 *   - emit bare {"cards":[…]} JSON → still parsed as cards (compat),
 *   - emit an invalid card JSON → kept as TEXT (content is never dropped
 *     silently; the user sees what the model actually said).
 *
 * The SAME machine parses both the live token stream and the final reply —
 * see [StreamHarness]. Pure functions only — unit-tested on the JVM.
 */
object ChatTags {

    /** One rendered piece of an assistant reply, in original order. */
    sealed class Segment {
        data class Text(val text: String) : Segment()
        data class CardSeg(val card: CardSanitizer.Card) : Segment()
        data class PosterSeg(val spec: PosterSpec, val rawJson: String) : Segment()
    }

    /** Compact, validated spec for a generated poster image. */
    data class PosterSpec(
        val title: String,
        val subtitle: String,
        val lines: List<String>,
        val palette: String,   // emerald|teal|amber|rose|violet|cyan|orange|lime
        val footer: String
    )

    val PALETTES = listOf("emerald", "teal", "amber", "rose", "violet", "cyan", "orange", "lime")

    /** Poster spec from a JSON object with hard limits + palette fixup. */
    fun parsePoster(o: JSONObject): PosterSpec {
        fun s(k: String, max: Int) = o.optString(k, "").replace(Regex("\\s+"), " ").trim().take(max)
        val lines = ArrayList<String>()
        val arr = o.optJSONArray("lines") ?: o.optJSONArray("bullets") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), 8)) {
            val v = arr.optString(i, "").trim().take(90)
            if (v.isNotEmpty()) lines.add(v)
        }
        val pal = o.optString("palette", "").lowercase().trim()
        return PosterSpec(
            title = s("title", 80).ifBlank { "Poster" },
            subtitle = s("subtitle", 120),
            lines = lines,
            palette = if (pal in PALETTES) pal else PALETTES[kotlin.math.abs(s("title", 80).hashCode()) % PALETTES.size],
            footer = s("footer", 80).ifBlank { "Generated on-device · GenCard Mobile" }
        )
    }

    /**
     * Split a raw SLM reply into ordered [Segment]s — single-shot parse of a
     * COMPLETE reply, driven by [StreamHarness] (the same machine the live
     * token stream uses, so streamed and persisted replies always agree).
     * Unclosed tags are finalized by the harness and their bodies salvaged.
     * Unknown/malformed tag bodies degrade to text — never lost content.
     */
    fun parseReply(raw: String): List<Segment> {
        val out = ArrayList<Segment>()
        if (raw.isBlank()) return out

        val texts = StringBuilder()
        fun flushText() {
            val t = texts.toString().trim()
            if (t.isNotEmpty()) out.addAll(looseJsonCards(t))
            texts.setLength(0)
        }

        StreamHarness.parseReplyEvents(raw) { ev ->
            when (ev) {
                is StreamHarness.Event.TextDelta -> texts.append(ev.text)
                is StreamHarness.Event.TagStart -> flushText()
                is StreamHarness.Event.TagChunk -> Unit // single-shot: no progress needed
                is StreamHarness.Event.TagEnd -> {
                    val body = ev.body.trim()
                    when (ev.kind) {
                        "poster" -> {
                            val json = firstJsonObject(body)
                                ?: StreamHarness.salvageJson(body)?.let { firstJsonObject(it) }
                            if (json != null) out.add(Segment.PosterSeg(parsePoster(json), body))
                            else out.add(Segment.Text(stripFences(body)))
                        }
                        "card", "cards" -> {
                            val json = firstJsonObject(body)
                                ?: StreamHarness.salvageJson(body)?.let { firstJsonObject(it) }
                            if (json != null) {
                                if (ev.kind == "card") {
                                    val c = CardSanitizer.sanitize(json)
                                    if (c != null) out.add(Segment.CardSeg(c)) else out.add(Segment.Text(stripFences(body)))
                                } else {
                                    val cards = CardSanitizer.parseCards(json.toString())
                                    if (cards.isNotEmpty()) cards.forEach { out.add(Segment.CardSeg(it)) }
                                    else out.add(Segment.Text(stripFences(body)))
                                }
                            } else out.add(Segment.Text(stripFences(body)))
                        }
                    }
                }
            }
        }
        flushText()
        return out
    }

    /**
     * Bare ```json {"cards":[…]} ``` blocks (or raw JSON objects with a
     * "cards" array) that appear OUTSIDE any tag are still rendered as cards.
     */
    private fun looseJsonCards(text: String): List<Segment> {
        val out = ArrayList<Segment>()
        val json = firstJsonObject(stripFences(text))
        if (json != null && json.optJSONArray("cards") != null) {
            val cards = CardSanitizer.parseCards(json.toString())
            if (cards.isNotEmpty()) {
                cards.forEach { out.add(Segment.CardSeg(it)) }
                // any prose around the JSON still matters
                val prose = text
                    .replace(Regex("```(json)?"), "")
                    .replace(Regex("\\{[\\s\\S]*\\}"), " ")
                    .trim()
                if (prose.isNotEmpty()) out.add(0, Segment.Text(prose.take(1200)))
                return out
            }
        }
        return listOf(Segment.Text(stripFences(text)))
    }

    /** First balanced {...} in the text (fences + prose tolerated). */
    fun firstJsonObject(raw: String): JSONObject? {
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

    /** Poster/HTML spec → the exact HTML the device renders to PNG. */
    fun posterHtml(spec: PosterSpec): String {
        val palettes = mapOf(
            "emerald" to Triple("#064e3b", "#10b981", "#a7f3d0"),
            "teal" to Triple("#134e4a", "#14b8a6", "#99f6e4"),
            "amber" to Triple("#78350f", "#f59e0b", "#fde68a"),
            "rose" to Triple("#881337", "#f43f5e", "#fecdd3"),
            "violet" to Triple("#4c1d95", "#8b5cf6", "#ddd6fe"),
            "cyan" to Triple("#164e63", "#06b6d4", "#a5f3fc"),
            "orange" to Triple("#7c2d12", "#f97316", "#fed7aa"),
            "lime" to Triple("#365314", "#84cc16", "#d9f99d")
        )
        val (bg, accent, soft) = palettes[spec.palette] ?: palettes["teal"]!!
        val lines = spec.lines.joinToString("") {
            "<li><span class='dot'></span>${esc(it)}</li>"
        }
        return """
<!doctype html><html><head><meta charset="utf-8"><style>
body{margin:0;padding:0;font-family:sans-serif;background:$bg;box-sizing:border-box}
.wrap{padding:56px 48px;min-height:960px;box-sizing:border-box;display:flex;flex-direction:column}
.kicker{color:$soft;font-size:22px;letter-spacing:3px;text-transform:uppercase;opacity:.85}
h1{color:#ffffff;font-size:64px;line-height:1.12;margin:14px 0 10px}
.sub{color:$soft;font-size:26px;line-height:1.4;margin:0 0 28px;opacity:.95}
ul{list-style:none;margin:0;padding:0}
li{display:flex;align-items:flex-start;color:#f1f5f9;font-size:26px;line-height:1.45;margin-bottom:16px}
.dot{width:14px;height:14px;border-radius:50%;background:$accent;margin:12px 16px 0 0;flex:0 0 auto}
.rule{height:4px;width:120px;background:$accent;border-radius:2px;margin-top:auto}
.foot{color:$soft;font-size:18px;margin-top:14px;opacity:.8}
</style></head><body><div class="wrap">
<div class="kicker">GenCard</div>
<h1>${esc(spec.title)}</h1>
${if (spec.subtitle.isNotBlank()) "<div class='sub'>${esc(spec.subtitle)}</div>" else ""}
<ul>$lines</ul>
<div class="rule"></div>
<div class="foot">${esc(spec.footer)}</div>
</div></body></html>
        """.trimIndent()
    }

    private fun stripFences(s: String): String =
        s.replace(Regex("```[a-zA-Z]*"), "").trim()

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
