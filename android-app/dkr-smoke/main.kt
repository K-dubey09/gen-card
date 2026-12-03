import com.gencard.mobile.OcrBlock
import com.gencard.mobile.dkr.ContextBuilder
import com.gencard.mobile.dkr.Dkr
import com.gencard.mobile.dkr.DocMeta
import com.gencard.mobile.dkr.Provenance
import com.gencard.mobile.dkr.SemanticEnricher
import com.gencard.mobile.dkr.StructureAnalyzer
import com.gencard.mobile.graphrag.Chunker

/**
 * JVM smoke test for the Document Knowledge Representation pipeline.
 * Builds a synthetic textbook page resembling the photosynthesis example:
 *   big heading, subtitle line, paragraph, [figure whitespace band],
 *   caption "Figure 4.2 — Overview of photosynthesis", paragraph referencing it.
 * Verifies the six dimensions end-to-end and prints the DKR JSON.
 */
fun main(args: Array<String>) {
    var failures = 0
    fun check(name: String, ok: Boolean, detail: String = "") {
        println(if (ok) "PASS  $name" else "FAIL  $name  $detail")
        if (!ok) failures++
    }

    val blocks = mutableListOf<OcrBlock>()
    fun line(page: Int, text: String, x0: Float, y0: Float, x1: Float, y1: Float, conf: Float = 0.92f) {
        blocks.add(OcrBlock(page, text, x0, y0, x1, y1, conf, "ppocr"))
    }

    // heading: 2x body height
    line(1, "Photosynthesis", 100f, 80f, 700f, 130f)
    // subtitle (contains "Chapter"/"Section" + " · ")
    line(1, "Biology · Chapter 4 · Section 4.2", 100f, 140f, 640f, 168f)
    // paragraph: 3 normal-height lines
    line(1, "Plants use light energy to convert carbon dioxide and water", 100f, 200f, 900f, 230f)
    line(1, "into glucose and oxygen. This process is called photosynthesis", 100f, 240f, 920f, 270f)
    line(1, "and it happens inside the chloroplasts of green plant cells.", 100f, 280f, 880f, 310f)
    // big whitespace band 320..520 (figure region) — 200px gap >> 2.8*30
    // caption
    line(1, "Figure 4.2 — Overview of photosynthesis", 100f, 530f, 620f, 558f)
    // paragraph referencing the figure
    line(1, "As shown in Figure 4.2, sunlight is captured by chlorophyll and", 100f, 590f, 900f, 620f)
    line(1, "the light-dependent reactions produce ATP and NADPH for the Calvin", 100f, 630f, 910f, 660f)
    // page 2: continuation (starts lowercase, previous line has no terminal punctuation)
    line(2, "cycle to build sugar molecules from carbon dioxide.", 100f, 80f, 760f, 110f)

    // ── 1. structure ──
    val analysis = StructureAnalyzer.analyze(blocks)
    println("── elements ──")
    analysis.elements.forEach {
        println("  ${it.id} [${it.type}/${it.role}] p${it.page} lvl=${it.level} sec=${it.sectionPath} :: ${it.content.take(60)}")
    }
    println("── outline ──")
    analysis.outline.forEach { println("  L${it.level} p${it.page}: ${it.title}") }

    val elements = ContextBuilder.withLocalContext(analysis.elements)
    val docCtx = ContextBuilder.documentContext(elements, 2)
    val meta = DocMeta("photosynthesis.pdf", "pdf", 0L, 2, listOf("ppocr", "text-layer"))
    val relations = SemanticEnricher.heuristicRelations(elements)
    println("── relations ──")
    relations.forEach { println("  ${it.source} --${it.relation}--> ${it.target} (${it.provenance}) :: ${it.evidence.take(70)}") }

    val dkr = Dkr(1, meta, analysis.pages, docCtx, elements, relations, analysis.outline)

    // ── 2. assertions on the six dimensions ──
    val heading = dkr.elements.firstOrNull { it.type == "heading" && it.content == "Photosynthesis" }
    check("FORM: title heading detected", heading != null, "no heading element")
    check("POSITION: heading has bbox + page", heading?.bbox != null && heading.page == 1)
    check("FORM: caption detected", dkr.elements.any { it.type == "caption" && "Figure 4.2" in it.content })
    check("FORM: figure region detected (whitespace band)",
        dkr.elements.any { it.type == "figure" && it.bbox != null })
    check("FORM: cross-page paragraph merged",
        dkr.elements.any { it.type == "paragraph" && "Calvin" in it.content && "carbon dioxide." in it.content },
        "content: " + dkr.elements.filter { it.type == "paragraph" }.joinToString(" | ") { it.content.take(50) })
    check("CONTEXT: subtitle line detected as chapter/section heading",
        dkr.elements.any { it.type == "heading" && "Chapter 4" in it.content })
    check("CONTEXT: document_context.title", docCtx.title == "Photosynthesis", "got ${docCtx.title}")
    check("CONTEXT: document_context.chapter", docCtx.chapter != null && "Chapter 4" in docCtx.chapter!!, "got ${docCtx.chapter}")
    check("CONTEXT: section paths assigned",
        dkr.elements.filter { it.type == "paragraph" }.all { it.sectionPath.isNotEmpty() },
        dkr.elements.filter { it.type == "paragraph" }.joinToString { it.sectionPath.toString() })
    check("LOCAL: local context filled", elements.first { it.type == "paragraph" }.localContext.isNotBlank())
    val ref = dkr.relationships.firstOrNull { it.relation == "references" }
    check("RELATIONSHIPS: paragraph references Figure 4.2 caption",
        ref != null, "relations: ${dkr.relationships.map { it.relation }}")
    val describes = dkr.relationships.firstOrNull { it.relation == "describes" }
    check("RELATIONSHIPS: caption describes figure region", describes != null)
    val scope = dkr.relationships.firstOrNull { it.relation == "defines_scope" }
    check("RELATIONSHIPS: heading defines_scope", scope != null)
    check("PROVENANCE: reference relation is EXTRACTED", ref?.provenance == Provenance.EXTRACTED)
    check("VISUAL: evidence layer keeps original blocks",
        dkr.visual.sumOf { it.blocks.size } >= blocks.size &&
            dkr.visual.first().blocks.first().text == "Photosynthesis")
    check("EVIDENCE: elements point back to visual blocks",
        dkr.elements.filter { it.type != "figure" }.all { it.blockIds.isNotEmpty() })

    // ── 3. DKR chunking for GraphRAG ──
    val chunks = Chunker.chunkDkr(dkr, 48)
    println("── chunks ──")
    chunks.forEach { println("  p${it.page} #${it.ord}: ${it.text.take(80)}") }
    check("GraphRAG: chunks carry section context",
        chunks.isNotEmpty() && chunks.all { "[Section: " in it.text })
    check("GraphRAG: chunks preserve page refs", chunks.all { it.page >= 1 })

    // ── 4. JSON round trip ──
    val json = dkr.toJsonString(true)
    check("JSON: schema keys present",
        setOf("document_context", "elements", "relationships", "visual", "outline").all { it in json })
    println()
    println("── DKR JSON (head) ──")
    println(json.take(1800))
    println("… (${json.length} chars total)")

    // Optional full dump: java -cp … MainKt dump → writes the complete JSON.
    if (args.isNotEmpty() && args[0] == "dump") {
        java.io.File("/tmp/sample-dkr.json").writeText(json)
        println("full DKR written to /tmp/sample-dkr.json")
    }

    println()
    if (failures == 0) {
        println("ALL CHECKS PASSED (${dkr.elements.size} elements, ${dkr.relationships.size} relations, ${chunks.size} chunks)")
    } else {
        println("$failures CHECK(S) FAILED")
        kotlin.system.exitProcess(1)
    }
}
