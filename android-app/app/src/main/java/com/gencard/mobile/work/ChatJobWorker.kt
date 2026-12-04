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
import com.gencard.mobile.chat.ChatStreamBus
import com.gencard.mobile.chat.ChatTags
import com.gencard.mobile.chat.StreamHarness
import com.gencard.mobile.graphrag.GraphRag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/**
 * One CHAT TURN, run as a chained background job so every send is processed
 * serially and survives app close — the full on-device pipeline:
 *
 *   1. user message persisted (ChatStore)
 *   2. attachment? → ChatIngest: intelligent parse (direct text / DOCX+media /
 *      PDF text layer + OCR chain / image OCR chain), DKR built
 *   3. parsed text → MiniLM embeddings + DETERMINISTIC graph build (no SLM,
 *      ~seconds) → GraphRAG knowledge graph — indexed ONCE per document
 *   4. GraphRag.retrieveAcross(query) → cited context pack
 *   5. Qwen2.5-1.5B answers through the WARM KV session — the model stays
 *      loaded between turns and tokens stream as they decode
 *      (LlmEngine.chatTurnStreaming)
 *   6. StreamHarness splits the stream: prose streams into the chat bubble;
 *      card/poster tags become PLACEHOLDER chips, their bodies are chunked
 *      in the background and parsed on completion; posters render to PNG IN
 *      PARALLEL while the prose keeps streaming
 *   7. everything saved (conversation JSON + outputs) → notification
 *
 * Interruptible: the chat's Stop button flips ChatStreamBus.cancelRequested
 * — the turn finalizes within ~200 ms with everything decoded so far kept,
 * and the user can immediately ask a new question (turns run serially).
 *
 * If any stage fails the user still gets a visible chat message describing
 * what to do — the chat never dies silently.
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

            // ── 3. retrieval ─────────────────────────────────────────────────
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

            // WARM KV SESSIONS: the conversation lives in the session's KV
            // cache — the history is re-sent ONLY when the session is (re)built
            // (first turn after app start, window overflow, after a Stop).
            val firstTurn = !LlmEngine.hasSession(convId)
            val history = ChatModels.historyDigest(
                ChatStore.load(ctx, convId)?.messages
                    ?.filter { it.id != genMsgId && it.id != pendingMsgId }
                    ?: conv.messages,
                maxChars = 700
            )
            val attDigest = attRef?.let {
                ChatEngine.attachmentDigestOf(it, packed?.chunks?.firstOrNull()?.text ?: "")
            }
            val prompt = ChatEngine.buildTurnPrompt(
                history = if (firstTurn) history else "",
                graphContext = packed?.context,
                attachmentDigest = attDigest,
                userText = text.ifBlank { "Summarize the attached document for me." }
            )

            // ── 4. STREAMING generation ──────────────────────────────────────
            var cancelled = false
            val finalSegs = ArrayList<ChatModels.ReplySegment>()
            val finalCards = ArrayList<CardSanitizer.Card>()
            val finalImages = ArrayList<String>()
            // the decoder thread (text deltas) and the parallel poster render
            // jobs (segment completion) mutate the SAME lists — every access
            // is guarded by this monitor
            val segLock = Any()

            coroutineScope {
                val renderJobs = mutableListOf<Job>()
                val renderGate = Semaphore(2)        // max 2 poster renders at once
                var lastPersist = 0L
                var openKind = ""                    // kind of the tag currently open

                /** Durable snapshot of the in-flight reply (atomic save). */
                fun runSnapshotSync(done: Boolean) {
                    try {
                        val segs: List<ChatModels.ReplySegment>
                        val cards: List<CardSanitizer.Card>
                        val imgs: List<String>
                        synchronized(segLock) {
                            segs = finalSegs.toList()
                            cards = finalCards.toList()
                            imgs = finalImages.toList()
                        }
                        val convNow = ChatStore.load(ctx, convId) ?: return
                        val snap = ChatModels.ChatMessage(
                            id = genMsgId,
                            role = ChatModels.Role.ASSISTANT,
                            text = segs.filter { it.t == "text" }
                                .joinToString("\n\n") { it.v.trim() }
                                .ifBlank { if (done) "(the model returned only rich content)" else "" },
                            cards = cards,
                            images = imgs,
                            segments = segs,
                            tsMs = System.currentTimeMillis(),
                            stage = if (done) "" else "Streaming…"
                        )
                        ChatStore.save(
                            ctx,
                            convNow.copy(
                                messages = ChatModels.trim(
                                    convNow.messages.filter { it.id != genMsgId } + snap
                                )
                            )
                        )
                    } catch (_: Throwable) {
                    }
                }

                fun persistThrottled() {
                    val now = System.currentTimeMillis()
                    if (now - lastPersist < 900) return
                    lastPersist = now
                    runSnapshotSync(done = false)
                }

                /** Safety net: a dangling pending segment becomes explanatory text. */
                fun finalizePending() {
                    synchronized(segLock) {
                        for (i in finalSegs.indices) {
                            if (finalSegs[i].t == "pending") {
                                finalSegs[i] = ChatModels.ReplySegment(
                                    t = "text",
                                    v = "(a " + finalSegs[i].kind +
                                        " was still being written when this answer stopped)"
                                )
                            }
                        }
                    }
                }

                // ONE harness session for the whole reply — the state machine
                // must live across token deltas
                val harness = StreamHarness.Session { ev ->
                    when (ev) {
                        is StreamHarness.Event.TextDelta -> {
                            synchronized(segLock) {
                                val last = finalSegs.lastOrNull()
                                if (last != null && last.t == "text") {
                                    finalSegs[finalSegs.size - 1] =
                                        last.copy(v = last.v + ev.text)
                                } else {
                                    finalSegs.add(ChatModels.ReplySegment(t = "text", v = ev.text))
                                }
                            }
                            ChatStreamBus.publish(
                                ChatStreamBus.Ev.Token(convId, genMsgId, ev.text)
                            )
                            persistThrottled()
                        }
                        is StreamHarness.Event.TagStart -> {
                            synchronized(segLock) {
                                finalSegs.add(ChatModels.ReplySegment(t = "pending", kind = ev.kind))
                            }
                            openKind = ev.kind
                            ChatStreamBus.publish(
                                ChatStreamBus.Ev.TagOpen(convId, genMsgId, ev.id, ev.kind)
                            )
                        }
                        is StreamHarness.Event.TagChunk -> {
                            ChatStreamBus.publish(
                                ChatStreamBus.Ev.TagChunk(
                                    convId, genMsgId, ev.id, openKind, ev.chars
                                )
                            )
                        }
                        is StreamHarness.Event.TagEnd -> handleTagEnd(
                            this@coroutineScope,
                            ctx, ev, convId, genMsgId, segLock,
                            finalSegs, finalCards, finalImages,
                            renderJobs, renderGate
                        ) { runSnapshotSync(done = false) }
                    }
                }

                ChatStreamBus.beginTurn(convId)
                ChatStreamBus.publish(ChatStreamBus.Ev.Stage(convId, genMsgId, "Streaming…"))
                updateStage(ctx, convId, genMsgId, "Streaming…")

                try {
                    val result = LlmEngine.chatTurnStreaming(
                        ctx = ctx,
                        convId = convId,
                        systemPrompt = ChatEngine.SYSTEM_PROMPT,
                        userChunk = ChatEngine.turnChunk(prompt),
                        digestChunk = ChatEngine.digestChunk(history),
                        onDelta = { delta -> harness.feed(delta) },
                        shouldCancel = { ChatStreamBus.cancelRequested() }
                    )
                    cancelled = result.cancelled
                    // EOF flush: held-back prose + unclosed-tag salvage — events
                    // flow through the same collector above
                    harness.close()
                    finalizePending()
                    renderJobs.joinAll()
                } finally {
                    ChatStreamBus.endTurn()
                }
                runSnapshotSync(done = true)
            }

            // ── 5. persist the final assistant turn ──────────────────────────
            val segsFinal: List<ChatModels.ReplySegment>
            val cardsFinal: List<CardSanitizer.Card>
            val imagesFinal: List<String>
            synchronized(segLock) {
                finalizePendingSegs(finalSegs)
                segsFinal = finalSegs.toList()
                cardsFinal = finalCards.toList()
                imagesFinal = finalImages.toList()
            }
            val convNow = ChatStore.load(ctx, convId) ?: conv
            val replyText = segsFinal.filter { it.t == "text" }
                .joinToString("\n\n") { it.v.trim() }
            val finalMsg = ChatModels.ChatMessage(
                id = genMsgId,
                role = ChatModels.Role.ASSISTANT,
                text = replyText.ifBlank { "(the model returned only rich content)" },
                cards = cardsFinal,
                images = imagesFinal,
                segments = segsFinal,
                tsMs = System.currentTimeMillis(),
                stage = ""
            )
            ChatStore.save(
                ctx,
                convNow.copy(
                    messages = ChatModels.trim(
                        convNow.messages.filter { it.id != genMsgId } + finalMsg
                    )
                )
            )
            ChatStreamBus.publish(ChatStreamBus.Ev.Finished(convId, genMsgId, cancelled))

            HistoryStore.add(
                ctx, "chat", "Chat: ${convNow.title}",
                "turn answered on-device — Qwen2.5-1.5B (streamed)" +
                    (if (packed != null) " + GraphRAG" else "") +
                    (if (cardsFinal.isNotEmpty()) ", ${cardsFinal.size} card(s)" else "") +
                    (if (imagesFinal.isNotEmpty()) ", ${imagesFinal.size} image(s)" else "") +
                    (if (cancelled) " · stopped by user" else ""),
                imagesFinal
            )
            Notifications.done(ctx, Notifications.ID_CARDS, "Chat ready",
                if (cancelled) "Answer stopped — partial reply kept"
                else "Reply generated on-device")
            Result.success(workDataOf(KEY_OUT to genMsgId.toString()))
        } catch (t: Throwable) {
            ChatStreamBus.endTurn()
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

    /**
     * Tag-body completion — parse (with JSON salvage for unclosed tags),
     * update the ordered segments, publish to the UI and, for posters, kick
     * off the PARALLEL PNG render while prose keeps streaming.
     *
     * All segment/list mutations happen under [segLock]; the in-flight
     * render job re-locates its segment BY IDENTITY (indexes can shift when
     * a later cards-array removes the pending slot).
     */
    private fun handleTagEnd(
        scope: CoroutineScope,
        ctx: Context,
        ev: StreamHarness.Event.TagEnd,
        convId: String,
        genMsgId: Long,
        segLock: Any,
        finalSegs: ArrayList<ChatModels.ReplySegment>,
        finalCards: ArrayList<CardSanitizer.Card>,
        finalImages: ArrayList<String>,
        renderJobs: MutableList<Job>,
        renderGate: Semaphore,
        onSegsChanged: () -> Unit
    ) {
        val body = ev.body.trim()
        val json = ChatTags.firstJsonObject(body)
            ?: StreamHarness.salvageJson(body)?.let { ChatTags.firstJsonObject(it) }
        val bus = ChatStreamBus

        /** The pending placeholder segment this TagEnd belongs to. */
        val pendingSeg: ChatModels.ReplySegment? = synchronized(segLock) {
            finalSegs.firstOrNull { it.t == "pending" }
        }

        fun locate(seg: ChatModels.ReplySegment?): Int =
            if (seg == null) -1 else finalSegs.indexOfFirst { it === seg }

        when (ev.kind) {
            "poster" -> {
                if (json == null) {
                    synchronized(segLock) {
                        val idx = locate(pendingSeg)
                        if (idx >= 0) finalSegs[idx] = ChatModels.ReplySegment(t = "text", v = body)
                    }
                    bus.publish(
                        ChatStreamBus.Ev.TagDone(convId, genMsgId, ev.id, "poster", null, null, body)
                    )
                    onSegsChanged()
                    return
                }
                val spec = ChatTags.parsePoster(json)
                bus.publish(
                    ChatStreamBus.Ev.TagDone(convId, genMsgId, ev.id, "poster", null, spec, null)
                )
                // PARALLEL RENDER — the prose keeps streaming while WebView draws
                renderJobs += scope.launch(Dispatchers.IO) {
                    renderGate.withPermit {
                        try {
                            val html = ChatTags.posterHtml(spec)
                            val bmp = HtmlRenderer.render(ctx, html, 1080)
                            val f = File(
                                Outputs.outputsDir(ctx),
                                Outputs.uniqueName("chat-poster", "png")
                            )
                            f.outputStream().use {
                                bmp.compress(Bitmap.CompressFormat.PNG, 95, it)
                            }
                            Outputs.publishToDownloads(ctx, f, "image/png")
                            bmp.recycle()
                            synchronized(segLock) {
                                val idx = locate(pendingSeg)
                                if (idx >= 0) {
                                    finalSegs[idx] = ChatModels.ReplySegment(
                                        t = "poster", image = f.absolutePath
                                    )
                                } else {
                                    finalSegs.add(
                                        ChatModels.ReplySegment(t = "poster", image = f.absolutePath)
                                    )
                                }
                                finalImages.add(f.absolutePath)
                            }
                            bus.publish(
                                ChatStreamBus.Ev.TagImage(convId, genMsgId, ev.id, f.absolutePath)
                            )
                            onSegsChanged()
                        } catch (t: Throwable) {
                            synchronized(segLock) {
                                val idx = locate(pendingSeg)
                                if (idx >= 0) {
                                    finalSegs[idx] = ChatModels.ReplySegment(
                                        t = "text", v = "(poster render failed: ${t.message})"
                                    )
                                }
                            }
                            bus.publish(
                                ChatStreamBus.Ev.TagDone(
                                    convId, genMsgId, ev.id, "poster",
                                    null, null, "(poster render failed)"
                                )
                            )
                            onSegsChanged()
                        }
                    }
                }
            }
            "card", "cards" -> {
                synchronized(segLock) {
                    val idx = locate(pendingSeg)
                    if (json == null) {
                        if (idx >= 0) finalSegs[idx] = ChatModels.ReplySegment(t = "text", v = body)
                        bus.publish(
                            ChatStreamBus.Ev.TagDone(convId, genMsgId, ev.id, ev.kind, null, null, body)
                        )
                    } else if (ev.kind == "card") {
                        val c = CardSanitizer.sanitize(json)
                        if (c != null) {
                            finalCards.add(c)
                            if (idx >= 0) {
                                finalSegs[idx] = ChatModels.ReplySegment(
                                    t = "card", cardIndex = finalCards.size - 1
                                )
                            } else {
                                finalSegs.add(
                                    ChatModels.ReplySegment(
                                        t = "card", cardIndex = finalCards.size - 1
                                    )
                                )
                            }
                            bus.publish(
                                ChatStreamBus.Ev.TagDone(convId, genMsgId, ev.id, "card", c, null, null)
                            )
                        } else {
                            if (idx >= 0) finalSegs[idx] =
                                ChatModels.ReplySegment(t = "text", v = body)
                            bus.publish(
                                ChatStreamBus.Ev.TagDone(
                                    convId, genMsgId, ev.id, "card", null, null, body
                                )
                            )
                        }
                    } else {
                        val cs = CardSanitizer.parseCards(json.toString())
                        if (cs.isNotEmpty()) {
                            if (idx >= 0 && finalSegs[idx].t == "pending") finalSegs.removeAt(idx)
                            for (c in cs) {
                                finalCards.add(c)
                                finalSegs.add(
                                    ChatModels.ReplySegment(
                                        t = "card", cardIndex = finalCards.size - 1
                                    )
                                )
                            }
                            bus.publish(
                                ChatStreamBus.Ev.TagDone(
                                    convId, genMsgId, ev.id, "cards", cs.first(), null, null
                                )
                            )
                        } else {
                            if (idx >= 0) finalSegs[idx] =
                                ChatModels.ReplySegment(t = "text", v = body)
                            bus.publish(
                                ChatStreamBus.Ev.TagDone(
                                    convId, genMsgId, ev.id, "cards", null, null, body
                                )
                            )
                        }
                    }
                }
                onSegsChanged()
            }
        }
    }

    private fun finalizePendingSegs(segs: ArrayList<ChatModels.ReplySegment>) {
        for (i in segs.indices) {
            if (segs[i].t == "pending") {
                segs[i] = ChatModels.ReplySegment(
                    t = "text",
                    v = "(a " + segs[i].kind + " was still being written when this answer stopped)"
                )
            }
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
