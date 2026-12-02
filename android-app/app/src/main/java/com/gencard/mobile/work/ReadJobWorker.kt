package com.gencard.mobile.work

import android.content.Context
import android.content.pm.ServiceInfo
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
import com.gencard.mobile.ModelStore
import com.gencard.mobile.Notifications
import com.gencard.mobile.OcrEngine
import com.gencard.mobile.Outputs
import com.gencard.mobile.PdfTools
import com.gencard.mobile.Query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Read job: PDF / image → text, 100% on-device.
 *
 *  1. If the PDF has a digital text layer → use it (fast, exact).
 *  2. Pages/images without a text layer → rendered and read with the local
 *     OCR model, which is loaded from LOCAL STORAGE into RAM for the duration
 *     of the job and unloaded immediately after (OcrEngine.release).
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
        val lang = inputData.getString(KEY_LANG) ?: "eng"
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
            val mode = listOf(
                if (useText) "text layer" else null,
                if (useOcr) "OCR [$lang]" else null
            ).filterNotNull().joinToString(" + ")
            sb.append("Mode: $mode\n")
            sb.append("=".repeat(60)).append("\n\n")

            var pages = 0

            if (kind == "pdf") {
                val embedded: List<String> =
                    if (useText) withContext(Dispatchers.IO) { PdfTools.extractEmbeddedText(ctx, uri) }
                    else emptyList()

                if (useOcr) {
                    // Load model from LOCAL STORAGE into RAM once for the whole doc.
                    OcrEngine.ensure(ctx, lang)
                    try {
                        PdfTools.renderPages(ctx, uri, width) { index, bmp ->
                            pages = index + 1
                            Notifications.progress(
                                ctx, Notifications.CH_JOBS, Notifications.ID_READ,
                                "Reading document", "Page ${index + 1} — OCR…"
                            )
                            val layer = embedded.getOrNull(index)?.trim().orEmpty()
                            val fromLayer = layer.length >= 40
                            val text = if (fromLayer) layer else try {
                                OcrEngine.recognize(ctx, bmp, lang).trim()
                            } catch (t: Throwable) {
                                "[OCR failed on this page: ${t.message}]"
                            }
                            sb.append("----- Page ${index + 1} (${if (fromLayer) "text layer" else "OCR"}) -----\n")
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
                        sb.append("----- Page ${i + 1} (text layer) -----\n")
                        sb.append(t.ifBlank { "[no text]" })
                        sb.append("\n\n")
                    }
                }
            } else {
                val bmp = withContext(Dispatchers.IO) { Images.loadScaled(ctx, uri, 2400) }
                try {
                    if (useOcr) {
                        Notifications.progress(
                            ctx, Notifications.CH_JOBS, Notifications.ID_READ,
                            "Reading document", "OCR…"
                        )
                        OcrEngine.ensure(ctx, lang)
                        try {
                            pages = 1
                            val text = OcrEngine.recognize(ctx, bmp, lang).trim()
                            sb.append("----- OCR result -----\n")
                            sb.append(text.ifBlank { "[no text found]" }).append("\n")
                        } finally {
                            OcrEngine.release("image OCR finished")
                        }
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

            HistoryStore.add(
                ctx, "read", "Read: $name",
                "$pages page(s) • ${ModelStore.sizeMb(outFile.length())} • mode: $mode",
                listOf(outFile.absolutePath)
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
        const val KEY_WIDTH = "width"
        const val KEY_OUT = "out"
        const val UNIQUE_NAME = "job-read"

        fun enqueue(
            ctx: Context,
            uri: Uri,
            kind: String,
            useText: Boolean,
            useOcr: Boolean,
            lang: String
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
                            KEY_WIDTH to 1240
                        )
                    )
                    .build()
            )
        }
    }
}
