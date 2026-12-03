package com.gencard.mobile.dkr

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Storage for Document Knowledge Representations — app-local storage
 * (filesDir/dkr/), same lifecycle rule as every model: saved once, never
 * erased by closing the app, deletable explicitly.
 *
 * The DKR is the traceable middle layer between OCR and GraphRAG: fixing a
 * structure/semantic bug later only means re-running the affected layer over
 * the stored JSON — the OCR evidence inside it stays untouched.
 */
object DkrStore {

    private const val TAG = "DkrStore"

    fun dir(ctx: Context): File = File(ctx.filesDir, "dkr").apply { mkdirs() }

    /** Saves a DKR under a unique, sortable name; returns the file (null on failure). */
    fun save(ctx: Context, docName: String, dkr: Dkr): File? = try {
        val safe = docName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]+"), "-").take(48)
        val f = File(dir(ctx), "dkr-$safe-${System.currentTimeMillis()}.json")
        f.writeText(dkr.toJsonString(pretty = true))
        Log.i(TAG, "DKR saved: ${f.name} (${dkr.elements.size} elements, " +
            "${dkr.relationships.size} relations)")
        f
    } catch (t: Throwable) {
        Log.w(TAG, "DKR save failed: ${t.message}")
        null
    }

    /** Most recent DKR for a document name (prefix match on the safe name). */
    fun latest(ctx: Context, docName: String): File? {
        val safe = docName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]+"), "-").take(48)
        return dir(ctx).listFiles()
            ?.filter { it.name.startsWith("dkr-$safe-") && it.name.endsWith(".json") }
            ?.maxByOrNull { it.lastModified() }
    }

    fun list(ctx: Context): List<File> =
        dir(ctx).listFiles()?.filter { it.name.endsWith(".json") }?.sortedByDescending { it.lastModified() }
            ?: emptyList()
}
