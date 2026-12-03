package com.gencard.mobile.dkr

import com.gencard.mobile.OcrBlock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * DOCUMENT STRUCTURE RECONSTRUCTION — turns recognized blocks (text + bbox)
 * into the knowledge layer of the DKR, using only deterministic, traceable
 * rules. No model calls here: everything this class decides can be pointed
 * at the geometric/lexical evidence that caused the decision.
 *
 * Pipeline (each stage independent so a layer can be improved alone):
 *   1. reading order      — row grouping + conservative column detection
 *   2. line classification — heading / caption / list / equation / footnote
 *   3. grouping            — lines → paragraphs, lists, tables (FORM dimension)
 *   4. figure regions      — large whitespace bands = visual-evidence areas
 *   5. hierarchy           — heading stack → section paths (CONTEXT dimension)
 *   6. cross-page merge    — paragraphs that continue on the next page
 *
 * Honesty rules: pages whose lines lack geometry (PDF text layer) are
 * classified lexically only; two-column layouts with crossing lines stay
 * single-column; a figure band is recorded as a REGION, never interpreted.
 */
object StructureAnalyzer {

    data class Analysis(
        val elements: List<KElement>,
        val pages: List<PageVisual>,
        val outline: List<OutlineEntry>
    )

    private data class Line(
        val page: Int,
        val text: String,
        val bbox: BBox?,
        val confidence: Float,
        val engine: String,
        val srcIndex: Int,      // index into the page's original OcrBlock list
        val column: Int,
        val kind: LineKind,
        val headingLevel: Int? = null
    )

    private enum class LineKind { TEXT, HEADING, CAPTION, LIST_ITEM, EQUATION, FOOTNOTE }

    private data class Band(val page: Int, val bbox: BBox, val afterLineIdx: Int)

    private val CAPTION_RX =
        Regex("^(figure|fig\\.?|table|diagram|chart|illustration|图|图表)\\s*#?\\s*[\\w\\d]", RegexOption.IGNORE_CASE)
    private val LIST_RX = Regex("^([•\\-–*▪◦○·]|\\(?[0-9ivxIVX]{1,4}[.)]|[a-zA-Z][.)])\\s+")
    private val CHAPTER_RX = Regex("(?i)(chapter\\s*\\d+|第\\s*\\d+\\s*章|section\\s*\\d+(\\.\\d+)?)")
    private val SENTENCE_END = setOf('.', '!', '?', '।', ':', '"', ')', ']', '»')

    fun analyze(blocks: List<OcrBlock>): Analysis {
        if (blocks.none { it.text.isNotBlank() }) {
            return Analysis(emptyList(), emptyList(), emptyList())
        }
        val perPage = blocks.groupBy { it.page }.toSortedMap(compareBy { it })

        // ── 1. per page: ordered, classified lines ───────────────────────
        val pageLines = LinkedHashMap<Int, List<Line>>()
        for ((page, blks) in perPage) {
            pageLines[page] = processPage(page, blks)
        }

        // ── 2..4. group into elements (+ figure bands) ───────────────────
        val elements = groupElements(pageLines)

        // ── 5. hierarchy ─────────────────────────────────────────────────
        val sectioned = assignSections(elements)
        val outline = sectioned
            .filter { it.type == "heading" && it.level != null }
            .map { OutlineEntry(it.id, it.content.take(120), it.level!!, it.page) }

        // ── 6. cross-page continuation ───────────────────────────────────
        val merged = mergeCrossPage(sectioned)

        // ── visual layer: original blocks, reading order preserved ───────
        val pagesVisual = perPage.entries.map { (page, blks) ->
            val lines = pageLines[page] ?: emptyList()
            val ordBySrc = HashMap<Int, Int>()
            lines.forEachIndexed { i, l ->
                val existing = ordBySrc[l.srcIndex]
                if (existing == null || i < existing) ordBySrc[l.srcIndex] = i
            }
            PageVisual(
                page = page,
                blocks = blks.mapIndexed { idx, b ->
                    VisualBlock(
                        id = "b$page-$idx",
                        text = b.text,
                        bbox = if (b.hasBbox) BBox(b.xmin!!, b.ymin!!, b.xmax!!, b.ymax!!) else null,
                        readingOrder = ordBySrc[idx] ?: blks.size + idx,
                        confidence = b.confidence,
                        engine = b.engine
                    )
                }
            )
        }

        return Analysis(elements = merged, pages = pagesVisual, outline = outline)
    }

