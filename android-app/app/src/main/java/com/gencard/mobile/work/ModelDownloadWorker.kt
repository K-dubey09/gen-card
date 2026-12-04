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
import com.gencard.mobile.DownloadQueue
import com.gencard.mobile.HistoryStore
import com.gencard.mobile.ModelCatalog
import com.gencard.mobile.ModelStore
import com.gencard.mobile.Notifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * Downloads one model into LOCAL STORAGE, one at a time:
 *  - a [ModelCatalog] bundle (PP-OCRv4 / TrOCR / MiniLM / Qwen2.5), or
 *  - a Tesseract language pack (filesDir/tessdata/<lang>.traineddata).
 *
 * Rules implemented here (per product spec):
 *  - SERIAL QUEUE — [DownloadQueue.withTurn] guarantees a single active
 *    download; every other job stays in the queue and reports its position
 *    ("Queued — position N") via progress data.
 *  - PROGRESS — throttled to ~every 0.4 s / 256 KB with a percentage; the
 *    UI updates its cards IN PLACE, so nothing rebuilds or flickers.
 *  - PAUSE — cancels the work but keeps `<file>.part` so the next
 *    Download/Resume continues from where it stopped.
 *  - CANCEL — cancels the work AND deletes the .part files.
 *  - ROBUST NETWORK — manual redirect following, a proper User-Agent,
 *    Range-based resume, 8 retry attempts and long back-offs that respect
 *    HuggingFace's HTTP 429 rate limiting (the reason MiniLM/Qwen used to
 *    die mid-download: parallel jobs + tiny back-offs tripped the limiter).
 *  - FAILURE IS VISIBLE — the failure reason is persisted so the card shows
 *    "Failed — <reason>" with a Download button instead of silently
 *    reverting to "Not downloaded".
 *
 * Loading into RAM happens on demand at job time (OcrEngine / Embedder /
 * LlmEngine) — never here.
 */
class ModelDownloadWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {

    /** User pressed Pause/Cancel → keep (or delete) .part and stop quietly. */
    private class PausedException : IOException("download paused by user")

    /** HTTP 429 / 503 — HuggingFace throttling; needs a LONG back-off. */
    private class RateLimitedException(val retryAfterSec: Int?) :
        IOException("source is rate-limiting (HTTP 429) — retrying with a longer wait")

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
        val bundle = ModelCatalog.byCode(code)
        val label = bundle?.label ?: ModelStore.langByCode(code).label

        // Try to go foreground so the download survives the app closing.
        // If the OS refuses (app in background on newer Android), keep going
        // anyway — failing the whole download here was another silent-kill.
        try {
            setForeground(getForegroundInfo())
        } catch (_: Throwable) {
            // continue without a foreground service
        }

        ModelStore.setDownloadStatus(ctx, code, ModelStore.DlState.QUEUED)

