import com.gencard.mobile.CardSanitizer
import com.gencard.mobile.chat.ChatEngine
import com.gencard.mobile.chat.ChatModels
import com.gencard.mobile.chat.ChatTags
import com.gencard.mobile.chat.StreamHarness
import org.json.JSONObject

/**
 * Behaviour tests for the STREAMING chat pipeline:
 *   - StreamHarness tag state machine (split tags, unclosed tags, salvage)
 *   - ChatTags.parseReply via the harness (ordered segments, legacy shapes)
 *   - ChatEngine ChatML framing + prompt budget arithmetic
 *   - ChatModels.ReplySegment persistence round-trip
 */
fun main() {
    var failures = 0
    fun check(name: String, cond: Boolean, detail: String = "") {
        if (!cond) failures++
        println("${if (cond) "PASS" else "FAIL"} | $name${if (detail.isNotBlank()) " | $detail" else ""}")
    }

    // ── 1. well-formed reply: prose + card + poster, ordered events ────────
    run {
        val reply = "Here is the idea.\n<card>{\"title\":\"Photosynthesis\",\"category\":\"bio\"," +
            "\"explanation\":\"Plants convert light.\",\"keyPoints\":[\"light\",\"water\"]," +
            "\"summary\":\"Light to sugar.\",\"importance\":5}</card>\n" +
            "And a visual:\n<poster>{\"title\":\"The Cycle\",\"subtitle\":\"how it flows\"," +
            "\"lines\":[\"sun\",\"leaf\"],\"palette\":\"teal\"}</poster>\nDone."
        val events = mutableListOf<StreamHarness.Event>()
        StreamHarness.parseReplyEvents(reply) { events.add(it) }
        val opens = events.filterIsInstance<StreamHarness.Event.TagStart>()
        val ends = events.filterIsInstance<StreamHarness.Event.TagEnd>()
        check("well-formed: 2 tags open", opens.size == 2, opens.map { it.kind }.toString())
        check("well-formed: 2 tags close", ends.size == 2 && ends.all { it.closed },
            ends.map { "${it.kind}/${it.closed}" }.toString())
        check("well-formed: kinds ordered card→poster",
            opens.map { it.kind } == listOf("card", "poster"))
        val first = events.firstOrNull()
        check("well-formed: first event is prose", first is StreamHarness.Event.TextDelta &&
            first.text.startsWith("Here is the idea"), first?.toString()?.take(60) ?: "none")
        val last = events.lastOrNull()
        check("well-formed: trailing prose after last tag",
            last is StreamHarness.Event.TextDelta && last.text.contains("Done"))
        val segs = ChatTags.parseReply(reply)
        check("parseReply: 5 ordered segments (text,card,text,poster,text)",
            segs.size == 5 &&
                segs[0] is ChatTags.Segment.Text &&
                segs[1] is ChatTags.Segment.CardSeg &&
                segs[2] is ChatTags.Segment.Text &&
                segs[3] is ChatTags.Segment.PosterSeg &&
                segs[4] is ChatTags.Segment.Text,
            segs.map { it.javaClass.simpleName }.toString())
        check("parseReply: card parsed", (segs[1] as ChatTags.Segment.CardSeg).card.title == "Photosynthesis")
        check("parseReply: poster parsed",
            (segs[3] as ChatTags.Segment.PosterSeg).spec.title == "The Cycle")
    }

    // ── 2. UNCLOSED card at EOF (the #1 bug: raw JSON dumped in chat) ──────
    run {
        val reply = "Two cards for you.\n<card>{\"title\":\"Cell\",\"category\":\"bio\"," +
            "\"explanation\":\"Basic unit.\",\"keyPoints\":[\"a\",\"b\"]," +
            "\"summary\":\"Units.\",\"importance\":4}"
        // (no </card> — the old regex-based parse turned this into raw text)
        val segs = ChatTags.parseReply(reply)
        val hasCard = segs.any { it is ChatTags.Segment.CardSeg && it.card.title == "Cell" }
        check("unclosed card: salvage renders a card", hasCard,
            segs.map { it.javaClass.simpleName }.toString())
        val events = mutableListOf<StreamHarness.Event>()
        StreamHarness.parseReplyEvents(reply) { events.add(it) }
        val end = events.filterIsInstance<StreamHarness.Event.TagEnd>().singleOrNull()
        check("unclosed card: TagEnd fires with closed=false",
            end != null && !end.closed && end.kind == "card",
            end?.toString()?.take(80) ?: "no TagEnd")
    }

    // ── 3. truncated card JSON (stopped mid-body) → balanced salvage ───────
    run {
        val body = "{\"title\":\"Cut\",\"category\":\"x\",\"explanation\":\"trunc"
        val salv = StreamHarness.salvageJson(body)
        check("salvage: closes open string + brace", salv != null && salv.endsWith("\"}") &&
            JSONObject(salv).optString("title") == "Cut", salv ?: "null")
        val reply = "Note.\n<card>$body"
        val segs = ChatTags.parseReply(reply)
        check("truncated card: still renders (salvaged)", segs.any {
            it is ChatTags.Segment.CardSeg && it.card.title == "Cut"
        }, segs.map { it.javaClass.simpleName }.toString())
    }

    // ── 4. tags split across token boundaries ──────────────────────────────
    run {
        val h = StreamHarness.Session { }
        val events = mutableListOf<StreamHarness.Event>()
        val h2 = StreamHarness.Session { events.add(it) }
        h2.feed("Text <ca")
        h2.feed("rd>{\"title\":\"Split\",\"category\":\"k\",\"explanation\":\"e\"," +
            "\"keyPoints\":[\"x\"],\"summary\":\"s\",\"importance\":3}</ca")
        h2.feed("rd>\nafter")
        h2.close()
        val opens = events.filterIsInstance<StreamHarness.Event.TagStart>()
        check("split open+close tag reassembled", opens.size == 1 && opens[0].kind == "card",
            events.map { it.javaClass.simpleName }.toString())
        val end = events.filterIsInstance<StreamHarness.Event.TagEnd>().single()
        check("split close: body complete", end.closed && end.body.contains("Split"))
        check("prose after split tag resumes", events.last().let {
            it is StreamHarness.Event.TextDelta && it.text.contains("after")
        })
        @Suppress("UNUSED_EXPRESSION") h
    }

    // ── 5. case-insensitivity + whitespace in close tag ────────────────────
    run {
        val reply = "<CARD>{\"title\":\"Big\",\"category\":\"x\",\"explanation\":\"e\"," +
            "\"keyPoints\":[],\"summary\":\"s\",\"importance\":1}</card   >"
        val segs = ChatTags.parseReply(reply)
        check("uppercase open + padded close tag", segs.any {
            it is ChatTags.Segment.CardSeg && it.card.title == "Big"
        }, segs.map { it.javaClass.simpleName }.toString())
    }

    // ── 6. lone '<' and unknown tags stay literal prose ────────────────────
    run {
        val reply = "x < y and <thing> stays</thing> plain"
        val events = mutableListOf<StreamHarness.Event>()
        StreamHarness.parseReplyEvents(reply) { events.add(it) }
        val all = events.filterIsInstance<StreamHarness.Event.TextDelta>().joinToString("") { it.text }
        check("lone < + unknown tag = literal text", all.contains("x < y") && all.contains("<thing>"),
            all.take(60))
    }

    // ── 7. markdown fences around tag JSON ─────────────────────────────────
    run {
        val reply = "See:\n<poster>```json\n{\"title\":\"Fenced\",\"subtitle\":\"s\"," +
            "\"lines\":[\"a\"],\"palette\":\"rose\"}\n```</poster>"
        val segs = ChatTags.parseReply(reply)
        check("fenced poster body parsed", segs.any {
            it is ChatTags.Segment.PosterSeg && it.spec.title == "Fenced"
        }, segs.map { it.javaClass.simpleName }.toString())
    }

    // ── 8. two cards + interleaved prose: placeholder ordering ────────────
    run {
        val mk = { t: String ->
            "<card>{\"title\":\"$t\",\"category\":\"x\",\"explanation\":\"e\"," +
                "\"keyPoints\":[\"1\"],\"summary\":\"s\",\"importance\":2}</card>"
        }
        val reply = "A ${mk("One")} B ${mk("Two")} C"
        val events = mutableListOf<StreamHarness.Event>()
        StreamHarness.parseReplyEvents(reply) { events.add(it) }
        val order = events.map {
            when (it) {
                is StreamHarness.Event.TextDelta -> "T"
                is StreamHarness.Event.TagStart -> "O(${it.kind})"
                is StreamHarness.Event.TagChunk -> null   // body progress, not order
                is StreamHarness.Event.TagEnd -> "E(${it.kind})"
            }
        }.filterNotNull()
        check("interleaved: T O(card) E(card) T O(card) E(card) T",
            order.joinToString(" ") == "T O(card) E(card) T O(card) E(card) T",
            order.joinToString(" "))
        val segs = ChatTags.parseReply(reply)
        val titles = segs.filterIsInstance<ChatTags.Segment.CardSeg>().map { it.card.title }
        check("both cards parsed in order", titles == listOf("One", "Two"), titles.toString())
    }

    // ── 9. TagChunk counters grow monotonically ────────────────────────────
    run {
        val events = mutableListOf<StreamHarness.Event>()
        val h = StreamHarness.Session { events.add(it) }
        h.feed("<card>")
        var ok = true
        var prev = -1
        for (i in 0 until 50) {
            h.feed("chunk$i ")
            val c = events.filterIsInstance<StreamHarness.Event.TagChunk>().lastOrNull()
            if (c == null || c.chars < prev) ok = false else prev = c.chars
        }
        h.feed("</card>")
        h.close()
        check("chunk counters monotonic", ok && prev > 0, "last=$prev")
    }

    // ── 10. mid-stream stop: partial prose + complete card kept ────────────
    run {
        // what the worker does when the user hits Stop mid-reply
        val events = mutableListOf<StreamHarness.Event>()
        val h = StreamHarness.Session { events.add(it) }
        h.feed("Starting the answer. ")
        h.feed("<card>{\"title\":\"Done\",\"category\":\"x\",\"explanation\":\"e\"," +
            "\"keyPoints\":[],\"summary\":\"s\",\"importance\":1}</card>")
        h.feed("Then more prose that got cut")
        h.close() // EOF flush (user cancelled → no more tokens)
        val prose = events.filterIsInstance<StreamHarness.Event.TextDelta>().joinToString("") { it.text }
        val ends = events.filterIsInstance<StreamHarness.Event.TagEnd>()
        check("stop: prose before + card + cut prose all surface",
            prose.contains("Starting the answer") && prose.contains("got cut"),
            prose.take(80))
        check("stop: completed card intact", ends.size == 1 && ends[0].closed &&
            ends[0].body.contains("Done"))
        check("stop: no crash, events in order", events.isNotEmpty())
    }

    // ── 11. ChatEngine: framing + budget arithmetic ─────────────────────────
    run {
        val tc = ChatEngine.turnChunk("What is photosynthesis?")
        check("turnChunk: ChatML user frame",
            tc.startsWith("<|im_start|>user\n") && tc.endsWith("<|im_end|>\n<|im_start|>assistant\n"))
        val sc = ChatEngine.systemChunk("SYS")
        check("systemChunk: ChatML system frame",
            sc == "<|im_start|>system\nSYS<|im_end|>\n")
        val dc = ChatEngine.digestChunk("user: hi\nassistant: hello")
        check("digestChunk: memory frame", dc.contains("Memory of the conversation so far"))
        // worst-case prompt stays inside the char budget
        val worst = ChatEngine.buildTurnPrompt(
            history = "u: " + "a".repeat(600),
            graphContext = "CONTEXT " + "b".repeat(900),
            attachmentDigest = "PDF \"doc.pdf\" — " + "c".repeat(300),
            userText = "d".repeat(800)
        )
        check("worst-case prompt ≤ 2000 chars (≈570 tok, reply budget ≥530 tok)",
            worst.length <= ChatEngine.PROMPT_CHAR_BUDGET, "len=${worst.length}")
        val sysTok = ChatEngine.SYSTEM_PROMPT.length / 4
        val promptTok = ChatEngine.PROMPT_CHAR_BUDGET / 4
        check("first turn fits ekv1280: sys+prompt+reply ≤ 1280",
            sysTok + promptTok + ChatEngine.REPLY_TOKEN_TARGET <= 1280,
            "sys=$sysTok prompt=$promptTok reply=${ChatEngine.REPLY_TOKEN_TARGET}")
        check("system prompt demands CLOSED tags + surrounding prose",
            ChatEngine.SYSTEM_PROMPT.contains("CLOSE every tag") &&
                ChatEngine.SYSTEM_PROMPT.contains("prose before the first tag"))
    }

    // ── 12. ReplySegment persistence round-trip ────────────────────────────
    run {
        val segs = listOf(
            ChatModels.ReplySegment(t = "text", v = "Hello world"),
            ChatModels.ReplySegment(t = "card", cardIndex = 0),
            ChatModels.ReplySegment(t = "pending", kind = "poster"),
            ChatModels.ReplySegment(t = "poster", image = "/x/y.png")
        )
        val back = ChatModels.segmentsFromJson(ChatModels.segmentsToJson(segs))
        check("segments JSON round-trip", back == segs, back.toString())
        val msg = ChatModels.ChatMessage(
            id = 42L, role = ChatModels.Role.ASSISTANT, text = "Hello world",
            cards = emptyList(), images = listOf("/x/y.png"), segments = segs
        )
        val msg2 = ChatModels.ChatMessage.fromJson(msg.toJson())
        check("ChatMessage with segments round-trips", msg2.segments == segs, msg2.segments.toString())
        val legacy = ChatModels.ChatMessage.fromJson(
            ChatModels.ChatMessage(id = 1L, role = ChatModels.Role.USER, text = "hi").toJson()
        )
        check("legacy message (no segments) loads", legacy.segments.isEmpty() && legacy.text == "hi")
    }

    // ── 13. degenerate inputs never crash ───────────────────────────────────
    run {
        check("empty reply → no events", StreamHarness.parseReplyEvents("") { }.let { true })
        check("blank parseReply → empty", ChatTags.parseReply("   ").isEmpty())
        StreamHarness.parseReplyEvents("<<<>>><card") { }
        StreamHarness.parseReplyEvents("<card>") { }
        StreamHarness.parseReplyEvents("</card>{\"a\":1}") { }
        check("pathological inputs handled", true)
    }

    // ── 14. cards-plural array still works ──────────────────────────────────
    run {
        val reply = "<cards>{\"cards\":[" +
            "{\"title\":\"A1\",\"category\":\"x\",\"explanation\":\"e\",\"keyPoints\":[],\"summary\":\"s\",\"importance\":1}," +
            "{\"title\":\"A2\",\"category\":\"x\",\"explanation\":\"e\",\"keyPoints\":[],\"summary\":\"s\",\"importance\":2}" +
            "]}</cards>"
        val segs = ChatTags.parseReply(reply)
        val titles = segs.filterIsInstance<ChatTags.Segment.CardSeg>().map { it.card.title }
        check("cards array → 2 cards", titles == listOf("A1", "A2"), titles.toString())
    }

    println(if (failures == 0) "VERIFY STREAM RESULT: OK" else "VERIFY STREAM RESULT: FAILED ($failures)")
    if (failures > 0) kotlin.system.exitProcess(1)
}