    // ── page processing ───────────────────────────────────────────────────

    private fun processPage(page: Int, blks: List<OcrBlock>): List<Line> {
        val withBbox = blks.filter { it.hasBbox && it.text.isNotBlank() }
        val geometric = withBbox.size >= 3 && withBbox.size >= blks.size * 0.7f

        if (geometric) {
            val lines = withBbox.mapIndexed { idx, b ->
                Line(
                    page = page, text = b.text.trim(),
                    bbox = BBox(b.xmin!!, b.ymin!!, b.xmax!!, b.ymax!!),
                    confidence = b.confidence, engine = b.engine,
                    srcIndex = idx, column = 0, kind = LineKind.TEXT
                )
            }
            val (left, right) = splitColumns(lines)
            val ordered = if (right.isNotEmpty()) {
                orderRows(left, 0) + orderRows(right, 1)
            } else {
                orderRows(left, 0)
            }
            return ordered.map { classifyFull(it) }
        }

        // text-layer / text-file path: split into lines, lexical order kept
        val out = mutableListOf<Line>()
        for ((idx, b) in blks.withIndex()) {
            for (raw in b.text.split('\n')) {
                val t = raw.trim()
                if (t.isEmpty()) continue
                out.add(
                    Line(
                        page = page, text = t, bbox = null,
                        confidence = b.confidence, engine = b.engine,
                        srcIndex = idx, column = 0, kind = LineKind.TEXT
                    )
                )
            }
        }
        return out.map { classifyFull(it) }
    }

    private fun orderRows(lines: List<Line>, column: Int): List<Line> {
        val sorted = lines.sortedBy { it.bbox?.ymin ?: Float.MAX_VALUE }
        val rows = mutableListOf<MutableList<Line>>()
        for (l in sorted) {
            val row = rows.lastOrNull { r ->
                val last = r.last()
                val b1 = last.bbox ?: return@lastOrNull false
                val b2 = l.bbox ?: return@lastOrNull false
                val overlap = min(b1.ymax, b2.ymax) - max(b1.ymin, b2.ymin)
                overlap > 0.4f * min(b1.height, b2.height)
            }
            if (row != null) row.add(l) else rows.add(mutableListOf(l))
        }
        return rows.flatMap { r -> r.sortedBy { it.bbox?.xmin ?: Float.MAX_VALUE } }
            .map { it.copy(column = column) }
    }

    /**
     * Conservative 2-column detection: requires a gutter that NO line crosses
     * and ≥ 3 lines on each side. Any crossing line (full-width heading,
     * banner) keeps the page single-column — we do not guess.
     */
    private fun splitColumns(lines: List<Line>): Pair<List<Line>, List<Line>> {
        if (lines.size < 8) return lines to emptyList()
        val minX = lines.minOf { it.bbox!!.xmin }
        val maxX = lines.maxOf { it.bbox!!.xmax }
        val w = maxX - minX
        if (w <= 0) return lines to emptyList()

        var t = 0.30f
        while (t < 0.70f) {
            val gx0 = minX + w * t
            val gx1 = gx0 + w * 0.045f
            val left = lines.filter { it.bbox!!.xmax <= gx0 }
            val right = lines.filter { it.bbox!!.xmin >= gx1 }
            val crossing = lines.count { it.bbox!!.xmin < gx0 && it.bbox!!.xmax > gx1 }
            if (left.size >= 3 && right.size >= 3 && crossing == 0 &&
                left.size + right.size == lines.size
            ) {
                return left to right
            }
            t += 0.04f
        }
        return lines to emptyList()
    }

    // ── line classification (FORM dimension) ──────────────────────────────