        return try {
            DownloadQueue.withTurn(
                code,
                onWaiting = { ahead ->
                    setProgress(
                        workDataOf(
                            "state" to "queued", "ahead" to ahead, "pct" to -1,
                            "msg" to (if (ahead > 0) "position ${ahead + 1}" else "next in line")
                        )
                    )
                }
            ) {
                ModelStore.setDownloadStatus(ctx, code, ModelStore.DlState.DOWNLOADING)
                setProgress(workDataOf("state" to "downloading", "pct" to 0, "msg" to "starting…"))
                if (bundle != null) downloadBundle(bundle) else downloadTessPack(code, label)
            }
            ModelStore.setDownloadStatus(ctx, code, null)
            ModelStore.clearCancelRequest(ctx, code)
            Result.success(workDataOf("code" to code))
        } catch (c: CancellationException) {
            // Pause / Cancel requested through WorkManager.
            if (ModelStore.cancelWantsDelete(ctx, code)) {
                deleteParts(code, bundle)
                ModelStore.setDownloadStatus(ctx, code, null)
                Notifications.done(
                    ctx, Notifications.ID_MODEL_DL,
                    "Download cancelled", "$label — nothing kept"
                )
            } else {
                ModelStore.setDownloadStatus(ctx, code, ModelStore.DlState.PAUSED)
                Notifications.done(
                    ctx, Notifications.ID_MODEL_DL,
                    "Download paused", "$label — tap Download in Models tab to resume"
                )
            }
            ModelStore.clearCancelRequest(ctx, code)
            throw c
        } catch (t: Throwable) {
            ModelStore.setDownloadStatus(ctx, code, ModelStore.DlState.FAILED, t.message ?: "network error")
            Notifications.done(
                ctx, Notifications.ID_MODEL_DL,
                "Model download failed",
                "${t.message ?: "network error"} — open Models tab and tap Download to retry (resumes)"
            )
            Result.failure()
        }
    }

    // ── bundle path (PP-OCRv4 / TrOCR / MiniLM embedder / Qwen2.5 SLM) ─────

    private suspend fun downloadBundle(bundle: ModelCatalog.Bundle): Result {
        val ctx = applicationContext
        withContext(Dispatchers.IO) {
            ModelCatalog.dir(ctx, bundle).mkdirs()
            var done = 0L
            val total = bundle.totalBytes
            var lastNotifiedPct = -1
            var sizeDrift = false

            for (f in bundle.files) {
                val target = ModelCatalog.fileFor(ctx, bundle, f)
                val expectedNow = ModelCatalog.effectiveBytes(ctx, bundle, f)
                if (target.exists() && (expectedNow <= 0 || target.length() == expectedNow)) {
                    done += target.length()
                    continue
                }
                val part = File(target.parentFile, target.name + ".part")
                // Resume: keep a partial .part from a previous paused run.
                var already = if (part.exists() && expectedNow > 0 && part.length() < expectedNow) {
                    part.length()
                } else if (part.exists() && expectedNow <= 0 && part.length() > 0) {
                    part.length()
                } else {
                    if (part.exists()) part.delete()
                    0L
                }

                val verified = fetchWithRetries(f.url, part, f.relPath) { read, fileTotal ->
                    val fileDone = already + read
                    val overall = done + fileDone
                    val pct = when {
                        total > 0 -> (overall * 100 / total).toInt()
                        fileTotal != null && fileTotal > 0 -> (fileDone * 100 / fileTotal).toInt()
                        else -> -1
                    }
                    setProgress(
                        workDataOf(
                            "state" to "downloading", "pct" to pct,
                            "msg" to "${f.relPath}: ${ModelStore.sizeMb(fileDone)}"
                        )
                    )
                    if (pct in 0..100 && pct != lastNotifiedPct) {
                        lastNotifiedPct = pct
                        Notifications.percent(
                            ctx, Notifications.CH_MODELS, Notifications.ID_MODEL_DL,
                            "Downloading ${bundle.kind.name.lowercase().replace('_', ' ')} model",
                            "${f.relPath} — ${ModelStore.sizeMb(overall)}" +
                                (if (total > 0) " / ${ModelStore.sizeMb(total)}" else ""),
                            pct
                        )
                    }
                }

                // Verify, then atomic swap (decision table in
                // [verifyDownloadedSize] below — unit-tested).
                when (val v = verifyDownloadedSize(part.length(), expectedNow, verified)) {
                    is SizeVerdict.Reject -> {
                        part.delete()
                        throw IOException("${f.relPath}: ${v.reason}")
                    }
                    is SizeVerdict.Accept -> {
                        if (v.overrideToPersist != null) {
                            ModelStore.setBundleSizeOverride(ctx, bundle.code, f.relPath, v.overrideToPersist)
                            if (v.drift) sizeDrift = true
                        }
                    }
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
                    "(local storage; loaded into RAM only while jobs run)" +
                    (if (sizeDrift) " — upstream file sizes changed; server-verified sizes accepted" else ""),
                emptyList()
            )
        }
        return Result.success(workDataOf("code" to bundle.code))
    }

    // ── legacy path: Tesseract language packs (single file) ───────────────

    private suspend fun downloadTessPack(code: String, label: String): Result {
        val ctx = applicationContext
        val lang = ModelStore.langByCode(code)
        withContext(Dispatchers.IO) {
            ModelStore.ensureDirs(ctx)
            val target = ModelStore.fileFor(ctx, code)
            val expected = lang.approxBytes.takeIf { it > 0 }
                ?: ModelStore.cachedRemoteSize(ctx, code)
                ?: ModelStore.remoteSize(lang.url)?.also {
                    ModelStore.cacheRemoteSize(ctx, code, it)
                }
            var lastNotifiedPct = -1

            fetchWithRetries(
                lang.url,
                File(target.parentFile, "${target.name}.part"),
                "${code}.traineddata"
            ) { read, _ ->
                val pct = expected?.takeIf { it > 0 }?.let { (read * 100 / it).toInt() } ?: -1
                setProgress(
                    workDataOf(
                        "state" to "downloading", "pct" to pct,
                        "msg" to "${lang.label}: ${ModelStore.sizeMb(read)}"
                    )
                )
                if (pct in 0..100 && pct != lastNotifiedPct) {
                    lastNotifiedPct = pct
                    Notifications.percent(
                        ctx, Notifications.CH_MODELS, Notifications.ID_MODEL_DL,
                        "Downloading OCR language pack",
                        "${lang.label} — ${ModelStore.sizeMb(read)}" +
                            (if (expected != null && expected > 0) " / ${ModelStore.sizeMb(expected)}" else ""),
                        pct
                    )
                }
            }

            val part = File(target.parentFile, "${target.name}.part")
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
                "OCR language pack ready",
                "$label saved to local storage — reloads from there on demand"
            )
            HistoryStore.add(
                ctx, "model", "Model downloaded: $label",
                "${ModelStore.sizeMb(target.length())} stored in filesDir/tessdata/${target.name} " +
                    "(local storage; loaded into RAM only while jobs run)",
                emptyList()
            )
        }
        return Result.success(workDataOf("code" to code))
    }

    // ── shared download plumbing ──────────────────────────────────────────

    /**
     * Fetch with up to 8 attempts, resuming from the .part after every
     * failure. Back-off grows per attempt; rate limiting (HTTP 429/503)
     * waits much longer, which is what finally makes the big HuggingFace
     * files succeed on mobile networks.
     *
     * Returns the SERVER-VERIFIED byte count of the completed file (the
     * server's content-length when it confirms the transfer end-to-end, else
     * the EOF count), or 0 when the size could not be established. Callers
     * use it to accept legitimately drifted upstream files.
     */
    private suspend fun fetchWithRetries(
        url: String,
        part: File,
        name: String,
        onBytes: suspend (read: Long, fileTotal: Long?) -> Unit
    ): Long {
        var attempt = 0
        while (true) {
            attempt++
            try {
                return fetchToFile(url, part, onBytes)
            } catch (p: PausedException) {
                throw p
            } catch (r: RateLimitedException) {
                if (part.exists() && part.length() == 0L) part.delete()
                if (attempt >= 8) throw r
                coroutineContext.ensureActive()
                val base = (r.retryAfterSec?.coerceIn(5, 120)?.toLong() ?: 15L)
                val wait = base * attempt
                setProgress(
                    workDataOf(
                        "state" to "downloading", "pct" to -1,
                        "msg" to "$name: rate-limited — waiting ${wait}s before retry $attempt/8"
                    )
                )
                delay(wait * 1000L)
            } catch (e: IOException) {
                if (part.exists() && part.length() == 0L) part.delete()
                if (attempt >= 8) throw IOException("$name: ${e.message}", e)
                coroutineContext.ensureActive()
                val wait = (2L * attempt).coerceAtMost(20L)
                setProgress(
                    workDataOf(
                        "state" to "downloading", "pct" to -1,
                        "msg" to "$name: ${e.message ?: "network error"} — retry $attempt/8 in ${wait}s"
                    )
                )
                delay(wait * 1000L)
            }
        }
    }

    /**
     * Streams one HTTP resource into [part] (resume via Range header),
     * following redirects manually (HuggingFace bounces to its CDN) and
     * checking for Pause/Cancel between chunks.
     *
     * Returns the verified byte count: the server content-length when the
     * transfer matches it end-to-end, else the number of bytes at EOF.
     * An empty 2xx body or a short transfer is a retryable failure — a
     * silent 0-byte "success" is what used to surface later as the
     * confusing "size mismatch (0 ≠ …)" error.
     */
    private suspend fun fetchToFile(
        url: String,
        part: File,
        onBytes: suspend (read: Long, fileTotal: Long?) -> Unit
    ): Long {
        var current = url
        var resumeFrom = if (part.exists()) part.length() else 0L
        var hop = 0
        var rangeRestarted = false
        while (true) {
            val conn = URL(current).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 20_000
                conn.readTimeout = 120_000
                conn.instanceFollowRedirects = false // manual → survives CDN hops
                conn.setRequestProperty("User-Agent", "GenCard-Mobile/1.0 (Android; model-downloader)")
                conn.setRequestProperty("Accept", "*/*")
                if (resumeFrom > 0) conn.setRequestProperty("Range", "bytes=$resumeFrom-")
                conn.connect()
                val rc = conn.responseCode
                when {
                    rc in 300..399 -> {
                        val loc = conn.getHeaderField("Location")
                            ?: throw IOException("HTTP $rc redirect without Location")
                        current = URL(URL(current), loc).toString()
                        if (++hop > 6) throw IOException("too many redirects")
                        // resumeFrom stays — the CDN honours the same Range
                        continue
                    }
                    rc == 416 && resumeFrom > 0 -> {
                        // Stale/oversized .part (server says the stored range
                        // is unsatisfiable): drop it and restart ONCE. A second
                        // 416 means something is genuinely wrong upstream.
                        if (rangeRestarted) throw IOException("HTTP 416 — stored part cannot be resumed")
                        rangeRestarted = true
                        FileOutputStream(part, false).use { /* truncate */ }
                        resumeFrom = 0L
                        continue
                    }
                    rc == 429 || rc == 503 -> throw RateLimitedException(
                        conn.getHeaderField("Retry-After")?.trim()?.toIntOrNull()
                    )
                    rc !in 200..299 -> throw IOException("HTTP $rc from source")
                    else -> {
                        val resuming = resumeFrom > 0 && rc == 206
                        if (!resuming && resumeFrom > 0 && rc == 200) {
                            // Server ignored the Range header → start over.
                            FileOutputStream(part, false).use { /* truncate */ }
                        }
                        val fileTotal = when {
                            rc == 206 -> resumeFrom + conn.contentLengthLong
                            else -> conn.contentLengthLong.takeIf { it > 0 }
                        }
                        var read = 0L
                        conn.inputStream.use { input ->
                            FileOutputStream(part, resuming).use { out ->
                                val buf = ByteArray(64 * 1024)
                                var lastEmitBytes = 0L
                                var lastEmitTime = 0L
                                while (true) {
                                    if (isStopped) throw PausedException()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    read += n
                                    val now = System.currentTimeMillis()
                                    if (read - lastEmitBytes >= 262_144 && now - lastEmitTime >= 400) {
                                        lastEmitBytes = read
                                        lastEmitTime = now
                                        onBytes(read, fileTotal)
                                    }
                                }
                                onBytes(read, fileTotal)
                            }
                        }
                        // part.length() already includes the resumed prefix.
                        val got = part.length()
                        if (got == 0L && read == 0L) {
                            // An empty 2xx body must NEVER count as success —
                            // retry (the CDN occasionally serves one under load).
                            throw IOException("source returned an empty response (HTTP $rc)")
                        }
                        if (fileTotal != null && fileTotal > 0 && got < fileTotal) {
                            // Connection closed early — retry (resumes) rather
                            // than surfacing a truncated file to verification.
                            throw IOException(
                                "connection closed early (${ModelStore.sizeMb(got)} of ${ModelStore.sizeMb(fileTotal)})"
                            )
                        }
                        return if (fileTotal != null && fileTotal > 0 && got == fileTotal) fileTotal else got
                    }
                }
            } finally {
                try { conn.disconnect() } catch (_: Exception) {}
            }
        }
    }

    /** Deletes every .part file belonging to a bundle or tess pack. */
    private fun deleteParts(code: String, bundle: ModelCatalog.Bundle?) {
        val ctx = applicationContext
        if (bundle != null) {
            bundle.files.forEach { ModelStore.deletePart(ModelCatalog.fileFor(ctx, bundle, it)) }
        } else {
            ModelStore.deletePart(ModelStore.fileFor(ctx, code))
        }
    }

    companion object {
        const val KEY_CODE = "code"
        const val TAG_ALL = "model-dl"
        fun uniqueName(code: String) = "model-dl-$code"

        fun enqueue(ctx: Context, code: String) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                uniqueName(code),
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                    .addTag(TAG_ALL)
                    .addTag("model-dl-$code")
                    .setInputData(workDataOf(KEY_CODE to code))
                    .build()
            )
        }

        fun cancel(ctx: Context, code: String, deleteParts: Boolean) {
            ModelStore.requestCancel(ctx, code, deleteParts)
            WorkManager.getInstance(ctx).cancelUniqueWork(uniqueName(code))
        }

        fun isQueuedOrRunning(ctx: Context, code: String): Boolean = try {
            WorkManager.getInstance(ctx)
                .getWorkInfosForUniqueWork(uniqueName(code)).get()
                .any { !it.state.isFinished }
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Pure decision table for one downloaded file (unit-tested, no Android):
 *
 *  - exact match with the effective expected size → accept;
 *  - server-verified transfer (verified == got) whose size differs from the
 *    catalog → accept + persist the live size as an override (upstream drift
 *    self-heals — this is what bricked MiniLM's card forever before);
 *  - unknown expected size → accept + remember the learned size;
 *  - anything else (truncated/oversized vs BOTH references) → reject with
 *    an actionable reason;
 *  - implausibly small files are always error pages → reject.
 */
internal sealed class SizeVerdict {
    /** [overrideToPersist] != null → store it as the file's live size. */
    class Accept(val overrideToPersist: Long?, val drift: Boolean) : SizeVerdict()
    class Reject(val reason: String) : SizeVerdict()
}

internal fun verifyDownloadedSize(
    got: Long,
    expected: Long,
    verified: Long,
    minPlausible: Long = 256L
): SizeVerdict = when {
    got < minPlausible -> SizeVerdict.Reject("source returned an error page ($got B)")
    got == expected -> SizeVerdict.Accept(null, drift = false)
    verified > 0 && got == verified -> SizeVerdict.Accept(got, drift = true)
    expected <= 0 -> SizeVerdict.Accept(got, drift = false)
    else -> SizeVerdict.Reject(
        "size mismatch (got $got B, expected $expected B" +
            (if (verified > 0) ", server reported $verified B" else "") + ")"
    )
}
