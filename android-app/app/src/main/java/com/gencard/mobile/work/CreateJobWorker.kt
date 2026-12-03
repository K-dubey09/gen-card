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
import com.gencard.mobile.CardSpec
import com.gencard.mobile.HistoryStore
import com.gencard.mobile.HtmlRenderer
import com.gencard.mobile.Notifications
import com.gencard.mobile.Outputs
import com.gencard.mobile.PdfWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Create job: HTML or JSON card spec → PNG image and/or PDF — 100% on-device.
 * HTML is rasterised with an offscreen WebView; JSON specs are drawn straight
 * onto a Canvas with the GenCard theme palettes.
 */
class CreateJobWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val n = Notifications.buildProgress(
            applicationContext, Notifications.CH_JOBS,
            "Rendering document", "Preparing…"
        )
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(Notifications.ID_CREATE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(Notifications.ID_CREATE, n)
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val kind = inputData.getString(KEY_KIND) ?: "html" // html | json
        val fromUri = inputData.getBoolean(KEY_FROM_URI, false)
        val uriStr = inputData.getString(KEY_URI) ?: ""
        val contentFile = inputData.getString(KEY_CONTENT_FILE) ?: ""
        val width = inputData.getInt(KEY_WIDTH, 1080)
        val wantPng = inputData.getBoolean(KEY_PNG, true)
        val wantPdf = inputData.getBoolean(KEY_PDF, true)

        return try {
            setForeground(getForegroundInfo())
            val outputs = mutableListOf<String>()

            Notifications.progress(
                ctx, Notifications.CH_JOBS, Notifications.ID_CREATE,
                "Rendering document", "Loading content…"
            )

            val content: String = if (fromUri) {
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(Uri.parse(uriStr))
                        ?.bufferedReader()?.use { it.readText() }
                        ?: throw IllegalStateException("Cannot open picked file")
                }
            } else {
                withContext(Dispatchers.IO) {
                    val f = File(contentFile)
                    val text = f.takeIf { it.exists() }?.readText()
                        ?: throw IllegalStateException("Input content missing")
                    f.delete() // consume the stash
                    text
                }
            }

            Notifications.progress(
                ctx, Notifications.CH_JOBS, Notifications.ID_CREATE,
                "Rendering document", if (kind == "json") "Drawing card…" else "Rendering HTML…"
            )

            val bitmaps: List<Bitmap> = if (kind == "json") {
                listOf(CardSpec.render(JSONObject(content)))
            } else {
                listOf(HtmlRenderer.render(ctx, content, width))
            }

            try {
                val stamp = if (kind == "json") "card-json" else "card-html"
                if (wantPng) {
                    withContext(Dispatchers.IO) {
                        val png = File(Outputs.outputsDir(ctx), Outputs.uniqueName(stamp, "png"))
                        png.outputStream().use { fos ->
                            bitmaps[0].compress(Bitmap.CompressFormat.PNG, 100, fos)
                        }
                        Outputs.publishToDownloads(ctx, png, "image/png")
                        outputs.add(png.absolutePath)
                    }
                }
                if (wantPdf) {
                    withContext(Dispatchers.IO) {
                        val pdf = File(Outputs.outputsDir(ctx), Outputs.uniqueName(stamp, "pdf"))
                        if (kind == "json") {
                            PdfWriter.bitmapsToPdfExact(bitmaps, pdf, dpi = 144f)
                        } else {
                            PdfWriter.bitmapsToPdfA4(bitmaps, pdf)
                        }
                        Outputs.publishToDownloads(ctx, pdf, "application/pdf")
                        outputs.add(pdf.absolutePath)
                    }
                }
            } finally {
                bitmaps.forEach { if (!it.isRecycled) it.recycle() }
            }

            HistoryStore.add(
                ctx, "create",
                "Created ${if (kind == "json") "card (JSON)" else "document (HTML)"}",
                "${outputs.size} output(s) — PNG and/or PDF, rendered on-device",
                outputs
            )
            Notifications.done(
                ctx, Notifications.ID_CREATE,
                "Render complete",
                "${outputs.size} file(s) saved (History tab)"
            )
            Result.success(
                workDataOf(KEY_OUT to outputs.toTypedArray())
            )
        } catch (t: Throwable) {
            Notifications.done(
                ctx, Notifications.ID_CREATE,
                "Render failed",
                t.message ?: "unknown error"
            )
            Result.failure()
        }
    }

    companion object {
        const val KEY_KIND = "kind"
        const val KEY_FROM_URI = "fromUri"
        const val KEY_URI = "uri"
        const val KEY_CONTENT_FILE = "contentFile"
        const val KEY_WIDTH = "width"
        const val KEY_PNG = "png"
        const val KEY_PDF = "pdf"
        const val KEY_OUT = "outputs"
        const val UNIQUE_NAME = "job-create"

        fun enqueue(
            ctx: Context,
            kind: String,
            fromUri: Boolean,
            uri: Uri?,
            contentFile: File?,
            width: Int,
            png: Boolean,
            pdf: Boolean
        ) {
            val data = workDataOf(
                KEY_KIND to kind,
                KEY_FROM_URI to fromUri,
                KEY_URI to (uri?.toString() ?: ""),
                KEY_CONTENT_FILE to (contentFile?.absolutePath ?: ""),
                KEY_WIDTH to width,
                KEY_PNG to png,
                KEY_PDF to pdf
            )
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<CreateJobWorker>()
                    .addTag("create")
                    .setInputData(data)
                    .build()
            )
        }
    }
}
