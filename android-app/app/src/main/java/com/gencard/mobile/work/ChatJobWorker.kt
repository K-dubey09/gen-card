package com.gencard.mobile.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.gencard.mobile.CardSanitizer
import com.gencard.mobile.HtmlRenderer
import com.gencard.mobile.HistoryStore
import com.gencard.mobile.LlmEngine
import com.gencard.mobile.ModelCatalog
import com.gencard.mobile.Notifications
import com.gencard.mobile.Outputs
import com.gencard.mobile.Query
import com.gencard.mobile.chat.ChatEngine
import com.gencard.mobile.chat.ChatIngest
import com.gencard.mobile.chat.ChatModels
import com.gencard.mobile.chat.ChatStore
import com.gencard.mobile.chat.ChatTags
import com.gencard.mobile.graphrag.GraphRag
import com.gencard.mobile.graphrag.GraphStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * One CHAT TURN, run as a chained background job so every send is processed
 * serially and survives app close — the full on-device pipeline:
 *
 *   1. user message persisted (ChatStore)
 *   2. attachment? → ChatIngest: intelligent parse (direct text / DOCX+media /
 *      PDF text layer + OCR chain / image OCR chain), embedded images OCR'd
 *      and saved as PNGs, DKR built
 *   3. parsed text → MiniLM embeddings + DETERMINISTIC graph build (no SLM,
 *      ~seconds) → GraphRAG knowledge graph (chunks, entities, relations,
 *      communities) — persisted across turns, indexed once per document
 *   4. GraphRag.retrieveAcross(query) → cited context pack
 *   5. Qwen2.5-1.5B answers with the TAG PROTOCOL (ChatML system prompt)
 *   6. ChatTags.parseReply → cards rendered natively in the chat, poster
 *      specs rendered to PNG by the on-device HTML renderer and shown inline
 *   7. everything saved (conversation JSON + outputs) → notification
 *
 * If any stage fails the user still gets a visible chat message describing
 * what to do (download a model, retry, …) — the chat never dies silently.
 */
