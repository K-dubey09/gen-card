package com.gencard.mobile

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Manages OCR language packs ("models") in LOCAL STORAGE.
 *
 * Design (per requirement):
 *  - Models are NEVER bundled with the APK.
 *  - Each pack is downloaded exactly once into `filesDir/tessdata/` — device
 *    persistent storage, NOT RAM. Closing the app or rebooting never erases it;
 *    only an explicit uninstall (or the Delete button) removes it.
 *  - On every recognition job the pack is loaded from local storage into RAM
 *    (TessBaseAPI.init), and unloaded again when the job finishes or the system
 *    is under memory pressure — see [OcrEngine] and [App.onTrimMemory].
 *
 * Source: tesseract-ocr/tessdata_fast (Apache-2.0 licensed LSTM packs, small
 * and fast — ideal for on-device work).
 */
object ModelStore {

    data class Lang(val code: String, val label: String, val url: String, val approxBytes: Long = -1L)

    private const val BASE = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main"

    val LANGS: List<Lang> = listOf(
        Lang("eng", "English (recommended)", "$BASE/eng.traineddata"),
        Lang("hin", "Hindi", "$BASE/hin.traineddata"),
        Lang("ben", "Bengali", "$BASE/ben.traineddata"),
        Lang("urk", "Urdu", "$BASE/urk.traineddata"),
        Lang("ara", "Arabic", "$BASE/ara.traineddata"),
        Lang("chi_sim", "Chinese (Simplified)", "$BASE/chi_sim.traineddata"),
        Lang("chi_tra", "Chinese (Traditional)", "$BASE/chi_tra.traineddata"),
        Lang("jpn", "Japanese", "$BASE/jpn.traineddata"),
        Lang("kor", "Korean", "$BASE/kor.traineddata"),
        Lang("spa", "Spanish", "$BASE/spa.traineddata"),
        Lang("fra", "French", "$BASE/fra.traineddata"),
        Lang("deu", "German", "$BASE/deu.traineddata"),
        Lang("ita", "Italian", "$BASE/ita.traineddata"),
        Lang("por", "Portuguese", "$BASE/por.traineddata"),
        Lang("nld", "Dutch", "$BASE/nld.traineddata"),
        Lang("rus", "Russian", "$BASE/rus.traineddata"),
        Lang("tam", "Tamil", "$BASE/tam.traineddata"),
        Lang("tel", "Telugu", "$BASE/tel.traineddata"),
        Lang("mar", "Marathi", "$BASE/mar.traineddata"),
        Lang("guj", "Gujarati", "$BASE/guj.traineddata")
    )

    fun tessdataDir(ctx: Context): File = File(ctx.filesDir, "tessdata")

    fun ensureDirs(ctx: Context) {
        tessdataDir(ctx).mkdirs()
    }

    fun fileFor(ctx: Context, code: String): File = File(tessdataDir(ctx), "$code.traineddata")

    fun isDownloaded(ctx: Context, code: String): Boolean {
        val f = fileFor(ctx, code)
        // A real traineddata pack is always > 100 KB; smaller files are error bodies.
        return f.exists() && f.length() > 100_000L
    }

    fun downloadedCodes(ctx: Context): List<String> =
        tessdataDir(ctx).listFiles()
            ?.filter { it.name.endsWith(".traineddata") && it.length() > 100_000L }
            ?.map { it.name.removeSuffix(".traineddata") }
            ?.sorted()
            ?: emptyList()

    fun delete(ctx: Context, code: String) {
        fileFor(ctx, code).delete()
    }

    fun langByCode(code: String): Lang =
        LANGS.firstOrNull { it.code == code } ?: Lang(code, code, "$BASE/$code.traineddata")