    private fun classifyFull(l: Line, medianH: Float = 0f, pageBottom: Float = 0f, pageTop: Float = 0f): Line {
        val t = l.text
        val h = l.bbox?.height ?: 0f

        // captions: "Figure 4.2 —", "Table 2.", "图 3-1 …"
        if (CAPTION_RX.containsMatchIn(t) && t.length <= 160) {
            return l.copy(kind = LineKind.CAPTION)
        }
        // list items
        if (LIST_RX.containsMatchIn(t) && t.length <= 300) {
            return l.copy(kind = LineKind.LIST_ITEM)
        }
        // equations
        if (isEquation(t)) return l.copy(kind = LineKind.EQUATION)

        // footnotes: small text in the bottom band of the page
        if (l.bbox != null && medianH > 0f && h < 0.85f * medianH &&
            l.bbox.ymin > pageBottom - 0.16f * (pageBottom - pageTop) &&
            Regex("^[0*†‡①-⑳]").containsMatchIn(t)
        ) {
            return l.copy(kind = LineKind.FOOTNOTE)
        }

        // headings (geometry first; lexical fallback for text-layer pages)
        if (l.bbox != null && medianH > 0f && h >= 1.30f * medianH &&
            t.length <= 120 && !t.endsWith(".")
        ) {
            val level = if (h >= 1.7f * medianH) 1 else 2
            return l.copy(kind = LineKind.HEADING, headingLevel = level)
        }
        if (l.bbox == null && t.length <= 120 && !t.endsWith(".") &&
            (CHAPTER_RX.containsMatchIn(t) || Regex("^(第\\s*[\\d一二三四五六七八九十]+\\s*[章篇节])").containsMatchIn(t))
        ) {
            return l.copy(kind = LineKind.HEADING, headingLevel = 2)
        }
        // "Biology · Chapter 4 · Section 4.2" style subtitle
        if (t.length <= 90 && CHAPTER_RX.containsMatchIn(t) && " · " in t) {
            return l.copy(kind = LineKind.HEADING, headingLevel = 3)
        }
        // all-caps short line
        val letters = t.filter { it.isLetter() }
        if (letters.length in 6..60 && letters.all { !it.isLowerCase() } &&
            t.split(Regex("\\s+")).size >= 2 && !t.endsWith(".")
        ) {
            return l.copy(kind = LineKind.HEADING, headingLevel = 3)
        }
        return l
    }

    private fun isEquation(t: String): Boolean {
        if (t.length > 160) return false
        val symbols = t.count { it in "=+−×÷*/^∑∫√±≤≥≈→~" }
        val letters = t.count { it.isLetter() }
        val digits = t.count { it.isDigit() }
        return ("=" in t && symbols >= 2 && letters <= t.length * 0.55f) ||
            (symbols >= 3 && letters < digits)
    }

    // ── grouping into elements ────────────────────────────────────────────

