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
import com.gencard.mobile.ModelCatalog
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
 * Downloads one model into LOCAL STORAGE:
 *  - a Tesseract language pack (legacy path: filesDir/tessdata/<lang>.traineddata), or
 *  - a [ModelCatalog] bundle (multi-file, resumable, size-verified).
 *
 * Runs as a foreground service so a multi-hundred-MB download (TrOCR ~340 MB,
 * SLM ~1.5 GB) survives the app being closed. Files land as `<name>.part`
 * first and are atomically swapped in only after their byte size verifies.
 * Loading into RAM happens on demand at job time (OcrEngine / Embedder /
 * LlmEngine) — never here.
 */
class ModelDownloadWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val code = inputData.getString(KEY_CODE) ?: "model"
        val title = if (ModelCatalog.byCode(code) != null) "Downloading model" else "Downloading OCR model"
        val n = Notifications.buildProgress(
            applicationContext, Notifications.CH_MODELS,
            title, "Starting…"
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
        return if (ModelCatalog.byCode(code) != null) downloadBundle(code) else downloadTessPack(code)
    }

    // ── bundle path (PP-OCRv4 / TrOCR / embedder / SLM) ────────────────────

    private suspend fun downloadBundle(code: String): Result {
        val ctx = applicationContext
        val bundle = ModelCatalog.byCode(code) ?: return Result.failure()
        return try {
            setForeground(getForegroundInfo())
            withContext(Dispatchers.IO) {
                ModelCatalog.dir(ctx, bundle).mkdirs()
                var done = 0L
                val total = bundle.totalBytes

                for (f in bundle.files) {
                    val target = ModelCatalog.fileFor(ctx, bundle, f)
                    if (target.exists() && (f.expectedBytes <= 0 || target.length() == f.expectedBytes)) {
                        done += target.length()
                        continue
                    }
                    val part = File(target.parentFile, target.name + ".part")
                    // Resume: keep a partial .part from a previous interrupted run.
                    var already = if (part.exists() && f.expectedBytes > 0 && part.length() < f.expectedBytes) {
                        part.length()
                    } else 0L
                    if (part.exists() && already == 0L) part.delete()

                    var attempt = 0
                    while (true) {
                        attempt++
                        try {
                            fetchToFile(f.url, part, already) { readNow ->
                                val read = already + readNow
                                val overall = done + read
                                val pct = if (total > 0) (overall * 100 / total).toInt() else -1
                                setProgress(workDataOf("pct" to pct, "msg" to "${f.relPath}: ${ModelStore.sizeMb(read)}"))
                                Notifications.percent(
                                    ctx, Notifications.CH_MODELS, Notifications.ID_MODEL_DL,
                                    "Downloading ${bundle.kind.name.lowercase().replace('_', ' ')} model",
                                    "${f.relPath} — ${ModelStore.sizeMb(overall)}" +
                                        (if (total > 0) " / ${ModelStore.sizeMb(total)}" else ""),
                                    pct
                                )
                            }
                            break
                        } catch (e: IOException) {
                            already = if (part.exists()) part.length() else 0L
                            if (attempt >= 4) throw e
                            kotlinx.coroutines.delay(1500L * attempt)
                        }
                    }

                    // Verify, then atomic swap.
                    if (f.expectedBytes > 0 && part.length() != f.expectedBytes) {
                        part.delete()
                        throw IOException("${f.relPath}: size mismatch (${part.length()} ≠ ${f.expectedBytes})")
                    }
                    if (part.length() < 256L) {
                        part.delete()
                        throw IOException("${f.relPath}: source returned an error page")
                    }
                    if (target.exists()) target.delete()
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                        part.delete()
                    }
                    done += target.length()
                }

                if (!ModelCatalog.isComplete(ctx, bundle)) {
                    throw IOException("Bundle verification failed — some files are missing/corrupt")
                }

                Notifications.done(
                    ctx, Notifications.ID_MODEL_DL,
                    "Model ready",
                    "${bundle.label} saved to local storage (${ModelStore.sizeMb(ModelCatalog.storedBytes(ctx, bundle))})"
                )
                HistoryStore.add(
                    ctx, "model", "Model downloaded: ${bundle.label}",
                    "${ModelStore.sizeMb(ModelCatalog.storedBytes(ctx, bundle))} in filesDir/${bundle.dirName}/ " +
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

    /** HTTP GET (with Range resume) streaming to [part]; reports bytes written this call. */
    private suspend fun fetchToFile(url: String, part: File, resumeFrom: Long, onBytes: suspend (Long) -> Unit) {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            if (resumeFrom > 0) conn.setRequestProperty("Range", "bytes=$resumeFrom-")
            conn.connect()
            val rc = conn.responseCode
            if (rc !in 200..299) throw IOException("HTTP $rc for $url")
            val resuming = resumeFrom > 0 && rc == 206
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(part, resuming).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    var lastCall = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        if (read - lastCall >= 262_144) { // throttle progress UI
                            lastCall = read
                            onBytes(read)
                        }
                    }
                    onBytes(read)
                }
            }
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    // ── legacy path: Tesseract language packs (single file) ───────────────

    private suspend fun downloadTessPack(code: String): Result {
        val ctx = applicationContext
        val lang = ModelStore.langByCode(code)
        return try {
            setForeground(getForegroundInfo())
            withContext(Dispatchers.IO) {
                val target = ModelStore.fileFor(ctx, code)
                val part = File(target.parentFile, "${target.name}.part")
                fetchToFile(lang.url, part, 0L) { read ->
                    val pct = if (lang.approxBytes > 0) (read * 100 / lang.approxBytes).toInt() else -1
                    Notifications.percent(
                        ctx, Notifications.CH_MODELS, Notifications.ID_MODEL_DL,
                        "Downloading OCR model",
                        "${lang.label} — ${ModelStore.sizeMb(read)}", pct
                    )
                }
                if (part.length() < 100_000L) {
                    part.delete()
                    throw IOException("Downloaded file is too small — the source returned an error page")
                }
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
