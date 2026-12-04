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
import com.gencard.mobile.HistoryStore
import com.gencard.mobile.Images
import com.gencard.mobile.ModelCatalog
import com.gencard.mobile.ModelStore
import com.gencard.mobile.Notifications
import com.gencard.mobile.OcrBlock
import com.gencard.mobile.OcrEngine
import com.gencard.mobile.joinBlocksAsText
import com.gencard.mobile.Outputs
import com.gencard.mobile.PdfTools
import com.gencard.mobile.Query
import com.gencard.mobile.dkr.ContextBuilder
import com.gencard.mobile.dkr.Dkr
import com.gencard.mobile.dkr.DkrStore
import com.gencard.mobile.dkr.DocMeta
import com.gencard.mobile.dkr.Provenance
import com.gencard.mobile.dkr.SemanticEnricher
import com.gencard.mobile.dkr.StructureAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Read job: PDF / image → text, 100% on-device.
 *
 *  1. If the PDF has a digital text layer → use it (fast, exact).
 *  2. Pages/images without a text layer → rendered and read with the OCR
 *     engine THE USER PICKED:
 *       • PP-OCRv4 det+rec (~16 MB, printed — recommended)
 *       • TrOCR-base-handwritten int8 (~340 MB, optional download)
 *       • Tesseract language packs (20 languages)
 *     Each model is loaded from LOCAL STORAGE into RAM for the duration of
 *     the job and unloaded immediately after (OcrEngine.release).
 */
class ReadJobWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val n = Notifications.buildProgress(
            applicationContext, Notifications.CH_JOBS,
            "Reading document", "Starting…"
        )
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(Notifications.ID_READ, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(Notifications.ID_READ, n)
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val uriStr = inputData.getString(KEY_URI) ?: return Result.failure()
        val kind = inputData.getString(KEY_KIND) ?: "pdf" // pdf | image
        val useText = inputData.getBoolean(KEY_TEXT_LAYER, true)
        val useOcr = inputData.getBoolean(KEY_OCR, true)
        val lang = inputData.getString(KEY_LANG) ?: OcrEngine.AUTO_TAG
        val engineId = inputData.getString(KEY_ENGINE) ?: OcrEngine.Engine.PPOCR.id
        val engine = OcrEngine.Engine.entries.firstOrNull { it.id == engineId } ?: OcrEngine.Engine.PPOCR
        val width = inputData.getInt(KEY_WIDTH, 1240)

        return try {
            setForeground(getForegroundInfo())
            val uri = Uri.parse(uriStr)
            val rawName = Query.nameOf(ctx, uri) ?: "document"
            val name = rawName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]+"), "-").take(48)

            Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_READ, "Reading document", rawName)

            val sb = StringBuilder()
            sb.append("GenCard Mobile — local text extraction\n")
            sb.append("Input: $rawName ($kind)\n")
            // Tesseract AUTO reads EVERY downloaded language pack in one pass;
            // show the resolved set so the output documents its own provenance.
            val tessResolved = if (engine == OcrEngine.Engine.TESS)
                OcrEngine.resolvedTessTag(ctx) ?: "no packs downloaded" else null
            val mode = listOf(
                if (useText) "text layer" else null,
                if (useOcr) "OCR [${engine.label}" +
                    (if (engine == OcrEngine.Engine.TESS) ": auto — $tessResolved]" else "]") else null
            ).filterNotNull().joinToString(" + ")
            sb.append("Mode: $mode\n")
            sb.append("=".repeat(60)).append("\n\n")

            var pages = 0
            val allBlocks = mutableListOf<OcrBlock>()

            if (kind == "pdf") {
                val embedded: List<String> =
                    if (useText) withContext(Dispatchers.IO) { PdfTools.extractEmbeddedText(ctx, uri) }
                    else emptyList()

                if (useOcr) {
                    requireOcrModel(ctx, engine, lang)
                    // Load model from LOCAL STORAGE into RAM once for the whole doc.
                    // Layout-aware path: every page yields blocks WITH bounding boxes
                    // so the Document Knowledge Representation can be built below.
                    val recognizer: (Bitmap, Int) -> List<OcrBlock> = { bmp, pageIdx ->
                        OcrEngine.recognizeBlocks(ctx, bmp, pageIdx + 1, engine, lang) { done, total ->
                            Notifications.progress(
                                ctx, Notifications.CH_JOBS, Notifications.ID_READ,
                                "Reading document", "Page ${pageIdx + 1} — reading $done/$total"
                            )
                        }
                    }
                    try {
                        PdfTools.renderPages(ctx, uri, width) { index, bmp ->
                            pages = index + 1
                            Notifications.progress(
                                ctx, Notifications.CH_JOBS, Notifications.ID_READ,
                                "Reading document", "Page ${index + 1} — OCR (${engine.label})…"
                            )
                            val layer = embedded.getOrNull(index)?.trim().orEmpty()
                            val fromLayer = layer.length >= 40
                            val blocks: List<OcrBlock> = if (fromLayer) {
                                textLayerBlocks(index + 1, layer, "text-layer")
                            } else try {
                                recognizer(bmp, index)
                            } catch (t: Throwable) {
                                listOf(
                                    OcrBlock(
                                        index + 1, "[OCR failed on this page: ${t.message}]",
                                        null, null, null, null, -1f, engine.id
                                    )
                                )
                            }
                            allBlocks.addAll(blocks)
                            val text = joinBlocksAsText(blocks)
                            sb.append("----- Page ${index + 1} (${if (fromLayer) "text layer" else "OCR · " + engine.id}) -----\n")
                            sb.append(text.ifBlank { "[no text found]" })
                            sb.append("\n\n")
                            bmp.recycle()
                        }
                    } finally {
                        // Unload model from RAM right away; it stays on local storage.
                        OcrEngine.release("read job finished")
                    }
                } else {
                    embedded.forEachIndexed { i, t ->
                        pages = i + 1
                        allBlocks.addAll(textLayerBlocks(i + 1, t, "text-layer"))
                        sb.append("----- Page ${i + 1} (text layer) -----\n")
                        sb.append(t.ifBlank { "[no text]" })
                        sb.append("\n\n")
                    }
                }
            } else {
                val bmp = withContext(Dispatchers.IO) { Images.loadScaled(ctx, uri, 2400) }
                try {
                    if (useOcr) {
                        requireOcrModel(ctx, engine, lang)
                        Notifications.progress(
                            ctx, Notifications.CH_JOBS, Notifications.ID_READ,
                            "Reading document", "OCR (${engine.label})…"
                        )
                        pages = 1
                        val blocks = try {
                            OcrEngine.recognizeBlocks(ctx, bmp, 1, engine, lang)
                        } catch (t: Throwable) {
                            listOf(
                                OcrBlock(
                                    1, "[OCR failed: ${t.message}]",
                                    null, null, null, null, -1f, engine.id
                                )
                            )
                        }
                        allBlocks.addAll(blocks)
                        val text = joinBlocksAsText(blocks)
                        sb.append("----- OCR result (${engine.label}) -----\n")
                        sb.append(text.ifBlank { "[no text found]" }).append("\n")
                    } else {
                        sb.append("[OCR disabled — a plain image has no text layer]\n")
                    }
                } finally {
                    bmp.recycle()
                }
            }

            Notifications.progress(
                ctx, Notifications.CH_JOBS, Notifications.ID_READ, "Reading document", "Saving result…"
            )

            val outFile = File(Outputs.outputsDir(ctx), Outputs.uniqueName("read-$name", "txt"))
            withContext(Dispatchers.IO) { outFile.writeText(sb.toString()) }
            Outputs.publishToDownloads(ctx, outFile, "text/plain")

            // ── Document Knowledge Representation ──────────────────────────
            // Reconstructs structure + relationships from the blocks above.
            // Never fails the read job: on any problem we keep the plain text.
            var dkrOut: File? = null
            if (allBlocks.isNotEmpty()) {
                try {
                    Notifications.progress(
                        ctx, Notifications.CH_JOBS, Notifications.ID_READ,
                        "Reading document", "Reconstructing document structure…"
                    )
                    val dkr = buildDkr(allBlocks, name, kind, pages, engine)
                    withContext(Dispatchers.IO) {
                        DkrStore.save(ctx, name, dkr)?.let { stored ->
                            val shared = File(Outputs.outputsDir(ctx), Outputs.uniqueName("dkr-$name", "json"))
                            shared.writeText(stored.readText())
                            Outputs.publishToDownloads(ctx, shared, "application/json")
                            dkrOut = shared
                        }
                    }
                } catch (t: Throwable) {
                    Notifications.progress(
                        ctx, Notifications.CH_JOBS, Notifications.ID_READ,
                        "Reading document", "(structure reconstruction skipped: ${t.message})"
                    )
                }
            }

            val outputs = mutableListOf(outFile.absolutePath)
            dkrOut?.let { outputs.add(it.absolutePath) }
            HistoryStore.add(
                ctx, "read", "Read: $name",
                "$pages page(s) • ${ModelStore.sizeMb(outFile.length())} • mode: $mode" +
                    (if (dkrOut != null) " • structure reconstructed (DKR JSON)" else ""),
                outputs
            )
            Notifications.done(
                ctx, Notifications.ID_READ,
                "Text extracted", "$pages page(s) — saved (History tab)"
            )
            Result.success(
                workDataOf(
                    KEY_OUT to outFile.absolutePath,
                    "pages" to pages
                )
            )
        } catch (t: Throwable) {
            OcrEngine.release("read job failed")
            Notifications.done(
                ctx, Notifications.ID_READ,
                "Read failed",
                t.message ?: "unknown error"
            )
            Result.failure()
        }
    }

    companion object {
        const val KEY_URI = "uri"
        const val KEY_KIND = "kind"
        const val KEY_TEXT_LAYER = "textLayer"
        const val KEY_OCR = "ocr"
        const val KEY_LANG = "lang"
        const val KEY_ENGINE = "engine"
        const val KEY_WIDTH = "width"
        const val KEY_OUT = "out"
        const val UNIQUE_NAME = "job-read"

        /** A PDF text-layer page becomes line blocks (no geometry — honest). */
        private fun textLayerBlocks(page: Int, layerText: String, engine: String): List<OcrBlock> =
            layerText.split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { OcrBlock(page, it, null, null, null, null, -1f, engine) }

        /**
         * Structure → context → deterministic relations. Independent layers:
         * each can be improved without touching OCR or the others.
         */
        private fun buildDkr(
            blocks: List<OcrBlock>,
            name: String,
            kind: String,
            pages: Int,
            engine: OcrEngine.Engine
        ): Dkr {
            val analysis = StructureAnalyzer.analyze(blocks)
            val elements = ContextBuilder.withLocalContext(analysis.elements)
            val docCtx = ContextBuilder.documentContext(elements, maxOf(pages, analysis.pages.size))
            val engines = blocks.map { it.engine }.distinct()
            val meta = DocMeta(
                name = name,
                sourceKind = kind,
                createdAtMs = System.currentTimeMillis(),
                pageCount = maxOf(pages, analysis.pages.size),
                engines = engines
            )
            val relations = SemanticEnricher.heuristicRelations(elements)
            return Dkr(
                schemaVersion = 1,
                document = meta,
                visual = analysis.pages,
                documentContext = docCtx,
                elements = elements,
                relationships = relations,
                outline = analysis.outline
            )
        }

        /** Fail fast (with an actionable message) when the picked model isn't on-device. */
        private fun requireOcrModel(ctx: Context, engine: OcrEngine.Engine, lang: String) {
            when (engine) {
                OcrEngine.Engine.PPOCR -> if (!ModelCatalog.isComplete(ctx, ModelCatalog.PPOCR))
                    throw IllegalStateException("PP-OCRv4 printed-text model not downloaded — get it in the Models tab (~16 MB).")
                OcrEngine.Engine.TROCR -> if (!ModelCatalog.isComplete(ctx, ModelCatalog.TROCR))
                    throw IllegalStateException("TrOCR handwriting model not downloaded — get it in the Models tab (~340 MB).")
                OcrEngine.Engine.TESS -> if (ModelStore.downloadedCodes(ctx).isEmpty())
                    throw IllegalStateException("No Tesseract language pack downloaded — get one in the Models tab.")
            }
        }

        fun enqueue(
            ctx: Context,
            uri: Uri,
            kind: String,
            useText: Boolean,
            useOcr: Boolean,
            lang: String,
            engine: OcrEngine.Engine
        ) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ReadJobWorker>()
                    .addTag("read")
                    .setInputData(
                        workDataOf(
                            KEY_URI to uri.toString(),
                            KEY_KIND to kind,
                            KEY_TEXT_LAYER to useText,
                            KEY_OCR to useOcr,
                            KEY_LANG to lang,
                            KEY_ENGINE to engine.id,
                            KEY_WIDTH to 1240
                        )
                    )
                    .build()
            )
        }
    }
}