    private fun groupElements(pageLines: LinkedHashMap<Int, List<Line>>): List<KElement> {
        val elements = mutableListOf<KElement>()
        var ord = 0

        for ((page, lines0) in pageLines) {
            val lines = mutableListOf<Line>()
            lines.addAll(lines0)

            val bbed = lines.mapNotNull { it.bbox }
            val medianH = if (bbed.size >= 4) bbed.map { it.height }.sorted()[bbed.size / 2] else 0f
            val pageTop = bbed.minOfOrNull { it.ymin } ?: 0f
            val pageBottom = bbed.maxOfOrNull { it.ymax } ?: 0f
            val singleColumn = lines.all { it.column == 0 }

            // re-classify with geometry statistics now available
            for (i in lines.indices) lines[i] = classifyFull(lines[i], medianH, pageBottom, pageTop)

            // figure bands (single-column pages only — honest detection)
            val bands = mutableListOf<Band>()
            if (singleColumn && bbed.size >= 3 && bbed.size == lines.size) {
                val pageH = pageBottom - pageTop
                val minX = bbed.minOf { it.xmin }
                val maxX = bbed.maxOf { it.xmax }
                var prev = pageTop
                var idx = 0
                for ((i, l) in lines.withIndex()) {
                    val b = l.bbox!!
                    if (b.ymin - prev >= max(2.8f * medianH, 0.09f * pageH) &&
                        b.ymin - prev <= 0.75f * pageH
                    ) {
                        bands.add(
                            Band(
                                page,
                                BBox(minX, prev + medianH * 0.4f, maxX, b.ymin - medianH * 0.4f),
                                afterLineIdx = i - 1
                            )
                        )
                    }
                    prev = max(prev, b.ymax)
                    idx = i
                }
            }

            var i = 0
            var bandCursor = 0
            while (i <= lines.size) {
                // emit figure bands whose position we've passed
                if (bandCursor < bands.size && i > bands[bandCursor].afterLineIdx) {
                    val band = bands[bandCursor]
                    elements.add(
                        KElement(
                            id = "e${ord + 1}", type = "figure", role = "visual",
                            content = "", page = page, bbox = band.bbox, level = null,
                            sectionPath = emptyList(), readingOrder = ord++,
                            localContext = "", blockIds = emptyList(),
                            confidence = 0.3f, provenance = Provenance.HEURISTIC
                        )
                    )
                    bandCursor++
                    continue
                }
                if (i >= lines.size) break

                val l = lines[i]
                when (l.kind) {
                    LineKind.HEADING -> {
                        elements.add(
                            KElement(
                                id = "e${ord + 1}", type = "heading", role = "unknown",
                                content = l.text, page = page, bbox = l.bbox,
                                level = l.headingLevel, sectionPath = emptyList(),
                                readingOrder = ord++, localContext = "",
                                blockIds = listOf(lineBlockId(l)),
                                confidence = confOf(l), provenance = Provenance.HEURISTIC
                            )
                        )
                        i++
                    }
                    LineKind.CAPTION -> {
                        elements.add(
                            KElement(
                                id = "e${ord + 1}", type = "caption", role = "visual",
                                content = l.text, page = page, bbox = l.bbox,
                                level = null, sectionPath = emptyList(),
                                readingOrder = ord++, localContext = "",
                                blockIds = listOf(lineBlockId(l)),
                                confidence = confOf(l), provenance = Provenance.EXTRACTED
                            )
                        )
                        i++
                    }
                    LineKind.FOOTNOTE -> {
                        elements.add(
                            KElement(
                                id = "e${ord + 1}", type = "footnote", role = "evidence",
                                content = l.text, page = page, bbox = l.bbox,
                                level = null, sectionPath = emptyList(),
                                readingOrder = ord++, localContext = "",
                                blockIds = listOf(lineBlockId(l)),
                                confidence = confOf(l), provenance = Provenance.HEURISTIC
                            )
                        )
                        i++
                    }
                    LineKind.EQUATION -> {
                        elements.add(
                            KElement(
                                id = "e${ord + 1}", type = "equation", role = "math_relation",
                                content = l.text, page = page, bbox = l.bbox,
                                level = null, sectionPath = emptyList(),
                                readingOrder = ord++, localContext = "",
                                blockIds = listOf(lineBlockId(l)),
                                confidence = confOf(l), provenance = Provenance.HEURISTIC
                            )
                        )
                        i++
                    }
                    LineKind.LIST_ITEM -> {
                        val group = mutableListOf(l)
                        var j = i + 1
                        while (j < lines.size && lines[j].kind == LineKind.LIST_ITEM &&
                            lines[j].column == l.column
                        ) {
                            group.add(lines[j]); j++
                        }
                        elements.add(
                            KElement(
                                id = "e${ord + 1}", type = "list", role = "enumeration",
                                content = group.joinToString("\n") { it.text },
                                page = page, bbox = union(group.map { it.bbox }),
                                level = null, sectionPath = emptyList(),
                                readingOrder = ord++, localContext = "",
                                blockIds = group.map { lineBlockId(it) },
                                confidence = 0.7f, provenance = Provenance.HEURISTIC
                            )
                        )
                        i = j
                    }
                    LineKind.TEXT -> {
                        // table run first
                        val table = tryTable(lines, i, l.column)
                        if (table != null) {
                            elements.add(
                                KElement(
                                    id = "e${ord + 1}", type = "table", role = "structured_data",
                                    content = table.second.joinToString("\n") { it.text.trim() },
                                    page = page, bbox = union(table.second.map { it.bbox }),
                                    level = null, sectionPath = emptyList(),
                                    readingOrder = ord++, localContext = "",
                                    blockIds = table.second.map { lineBlockId(it) },
                                    confidence = 0.4f, provenance = Provenance.HEURISTIC
                                )
                            )
                            i = table.first
                            continue
                        }
                        // paragraph
                        val group = mutableListOf(l)
                        var j = i + 1
                        while (j < lines.size && lines[j].kind == LineKind.TEXT &&
                            lines[j].column == l.column &&
                            canMerge(group.last(), lines[j])
                        ) {
                            group.add(lines[j]); j++
                        }
                        val confs = group.map { it.confidence }.filter { it in 0f..1f }
                        elements.add(
                            KElement(
                                id = "e${ord + 1}", type = "paragraph", role = "unknown",
                                content = group.joinToString(" ") { it.text.trim() },
                                page = page, bbox = union(group.map { it.bbox }),
                                level = null, sectionPath = emptyList(),
                                readingOrder = ord++, localContext = "",
                                blockIds = group.map { lineBlockId(it) },
                                confidence = if (confs.isEmpty()) -1f else confs.average().toFloat(),
                                provenance = Provenance.HEURISTIC
                            )
                        )
                        i = j
                    }
                }
            }
        }

        val renumbered = elements.mapIndexed { idx, e -> e.copy(id = "e${idx + 1}", readingOrder = idx) }
        return renumbered
    }

