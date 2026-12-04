package com.gencard.mobile.chat

import org.json.JSONArray
import org.json.JSONObject

/**
 * Chat data model for the GenCard chat page.
 *
 * A conversation is a persisted list of [ChatMessage]s (JSON, app-local
 * storage — see [ChatStore]). Assistant messages carry RICH BLOCKS produced
 * by the local SLM's tag protocol (see [ChatTags]):
 *   - plain text segments,
 *   - rendered study cards ([com.gencard.mobile.CardSanitizer.Card]),
 *   - generated poster images (PNG files rendered from the model's spec).
 *
 * In-progress assistant messages exist too: the job writes a placeholder
 * message and updates its [stage] as parsing / indexing / generation runs,
 * so the user sees live progress inside the chat itself.
 */
object ChatModels {

    enum class Role { USER, ASSISTANT }

    /**
     * One ordered piece of an assistant reply — lets the chat render text,
     * cards and poster images IN THE ORDER the model produced them (the flat
     * `cards`/`images` lists alone lose the interleaving).
     *
     * t = "text"    → v carries the prose
     * t = "card"    → cardIndex points into ChatMessage.cards
     * t = "poster"  → image carries the rendered PNG path
     * t = "pending" → placeholder while a tag body streams / a poster renders
     *                 (kind = "card" | "poster"); replaced when done
     */
    data class ReplySegment(
        val t: String,
        val v: String = "",
        val cardIndex: Int = -1,
        val image: String = "",
        val kind: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("t", t)
            .put("v", v)
            .put("i", cardIndex)
            .put("img", image)
            .put("k", kind)

        companion object {
            fun fromJson(o: JSONObject): ReplySegment = ReplySegment(
                t = o.optString("t", "text"),
                v = o.optString("v", ""),
                cardIndex = o.optInt("i", -1),
                image = o.optString("img", ""),
                kind = o.optString("k", "")
            )
        }
    }

    fun segmentsToJson(segs: List<ReplySegment>): JSONArray =
        JSONArray().apply { segs.forEach { put(it.toJson()) } }

    fun segmentsFromJson(arr: JSONArray?): List<ReplySegment> {
        if (arr == null) return emptyList()
        val out = ArrayList<ReplySegment>(arr.length())
        for (i in 0 until arr.length()) {
            (arr.optJSONObject(i) ?: continue).let { out.add(ReplySegment.fromJson(it)) }
        }
        return out
    }

    /** Where an attachment came from / how it was read — shown in the chat. */
    data class AttachmentRef(
        val name: String,
        val kind: String,          // pdf | docx | txt | md | image | json | html | csv | file
        val pages: Int,            // pages / paragraphs / images counted
        val chars: Int,            // extracted characters
        val images: Int,           // extracted embedded images
        val engines: List<String>, // provenance: text-layer / ppocr / tess-auto[eng+hin] / trocr
        val indexed: Boolean,      // went through embedding + GraphRAG
        val note: String           // human-readable parse report headline
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("name", name).put("kind", kind).put("pages", pages)
            .put("chars", chars).put("images", images)
            .put("engines", JSONArray(engines)).put("indexed", indexed)
            .put("note", note)

        companion object {
            fun fromJson(o: JSONObject): AttachmentRef {
                val engArr = o.optJSONArray("engines") ?: JSONArray()
                val engines = (0 until engArr.length()).map { engArr.optString(it) }
                return AttachmentRef(
                    name = o.optString("name", "file"),
                    kind = o.optString("kind", "file"),
                    pages = o.optInt("pages", 0),
                    chars = o.optInt("chars", 0),
                    images = o.optInt("images", 0),
                    engines = engines,
                    indexed = o.optBoolean("indexed", false),
                    note = o.optString("note", "")
                )
            }
        }
    }

