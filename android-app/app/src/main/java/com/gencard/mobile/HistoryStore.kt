package com.gencard.mobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local job history — a small JSON file in app-private storage (survives app
 * close / device reboot; cleared on uninstall together with outputs).
 */
object HistoryStore {

    private fun file(ctx: Context) = File(ctx.filesDir, "history.json")

    fun ensure(ctx: Context) {
        if (!file(ctx).exists()) file(ctx).writeText("[]")
    }

    @Synchronized
    fun add(
        ctx: Context,
        type: String,
        title: String,
        detail: String,
        outputs: List<String>
    ) {
        val prev = readArr(ctx)
        val entry = JSONObject()
            .put("id", System.currentTimeMillis())
            .put("type", type)
            .put("title", title)
            .put("detail", detail)
            .put("outputs", JSONArray(outputs))
            .put("createdAt", System.currentTimeMillis())
        val next = JSONArray()
        next.put(entry)
        for (i in 0 until minOf(prev.length(), 99)) next.put(prev.get(i))
        val tmp = File(ctx.filesDir, "history.json.tmp")
        tmp.writeText(next.toString(2))
        if (!tmp.renameTo(file(ctx))) file(ctx).writeText(next.toString(2))
    }

    @Synchronized
    fun list(ctx: Context): List<JSONObject> {
        val arr = readArr(ctx)
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun readArr(ctx: Context): JSONArray = try {
        JSONArray(file(ctx).takeIf { it.exists() }?.readText() ?: "[]")
    } catch (_: Exception) {
        JSONArray()
    }
}
