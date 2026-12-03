package com.gencard.mobile

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    /** HEAD request for the pack size shown in the UI (null when offline). */
    suspend fun remoteSize(url: String): Long? = withContext(Dispatchers.IO) {
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"
            c.connectTimeout = 8000
            c.readTimeout = 8000
            val len = c.contentLengthLong
            c.disconnect()
            if (len > 0) len else null
        } catch (e: Exception) {
            Log.w(TAG, "HEAD ${url.substringAfterLast('/')}: ${e.message}")
            null
        }
    }

    private const val TAG = "ModelStore"
}