    data class ChatMessage(
        val id: Long,
        val role: Role,
        val text: String,
        val cards: List<com.gencard.mobile.CardSanitizer.Card> = emptyList(),
        val images: List<String> = emptyList(),      // absolute PNG paths (posters / doc images)
        val attachment: AttachmentRef? = null,
        val tsMs: Long = System.currentTimeMillis(),
        val stage: String = "",                       // non-empty ⇒ message is IN PROGRESS
        val segments: List<ReplySegment> = emptyList() // ordered reply layout (text/card/poster)
    ) {
        val isPending: Boolean get() = stage.isNotEmpty()

        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("role", role.name.lowercase())
            .put("text", text)
            .put("cards", JSONArray().apply { cards.forEach { put(it.toJson()) } })
            .put("images", JSONArray(images))
            .put("attachment", attachment?.toJson() ?: JSONObject.NULL)
            .put("ts", tsMs)
            .put("stage", stage)
            .put("segments", segmentsToJson(segments))

        companion object {
            fun fromJson(o: JSONObject): ChatMessage {
                val cards = ArrayList<com.gencard.mobile.CardSanitizer.Card>()
                val carr = o.optJSONArray("cards") ?: JSONArray()
                for (i in 0 until carr.length()) {
                    val c = com.gencard.mobile.CardSanitizer.sanitize(carr.optJSONObject(i) ?: JSONObject())
                    if (c != null) cards.add(c)
                }
                val imgs = ArrayList<String>()
                val iarr = o.optJSONArray("images") ?: JSONArray()
                for (i in 0 until iarr.length()) imgs.add(iarr.optString(i))
                val att = o.optJSONObject("attachment")?.let { AttachmentRef.fromJson(it) }
                return ChatMessage(
                    id = o.optLong("id", 0L),
                    role = if (o.optString("role") == "user") Role.USER else Role.ASSISTANT,
                    text = o.optString("text", ""),
                    cards = cards,
                    images = imgs,
                    attachment = att,
                    tsMs = o.optLong("ts", 0L),
                    stage = o.optString("stage", ""),
                    segments = segmentsFromJson(o.optJSONArray("segments"))
                )
            }
        }
    }

    data class Conversation(
        val id: String,
        val title: String,
        val createdAtMs: Long,
        val messages: List<ChatMessage>
    )

    // ── pure helpers (unit-tested on the JVM) ──────────────────────────────

    /** Cap a conversation's stored history (oldest messages are dropped). */
    fun trim(messages: List<ChatMessage>, max: Int = 200): List<ChatMessage> =
        if (messages.size <= max) messages else messages.subList(messages.size - max, messages.size)

    /**
     * Rolling transcript fed to the SLM: the most recent turns first-come,
     * newest-last, budgeted to [maxChars]. Parse-report attachments collapse
     * to one short line (their full text lives in the GraphRAG index), so
     * precious prompt space is spent on real dialogue, not on noise.
     */
    fun historyDigest(messages: List<ChatMessage>, maxChars: Int = 1600): String {
        val lines = ArrayList<String>()
        for (m in messages) {
            if (m.isPending) continue
            when (m.role) {
                Role.USER -> {
                    val att = m.attachment
                    val head = if (att != null) "[attached: ${att.name} — ${att.note}]" else ""
                    lines.add("user: ${(head + " " + m.text).trim().take(500)}")
                }
                Role.ASSISTANT -> {
                    val body = buildString {
                        append(m.text)
                        if (m.cards.isNotEmpty()) append(" [generated ${m.cards.size} card(s)]")
                        if (m.images.isNotEmpty()) append(" [generated ${m.images.size} image(s)]")
                    }.take(400)
                    if (body.isNotBlank()) lines.add("assistant: $body")
                }
            }
        }
        // keep the NEWEST turns: walk from the end until the budget is spent
        val kept = ArrayList<String>()
        var used = 0
        for (i in lines.indices.reversed()) {
            val l = lines[i]
            if (used + l.length > maxChars && kept.isNotEmpty()) break
            kept.add(l); used += l.length + 1
            if (used >= maxChars) break
        }
        return kept.reversed().joinToString("\n")
    }

    /** First user message → conversation title (file name or chat headline). */
    fun titleFor(messages: List<ChatMessage>): String {
        val first = messages.firstOrNull { it.role == Role.USER } ?: return "New chat"
        val att = first.attachment
        if (att != null && first.text.isBlank()) return att.name
        val t = first.text.trim().replace(Regex("\\s+"), " ")
        return if (t.length > 48) t.take(45) + "…" else t.ifBlank { att?.name ?: "New chat" }
    }

    // ── conversation JSON ───────────────────────────────────────────────────

    fun convToJson(c: Conversation): JSONObject = JSONObject()
        .put("id", c.id).put("title", c.title).put("createdAt", c.createdAtMs)
        .put("messages", JSONArray().apply { c.messages.forEach { put(it.toJson()) } })

    fun convFromJson(o: JSONObject): Conversation {
        val msgs = ArrayList<ChatMessage>()
        val arr = o.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            msgs.add(ChatMessage.fromJson(m))
        }
        return Conversation(
            id = o.optString("id", ""),
            title = o.optString("title", "Chat"),
            createdAtMs = o.optLong("createdAt", 0L),
            messages = trim(msgs)
        )
    }
}