    private fun lineBlockId(l: Line) = "b${l.page}-${l.srcIndex}"

    private fun canMerge(prev: Line, next: Line): Boolean {
        val b1 = prev.bbox
        val b2 = next.bbox
        if (b1 != null && b2 != null) {
            val gap = b2.ymin - b1.ymax
            val h = max(b1.height, b2.height)
            if (gap > 1.4f * h) return false
            if (abs(b2.xmin - b1.xmin) > 0.22f * max(b1.width, b2.width)) return false
            return true
        }
        val last = prev.text.trim().lastOrNull() ?: return false
        if (last in SENTENCE_END) return false
        if (prev.text.trimEnd().endsWith('-')) return true
        val first = next.text.firstOrNull() ?: return false
        return first.isLowerCase() || !first.isLetter()
    }

    private fun tryTable(lines: List<Line>, start: Int, column: Int): Pair<Int, List<Line>>? {
        var end = start
        while (end < lines.size && lines[end].kind == LineKind.TEXT &&
            lines[end].column == column && hasColumnGaps(lines[end].text)
        ) {
            end++
        }
        return if (end - start >= 3) end to lines.subList(start, end) else null
    }

    private fun hasColumnGaps(t: String): Boolean =
        Regex("\\S(\\s{2,})\\S").findAll(t).count() >= 2

    private fun union(bbs: List<BBox?>): BBox? {
        val bb = bbs.filterNotNull()
        if (bb.isEmpty()) return null
        return BBox(
            bb.minOf { it.xmin }, bb.minOf { it.ymin },
            bb.maxOf { it.xmax }, bb.maxOf { it.ymax }
        )
    }

    private fun confOf(l: Line): Float =
        if (l.confidence in 0f..1f) l.confidence else -1f

    // ── hierarchy (CONTEXT dimension) ─────────────────────────────────────

    private fun assignSections(elements: List<KElement>): List<KElement> {
        val stack = mutableListOf<KElement>()
        return elements.map { e ->
            if (e.type == "heading" && e.level != null) {
                while (stack.isNotEmpty() && (stack.last().level ?: 1) >= e.level) {
                    stack.removeAt(stack.size - 1)
                }
                stack.add(e)
                e.copy(sectionPath = listOf(e.content))
            } else {
                e.copy(sectionPath = stack.map { it.content })
            }
        }
    }

    private fun mergeCrossPage(elements: List<KElement>): List<KElement> {
        val out = mutableListOf<KElement>()
        for (e in elements) {
            val prev = out.lastOrNull()
            if (prev != null && prev.type == "paragraph" && e.type == "paragraph" &&
                prev.sectionPath == e.sectionPath &&
                prev.content.trim().lastOrNull() !in SENTENCE_END &&
                e.content.firstOrNull()?.isLowerCase() == true
            ) {
                out[out.size - 1] = prev.copy(
                    content = prev.content.trimEnd() + " " + e.content.trim(),
                    blockIds = prev.blockIds + e.blockIds,
                    provenance = Provenance.EXTRACTED
                )
            } else {
                out.add(e)
            }
        }
        return out
    }
}
