package com.gencard.mobile.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.gencard.mobile.CardSanitizer
import com.gencard.mobile.HistoryStore
import com.gencard.mobile.HtmlRenderer
import com.gencard.mobile.LlmEngine
import com.gencard.mobile.ModelCatalog
import com.gencard.mobile.Notifications
import com.gencard.mobile.OcrBlock
import com.gencard.mobile.joinBlocksAsText
import com.gencard.mobile.Outputs
import com.gencard.mobile.PdfTools
import com.gencard.mobile.PdfWriter
import com.gencard.mobile.Query
import com.gencard.mobile.dkr.ContextBuilder
import com.gencard.mobile.dkr.Dkr
import com.gencard.mobile.dkr.DkrStore
import com.gencard.mobile.dkr.DocMeta
import com.gencard.mobile.dkr.SemanticEnricher
import com.gencard.mobile.dkr.StructureAnalyzer
import com.gencard.mobile.graphrag.Embedder
import com.gencard.mobile.graphrag.GraphRag
import com.gencard.mobile.graphrag.GraphStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Study-cards job — the GraphRAG ⇄ SLM pipeline, 100% on-device:
 *
 *   1. document text (PDF text layer → or PP-OCRv4 OCR → or a picked .txt)
 *   2. GraphRag.indexDocument: chunk → MiniLM embed → DETERMINISTIC
 *      entity/relation extraction (no SLM — the index builds in seconds) →
 *      knowledge graph (SQLite) → communities + summaries
 *   3. per card: ONE embedder load, then GraphRag.retrieveWithVector(topic)
 *      → pack ≤1.9k chars of cited context → Qwen2.5-1.5B writes one
 *      web-compatible card as JSON
 *   4. outputs: cards .json (GenCard web-compatible), a printable HTML study
 *      sheet rendered to PNG, and a PDF
 */
class CardsJobWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val n = Notifications.buildProgress(
            applicationContext, Notifications.CH_JOBS,
            "Generating study cards", "Preparing…"
        )
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(Notifications.ID_CARDS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(Notifications.ID_CARDS, n)
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val uriStr = inputData.getString(KEY_URI) ?: return Result.failure()
        val topic = inputData.getString(KEY_TOPIC) ?: ""
        val nCards = inputData.getInt(KEY_COUNT, 6).coerceIn(1, 12)

        return try {
            setForeground(getForegroundInfo())
            val uri = Uri.parse(uriStr)
            val rawName = Query.nameOf(ctx, uri) ?: "document"
            val name = rawName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]+"), "-").take(40)

            // ── 1. get the document text ────────────────────────────────────
            Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                "Generating study cards", "Reading document…")
            val (text, dkr0) = withContext(Dispatchers.IO) { readDocument(ctx, uri, rawName) }
            if (text.isBlank()) throw IllegalStateException("No readable text found in this document.")

            // Refine the DKR with the local SLM when it is downloaded. This runs
            // BEFORE indexing so the SLM loads once for enrich + extraction.
            var dkr = dkr0
            if (dkr != null && ModelCatalog.isComplete(ctx, ModelCatalog.LLM)) {
                try {
                    dkr = SemanticEnricher.enrichWithLlm(ctx, dkr, maxCalls = 6) { stage ->
                        Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                            "Generating study cards", stage)
                    }
                    DkrStore.save(ctx, rawName, dkr)
                } catch (_: Throwable) {
                    // enrichment is optional — heuristic relations remain, nothing breaks
                }
            }

            // With a DKR present, chunks are RECONSTRUCTED ELEMENTS carrying
            // their section heading chain (structure-aware indexing).
            val docId = GraphRag.indexDocument(ctx, name, text, dkr = dkr) { stage, done, total ->
                val msg = if (total > 1) "$stage — $done/$total" else stage
                Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                    "Generating study cards", msg)
            }

            // ── 3. generate cards with the SLM over retrieved context ──────
            // ONE embedder load amortised over every card topic (the old path
            // paid one ONNX session load + query embedding lifecycle per card).
            val cards = mutableListOf<CardSanitizer.Card>()
            val triedTopics = seededTopics(topic, text, dkr, nCards)
            Embedder.ensure(ctx)
            val store = GraphStore(ctx)
            try {
                for (i in 0 until nCards) {
                    Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                        "Generating study cards", "card ${i + 1}/$nCards — retrieving + writing…")
                    val t = triedTopics[i % triedTopics.size]
                    val packed = GraphRag.retrieveWithVector(store, docId, Embedder.embedOne(t))
                    val card = generateCard(t, packed.context, i)
                    if (card != null && cards.none { it.title.equals(card.title, true) }) {
                        cards.add(card)
                    }
                }
            } finally {
                Embedder.release("cards retrieval done")
            }
            if (cards.isEmpty()) throw IllegalStateException(
                "The SLM could not produce usable cards — try a more specific topic."
            )

            // ── 4. outputs ──────────────────────────────────────────────────
            val outputs = mutableListOf<String>()
            withContext(Dispatchers.IO) {
                val json = JSONObject()
                    .put("source", rawName)
                    .put("topic", topic.ifBlank { "whole document" })
                    .put("cards", JSONArray().apply { cards.forEach { put(it.toJson()) } })
                val jf = File(Outputs.outputsDir(ctx), Outputs.uniqueName("cards-$name", "json"))
                jf.writeText(json.toString(2))
                Outputs.publishToDownloads(ctx, jf, "application/json")
                outputs.add(jf.absolutePath)

                val html = studySheetHtml(cards, rawName)
                val png = File(Outputs.outputsDir(ctx), Outputs.uniqueName("cards-$name", "png"))
                val bmp = HtmlRenderer.render(ctx, html, 1080)
                try {
                    png.outputStream().use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
                    Outputs.publishToDownloads(ctx, png, "image/png")
                    outputs.add(png.absolutePath)
                } finally {
                    bmp.recycle()
                }

                val pdf = File(Outputs.outputsDir(ctx), Outputs.uniqueName("cards-$name", "pdf"))
                PdfWriter.bitmapsToPdfA4(listOf(HtmlRenderer.render(ctx, html, 1240)), pdf)
                Outputs.publishToDownloads(ctx, pdf, "application/pdf")
                outputs.add(pdf.absolutePath)
            }

            HistoryStore.add(
                ctx, "cards", "Cards: $name",
                "${cards.size} card(s) • GraphRAG index + Qwen2.5-1.5B, fully on-device",
                outputs
            )
            Notifications.done(
                ctx, Notifications.ID_CARDS,
                "Study cards ready", "${cards.size} card(s) — JSON, PNG and PDF saved"
            )
            Result.success(workDataOf(KEY_OUT to outputs.toTypedArray(), "cards" to cards.size))
        } catch (t: Throwable) {
            LlmEngine.release("cards job failed")
            Notifications.done(
                ctx, Notifications.ID_CARDS,
                "Card generation failed",
                t.message ?: "unknown error"
            )
            Result.failure()
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    /** PDF/image → text + structured blocks; also builds the DKR. */
    private suspend fun readDocument(ctx: Context, uri: Uri, rawName: String): Pair<String, Dkr?> {
        val isTxt = rawName.lowercase().endsWith(".txt") ||
            rawName.lowercase().endsWith(".md")
        if (isTxt) {
            val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: throw IllegalStateException("Cannot open picked file")
            return text to buildDkrFromLines(text, rawName, "txt")
        }
        val blocks = mutableListOf<OcrBlock>()
        val sb = StringBuilder()
        if (rawName.lowercase().endsWith(".pdf")) {
            val embedded = PdfTools.extractEmbeddedText(ctx, uri)
            PdfTools.renderPages(ctx, uri, 1240) { index, bmp ->
                val layer = embedded.getOrNull(index)?.trim().orEmpty()
                sb.append("----- Page ${index + 1} -----\n")
                if (layer.length >= 40) {
                    blocks.addAll(
                        layer.split('\n')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .map { OcrBlock(index + 1, it, null, null, null, null, -1f, "text-layer") }
                    )
                    sb.append(layer)
                } else {
                    // scanned page → local PP-OCRv4 (printed) if available
                    val pageBlocks = try {
                        com.gencard.mobile.PaddleOcrEngine.recognizeBlocks(ctx, bmp)
                            .map { it.copy(page = index + 1) }
                    } catch (t: Throwable) {
                        if (layer.isBlank()) throw IllegalStateException(
                            "Scanned page needs the PP-OCRv4 model — download it in the Models tab (~16 MB)."
                        ) else emptyList()
                    }
                    blocks.addAll(pageBlocks)
                    sb.append(joinBlocksAsText(pageBlocks).ifBlank { layer.ifBlank { "[no text]" } })
                }
                sb.append("\n\n")
                bmp.recycle()
            }
        } else {
            // plain image → OCR
            val bmp = com.gencard.mobile.Images.loadScaled(ctx, uri, 2400)
            try {
                val pageBlocks = try {
                    com.gencard.mobile.PaddleOcrEngine.recognizeBlocks(ctx, bmp)
                        .map { it.copy(page = 1) }
                } catch (t: Throwable) {
                    throw IllegalStateException(
                        "Image OCR needs the PP-OCRv4 model — download it in the Models tab (~16 MB)."
                    )
                }
                blocks.addAll(pageBlocks)
                sb.append(joinBlocksAsText(pageBlocks))
            } finally {
                bmp.recycle()
            }
        }
        val text = sb.toString()
        val dkr = if (blocks.isEmpty()) null else try {
            buildDkr(
                blocks,
                rawName.substringBeforeLast('.'),
                if (rawName.lowercase().endsWith(".pdf")) "pdf" else "image"
            )
        } catch (_: Throwable) {
            null
        }
        return text to dkr
    }

    /** TXT/MD files get a lightweight DKR too (line blocks, no geometry). */
    private fun buildDkrFromLines(text: String, rawName: String, kind: String): Dkr? = try {
        val blocks = text.split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { OcrBlock(1, it, null, null, null, null, -1f, "text-file") }
        if (blocks.isEmpty()) null else buildDkr(blocks, rawName.substringBeforeLast('.'), kind)
    } catch (_: Throwable) {
        null
    }

    /** Structure → context → deterministic relations (independent layers). */
    private fun buildDkr(blocks: List<OcrBlock>, name: String, kind: String): Dkr {
        val analysis = StructureAnalyzer.analyze(blocks)
        val elements = ContextBuilder.withLocalContext(analysis.elements)
        val docCtx = ContextBuilder.documentContext(elements, analysis.pages.size)
        val meta = DocMeta(
            name = name,
            sourceKind = kind,
            createdAtMs = System.currentTimeMillis(),
            pageCount = analysis.pages.size,
            engines = blocks.map { it.engine }.distinct()
        )
        return Dkr(
            schemaVersion = 1,
            document = meta,
            visual = analysis.pages,
            documentContext = docCtx,
            elements = elements,
            relationships = SemanticEnricher.heuristicRelations(elements),
            outline = analysis.outline
        )
    }

    /**
     * The user's topic first; otherwise topics from the DKR outline (REAL
     * document structure) when available, falling back to word frequency.
     */
    private fun seededTopics(topic: String, text: String, dkr: Dkr?, n: Int): List<String> {
        if (topic.isNotBlank()) return listOf(topic)
        if (dkr != null) {
            val headings = dkr.outline.filter { it.level <= 2 }.map { it.title }
            if (headings.isNotEmpty()) {
                val out = mutableListOf<String>()
                for (i in 0 until n) {
                    out.add("explain the section \"${headings[i % headings.size]}\" from this document")
                }
                return out
            }
        }
        val words = text.lowercase()
            .replace(Regex("[^a-z\\u00C0-\\uFFFF ]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length > 4 && it !in STOPWORDS }
        val freq = HashMap<String, Int>()
        words.forEach { freq[it] = (freq[it] ?: 0) + 1 }
        val top = freq.entries.sortedByDescending { it.value }.take(n * 2).map { it.key }
        if (top.isEmpty()) return listOf("the most important concepts of this document")
        val out = mutableListOf<String>()
        for (i in 0 until n) out.add("explain the concept \"${top[i % top.size]}\" from this document")
        return out
    }

    private val STOPWORDS = setOf(
        "which", "there", "their", "about", "would", "these", "other", "because",
        "through", "between", "should", "could", "being", "under", "after", "before",
        "where", "while", "chapter", "figure", "table", "example", "section"
    )

    /** One SLM call = one card, from ≤1.9k chars of retrieved, cited context. */
    private fun generateCard(topic: String, context: String, index: Int): CardSanitizer.Card? {
        val system = "You write study flashcards as STRICT JSON. No markdown, no extra keys."
        val user = """
            Using ONLY the CONTEXT, write ONE study card about: $topic

            CONTEXT (with page citations):
            $context

            Return JSON exactly:
            {"cards":[{"title":"<=90 chars","category":"<=30 chars","explanation":"2-4 sentences grounded in the context","keyPoints":["3-5 short facts"],"summary":"one sentence","importance":1-5,"color":"emerald|teal|amber|rose|violet|cyan|orange|lime","visualBrief":{"central":"<=8 words","branches":[{"label":"<=5 words","children":["<=6 words","<=6 words"]}]},"pages":"page numbers you used"}]}
        """.trimIndent()
        return try {
            val raw = LlmEngine.chat(system, user, temperature = 0.45f)
            CardSanitizer.parseCards(raw).firstOrNull()
        } catch (t: Throwable) {
            null
        }
    }

    /** Printable HTML study sheet (same palette names as the web app). */
    private fun studySheetHtml(cards: List<CardSanitizer.Card>, source: String): String {
        val palette = mapOf(
            "emerald" to ("#065f46" to "#a7f3d0"),
            "teal" to ("#115e59" to "#99f6e4"),
            "amber" to ("#92400e" to "#fde68a"),
            "rose" to ("#9f1239" to "#fecdd3"),
            "violet" to ("#5b21b6" to "#ddd6fe"),
            "cyan" to ("#155e75" to "#a5f3fc"),
            "orange" to ("#9a3412" to "#fed7aa"),
            "lime" to ("#3f6212" to "#d9f99d")
        )
        val cardsHtml = cards.joinToString("") { c ->
            val (fg, bg) = palette[c.color] ?: (palette["teal"]!!)
            val points = c.keyPoints.joinToString("") { "<li>${esc(it)}</li>" }
            val branches = c.visualBrief.branches.take(4).joinToString("") { b ->
                "<span class='chip'>${esc(b.first)}</span>"
            }
            """
            <div class="card" style="background:${bg};color:${fg};border-color:${fg}">
              <div class="cat">${esc(c.category)} · importance ${c.importance}/5</div>
              <h2>${esc(c.title)}</h2>
              <p>${esc(c.explanation)}</p>
              <ul>${points}</ul>
              <div class="chips">${branches}</div>
              <div class="sum">${esc(c.summary)}</div>
            </div>
            """.trimIndent()
        }
        return """
            <!doctype html><html><head><meta charset="utf-8"><style>
              body{margin:0;padding:24px;background:#f8fafc;font-family:sans-serif;color:#0f172a}
              h1{font-size:28px;margin:0 0 4px} .src{font-size:12px;color:#64748b;margin-bottom:16px}
              .grid{display:grid;grid-template-columns:1fr 1fr;gap:14px}
              .card{border:2px solid;border-radius:14px;padding:14px;box-sizing:border-box;break-inside:avoid}
              .cat{font-size:10px;opacity:.75;text-transform:uppercase;letter-spacing:1px}
              .card h2{font-size:17px;margin:4px 0 6px} .card p{font-size:12px;line-height:1.45;margin:0 0 8px}
              ul{margin:0 0 8px 16px;padding:0;font-size:11px} li{margin-bottom:2px}
              .chips{margin-bottom:6px} .chip{display:inline-block;border:1px solid currentColor;border-radius:999px;
                padding:2px 8px;font-size:10px;margin:0 4px 4px 0}
              .sum{font-size:11px;font-style:italic;opacity:.85}
            </style></head><body>
              <h1>GenCard study sheet — GraphRAG on-device</h1>
              <div class="src">${esc(source)} · ${cards.size} cards · indexed &amp; written locally (MiniLM + Qwen2.5-1.5B)</div>
              <div class="grid">${cardsHtml}</div>
            </body></html>
        """.trimIndent()
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    companion object {
        const val KEY_URI = "uri"
        const val KEY_TOPIC = "topic"
        const val KEY_COUNT = "count"
        const val KEY_OUT = "outputs"
        const val UNIQUE_NAME = "job-cards"

        fun enqueue(ctx: Context, uri: Uri, topic: String, count: Int) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<CardsJobWorker>()
                    .addTag("cards")
                    .setInputData(
                        workDataOf(
                            KEY_URI to uri.toString(),
                            KEY_TOPIC to topic,
                            KEY_COUNT to count
                        )
                    )
                    .build()
            )
        }
    }
}