class ChatJobWorker(ctx: Context, params: WorkerParameters) :
    CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val n = Notifications.buildProgress(
            applicationContext, Notifications.CH_JOBS,
            "Chat", "Preparing…"
        )
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(Notifications.ID_CARDS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(Notifications.ID_CARDS, n)
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val convId = inputData.getString(KEY_CONV) ?: return Result.failure()
        val text = inputData.getString(KEY_TEXT) ?: ""
        val attUri = inputData.getString(KEY_URI)
        val attName0 = inputData.getString(KEY_NAME) ?: ""
        val userMsgId = inputData.getLong(KEY_MSGID, 0L)

        // ── 0. SLM readiness — the model IS the chat ────────────────────────
        if (!ModelCatalog.isComplete(ctx, ModelCatalog.LLM)) {
            failVisibly(ctx, convId,
                "The local SLM isn't downloaded yet — get Qwen2.5-1.5B-Instruct in the " +
                    "Models tab (~1.5 GB, one-time). Chat activates the moment it lands.")
            return Result.failure()
        }

        var pendingMsgId = 0L
        var attRef: ChatModels.AttachmentRef? = null

        return try {
            setForeground(getForegroundInfo())

            // resolve the attachment display name from the resolver when the
            // UI did not pass one (blank = no attachment)
            val attName = if (!attUri.isNullOrBlank())
                attName0.ifBlank {
                    Query.nameOf(ctx, android.net.Uri.parse(attUri)) ?: "file"
                }
            else ""

            // ── 1. persist the user turn ─────────────────────────────────────
            val conv0 = ChatStore.load(ctx, convId) ?: ChatStore.newConversation().copy(id = convId)
            // the UI may have already persisted this user message (same id) —
            // then keep it; otherwise append (covers sends from notifications etc.)
            val alreadyThere = userMsgId != 0L && conv0.messages.any { it.id == userMsgId }
            var conv = if (alreadyThere) conv0 else conv0.copy(
                messages = conv0.messages + ChatModels.ChatMessage(
                    id = if (userMsgId != 0L) userMsgId else nextId(),
                    role = ChatModels.Role.USER,
                    text = text,
                    tsMs = System.currentTimeMillis()
                )
            )
            ChatStore.save(ctx, conv)

            // ── 2. attachment? parse + index ─────────────────────────────────
            if (!attUri.isNullOrBlank()) {
                val uri = android.net.Uri.parse(attUri)
                val parsePendingId = ensurePending(
                    ctx, convId, nextId(),
                    "Parsing ${Query.nameOf(ctx, uri) ?: attName}…"
                )
                pendingMsgId = parsePendingId
                Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                    "Chat", "Parsing $attName…")

                val parsed = ChatIngest.parse(ctx, uri, attName) { stage ->
                    Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                        "Chat", stage)
                }
                if (parsed.text.isBlank() && parsed.imageFiles.isEmpty()) {
                    throw IllegalStateException(
                        "Nothing readable found in $attName — it may be empty or a format I can't parse yet."
                    )
                }

                // index into GraphRAG (MiniLM + deterministic extraction, SLM-free) — needs the embedder
                var indexed = false
                if (ModelCatalog.isComplete(ctx, ModelCatalog.EMBEDDER)) {
                    Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                        "Chat", "Building knowledge graph…")
                    updateStage(ctx, convId, pendingMsgId, "Indexing into GraphRAG (fast, no SLM)…")
                    try {
                        GraphRag.indexDocument(
                            ctx = ctx,
                            docName = parsed.name.substringBeforeLast('.'),
                            fullText = parsed.text,
                            dkr = parsed.dkr
                        ) { stage, done, total ->
                            val msg = if (total > 1) "$stage — $done/$total" else stage
                            Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                                "Chat", msg)
                        }
                        indexed = true
                    } catch (t: Throwable) {
                        // indexing is an enhancement — chat continues without it
                        Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                            "Chat", "(GraphRAG indexing skipped: ${t.message})")
                    }
                } else {
                    Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                        "Chat", "(no MiniLM embedder — document not indexed; download it in Models tab)")
                }

                attRef = ChatModels.AttachmentRef(
                    name = attName,
                    kind = parsed.kind,
                    pages = parsed.pages,
                    chars = parsed.text.length,
                    images = parsed.imageFiles.size,
                    engines = parsed.enginesUsed.toList(),
                    indexed = indexed,
                    note = parsed.chainLine
                )

                // assistant parse-report message (attachments + provenance visible in chat)
                val report = ChatModels.ChatMessage(
                    id = nextId(),
                    role = ChatModels.Role.ASSISTANT,
                    text = buildString {
                        append("Parsed ")
                        append("\"${parsed.name}\" (${parsed.kind}): ")
                        append(if (parsed.kind == "docx") "${parsed.pages} paragraphs" else "${parsed.pages} page(s)/part(s)")
                        append(", ${parsed.text.length} chars")
                        if (parsed.imageFiles.isNotEmpty()) append(", ${parsed.imageFiles.size} embedded image(s) OCR'd")
                        append(".\nRead via: ${parsed.chainLine}.")
                        append(if (indexed) " Indexed into the GraphRAG knowledge graph — ask me anything about it."
                        else " Not indexed (MiniLM missing) — I can still discuss the text directly.")
                    },
                    images = parsed.imageFiles,
                    attachment = attRef,
                    tsMs = System.currentTimeMillis()
                )
                conv = conv.copy(
                    messages = ChatModels.trim(
                        conv.messages.filter { it.id != parsePendingId } + report
                    )
                )
                ChatStore.save(ctx, conv)
            }

            // ── 3. retrieval + generation ────────────────────────────────────
            val genMsgId = nextId()
            ensurePending(ctx, convId, genMsgId, "Retrieving context…")
            Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                "Chat", "Retrieving context…")

            val packed = withContext(Dispatchers.IO) {
                try {
                    GraphRag.retrieveAcross(ctx, text.ifBlank { attName.ifBlank { "documents" } })
                } catch (_: Throwable) {
                    null
                }
            }

            updateStage(ctx, convId, genMsgId, "Thinking with Qwen2.5-1.5B…")
            Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                "Chat", "Thinking…")

            val history = ChatModels.historyDigest(
                conv.messages.filter { it.id != genMsgId && it.id != pendingMsgId },
                maxChars = 600
            )
            val attDigest = attRef?.let {
                ChatEngine.attachmentDigestOf(it, packed?.chunks?.firstOrNull()?.text ?: "")
            }
            val prompt = ChatEngine.buildTurnPrompt(
                history = history,
                graphContext = packed?.context,
                attachmentDigest = attDigest,
                userText = text.ifBlank { "Summarize the attached document for me." }
            )

            val raw = LlmEngine.run {
                ensure(ctx)
                try { chat(ChatEngine.SYSTEM_PROMPT, prompt, temperature = 0.5f) }
                finally { release("chat turn done") }
            }

            // ── 4. render the reply: tags → rich blocks ─────────────────────
            val segments = ChatTags.parseReply(raw)
            val replyText = segments.filterIsInstance<ChatTags.Segment.Text>()
                .joinToString("\n\n") { it.text.trim() }
                .ifBlank { raw.substringBefore("<card").substringBefore("<poster").trim() }
            val cards = segments.filterIsInstance<ChatTags.Segment.CardSeg>().map { it.card }
            val posters = segments.filterIsInstance<ChatTags.Segment.PosterSeg>()

            val posterFiles = mutableListOf<String>()
            withContext(Dispatchers.IO) {
                posters.take(1).forEachIndexed { i, p ->
                    Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
                        "Chat", "Rendering poster…")
                    val html = ChatTags.posterHtml(p.spec)
                    val bmp = HtmlRenderer.render(ctx, html, 1080)
                    try {
                        val f = File(Outputs.outputsDir(ctx), Outputs.uniqueName("chat-poster", "png"))
                        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
                        Outputs.publishToDownloads(ctx, f, "image/png")
                        posterFiles.add(f.absolutePath)
                    } finally {
                        bmp.recycle()
                    }
                }
            }

            // ── 5. persist the assistant turn ────────────────────────────────
            val convNow = ChatStore.load(ctx, convId) ?: conv
            val finalMsg = ChatModels.ChatMessage(
                id = genMsgId,
                role = ChatModels.Role.ASSISTANT,
                text = replyText.ifBlank { "(the model returned only rich content)" },
                cards = cards,
                images = posterFiles,
                tsMs = System.currentTimeMillis(),
                stage = ""
            )
            // replace the pending placeholder (same id) with the final reply
            ChatStore.save(
                ctx,
                convNow.copy(
                    messages = ChatModels.trim(
                        convNow.messages.filter { it.id != genMsgId } + finalMsg
                    )
                )
            )

            HistoryStore.add(
                ctx, "chat", "Chat: ${convNow.title}",
                "turn answered on-device — Qwen2.5-1.5B${if (packed != null) " + GraphRAG" else ""}" +
                    (if (cards.isNotEmpty()) ", ${cards.size} card(s)" else "") +
                    (if (posterFiles.isNotEmpty()) ", ${posterFiles.size} image(s)" else ""),
                posterFiles
            )
            Notifications.done(ctx, Notifications.ID_CARDS, "Chat ready",
                "Reply generated on-device")
            Result.success(workDataOf(KEY_OUT to genMsgId.toString()))
        } catch (t: Throwable) {
            LlmEngine.release("chat turn failed")
            failVisibly(ctx, convId,
                when {
                    t.message?.contains("MiniLM", true) == true -> t.message!!
                    else -> "Sorry — this turn failed: ${t.message ?: "unknown error"}. " +
                        "Check the Models tab for required downloads and try again."
                }
            )
            Result.failure()
        }
    }

    // ── pending-message helpers (live progress INSIDE the chat) ──────────────

    /** Creates (or refreshes) the IN-PROGRESS assistant bubble the user sees. */
    private fun ensurePending(ctx: Context, convId: String, id: Long, stage: String): Long {
        val conv = ChatStore.load(ctx, convId) ?: return id
        val exists = conv.messages.any { it.id == id }
        val msgs = if (exists) {
            conv.messages.map { if (it.id == id) it.copy(stage = stage) else it }
        } else {
            conv.messages + ChatModels.ChatMessage(
                id = id,
                role = ChatModels.Role.ASSISTANT,
                text = "",
                stage = stage,
                tsMs = System.currentTimeMillis()
            )
        }
        ChatStore.save(ctx, conv.copy(messages = ChatModels.trim(msgs)))
        return id
    }

    private fun updateStage(ctx: Context, convId: String, msgId: Long, stage: String) {
        val conv = ChatStore.load(ctx, convId) ?: return
        val msgs = conv.messages.map { if (it.id == msgId) it.copy(stage = stage) else it }
        ChatStore.save(ctx, conv.copy(messages = msgs))
        Notifications.progress(ctx, Notifications.CH_JOBS, Notifications.ID_CARDS,
            "Chat", stage)
    }

    private fun failVisibly(ctx: Context, convId: String, message: String) {
        try {
            val conv = ChatStore.load(ctx, convId) ?: return
            // one final error bubble; pending placeholders are dropped
            val msgs = conv.messages.filter { !it.isPending } + ChatModels.ChatMessage(
                id = nextId(),
                role = ChatModels.Role.ASSISTANT,
                text = message,
                tsMs = System.currentTimeMillis()
            )
            ChatStore.save(ctx, conv.copy(messages = ChatModels.trim(msgs)))
            Notifications.done(ctx, Notifications.ID_CARDS, "Chat failed", message.take(120))
        } catch (_: Throwable) {
        }
    }

    private fun nextId(): Long = System.currentTimeMillis() * 1000 +
        (0..999).random().toLong().let { if (it < 0) -it else it } % 1000

    companion object {
        const val KEY_CONV = "conv"
        const val KEY_TEXT = "text"
        const val KEY_URI = "uri"
        const val KEY_NAME = "name"
        const val KEY_MSGID = "msgid"
        const val KEY_OUT = "out"
        const val UNIQUE_NAME = "job-chat"

        /**
         * APPEND_OR_REPLACE ⇒ turns run SERIALLY (a send while one is
         * running joins the chain; a failed chain is replaced cleanly).
         * [userMsgId] lets the worker detect the message the UI already
         * persisted (no duplicate user bubbles).
         */
        fun enqueue(
            ctx: Context,
            convId: String,
            text: String,
            uri: String?,
            name: String?,
            userMsgId: Long = 0L
        ) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<ChatJobWorker>()
                    .addTag("chat")
                    .setInputData(
                        workDataOf(
                            KEY_CONV to convId,
                            KEY_TEXT to text,
                            KEY_URI to (uri ?: ""),
                            KEY_NAME to (name ?: ""),
                            KEY_MSGID to userMsgId
                        )
                    )
                    .build()
            )
        }
    }
}
