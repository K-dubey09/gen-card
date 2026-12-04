import com.gencard.mobile.CardSanitizer
import com.gencard.mobile.chat.ChatEngine
import com.gencard.mobile.chat.ChatModels
import com.gencard.mobile.chat.ChatTags
import com.gencard.mobile.chat.DocxReader
import com.gencard.mobile.chat.OcrRouter
import com.gencard.mobile.graphrag.ExtractionJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * GenCard Mobile — JVM behaviour tests for the CHAT pipeline
 * (run by CI: android-app/verify/verify.sh).
 *
 * Covers the pure logic of: OcrRouter (engine decision table + escalation),
 * ChatTags (tag protocol), ChatModels (history budget, trim, JSON round-trip),
 * ChatEngine (prompt budget), DocxReader (synthetic .docx round-trip) and the
 * card sanitizer integration. 100% local — no Android framework needed.
 */
fun main() {
    var passed = 0
    var failed = 0
    fun check(name: String, actual: Any?, expected: Any?) {
        val ok = actual == expected
        if (ok) passed++ else failed++
        println("${if (ok) "PASS" else "FAIL"} | $name | got=[$actual] want=[$expected]")
    }
    fun checkTrue(name: String, cond: Boolean, detail: String = "") {
        if (cond) passed++ else failed++
        println("${if (cond) "PASS" else "FAIL"} | $name ${if (cond) "" else "| $detail"}")
    }

    // ── shared fixtures (visible to every section) ─────────────────────────
    val cardJson = """{"title":"Photosynthesis","category":"Biology",
            "explanation":"Plants convert light into chemical energy.",
            "keyPoints":["light reactions","Calvin cycle","chlorophyll"],
            "summary":"Light to sugar.","importance":4,"color":"teal",
            "visualBrief":{"central":"Photosynthesis","branches":[{"label":"Inputs","children":["light","water"]}]}}"""
    val att = ChatModels.AttachmentRef(
        name = "report.pdf", kind = "pdf", pages = 3, chars = 1200,
        images = 0, engines = listOf("text-layer"), indexed = true, note = "embedded text layer"
    )

    // ══════════ 1. OcrRouter — engine chain decision table ══════════
    run {
        val all = OcrRouter.EngineAvail(ppocr = true, trocr = true, tessPacks = 5)
        check("doc chain all engines", OcrRouter.engineChain(true, all),
            listOf(OcrRouter.PPOCR, OcrRouter.TESS, OcrRouter.TROCR))
        check("image chain tess first", OcrRouter.engineChain(false, all),
            listOf(OcrRouter.TESS, OcrRouter.PPOCR, OcrRouter.TROCR))

        val onlyTess = OcrRouter.EngineAvail(ppocr = false, trocr = false, tessPacks = 1)
        check("doc chain tess-only", OcrRouter.engineChain(true, onlyTess), listOf(OcrRouter.TESS))
        check("image chain tess-only", OcrRouter.engineChain(false, onlyTess), listOf(OcrRouter.TESS))

        val onlyPp = OcrRouter.EngineAvail(ppocr = true, trocr = false, tessPacks = 0)
        check("doc chain ppocr-only", OcrRouter.engineChain(true, onlyPp), listOf(OcrRouter.PPOCR))
        check("image chain ppocr fallback", OcrRouter.engineChain(false, onlyPp), listOf(OcrRouter.PPOCR))

        val none = OcrRouter.EngineAvail(ppocr = false, trocr = false, tessPacks = 0)
        check("empty chain", OcrRouter.engineChain(true, none), emptyList<String>())
        checkTrue("empty-chain message is actionable",
            OcrRouter.nothingAvailableMessage(true, none).contains("Models tab"))

        check("direct text kinds",
            listOf("txt", "md", "json", "html", "csv", "log").all { OcrRouter.isDirectTextKind(it) },
            true)
        check("ocr kinds",
            listOf("pdf", "docx", "image", "file").none { OcrRouter.isDirectTextKind(it) },
            true)
    }

    // ══════════ 2. OcrRouter — escalation logic ══════════
    run {
        checkTrue("escalate on empty", OcrRouter.shouldEscalate(OcrRouter.EngineStats(0, -1f, 0)))
        checkTrue("escalate on tiny 2-block page",
            OcrRouter.shouldEscalate(OcrRouter.EngineStats(30, 0.9f, 2)))
        checkTrue("escalate on low conf",
            OcrRouter.shouldEscalate(OcrRouter.EngineStats(120, 0.3f, 8)))
        checkTrue("no escalation on healthy read",
            !OcrRouter.shouldEscalate(OcrRouter.EngineStats(600, 0.85f, 12)))
        checkTrue("no escalation on big low-conf read",
            !OcrRouter.shouldEscalate(OcrRouter.EngineStats(300, 0.3f, 8)))

        // score: known conf beats unknown conf for the same mass
        val sKnown = OcrRouter.resultScore(OcrRouter.EngineStats(500, 0.9f, 5))
        val sUnknown = OcrRouter.resultScore(OcrRouter.EngineStats(500, -1f, 5))
        checkTrue("known conf > unknown conf", sKnown > sUnknown,
            "known=$sKnown unknown=$sUnknown")
        // score grows with chars (mass saturation)
        val sSmall = OcrRouter.resultScore(OcrRouter.EngineStats(50, 0.9f, 1))
        checkTrue("score grows with mass", sKnown > sSmall, "$sKnown vs $sSmall")
        check("score of empty result", OcrRouter.resultScore(OcrRouter.EngineStats(0, 0.9f, 0)), 0f)

        check("pickBest picks stronger",
            OcrRouter.pickBest("a", OcrRouter.EngineStats(100, 0.9f, 2),
                "b", OcrRouter.EngineStats(500, 0.8f, 10)), "b")
        checkTrue("chain description marks used engines",
            OcrRouter.describeChain(listOf(OcrRouter.PPOCR, OcrRouter.TESS), setOf(OcrRouter.TESS))
                .contains("Tesseract auto"))
    }

    // ══════════ 3. ChatTags — the tag protocol ══════════
    run {
        // 3a. plain text reply
        val plain = ChatTags.parseReply("Hello, I am the offline assistant.")
        check("plain text segments", plain.size, 1)
        checkTrue("plain text content", (plain[0] as ChatTags.Segment.Text).text.contains("offline assistant"))

        // 3b. text + card + text, order preserved
        val mixed = ChatTags.parseReply(
            "Here is a card about it:\n<card>$cardJson</card>\nHope it helps!"
        )
        check("mixed reply segment count", mixed.size, 3)
        checkTrue("mixed order: text first", mixed[0] is ChatTags.Segment.Text)
        val cardSeg = mixed[1] as ChatTags.Segment.CardSeg
        checkTrue("mixed order: card second", mixed[1] is ChatTags.Segment.CardSeg)
        check("card title", cardSeg.card.title, "Photosynthesis")
        checkTrue("mixed order: text last", mixed[2] is ChatTags.Segment.Text)

        // 3c. cards tag (plural) expands into multiple cards
        val multi = ChatTags.parseReply(
            "<cards>{\"cards\":[{\"title\":\"Card A\",\"explanation\":\"Alpha.\"},{\"title\":\"Card B\",\"explanation\":\"Beta.\"}]}</cards>"
        )
        val segCards = multi.filterIsInstance<ChatTags.Segment.CardSeg>()
        check("cards tag expands", segCards.map { it.card.title }, listOf("Card A", "Card B"))

        // 3d. poster spec
        val poster = ChatTags.parseReply(
            "<poster>{\"title\":\"Mind map: OCR\",\"subtitle\":\"How text is read\",\"lines\":[\"text layer\",\"PP-OCR\",\"Tesseract auto\"],\"palette\":\"violet\"}</poster>"
        )
        checkTrue("poster parsed", poster[0] is ChatTags.Segment.PosterSeg)
        val ps = (poster[0] as ChatTags.Segment.PosterSeg).spec
        check("poster palette", ps.palette, "violet")
        check("poster lines", ps.lines, listOf("text layer", "PP-OCR", "Tesseract auto"))
        checkTrue("poster default footer", ps.footer.contains("GenCard"))

        // 3e. malformed card JSON degrades to TEXT (never lost)
        val broken = ChatTags.parseReply("<card>{not json at all</card>")
        checkTrue("broken card JSON kept as text", broken.all { it is ChatTags.Segment.Text })
        checkTrue("broken card content preserved",
            (broken[0] as ChatTags.Segment.Text).text.contains("not json at all"))

        // 3f. bare {"cards":[...]} outside tags (fenced or not)
        val bare = ChatTags.parseReply(
            "Sure:\n```json\n{\"cards\":[{\"title\":\"Bare card\",\"explanation\":\"From JSON only.\"}]}\n```"
        )
        checkTrue("bare JSON cards parsed", bare.any { it is ChatTags.Segment.CardSeg })

        // 3g. html escaping in poster
        val html = ChatTags.posterHtml(ChatTags.PosterSpec("A<b>&c", "", listOf("x<y"), "teal", "f"))
        checkTrue("poster escapes angle brackets", !html.contains("A<b>&c"))
        checkTrue("poster contains escaped title", html.contains("A&lt;b&gt;&amp;c"))

        // 3h. unclosed tag degrades to text (no crash, content present)
        val unclosed = ChatTags.parseReply("Answer <card>{\"title\":\"X\",\"explanation\":\"Y.\"}")
        checkTrue("unclosed tag no crash", unclosed.isNotEmpty())
    }

    // ══════════ 4. ChatModels — history budget, trim, JSON round-trip ══════════
    run {
        val msgs = (1..50).map {
            ChatModels.ChatMessage(
                id = it.toLong(), role = ChatModels.Role.USER, text = "msg $it"
            )
        }
        check("trim keeps newest 200 window", ChatModels.trim(msgs, 10).first().text, "msg 41")
        check("trim size", ChatModels.trim(msgs, 10).size, 10)
        check("no trim below cap", ChatModels.trim(msgs.take(5), 10).size, 5)

        // history digest: budget respected, newest turns kept, pending skipped
        val digest = ChatModels.historyDigest(msgs, maxChars = 60)
        checkTrue("digest within budget", digest.length <= 60, "len=${digest.length}")
        checkTrue("digest keeps newest", digest.contains("msg 50"), digest)
        val withPending = msgs + ChatModels.ChatMessage(99, ChatModels.Role.ASSISTANT, "", stage = "Thinking…")
        checkTrue("digest skips pending", !ChatModels.historyDigest(withPending, 500).contains("assistant"))

        // attachment line format
        val attMsg = ChatModels.ChatMessage(7, ChatModels.Role.USER, "summarize", attachment = att)
        checkTrue("digest shows attachment",
            ChatModels.historyDigest(listOf(attMsg), 500).contains("[attached: report.pdf"))

        // title
        check("title from text", ChatModels.titleFor(msgs.take(1)), "msg 1")
        check("title truncated", ChatModels.titleFor(
            listOf(ChatModels.ChatMessage(1, ChatModels.Role.USER, "x".repeat(80)))).length <= 48, true)
        check("title from attachment when text blank",
            ChatModels.titleFor(listOf(ChatModels.ChatMessage(1, ChatModels.Role.USER, "", attachment = att))),
            "report.pdf")

        // JSON round-trip with everything set
        val card = CardSanitizer.sanitize(JSONObject(cardJson))!!
        val conv = ChatModels.Conversation(
            id = "c1", title = "Test", createdAtMs = 42L,
            messages = listOf(
                ChatModels.ChatMessage(1, ChatModels.Role.USER, "hello", tsMs = 1L),
                ChatModels.ChatMessage(2, ChatModels.Role.ASSISTANT, "hi", cards = listOf(card),
                    images = listOf("/tmp/a.png"), tsMs = 2L),
                attMsg
            )
        )
        val back = ChatModels.convFromJson(JSONObject(ChatModels.convToJson(conv).toString()))
        check("round-trip id", back.id, "c1")
        check("round-trip msg count", back.messages.size, 3)
        check("round-trip cards", back.messages[1].cards.size, 1)
        check("round-trip card title", back.messages[1].cards[0].title, "Photosynthesis")
        check("round-trip images", back.messages[1].images, listOf("/tmp/a.png"))
        check("round-trip attachment", back.messages[2].attachment?.name, "report.pdf")
        check("round-trip attachment engines", back.messages[2].attachment?.engines, listOf("text-layer"))
        check("round-trip indexed", back.messages[2].attachment?.indexed, true)
    }

    // ══════════ 5. ChatEngine — prompt budget ══════════
    run {
        val longHistory = "h".repeat(5000)
        val longCtx = "c".repeat(5000)
        val longAtt = "a".repeat(5000)
        val longUser = "u".repeat(5000)
        val prompt = ChatEngine.buildTurnPrompt(longHistory, longCtx, longAtt, longUser)
        checkTrue("prompt within hard budget", prompt.length <= ChatEngine.PROMPT_CHAR_BUDGET,
            "len=${prompt.length} budget=${ChatEngine.PROMPT_CHAR_BUDGET}")
        checkTrue("prompt keeps user text",
            prompt.contains("u".repeat(100)), "(user text truncated away)")

        val minimal = ChatEngine.buildTurnPrompt("", null, null, "hello")
        check("minimal prompt = user text", minimal, "hello")

        checkTrue("hasRenderableTags card",
            ChatEngine.hasRenderableTags("text <card>{}</card>"))
        checkTrue("hasRenderableTags poster",
            ChatEngine.hasRenderableTags("text <poster>{}</poster>"))
        checkTrue("no tags",
            !ChatEngine.hasRenderableTags("just text"))

        val digest = ChatEngine.attachmentDigestOf(att, "first text")
        checkTrue("digest names kind", digest.contains("PDF \"report.pdf\""), digest)
        checkTrue("digest counts chars", digest.contains("1200 chars"), digest)
        checkTrue("digest mentions indexing", digest.contains("indexed"), digest)
    }

    // ══════════ 6. DocxReader — synthetic .docx round-trip ══════════
    run {
        val docXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
<w:body>
<w:p><w:r><w:t>Hello </w:t></w:r><w:r><w:t>World</w:t></w:r></w:p>
<w:p><w:r><w:t>Tabbed</w:t></w:r><w:tab/><w:r><w:t>after tab</w:t></w:r></w:p>
<w:p><w:r><w:t>Line one</w:t></w:r><w:br/><w:r><w:t>Line two</w:t></w:r></w:p>
<w:tbl>
 <w:tr><w:tc><w:p><w:r><w:t>A1</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>B1</w:t></w:r></w:p></w:tc></w:tr>
 <w:tr><w:tc><w:p><w:r><w:t>A2</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>B2</w:t></w:r></w:p></w:tc></w:tr>
</w:tbl>
<w:p><w:instrText>PAGE</w:instrText><w:r><w:t>Final paragraph</w:t></w:r></w:p>
</w:body></w:document>"""

        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zip ->
            zip.putNextEntry(ZipEntry("[Content_Types].xml")); zip.write("<Types/>".toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("word/document.xml")); zip.write(docXml.toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("word/media/image1.png")); zip.write(ByteArray(64) { 1 }); zip.closeEntry()
            zip.putNextEntry(ZipEntry("word/media/vector.emf")); zip.write(ByteArray(16) { 2 }); zip.closeEntry()
        }

        val content = DocxReader.read(ByteArrayInputStream(bos.toByteArray()))
        check("docx paragraph count", content.paragraphs.size, 5)
        check("docx runs joined", content.paragraphs[0], "Hello World")
        check("docx tab to space", content.paragraphs[1], "Tabbed after tab")
        check("docx br to newline", content.paragraphs[2], "Line one\nLine two")
        check("docx table row", content.paragraphs[3], "A1 | B1\nA2 | B2")
        check("docx instrText skipped", content.paragraphs[4], "Final paragraph")
        check("docx media count (emf excluded)", content.media.size, 1)
        check("docx media name", content.media[0].name, "image1.png")
        check("docx media bytes", content.media[0].bytes.size, 64)

        // a non-docx zip (no document.xml) must fail with a clear message
        val bad = ByteArrayOutputStream()
        ZipOutputStream(bad).use { zip ->
            zip.putNextEntry(ZipEntry("readme.txt")); zip.write("x".toByteArray()); zip.closeEntry()
        }
        var msg = ""
        try { DocxReader.read(ByteArrayInputStream(bad.toByteArray())) } catch (t: Throwable) { msg = t.message ?: "" }
        checkTrue("non-docx zip rejected clearly", msg.contains("no word/document.xml"), msg)
    }

    // ══════════ 7. Card sanitizer integration (chat card path) ══════════
    run {
        // bad color fixed, importance clamped, links stripped
        val raw = JSONObject()
            .put("title", "Links https://evil.com inside")
            .put("category", "Test")
            .put("explanation", "Long text with https://spam.example/x link removed. Second sentence.")
            .put("keyPoints", JSONArray(listOf("kp1", "kp2")))
            .put("importance", 9)
            .put("color", "not-a-color")
        val c = CardSanitizer.sanitize(raw)!!
        checkTrue("card links stripped", !c.title.contains("evil.com"))
        check("card importance clamped", c.importance, 5)
        checkTrue("card color fixed", c.color in CardSanitizer.CARD_COLORS, c.color)
    }

    // ══════════ 8. END-TO-END chat turn integrity ══════════
    // The full data path of one turn with a docx attachment, using ONLY the
    // real production code: DocxReader → Chunker → OcrRouter provenance →
    // history digest → prompt budget → (simulated SLM reply) → ChatTags →
    // poster HTML. If any stage corrupts data, the checks below catch it.
    run {
        // 1. a real .docx with text + an embedded image
        val docXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
<w:body>
<w:p><w:r><w:t>Photosynthesis is the process by which plants convert light energy into chemical energy.</w:t></w:r></w:p>
<w:p><w:r><w:t>The light reactions occur in the thylakoid membranes and split water to release oxygen.</w:t></w:r></w:p>
<w:tbl><w:tr><w:tc><w:p><w:r><w:t>Stage</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Location</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
</w:body></w:document>"""
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml")); zip.write(docXml.toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("word/media/diagram1.png")); zip.write(ByteArray(32) { 7 }); zip.closeEntry()
        }
        val docx = DocxReader.read(ByteArrayInputStream(bos.toByteArray()))
        // 2 body paragraphs + 1 table block (cells joined "Stage | Location")
        check("e2e docx paragraphs", docx.paragraphs.size, 3)
        checkTrue("e2e docx table text present",
            docx.paragraphs.any { it.contains("Stage") && it.contains("Location") })
        check("e2e docx media", docx.media.size, 1)

        // 2. build the document text the way ChatIngest assembles it and chunk it
        //    with the REAL GraphRAG chunker
        val docText = docx.paragraphs.joinToString("\n\n") + "\n\n" +
            docx.paragraphs.joinToString("\n") // make it long enough for >1 chunk
        val chunks = com.gencard.mobile.graphrag.Chunker.chunk(docText)
        checkTrue("e2e chunker produced chunks", chunks.isNotEmpty(), "${chunks.size}")
        checkTrue("e2e chunks carry the content",
            chunks.any { it.text.contains("Photosynthesis") })

        // 3. OCR provenance line (what a parse report would say)
        val avail = OcrRouter.EngineAvail(ppocr = true, trocr = false, tessPacks = 3)
        val chain = OcrRouter.engineChain(isDocument = false, avail = avail)
        check("e2e image OCR chain for docx media", chain, listOf(OcrRouter.TESS, OcrRouter.PPOCR))
        checkTrue("e2e provenance line renders",
            OcrRouter.describeChain(chain, setOf(OcrRouter.TESS)).startsWith("– PP-OCRv4") ||
                OcrRouter.describeChain(chain, setOf(OcrRouter.TESS)).contains("PP-OCRv4"))

        // 4. history digest + prompt stay inside the KV budget
        val history = ChatModels.historyDigest(listOf(
            ChatModels.ChatMessage(1, ChatModels.Role.USER, "What is photosynthesis?"),
            ChatModels.ChatMessage(2, ChatModels.Role.ASSISTANT, "It is how plants convert light to sugar."),
            ChatModels.ChatMessage(3, ChatModels.Role.USER, "Make me a poster about it", attachment = ChatModels.AttachmentRef(
                "bio.docx", "docx", 1, docText.length, 1, listOf("text-layer"), true, "text from Word XML")
            )
        ))
        val prompt = ChatEngine.buildTurnPrompt(history, null, null, "Make me a poster about photosynthesis")
        checkTrue("e2e prompt within budget", prompt.length <= ChatEngine.PROMPT_CHAR_BUDGET,
            "len=${prompt.length}")
        checkTrue("e2e prompt carries the ask", prompt.contains("Make me a poster about photosynthesis"))

        // 5. the SLM's tag-protocol reply parses into renderable segments
        val reply = "Here is your poster:\n<poster>{\"title\":\"Photosynthesis\",\"subtitle\":\"Light to sugar\"," +
            "\"lines\":[\"Light reactions\",\"Calvin cycle\"],\"palette\":\"emerald\"}</poster>\n" +
            "Tap it to open full size."
        val segs = ChatTags.parseReply(reply)
        check("e2e segment count", segs.size, 3)
        val posterSeg = segs.filterIsInstance<ChatTags.Segment.PosterSeg>().firstOrNull()
        checkTrue("e2e poster segment present", posterSeg != null)
        check("e2e poster palette survives the round trip", posterSeg?.spec?.palette, "emerald")

        // 6. the poster HTML the device will render is complete and safe
        val html = ChatTags.posterHtml(posterSeg!!.spec)
        checkTrue("e2e poster html has title", html.contains("Photosynthesis"))
        checkTrue("e2e poster html has both lines", html.contains("Light reactions") && html.contains("Calvin cycle"))
        checkTrue("e2e poster html has the footer", html.contains("GenCard"))
        checkTrue("e2e poster html is self-contained (no external refs)",
            !html.contains("http://") && !html.contains("https://") && !html.contains("<img"))
    }

    // ══════════ 9. ExtractionJson — SLM extraction contracts (batched GraphRAG) ══════════
    run {
        // 9a. single clean JSON
        val single = ExtractionJson.parseSingle(
            "{\"entities\":[{\"name\":\"Photosynthesis\",\"type\":\"concept\",\"desc\":\"light to sugar\"}]," +
                "\"relations\":[{\"head\":\"Photosynthesis\",\"relation\":\"needs\",\"tail\":\"Chlorophyll\",\"desc\":\"pigment\"}]}"
        )
        check("single: 1 entity", single.entities.size, 1)
        check("single: entity name", single.entities[0].name, "Photosynthesis")
        check("single: 1 relation", single.relations.size, 1)
        check("single: relation head", single.relations[0].head, "Photosynthesis")

        // 9b. fenced / prose-wrapped JSON (what the 1.5B model actually emits)
        val fenced = ExtractionJson.parseSingle(
            "Sure! Here is the extraction:\n```json\n{\"entities\":[{\"name\":\"Chlorophyll\",\"type\":\"term\",\"desc\":\"green pigment\"}],\"relations\":[]}\n```\nDone."
        )
        check("fenced: parsed", fenced.entities.size, 1)
        check("fenced: name", fenced.entities[0].name, "Chlorophyll")

        // 9c. garbage → regex mining fallback
        val mined = ExtractionJson.parseSingle("sorry I cannot do that")
        checkTrue("garbage → mining fallback with no names", mined.entities.isEmpty(), "${mined.entities}")
        val mined2 = ExtractionJson.mineWithRegex("{\"name\":\"Broken\"} and {\"name\":\"Partly\"}")
        check("mining: 2 names", mined2.entities.map { it.name }, listOf("Broken", "Partly"))

        // 9d. entity cap — 12 offered, MAX_ENTITIES kept
        val many = (1..12).joinToString(",") { "{\"name\":\"E$it\"}" }
        val capped = ExtractionJson.parseSingle("{\"entities\":[$many],\"relations\":[]}")
        check("cap: entities truncated", capped.entities.size, ExtractionJson.MAX_ENTITIES)

        // 9e. desc containing braces must not break the outer-object scan
        val tricky = ExtractionJson.parseSingle(
            "{\"entities\":[{\"name\":\"Set\",\"desc\":\"a {fancy} notation\"}],\"relations\":[]}"
        )
        check("braces-in-string: parsed", tricky.entities.size, 1)
        checkTrue("braces-in-string: desc kept", tricky.entities[0].desc.contains("fancy"), tricky.entities[0].desc)

        // 9f. batch: exactly N items, order preserved
        val batch = ExtractionJson.parseBatch(
            "{\"extractions\":[" +
                "{\"entities\":[{\"name\":\"A-entity\",\"type\":\"concept\",\"desc\":\"d\"}],\"relations\":[]}," +
                "{\"entities\":[{\"name\":\"B-entity\",\"type\":\"term\",\"desc\":\"d\"}],\"relations\":[]}]}" , 2
        )!!
        check("batch: size matches", batch.size, 2)
        check("batch: slot 0 order", batch[0].entities[0].name, "A-entity")
        check("batch: slot 1 order", batch[1].entities[0].name, "B-entity")

        // 9g. batch with a missing slot → that slot is empty, others keep content
        val partial = ExtractionJson.parseBatch(
            "{\"extractions\":[{\"entities\":[{\"name\":\"OnlyFirst\"}],\"relations\":[]}]}", 2
        )!!
        check("partial batch: slot 0 kept", partial[0].entities[0].name, "OnlyFirst")
        check("partial batch: slot 1 empty", partial[1].entities.size, 0)

        // 9h. wrong shape / garbage / zero
        checkTrue("batch: wrong shape → all empty",
            ExtractionJson.parseBatch("{\"entities\":[]}", 2) == List(2) { ExtractionJson.EMPTY })
        checkTrue("batch: garbage → null", ExtractionJson.parseBatch("no json here", 2) == null)
        check("batch: n=0 → empty", ExtractionJson.parseBatch("{}", 0), emptyList<ExtractionJson.Extraction>())

        // 9i. invalid JSON item inside the array → skipped, not fatal
        val mixedArr = ExtractionJson.parseBatch(
            "{\"extractions\":[42,{\"entities\":[{\"name\":\"Survivor\"}],\"relations\":[]}]}", 2
        )!!
        check("batch: non-object slot skipped", mixedArr[0].entities.size, 0)
        check("batch: valid slot survives", mixedArr[1].entities[0].name, "Survivor")
    }

    println("----")
    println("RESULT: $passed passed, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
