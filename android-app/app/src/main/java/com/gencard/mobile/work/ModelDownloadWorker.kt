package com.gencard.mobile.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.gencard.mobile.HistoryStore
import com.gencard.mobile.ModelStore
import com.gencard.mobile.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads one OCR language pack into LOCAL STORAGE (filesDir/tessdata).
 * Runs as a foreground service so it survives the app being closed, with a
 * live progress notification. The model is never kept in RAM afterwards —
 * loading into RAM happens on demand at recognition time (OcrEngine).
 */
class ModelDownloadWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val code = inputData.getString(KEY_CODE) ?: "model"
        val lang = ModelStore.langByCode(code)
        val n = Notifications.buildProgress(
            applicationContext, Notifications.CH_MODELS,
            "Downloading OCR model", "${lang.label} — starting…"
        )
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(Notifications.ID_MODEL_DL, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(Notifications.ID_MODEL_DL, n)
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val code = inputData.getString(KEY_CODE) ?: return Result.failure()
        val lang = ModelStore.langByCode(code)
        return try {
            setForeground(getForegroundInfo())
            withContext(Dispatchers.IO) {
                val target = ModelStore.fileFor(ctx, code)
                val part = File(target.parentFile, "${target.name}.part")

                val conn = URL(lang.url).openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 60_000
                conn.instanceFollowRedirects = true
                conn.connect()

                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    throw IOException("HTTP ${conn.responseCode} for ${lang.url}")
                }
                val total = conn.contentLengthLong

                conn.inputStream.use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var read = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            read += n
                            val pct = if (total > 0) (read * 100 / total).toInt() else -1
                            if (pct != lastPct) {
                                lastPct = pct
                                setProgress(
                                    workDataOf(
                                        "pct" to pct,
                                        "msg" to "${ModelStore.sizeMb(read)}" +
                                            (if (total > 0) " / ${ModelStore.sizeMb(total)}" else "")
                                    )
                                )
                                Notifications.percent(
                                    ctx, Notifications.CH_MODELS, Notifications.ID_MODEL_DL,
                                    "Downloading OCR model",
                                    "${lang.label} — ${ModelStore.sizeMb(read)}" +
                                        (if (total > 0) " / ${ModelStore.sizeMb(total)}" else ""),
                                    pct
                                )
                            }
                        }
                    }
                }
                conn.disconnect()

                if (part.length() < 100_000L) {
                    part.delete()
                    throw IOException("Downloaded file is too small — the source returned an error page")
                }
                // Atomic swap into local storage.
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                if (!ModelStore.isDownloaded(ctx, code)) {
                    throw IOException("Model file verification failed")
                }
                Notifications.done(
                    ctx, Notifications.ID_MODEL_DL,
                    "OCR model ready",
                    "${lang.label} saved to local storage — reloads from there on demand"
                )
                HistoryStore.add(
                    ctx, "model", "Model downloaded: ${lang.label}",
                    "${ModelStore.sizeMb(target.length())} stored in filesDir/tessdata/${target.name} " +
                        "(local storage; loaded into RAM only while jobs run)",
                    emptyList()
                )
            }
            Result.success(workDataOf("code" to code))
        } catch (t: Throwable) {
            Notifications.done(
                ctx, Notifications.ID_MODEL_DL,
                "Model download failed",
                t.message ?: "unknown error — check internet once (model storage is local)"
            )
            Result.failure()
        }
    }

    companion object {
        const val KEY_CODE = "code"
        const val TAG_ALL = "model-dl"

        fun enqueue(ctx: Context, code: String) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "model-dl-$code",
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                    .addTag(TAG_ALL)
                    .addTag("model-dl-$code")
                    .setInputData(workDataOf(KEY_CODE to code))
                    .build()
            )
        }
    }
}
