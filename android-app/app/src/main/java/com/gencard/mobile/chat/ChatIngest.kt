package com.gencard.mobile.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.gencard.mobile.Images
import com.gencard.mobile.ModelCatalog
import com.gencard.mobile.ModelStore
import com.gencard.mobile.OcrBlock
import com.gencard.mobile.OcrEngine
import com.gencard.mobile.Outputs
import com.gencard.mobile.PdfTools
import com.gencard.mobile.dkr.ContextBuilder
import com.gencard.mobile.dkr.Dkr
import com.gencard.mobile.dkr.DocMeta
import com.gencard.mobile.dkr.SemanticEnricher
import com.gencard.mobile.dkr.StructureAnalyzer
import com.gencard.mobile.joinBlocksAsText
import java.io.File

/**
 * Chat file ingestion — turns ANY picked file into parsed knowledge:
 *
 *   .txt/.md/.json/.csv/.html/.log  → direct text (no OCR)
 *   .docx                           → DocxReader paragraphs + embedded
 *                                     images (each image OCR'd + saved)
 *   .pdf                            → embedded text layer per page; pages
 *                                     without one go through the OCR chain
 *   images                          → OCR chain (Tesseract-auto first)
 *
 * The OCR chain comes from [OcrRouter] (PP-OCRv4 ⇄ Tesseract-auto ⇄ TrOCR,
 * quality escalation keeps the stronger pass) and every block records the
 * engine that produced it. The output also builds the DKR so GraphRAG can
 * index structure-aware chunks — the SAME evidence chain the Read/Cards tabs
 * use, reused here under one intelligence layer.
 */
object ChatIngest {

    data class ParsedDoc(
        val name: String,
        val kind: String,
        val text: String,                    // final text (with page/section markers)
        val blocks: List<OcrBlock>,          // evidence for DKR
        val pages: Int,                      // pages / paragraphs / parts count
        val imageFiles: List<String>,        // extracted + OCR'd embedded images (PNG paths)
        val enginesUsed: Set<String>,        // provenance set
        val chainLine: String,               // human-readable engine chain for the report
        val dkr: Dkr?
    )

    /** Availability of every OCR engine on this device. */
    fun availability(ctx: Context): OcrRouter.EngineAvail = OcrRouter.EngineAvail(
        ppocr = ModelCatalog.isComplete(ctx, ModelCatalog.PPOCR),
        trocr = ModelCatalog.isComplete(ctx, ModelCatalog.TROCR),
        tessPacks = ModelStore.downloadedCodes(ctx).size
    )