    /** Human readable size in MB. */
    fun sizeMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1) String.format("%.1f MB", mb) else "${bytes / 1024} KB"
    }

    // ── persistent download status (survives process death) ──────────────
    //
    // The Models tab is built ONCE and then updated in place (to stop the
    // flicker/scroll-jumps). These prefs give the UI a durable "paused" /
    // "failed: …" state that WorkManager alone cannot answer after a restart,
    // so a card never silently falls back to "Not downloaded".

    private const val PREFS = "model_status"
    private const val KEY_STATUS = "status_json"   // code → {"state":…, "msg":…}
    private const val KEY_SIZES = "remote_json"    // code → known remote bytes
    private const val KEY_BUNDLE_SIZES = "bundle_sizes_json" // "<bundle>/<file>" → verified bytes

    enum class DlState { QUEUED, DOWNLOADING, PAUSED, FAILED }

    fun setDownloadStatus(ctx: Context, code: String, state: DlState?, msg: String = "") {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_STATUS, "{}") ?: "{}")
        if (state == null) {
            obj.remove(code)
        } else {
            obj.put(
                code,
                JSONObject().put("state", state.name).put("msg", msg)
            )
        }
        p.edit().putString(KEY_STATUS, obj.toString()).apply()
    }

    /** Returns (state, msg) or null when no persistent state is stored. */
    fun getDownloadStatus(ctx: Context, code: String): Pair<DlState, String>? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_STATUS, "{}") ?: "{}")
        val o = obj.optJSONObject(code) ?: return null
        val st = o.optString("state")
        val state = DlState.entries.firstOrNull { it.name == st } ?: return null
        return state to o.optString("msg")
    }

    /** Cache a learned remote size (HEAD / Content-Length) across restarts. */
    fun cacheRemoteSize(ctx: Context, code: String, bytes: Long) {
        if (bytes <= 0) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_SIZES, "{}") ?: "{}")
        obj.put(code, bytes)
        p.edit().putString(KEY_SIZES, obj.toString()).apply()
    }

    fun cachedRemoteSize(ctx: Context, code: String): Long? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_SIZES, "{}") ?: "{}")
        val v = obj.optLong(code, -1L)
        return if (v > 0) v else null
    }

    // ── runtime size overrides (upstream files can change) ────────────────
    //
    // The catalog's byte counts are build-time constants. HuggingFace can
    // re-publish a model file (it happened to MiniLM's model.onnx: the file
    // changed by 1,400 bytes), after which a strict "== catalog size" check
    // would fail FOREVER even for a perfect download. When the downloader
    // completes a file whose server-verified size differs from the catalog,
    // it stores the verified size here and every check (isComplete, repair,
    // progress) then uses the live value — the card self-heals instead of
    // getting bricked by a stale constant.

    /** Server-verified size for <bundleCode>/<relPath>, or 0 when not overridden. */
    fun bundleSizeOverride(ctx: Context, bundleCode: String, relPath: String): Long {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_BUNDLE_SIZES, "{}") ?: "{}")
        return obj.optLong("$bundleCode/$relPath", 0L)
    }

    /** Persist a server-verified size (called after a clean download). */
    fun setBundleSizeOverride(ctx: Context, bundleCode: String, relPath: String, bytes: Long) {
        if (bytes <= 0) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_BUNDLE_SIZES, "{}") ?: "{}")
        obj.put("$bundleCode/$relPath", bytes)
        p.edit().putString(KEY_BUNDLE_SIZES, obj.toString()).apply()
    }

    /** Drop overrides of one bundle (used by Delete so checks reset to catalog). */
    fun clearBundleSizeOverrides(ctx: Context, bundleCode: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_BUNDLE_SIZES, "{}") ?: "{}")
        val keys = mutableListOf<String>()
        val it0 = obj.keys()
        while (it0.hasNext()) { val k = it0.next(); if (k.startsWith("$bundleCode/")) keys.add(k) }
        keys.forEach { obj.remove(it) }
        p.edit().putString(KEY_BUNDLE_SIZES, obj.toString()).apply()
    }

    // ── .part helpers (pause / resume support) ───────────────────────────

    /** Sum of partial-download bytes kept for [file] (a resumed .part). */
    fun partBytes(target: File): Long {
        val part = File(target.parentFile, target.name + ".part")
        return if (part.exists()) part.length() else 0L
    }

    /** Deletes the .part file belonging to [target] (full cancel). */
    fun deletePart(target: File) {
        File(target.parentFile, target.name + ".part").delete()
    }

    // ── cancel intent (Pause keeps .part files / Cancel discards them) ────
    //
    // The UI cancels through WorkManager; the worker's cancellation handler
    // reads this flag to decide whether to keep the resumable .part files
    // (Pause) or wipe them (Cancel). Survives process death.

    private const val KEY_CANCEL = "cancel_json"   // code → "keep" | "delete"

    fun requestCancel(ctx: Context, code: String, deleteParts: Boolean) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_CANCEL, "{}") ?: "{}")
        obj.put(code, if (deleteParts) "delete" else "keep")
        p.edit().putString(KEY_CANCEL, obj.toString()).apply()
    }

    fun cancelWantsDelete(ctx: Context, code: String): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_CANCEL, "{}") ?: "{}")
        return obj.optString(code, "keep") == "delete"
    }

    fun clearCancelRequest(ctx: Context, code: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val obj = JSONObject(p.getString(KEY_CANCEL, "{}") ?: "{}")
        obj.remove(code)
        p.edit().putString(KEY_CANCEL, obj.toString()).apply()
    }

    /** HEAD request for the pack size shown in the UI (null when offline). */
    suspend fun remoteSize(url: String): Long? = withContext(Dispatchers.IO) {
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "GenCard-Mobile/1.0 (Android; model-downloader)")
            val len = c.contentLengthLong
            c.disconnect()
            if (len > 0) len else remoteSizeByRange(url)
        } catch (e: Exception) {
            Log.w(TAG, "HEAD ${url.substringAfterLast('/')}: ${e.message}")
            remoteSizeByRange(url)
        }
    }

    /**
     * Fallback size probe: a 1-byte Range GET. CDNs that refuse HEAD or
     * redirect with signed URLs (HuggingFace's xet bridge) still answer with
     * `content-range: bytes 0-0/<TOTAL>`, which gives the true remote size.
     */
    private fun remoteSizeByRange(url: String): Long? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "GenCard-Mobile/1.0 (Android; model-downloader)")
        c.setRequestProperty("Range", "bytes=0-0")
        val total = Regex("bytes\\s+0-0/(\\d+)", RegexOption.IGNORE_CASE)
            .find(c.getHeaderField("Content-Range") ?: "")?.groupValues?.get(1)?.toLongOrNull()
        c.disconnect()
        total
    } catch (e: Exception) {
        Log.w(TAG, "range-probe ${url.substringAfterLast('/')}: ${e.message}")
        null
    }

    private const val TAG = "ModelStore"
}
