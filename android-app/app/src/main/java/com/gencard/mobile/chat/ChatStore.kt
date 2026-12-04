package com.gencard.mobile.chat

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Local chat persistence — one JSON file per conversation in
 * filesDir/chat/, same lifecycle rule as everything else in GenCard:
 * survives app close and reboot, erased only by explicit delete / uninstall.
 *
 * All writes are atomic (tmp file + rename) and synchronized per process.
 */
object ChatStore {

    private const val MAX_STORED = 200

    private fun dir(ctx: Context): File = File(ctx.filesDir, "chat").apply { mkdirs() }

    fun newId(): String = "c" + System.currentTimeMillis().toString(36) +
        (0 until 4).map { ('a' + (0..25).random()) }.joinToString("")

    fun newConversation(): ChatModels.Conversation =
        ChatModels.Conversation(
            id = newId(),
            title = "New chat",
            createdAtMs = System.currentTimeMillis(),
            messages = emptyList()
        )

    fun list(ctx: Context): List<ChatModels.Conversation> =
        dir(ctx).listFiles()?.filter { it.name.endsWith(".json") }
            ?.mapNotNull { f ->
                try { ChatModels.convFromJson(JSONObject(f.readText())) } catch (_: Exception) { null }
            }
            ?.sortedByDescending { it.createdAtMs }
            ?: emptyList()

    fun load(ctx: Context, id: String): ChatModels.Conversation? {
        val f = fileFor(ctx, id) ?: return null
        if (!f.exists()) return null
        return try { ChatModels.convFromJson(JSONObject(f.readText())) } catch (_: Exception) { null }
    }

    /** Save (create or update). Title auto-fixes from content when generic. */
    @Synchronized
    fun save(ctx: Context, conv: ChatModels.Conversation) {
        val fixed = if (conv.title == "New chat" && conv.messages.isNotEmpty())
            conv.copy(title = ChatModels.titleFor(conv.messages)) else conv
        val trimmed = fixed.copy(messages = ChatModels.trim(fixed.messages, MAX_STORED))
        val f = fileFor(ctx, conv.id) ?: return
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(ChatModels.convToJson(trimmed).toString(2))
        if (!tmp.renameTo(f)) f.writeText(ChatModels.convToJson(trimmed).toString(2))
    }

    fun delete(ctx: Context, id: String) {
        fileFor(ctx, id)?.delete()
    }

    private fun fileFor(ctx: Context, id: String): File? {
        if (id.isBlank()) return null
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return null // path-safety
        return File(dir(ctx), "$id.json")
    }
}