    /** The chat's file-kind classifier (drives the router). */
    fun kindOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "pdf" -> "pdf"
            "docx", "docm" -> "docx"
            "txt", "log" -> "txt"
            "md", "markdown" -> "md"
            "json" -> "json"
            "csv", "tsv" -> "csv"
            "html", "htm" -> "html"
            "png", "jpg", "jpeg", "gif", "bmp", "webp" -> "image"
            else -> "file"
        }
    }

    /**
     * Parse a picked file end-to-end. Never throws for OCR/model reasons
     * without an actionable message in the exception text. (suspend: PDF
     * page rasterisation hands each page to a suspend callback.)
     */
    suspend fun parse(
        ctx: Context,
        uri: Uri,
        rawName: String,
        onProgress: (String) -> Unit
    ): ParsedDoc {
        val kind = kindOf(rawName)
        val avail = availability(ctx)
        val safeName = rawName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]+"), "-").take(48)

        // ── 1. direct-text kinds ────────────────────────────────────────────
        if (OcrRouter.isDirectTextKind(kind)) {
            onProgress("reading text…")
            val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: throw IllegalStateException("Cannot open $rawName")
            val blocks = text.split('\n')
                .map { it.trim() }.filter { it.isNotEmpty() }
                .map { OcrBlock(1, it, null, null, null, null, -1f, OcrRouter.TEXT_LAYER) }
            val dkr = buildDkr(blocks, safeName, kind, 1)
            return ParsedDoc(
                name = rawName, kind = kind, text = text, blocks = blocks,
                pages = 1, imageFiles = emptyList(),
                enginesUsed = setOf(OcrRouter.TEXT_LAYER),
                chainLine = "direct text extraction (no OCR needed)",
                dkr = dkr
            )
        }

        // ── 2. DOCX — paragraphs + embedded media ──────────────────────────
        if (kind == "docx") {
            onProgress("opening Word document…")
            val content = ctx.contentResolver.openInputStream(uri)?.use { DocxReader.read(it) }
                ?: throw IllegalStateException("Cannot open $rawName")
            val sb = StringBuilder()
            val blocks = ArrayList<OcrBlock>()
            content.paragraphs.forEachIndexed { i, p ->
                sb.append(p).append("\n\n")
                blocks.add(OcrBlock(1, p, null, null, null, null, -1f, OcrRouter.TEXT_LAYER))
            }

            // embedded images: extract → OCR → save as PNG outputs
            val imageFiles = ArrayList<String>()
            val engineChain = OcrRouter.engineChain(isDocument = false, avail = avail)
            if (content.media.isNotEmpty() && engineChain.isEmpty()) {
                throw IllegalStateException(OcrRouter.nothingAvailableMessage(false, avail) +
                    " (the document also contains ${content.media.size} embedded image(s) that need OCR)")
            }
            content.media.forEachIndexed { idx, m ->
                onProgress("embedded image ${idx + 1}/${content.media.size} — reading…")
                val bmp = decodeBytes(m.bytes) ?: return@forEachIndexed
                try {
                    val (blocksForImg, enginesUsed) = ocrWithChain(ctx, bmp, engineChain, avail) { _, _ -> }
                    blocks.addAll(blocksForImg.map { it.copy(page = 1) })
                    val png = File(Outputs.outputsDir(ctx), Outputs.uniqueName("docx-${safeName}-img${idx + 1}", "png"))
                    png.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
                    Outputs.publishToDownloads(ctx, png, "image/png")
                    imageFiles.add(png.absolutePath)
                    val joined = joinBlocksAsText(blocksForImg)
                    if (joined.isNotBlank()) sb.append("[image ${idx + 1}: ${m.name}]\n").append(joined).append("\n\n")
                } finally {
                    bmp.recycle()
                }
            }
            val usedEngines = mutableSetOf(OcrRouter.TEXT_LAYER)
            blocks.forEach {
                when {
                    it.engine == OcrRouter.PPOCR -> usedEngines.add(OcrRouter.PPOCR)
                    it.engine.startsWith(OcrRouter.TROCR) -> usedEngines.add(OcrRouter.TROCR)
                    it.engine.startsWith(OcrRouter.TESS) -> usedEngines.add("tess-auto")
                }
            }
            val text = sb.toString().trim()
            val dkr = buildDkr(blocks, safeName, "docx", 1)
            // embedded-image OCR loaded engines — unload them from RAM now
            if (content.media.isNotEmpty()) OcrEngine.release("chat docx parse done")
            return ParsedDoc(
                name = rawName, kind = "docx", text = text, blocks = blocks,
                pages = content.paragraphs.size, imageFiles = imageFiles,
                enginesUsed = usedEngines,
                chainLine = if (content.media.isEmpty()) "text from Word XML (no OCR needed)"
                else OcrRouter.describeChain(engineChain, usedEngines),
                dkr = dkr
            )
        }

        // ── 3. PDF — text layer first, OCR chain for naked pages ───────────
        if (kind == "pdf") {
            onProgress("opening PDF…")
            val embedded = PdfTools.extractEmbeddedText(ctx, uri)
            val engineChain = OcrRouter.engineChain(isDocument = true, avail = avail)
            // fail BEFORE rasterising when no OCR model exists (also avoids
            // leaking the first naked page's bitmap)
            val nakedPages = embedded.count { it.trim().length < 40 }
            if (nakedPages > 0 && engineChain.isEmpty()) {
                throw IllegalStateException(
                    "$nakedPages page(s) have no text layer and no OCR model is on the device. " +
                        OcrRouter.nothingAvailableMessage(true, avail)
                )
            }
            val usedEngines = LinkedHashSet<String>()
            val blocks = ArrayList<OcrBlock>()
            val sb = StringBuilder()
            var pageNo = 0
            var ocrPages = 0
            var lastChainForReport = ""

            try {
                PdfTools.renderPages(ctx, uri, 1240) { index, bmp ->
                    pageNo = index + 1
                    val layer = embedded.getOrNull(index)?.trim().orEmpty()
                    sb.append("----- Page ${index + 1} -----\n")
                    if (layer.length >= 40) {
                        layer.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                            blocks.add(OcrBlock(index + 1, it, null, null, null, null, -1f, OcrRouter.TEXT_LAYER))
                        }
                        sb.append(layer)
                        usedEngines.add(OcrRouter.TEXT_LAYER)
                    } else {
                        if (engineChain.isEmpty()) throw IllegalStateException(
                            OcrRouter.nothingAvailableMessage(true, avail)
                        )
                        onProgress("page ${index + 1} — OCR…")
                        val (pageBlocks, enginesUsed) = ocrWithChain(ctx, bmp, engineChain, avail) { _, _ -> }
                        blocks.addAll(pageBlocks.map { it.copy(page = index + 1) })
                        usedEngines.addAll(enginesUsed)
                        ocrPages++
                        lastChainForReport = OcrRouter.describeChain(engineChain, enginesUsed)
                        sb.append(joinBlocksAsText(pageBlocks).ifBlank { "[no text found]" })
                    }
                    sb.append("\n\n")
                    bmp.recycle()
                }
            } finally {
                OcrEngine.release("chat pdf parse done")
            }

            val text = sb.toString().trim()
            val dkr = if (blocks.isEmpty()) null else buildDkr(blocks, safeName, "pdf", pageNo)
            val chainLine = if (ocrPages == 0) "embedded text layer (no OCR needed)"
            else "$ocrPages page(s) OCR'd — $lastChainForReport"
            return ParsedDoc(
                name = rawName, kind = "pdf", text = text, blocks = blocks,
                pages = pageNo, imageFiles = emptyList(),
                enginesUsed = usedEngines, chainLine = chainLine, dkr = dkr
            )
        }

        // ── 4. loose image — OCR chain, Tesseract-auto first ───────────────
        onProgress("reading image…")
        val engineChain = OcrRouter.engineChain(isDocument = false, avail = avail)
        if (engineChain.isEmpty()) throw IllegalStateException(
            OcrRouter.nothingAvailableMessage(false, avail)
        )
        val bmp = Images.loadScaled(ctx, uri, 2400)
        try {
            val (blocks, enginesUsed) = ocrWithChain(ctx, bmp, engineChain, avail) { _, _ -> }
            val dkr = buildDkr(blocks, safeName, "image", 1)
            return ParsedDoc(
                name = rawName, kind = "image", text = joinBlocksAsText(blocks),
                blocks = blocks, pages = 1, imageFiles = emptyList(),
                enginesUsed = enginesUsed,
                chainLine = OcrRouter.describeChain(engineChain, enginesUsed),
                dkr = dkr
            )
        } finally {
            bmp.recycle()
            OcrEngine.release("chat image parse done")
        }
    }

    // ── engine chain execution with quality escalation ──────────────────────

    /**
     * Run the chain in order; escalate while the result looks weak; keep the
     * BEST pass's blocks. Returns the winning blocks + the engines actually
     * attempted (provenance — the winner is their strongest member).
     */
    private fun ocrWithChain(
        ctx: Context,
        bmp: Bitmap,
        chain: List<String>,
        avail: OcrRouter.EngineAvail,
        onPageProgress: (Int, Int) -> Unit
    ): Pair<List<OcrBlock>, Set<String>> {
        val attempted = LinkedHashSet<String>()
        var bestBlocks: List<OcrBlock> = emptyList()
        var bestStats = OcrRouter.EngineStats(0, -1f, 0)

        for (engine in chain) {
            attempted.add(engine)
            val blocks = try {
                runEngine(ctx, bmp, engine, avail)
            } catch (t: Throwable) {
                emptyList<OcrBlock>()
            }
            val text = joinBlocksAsText(blocks)
            val confs = blocks.map { it.confidence }.filter { it in 0f..1f }
            val stats = OcrRouter.EngineStats(
                chars = text.length,
                meanConf = if (confs.isEmpty()) -1f else confs.average().toFloat(),
                blocks = blocks.size
            )
            if (OcrRouter.pickBest("a", bestStats, "b", stats) == "b") {
                bestBlocks = blocks; bestStats = stats
            }
            if (!OcrRouter.shouldEscalate(stats)) break
            // escalate to the next engine in the chain
        }
        // tag winning blocks with the engine that produced them (already set)
        return bestBlocks to attempted
    }

    /** One engine pass (loads the model from local storage, blocks recorded). */
    private fun runEngine(ctx: Context, bmp: Bitmap, engine: String, avail: OcrRouter.EngineAvail): List<OcrBlock> =
        when (engine) {
            OcrRouter.PPOCR -> {
                requireComplete(ctx, ModelCatalog.PPOCR, "PP-OCRv4 (~16 MB)")
                com.gencard.mobile.PaddleOcrEngine.recognizeBlocks(ctx, bmp)
            }
            OcrRouter.TESS -> {
                if (!avail.tess) throw IllegalStateException("no Tesseract pack downloaded")
                OcrEngine.recognizeBlocks(ctx, bmp, 0, OcrEngine.Engine.TESS, OcrEngine.AUTO_TAG)
            }
            OcrRouter.TROCR -> {
                requireComplete(ctx, ModelCatalog.TROCR, "TrOCR handwriting (~340 MB)")
                com.gencard.mobile.TrocrEngine.recognizeBlocks(ctx, bmp)
            }
            else -> emptyList()
        }

    private fun requireComplete(ctx: Context, b: ModelCatalog.Bundle, what: String) {
        if (!ModelCatalog.isComplete(ctx, b)) {
            throw IllegalStateException("$what is not downloaded yet — get it in the Models tab.")
        }
    }

    // ── DKR ─────────────────────────────────────────────────────────────────

    private fun decodeBytes(bytes: ByteArray): Bitmap? {
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        return if (bmp != null && bmp.config == Bitmap.Config.HARDWARE) {
            bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp
        } else bmp
    }

    /** Same structure reconstruction as the Read/Cards pipelines. */
    fun buildDkr(blocks: List<OcrBlock>, name: String, kind: String, pages: Int): Dkr? {
        if (blocks.isEmpty()) return null
        return try {
            val analysis = StructureAnalyzer.analyze(blocks)
            val elements = ContextBuilder.withLocalContext(analysis.elements)
            val docCtx = ContextBuilder.documentContext(elements, maxOf(pages, analysis.pages.size))
            val meta = DocMeta(
                name = name,
                sourceKind = kind,
                createdAtMs = System.currentTimeMillis(),
                pageCount = maxOf(pages, analysis.pages.size),
                engines = blocks.map { it.engine }.distinct()
            )
            Dkr(
                schemaVersion = 1,
                document = meta,
                visual = analysis.pages,
                documentContext = docCtx,
                elements = elements,
                relationships = SemanticEnricher.heuristicRelations(elements),
                outline = analysis.outline
            )
        } catch (_: Throwable) {
            null
        }
    }
}
