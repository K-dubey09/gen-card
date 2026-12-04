import com.gencard.mobile.graphrag.Chunker
import com.gencard.mobile.graphrag.CommunityBuilder
import com.gencard.mobile.graphrag.ExtractionJson
import com.gencard.mobile.graphrag.GraphRows
import com.gencard.mobile.graphrag.LightExtractor

/**
 * GenCard Mobile — JVM behaviour tests for the FAST (SLM-free) GraphRAG build
 * pipeline (run by CI: android-app/verify/verify.sh).
 *
 * Integrity chain covered here:
 *   text → sentences → deterministic entities/relations ([LightExtractor])
 *   → cross-chunk merge (same fold logic as GraphRag.indexDocument)
 *   → community detection ([CommunityBuilder.detect])
 *   → deterministic theme summaries ([CommunityBuilder.summarizeAll]).
 *
 * Everything is pure JVM — no Android, no SQLite, no model, no network.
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

    // ── fixture: a small biology document ───────────────────────────────────
    val bioDoc = """
        Photosynthesis is the process by which green plants convert sunlight into chemical energy.
        Chlorophyll absorbs sunlight inside the chloroplasts of plant cells.
        The light reactions occur in the thylakoid membranes and produce ATP.
        The Calvin cycle uses ATP to build glucose from carbon dioxide and water.
        Respiration causes glucose to release energy inside the mitochondria.
        NASA studies photosynthesis in space because oxygen matters for long missions.
        The race covered 42 km through the valley.
        Dr. Fleming discovered penicillin in 1928 during his research on bacteria.
    """.trimIndent()

    // ── 1. deterministic extraction ─────────────────────────────────────────
    val ex1 = LightExtractor.extract(bioDoc)
    val ex2 = LightExtractor.extract(bioDoc)
    check("determinism: entity names identical", ex1.entities.map { it.name }, ex2.entities.map { it.name })
    check("determinism: relation triples identical",
        ex1.relations.map { "${it.head}|${it.relation}|${it.tail}" },
        ex2.relations.map { "${it.head}|${it.relation}|${it.tail}" })

    // ── 2. entity discovery + hygiene ───────────────────────────────────────
    val lowerNames = ex1.entities.map { it.name.lowercase() }
    checkTrue("entities: photosynthesis found", "photosynthesis" in lowerNames, "got $lowerNames")
    checkTrue("entities: chlorophyll found", "chlorophyll" in lowerNames, "got $lowerNames")
    checkTrue("entities: at least 5 concepts", ex1.entities.size >= 5, "got ${ex1.entities.size}")
    checkTrue("entities: no blank names", ex1.entities.all { it.name.isNotBlank() })
    checkTrue("entities: no stopword names",
        ex1.entities.none { it.name.lowercase() in setOf("the", "and", "is", "of", "which") })
    checkTrue("entities: types from the catalogue",
        ex1.entities.all { it.type in setOf("concept", "term", "person", "place", "event", "method", "formula", "fact") },
        ex1.entities.map { "${it.name}:${it.type}" }.toString())
    // substring folding: "chloroplast" must not coexist with "chloroplasts"
    val hasBoth = listOf("chloroplast", "chloroplasts").map { c -> lowerNames.any { it.startsWith(c) } }
        .count { it } > 1
    checkTrue("entities: substring folded (no chloroplast + chloroplasts)", !hasBoth)

    // ── 3. descriptions + typing ────────────────────────────────────────────
    val photo = ex1.entities.firstOrNull { it.name.lowercase() == "photosynthesis" }
    checkTrue("desc: photosynthesis has a definitional sentence",
        photo != null && photo.desc.contains("process"), photo?.desc ?: "missing")
    val nasaDoc = LightExtractor.extract(
        "NASA launched a rocket in 1969. NASA uses new technology every day for missions."
    )
    val nasa = nasaDoc.entities.firstOrNull { it.name.uppercase() == "NASA" }
    check("typing: NASA is an acronym→term", nasa?.type, "term")
    val unitEntity = ex1.entities.firstOrNull { Regex("\\d\\s?km").containsMatchIn(it.name) }
    check("typing: '42 km' classified as fact", unitEntity?.type, "fact")
    val personDoc = LightExtractor.extract(
        "Dr. Fleming discovered penicillin in 1928. Fleming worked at a hospital in London."
    )
    val person = personDoc.entities.firstOrNull { it.name.lowercase() == "fleming" }
    checkTrue("typing: honorific → person", person?.type == "person", person?.toString() ?: "no fleming entity")
    val eventDoc = LightExtractor.extract(
        "The French Revolution began in 1789. The revolution causes major changes in France."
    )
    val event = eventDoc.entities.firstOrNull { it.name.lowercase() == "french revolution" }
    checkTrue("typing: revolution vocabulary → event", event?.type == "event", event?.toString() ?: "no french revolution")

    // ── 4. relations ────────────────────────────────────────────────────────
    checkTrue("relations: at least 2 edges", ex1.relations.size >= 2, "got ${ex1.relations.size}")
    val entityNames = ex1.entities.map { it.name.lowercase() }.toSet()
    checkTrue("relations: endpoints are extracted entities",
        ex1.relations.all { it.head.lowercase() in entityNames && it.tail.lowercase() in entityNames },
        ex1.relations.map { "${it.head}->${it.tail}" }.toString())
    checkTrue("relations: labels from the pattern table",
        ex1.relations.all { it.relation in setOf("is", "defined-as", "includes", "causes", "uses", "part-of", "depends-on", "affects", "has-example", "alias-of", "measured-in", "occurs-in", "co-occurs") },
        ex1.relations.map { it.relation }.toString())
    checkTrue("relations: no self-loops", ex1.relations.all { it.head.lowercase() != it.tail.lowercase() })

    // ── 5. robustness ───────────────────────────────────────────────────────
    check("blank text → EMPTY", LightExtractor.extract("   \n  ") == ExtractionJson.EMPTY ||
        LightExtractor.extract("   \n  ").entities.isEmpty(), true)
    val hindi = "प्रकाश संश्लेषण एक जैविक प्रक्रिया है। पौधे सूर्य के प्रकाश से ऊर्जा बनाते हैं। यह प्रक्रिया क्लोरोफिल में होती है।"
    val hindiEx = LightExtractor.extract(hindi)
    checkTrue("hindi text: no crash, sane output", hindiEx.entities.all { it.name.isNotBlank() })
    val cjk = "光合作用是植物将阳光转化为能量的过程。叶绿素吸收阳光并产生氧气。卡尔文循环使用能量合成葡萄糖。"
    val cjkEx = LightExtractor.extract(cjk)
    checkTrue("cjk text: extracts shingle entities", cjkEx.entities.isNotEmpty() && cjkEx.entities.all { it.name.isNotBlank() },
        cjkEx.entities.take(5).map { it.name }.toString())
    checkTrue("garbage punctuation: no crash", LightExtractor.extract("...!!!???").entities.isEmpty())

    // ── 6. cross-chunk merge (same fold as GraphRag.indexDocument) ──────────
    val chunks = Chunker.chunk(bioDoc + "\n\n" + bioDoc.repeated(2))
    checkTrue("chunker: multi-chunk fixture", chunks.size >= 2, "got ${chunks.size}")
    val perChunk = LightExtractor.extractBatch(chunks.map { it.text })
    check("extractBatch: one extraction per chunk", perChunk.size, chunks.size)
    // merge replay — mirrors GraphRag exactly: lower(name) → first wins, extras bump
    val merged = LinkedHashMap<String, Int>()
    var relCount = 0
    for (e in perChunk) {
        for (ent in e.entities) {
            val k = ent.name.lowercase()
            merged[k] = (merged[k] ?: 0) + 1
        }
        relCount += e.relations.size
    }
    checkTrue("merge: freq totals equal occurrence counts", merged.values.sum() == perChunk.sumOf { it.entities.size })

    // ── 7. communities + deterministic summaries ────────────────────────────
    val rows = merged.entries.take(14).mapIndexed { i, (name, _) ->
        GraphRows.EntityRow(id = i.toLong() + 1, name = name, type = "concept", desc = "", freq = 2, vec = null)
    }
    val relRows = perChunk.flatMap { ex ->
        ex.relations.mapNotNull { r ->
            val h = rows.firstOrNull { it.name.equals(r.head, true) } ?: return@mapNotNull null
            val t = rows.firstOrNull { it.name.equals(r.tail, true) } ?: return@mapNotNull null
            if (h.id == t.id) null else GraphRows.RelationRow(
                id = 0, headId = h.id, headName = h.name, tailId = t.id, tailName = t.name,
                rel = r.relation, desc = r.desc, weight = 1, page = 1
            )
        }
    }.distinctBy { "${it.headId}|${it.rel}|${it.tailId}" }
    checkTrue("graph rows: relations resolved", relRows.isNotEmpty(), "got ${relRows.size}")

    val comms = CommunityBuilder.detect(rows, relRows)
    checkTrue("communities: detected", comms.isNotEmpty())
    val comms2 = CommunityBuilder.detect(rows, relRows)
    check("communities: deterministic partition",
        comms.map { it.members.sorted() }, comms2.map { it.members.sorted() })

    val memberGroups = comms.map { c -> rows.filter { it.id in c.members } }
    val summaries = CommunityBuilder.summarizeAll(memberGroups, relRows)
    checkTrue("summaries: aligned count", summaries.size == minOf(comms.size, 8),
        "got ${summaries.size} for ${comms.size} communities")
    checkTrue("summaries: non-blank + template", summaries.all { it.isNotBlank() && it.startsWith("Theme:") },
        summaries.firstOrNull() ?: "")
    checkTrue("summaries: ≤ 260 chars", summaries.all { it.length <= 260 })
    checkTrue("summaries: name the members", summaries.all { s -> memberGroups[summaries.indexOf(s)]!!
        .any { s.contains(it.name) } })
    val summaries2 = CommunityBuilder.summarizeAll(memberGroups, relRows)
    check("summaries: deterministic", summaries, summaries2)

    // ── 8. performance guard: the whole graph build must be milliseconds ────
    val bigChunks = (1..48).map { i ->
        val filler = bioDoc.repeated(6)
        Chunker.Chunk(page = i / 4 + 1, ord = i, text = "Section $i. " + filler)
    }
    val bigTexts = bigChunks.map { it.text.take(1100) }
    val t0 = System.nanoTime()
    val bigEx = LightExtractor.extractBatch(bigTexts)
    val ms = (System.nanoTime() - t0) / 1_000_000
    checkTrue("performance: 48-chunk extraction < 1500 ms (got ${ms} ms)", ms < 1500)
    check("performance: 48 extractions returned", bigEx.size, 48)

    println("----")
    println("RESULT: $passed passed, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}

private fun String.repeated(n: Int): String = (1..n).joinToString(" ") { this }
