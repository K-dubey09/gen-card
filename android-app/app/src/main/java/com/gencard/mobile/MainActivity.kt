package com.gencard.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.gencard.mobile.chat.ChatStreamBus
import com.gencard.mobile.work.CardsJobWorker
import com.gencard.mobile.work.ChatJobWorker
import com.gencard.mobile.work.CreateJobWorker
import com.gencard.mobile.work.ModelDownloadWorker
import com.gencard.mobile.work.ReadJobWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class MainActivity : AppCompatActivity() {

    // ── views ─────────────────────────────────────────────────────────────
    private lateinit var tabChat: LinearLayout
    private lateinit var tabCreate: ScrollView
    private lateinit var tabRead: ScrollView
    private lateinit var tabCards: ScrollView
    private lateinit var tabModels: ScrollView
    private lateinit var tabHistory: ScrollView
    private lateinit var chatScroll: ScrollView
    private lateinit var llChatMessages: LinearLayout
    private lateinit var etChat: EditText
    private lateinit var tvChatDoc: TextView
    private lateinit var tvChatStatus: TextView
    private lateinit var spChatConv: Spinner
    private lateinit var rbHtml: RadioButton
    private lateinit var rbJson: RadioButton
    private lateinit var etContent: EditText
    private lateinit var tvPickedCreate: TextView
    private lateinit var spWidth: Spinner
    private lateinit var cbPng: CheckBox
    private lateinit var cbPdf: CheckBox
    private lateinit var tvCreateStatus: TextView
    private lateinit var tvPickedRead: TextView
    private lateinit var cbTextLayer: CheckBox
    private lateinit var cbOcr: CheckBox
    private lateinit var spEngine: Spinner
    private lateinit var tvReadStatus: TextView
    private lateinit var tvReadResult: TextView
    private lateinit var tvPickedCards: TextView
    private lateinit var etTopic: EditText
    private lateinit var spCount: Spinner
    private lateinit var tvCardsStatus: TextView
    private lateinit var llBundles: LinearLayout
    private lateinit var llHistory: LinearLayout

    // ── Models tab: stable cards ──────────────────────────────────────────
    //
    // Every downloadable item (AI model bundle or shared OCR language pack)
    // is ONE card that is created once and then updated IN PLACE. Progress
    // ticks never rebuild the list — that was the cause of the previous
    // flicker / "screen keeps jumping down" behaviour.

    /** One stable card = its views. Kept in [cards] keyed by download code. */
    private class DownloadableCard(
        val code: String,
        val root: LinearLayout,
        val status: TextView,
        val bar: ProgressBar,
        val pct: TextView,
        val buttons: LinearLayout
    )

    private enum class Phase { IDLE, QUEUED, DOWNLOADING, PAUSED, FAILED, DONE }

    private data class CardUi(
        val phase: Phase,
        val pct: Int,
        val line: String,
        val stored: Long = 0,
        val parts: Long = 0
    )

    private val cards = linkedMapOf<String, DownloadableCard>()
    private val workStates = ConcurrentHashMap<String, WorkInfo>() // code → latest WorkInfo
    private val expandedCodes = mutableSetOf<String>()        // expanded language sections
    private val pendingCodes = mutableSetOf<String>()
    private var updateScheduled = false
    private val uiTick = Handler(Looper.getMainLooper())
    private val remoteSizes = ConcurrentHashMap<String, Long>() // pack code → remote bytes
    private var headFetched = false

    // ── state ─────────────────────────────────────────────────────────────
    private var pickedCreate: Uri? = null
    private var pickedRead: Uri? = null
    private var pickedReadKind: String = "pdf"
    private var pickedCards: Uri? = null
    private var pickedCardsKind: String = "pdf"

    // ── Chat tab state ────────────────────────────────────────────────
    private var currentConv: com.gencard.mobile.chat.ChatModels.Conversation? = null
    private var pickedChat: Uri? = null
    private var pickedChatName: String = ""
    private val chatConvIds = mutableListOf<String>()

    /** Stop button — visible only while a reply is streaming. */
    private lateinit var btnChatStop: Button

    /** Throttled autoscroll while tokens arrive. */
    private var lastChatAutoscroll = 0L

    /**
     * Live streaming bubble registry: msgId → the views the token stream
     * updates in place (no full re-render per token). Populated by
     * [renderChat] for pending messages, used by [handleStreamEvent].
     */
    private class LiveBubble(
        val bubble: LinearLayout,
        var stageV: TextView?,
        var textV: TextView?,
        val tagViews: MutableMap<Int, View> = mutableMapOf()
    )

    private val liveBubbles = mutableMapOf<Long, LiveBubble>()

    private val pickChat =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                takePersistable(uri)
                pickedChat = uri
                pickedChatName = Query.nameOf(this, uri) ?: uri.lastPathSegment ?: "file"
                tvChatDoc.text = "Attached: $pickedChatName"
            }
        }

    private val notifPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val pickCreate =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                takePersistable(uri)
                pickedCreate = uri
                val name = Query.nameOf(this, uri) ?: uri.lastPathSegment ?: "file"
                tvPickedCreate.text = "Picked: $name"
                val isJson = name.lowercase().endsWith(".json")
                rbJson.isChecked = isJson
                rbHtml.isChecked = !isJson
            }
        }

    private val pickRead =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                takePersistable(uri)
                pickedRead = uri
                val name = Query.nameOf(this, uri) ?: uri.lastPathSegment ?: "file"
                pickedReadKind =
                    if (name.lowercase().endsWith(".pdf")) "pdf" else "image"
                tvPickedRead.text = "Picked: $name ($pickedReadKind)"
            }
        }

    private val pickCards =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                takePersistable(uri)
                pickedCards = uri
                val name = Query.nameOf(this, uri) ?: uri.lastPathSegment ?: "file"
                pickedCardsKind = when {
                    name.lowercase().endsWith(".pdf") -> "pdf"
                    name.lowercase().endsWith(".txt") || name.lowercase().endsWith(".md") -> "txt"
                    else -> "image"
                }
                tvPickedCards.text = "Picked: $name ($pickedCardsKind)"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        wireTabs()
        wireChatTab()
        wireCreateTab()
        wireReadTab()
        wireCardsTab()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        buildModelsTab()
        refreshHistory()
        observeWork()

        // Chat: resume the most recent conversation (or start fresh)
        currentConv = com.gencard.mobile.chat.ChatStore.list(this).firstOrNull()
            ?: com.gencard.mobile.chat.ChatStore.newConversation().also {
                com.gencard.mobile.chat.ChatStore.save(this, it)
            }
        refreshConvSpinner()
        renderChat()

        // LIVE STREAMING: tokens flow from the worker through ChatStreamBus —
        // the bubble updates in place; placeholders swap for cards/images as
        // the tag bodies complete; posters render in parallel and pop in.
        lifecycleScope.launch {
            ChatStreamBus.generatingConv.collect { g ->
                btnChatStop.visibility = if (g != null) View.VISIBLE else View.GONE
            }
        }
        lifecycleScope.launch {
            ChatStreamBus.events.collect { ev -> handleStreamEvent(ev) }
        }

        // Prefill a tiny working example so first-run users can just press the button.
        etContent.setText(
            "<!doctype html><html><head><meta charset=\"utf-8\"><style>" +
                "body{margin:0;font-family:sans-serif;background:linear-gradient(135deg,#0d9488,#134e4a);" +
                "color:#fff;display:flex;flex-direction:column;justify-content:center;height:100vh;padding:48px;" +
                "box-sizing:border-box}" +
                "h1{font-size:64px;margin:0}p{font-size:26px;color:#99f6e4}" +
                "</style></head><body><h1>GenCard Mobile</h1>" +
                "<p>Offline HTML → image &amp; PDF — rendered on this device.</p></body></html>"
        )
    }

    private fun bindViews() {
        tabChat = findViewById(R.id.tab_chat)
        chatScroll = findViewById(R.id.chat_scroll)
        tabCreate = findViewById(R.id.tab_create)
        tabRead = findViewById(R.id.tab_read)
        tabCards = findViewById(R.id.tab_cards)
        tabModels = findViewById(R.id.tab_models)
        tabHistory = findViewById(R.id.tab_history)
        rbHtml = findViewById(R.id.rb_html)
        rbJson = findViewById(R.id.rb_json)
        etContent = findViewById(R.id.et_content)
        tvPickedCreate = findViewById(R.id.tv_picked_create)
        spWidth = findViewById(R.id.sp_width)
        cbPng = findViewById(R.id.cb_png)
        cbPdf = findViewById(R.id.cb_pdf)
        tvCreateStatus = findViewById(R.id.tv_create_status)
        tvPickedRead = findViewById(R.id.tv_picked_read)
        cbTextLayer = findViewById(R.id.cb_text_layer)
        cbOcr = findViewById(R.id.cb_ocr)
        spEngine = findViewById(R.id.sp_engine)
        // Tesseract is AUTO now (every downloaded language pack in one pass) —
        // the per-language picker row stays hidden permanently.
        findViewById<View>(R.id.row_lang).visibility = View.GONE
        tvReadStatus = findViewById(R.id.tv_read_status)
        tvReadResult = findViewById(R.id.tv_read_result)
        tvPickedCards = findViewById(R.id.tv_picked_cards)
        etTopic = findViewById(R.id.et_topic)
        spCount = findViewById(R.id.sp_count)
        tvCardsStatus = findViewById(R.id.tv_cards_status)
        llBundles = findViewById(R.id.ll_bundles)
        llHistory = findViewById(R.id.ll_history)
        llChatMessages = findViewById(R.id.ll_chat_messages)
        etChat = findViewById(R.id.et_chat)
        tvChatDoc = findViewById(R.id.tv_chat_doc)
        tvChatStatus = findViewById(R.id.tv_chat_status)
        spChatConv = findViewById(R.id.sp_chat_conv)

        spWidth.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            arrayOf("1080 px", "1240 px", "720 px")
        )
        spWidth.setSelection(0)

        spEngine.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            OcrEngine.Engine.entries.map { it.label }.toTypedArray()
        )
        spEngine.setSelection(0)

        spCount.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            arrayOf("4 cards", "6 cards", "8 cards", "12 cards")
        )
        spCount.setSelection(1)
    }

    private fun wireTabs() {
        val nav = findViewById<LinearLayout>(R.id.nav_bar)
        // 6 destinations — a custom bar (BottomNavigationView caps at 5 items).
        // Labels are built programmatically: same aapt2-safe approach as the
        // rest of the navigation wiring.
        val items = listOf(
            R.id.nav_chat to "Chat",
            R.id.nav_create to "Create",
            R.id.nav_read to "Read",
            R.id.nav_cards to "Cards",
            R.id.nav_models to "Models",
            R.id.nav_history to "History"
        )
        val allTabs = listOf(tabChat, tabCreate, tabRead, tabCards, tabModels, tabHistory)
        for (pair in items) {
            val (itemId, label) = pair
            val tv = TextView(this).apply {
                text = label
                textSize = 11f
                gravity = android.view.Gravity.CENTER
                setPadding(0, dp(8), 0, dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f
                )
                setOnClickListener {
                    val target = when (itemId) {
                        R.id.nav_chat -> tabChat
                        R.id.nav_create -> tabCreate
                        R.id.nav_read -> tabRead
                        R.id.nav_cards -> tabCards
                        R.id.nav_models -> tabModels
                        else -> tabHistory
                    }
                    allTabs.forEach { it.visibility = View.GONE }
                    target.visibility = View.VISIBLE
                    setActiveNav(nav, itemId)
                    when (itemId) {
                        R.id.nav_models -> buildModelsTab()
                        R.id.nav_history -> refreshHistory()
                        R.id.nav_chat -> renderChat()
                    }
                }
            }
            nav.addView(tv)
        }
        // default tab = Chat (the headline feature)
        allTabs.forEach { it.visibility = View.GONE }
        tabChat.visibility = View.VISIBLE
        setActiveNav(nav, R.id.nav_chat)
    }

    /** Highlights the active destination of the custom 6-item bar. */
    private fun setActiveNav(nav: LinearLayout, activeId: Int) {
        val ids = listOf(
            R.id.nav_chat, R.id.nav_create, R.id.nav_read,
            R.id.nav_cards, R.id.nav_models, R.id.nav_history
        )
        for (i in ids.indices) {
            val child = nav.getChildAt(i) as? TextView ?: continue
            val active = ids[i] == activeId
            child.setTextColor(
                if (active) ContextCompat.getColor(this, R.color.primary_dark)
                else ContextCompat.getColor(this, R.color.ink)
            )
            child.setTypeface(child.typeface, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    private fun wireCreateTab() {
        findViewById<Button>(R.id.btn_pick_create).setOnClickListener {
            pickCreate.launch(arrayOf("text/html", "application/json", "text/plain", "application/octet-stream"))
        }
        findViewById<Button>(R.id.btn_create).setOnClickListener {
            val isJson = rbJson.isChecked
            val fromUri = pickedCreate != null
            val pasted = etContent.text.toString().trim()
            if (!fromUri && pasted.isEmpty()) {
                toast("Paste HTML/JSON or pick a file first")
                return@setOnClickListener
            }
            if (!cbPng.isChecked && !cbPdf.isChecked) {
                toast("Choose at least one output (PNG or PDF)")
                return@setOnClickListener
            }
            val width = when (spWidth.selectedItemPosition) {
                1 -> 1240
                2 -> 720
                else -> 1080
            }
            // Pasted content can exceed WorkManager's 10 KB data cap → stash in cache.
            var stash: File? = null
            if (!fromUri) {
                stash = File(cacheDir, "input-${System.currentTimeMillis()}.txt").apply {
                    writeText(pasted)
                }
            }
            CreateJobWorker.enqueue(
                this,
                kind = if (isJson) "json" else "html",
                fromUri = fromUri,
                uri = pickedCreate,
                contentFile = stash,
                width = width,
                png = cbPng.isChecked,
                pdf = cbPdf.isChecked
            )
            toast("Job queued — runs in background even if you close the app")
        }
    }

    private fun wireReadTab() {
        findViewById<Button>(R.id.btn_pick_read).setOnClickListener {
            pickRead.launch(arrayOf("application/pdf", "image/*"))
        }
        findViewById<Button>(R.id.btn_read).setOnClickListener {
            val uri = pickedRead
            if (uri == null) {
                toast("Pick a PDF or image first")
                return@setOnClickListener
            }
            val wantOcr = cbOcr.isChecked
            val engine = OcrEngine.Engine.entries[spEngine.selectedItemPosition.coerceAtMost(
                OcrEngine.Engine.entries.size - 1
            )]
            if (wantOcr && engine == OcrEngine.Engine.TESS) {
                // AUTO mode needs at least one pack — say exactly what to do.
                val codes = ModelStore.downloadedCodes(this)
                if (codes.isEmpty()) {
                    toast("No Tesseract pack on this device — download one in the Models tab (Common card)")
                    return@setOnClickListener
                }
            }
            // lang is AUTO for Tesseract (all downloaded packs, no manual pick)
            // and ignored by the other engines.
            ReadJobWorker.enqueue(
                this, uri, pickedReadKind,
                useText = cbTextLayer.isChecked,
                useOcr = wantOcr,
                lang = OcrEngine.AUTO_TAG,
                engine = engine
            )
            toast("Job queued — runs in background even if you close the app")
        }
    }

    private fun wireCardsTab() {
        findViewById<Button>(R.id.btn_pick_cards).setOnClickListener {
            pickCards.launch(arrayOf("application/pdf", "text/plain", "image/*"))
        }
        findViewById<Button>(R.id.btn_cards).setOnClickListener {
            val uri = pickedCards
            if (uri == null) {
                toast("Pick a PDF / TXT / image first")
                return@setOnClickListener
            }
            // Model prerequisites: embedder + SLM (GraphRAG needs both).
            val missing = listOf(ModelCatalog.EMBEDDER, ModelCatalog.LLM)
                .filter { !ModelCatalog.isComplete(this, it) }
                .map { it.label }
            if (missing.isNotEmpty()) {
                toast("Download first (Models tab): ${missing.joinToString()}")
                return@setOnClickListener
            }
            val count = when (spCount.selectedItemPosition) {
                0 -> 4; 2 -> 8; 3 -> 12; else -> 6
            }
            CardsJobWorker.enqueue(
                this, uri,
                topic = etTopic.text.toString().trim(),
                count = count
            )
            toast("Queued — chunking → embedding → graph → cards, all on-device")
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  CHAT TAB — talk with the on-device 1.5B model, attach any file
    // ══════════════════════════════════════════════════════════════════════

    private fun wireChatTab() {
        findViewById<Button>(R.id.btn_chat_attach).setOnClickListener {
            pickChat.launch(
                arrayOf(
                    "application/pdf",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "application/msword",
                    "image/*",
                    "text/*",
                    "application/json",
                    "text/csv",
                    "application/octet-stream"
                )
            )
        }
        findViewById<Button>(R.id.btn_chat_new).setOnClickListener {
            val conv = com.gencard.mobile.chat.ChatStore.newConversation()
            com.gencard.mobile.chat.ChatStore.save(this, conv)
            currentConv?.id?.let { LlmEngine.dropSession(it) } // free the old KV session
            currentConv = conv
            pickedChat = null; pickedChatName = ""
            tvChatDoc.text = "No file attached"
            renderChat(); refreshConvSpinner()
        }
        findViewById<Button>(R.id.btn_chat_delete).setOnClickListener {
            val conv = currentConv ?: return@setOnClickListener
            LlmEngine.dropSession(conv.id)
            com.gencard.mobile.chat.ChatStore.delete(this, conv.id)
            currentConv = com.gencard.mobile.chat.ChatStore.newConversation().also {
                com.gencard.mobile.chat.ChatStore.save(this, it)
            }
            pickedChat = null; pickedChatName = ""
            tvChatDoc.text = "No file attached"
            renderChat(); refreshConvSpinner()
            toast("Chat deleted")
        }
        spChatConv.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos < 0 || pos >= chatConvIds.size) return
                val cid = chatConvIds[pos]
                if (cid == currentConv?.id) return
                currentConv = com.gencard.mobile.chat.ChatStore.load(this@MainActivity, cid)
                renderChat()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        findViewById<Button>(R.id.btn_chat_send).setOnClickListener {
            sendChatMessage()
        }
        btnChatStop = findViewById(R.id.btn_chat_stop)
        btnChatStop.setOnClickListener {
            ChatStreamBus.requestCancel()
            tvChatStatus.text = "Stopping — keeping what has already been written…"
        }
    }

    private fun sendChatMessage() {
        val text = etChat.text.toString().trim()
        val uri = pickedChat
        if (text.isEmpty() && uri == null) {
            toast("Type a message or attach a file first")
            return
        }
        // LLM prerequisites — fail HERE with the actionable message instead of
        // inside the worker, so the user sees it instantly on the button press.
        val missing = mutableListOf<String>()
        if (!ModelCatalog.isComplete(this, ModelCatalog.LLM)) missing.add(ModelCatalog.LLM.label)
        if (uri != null && !ModelCatalog.isComplete(this, ModelCatalog.EMBEDDER)) {
            missing.add(ModelCatalog.EMBEDDER.label)
        }
        if (missing.isNotEmpty()) {
            toast("Download first (Models tab): " + missing.joinToString())
            return
        }

        val conv = currentConv ?: com.gencard.mobile.chat.ChatStore.newConversation().also {
            com.gencard.mobile.chat.ChatStore.save(this, it)
            currentConv = it
        }
        // Persist the user turn HERE (with a known id); the worker only adds
        // it when it is missing — no duplicates, no lost queued messages.
        val msgId = System.currentTimeMillis() * 1000 + (0..999).random()
        val userMsg = com.gencard.mobile.chat.ChatModels.ChatMessage(
            id = msgId,
            role = com.gencard.mobile.chat.ChatModels.Role.USER,
            text = text,
            tsMs = System.currentTimeMillis()
        )
        val updated = conv.copy(messages = com.gencard.mobile.chat.ChatModels.trim(conv.messages + userMsg))
            .let { it.copy(title = com.gencard.mobile.chat.ChatModels.titleFor(it.messages)) }
        com.gencard.mobile.chat.ChatStore.save(this, updated)
        currentConv = updated

        ChatJobWorker.enqueue(
            this,
            convId = conv.id,
            text = text,
            uri = uri?.toString(),
            name = pickedChatName.ifBlank { null },
            userMsgId = msgId
        )

        etChat.setText("")
        pickedChat = null; pickedChatName = ""
        tvChatDoc.text = "No file attached"
        tvChatStatus.text = if (ChatStreamBus.generatingConv.value != null)
            "Queued — runs right after the current answer finishes"
        else
            "Turn queued — parsing / indexing / generation run in the background"
        renderChat()
        refreshConvSpinner()
    }

    /** Rebuilds the message list from the persisted conversation. */
    private fun renderChat() {
        llChatMessages.removeAllViews()
        liveBubbles.clear()
        val conv = currentConv
        if (conv == null || conv.messages.isEmpty()) {
            llChatMessages.addView(chatWelcomeView())
            return
        }
        for (m in conv.messages) {
            llChatMessages.addView(when (m.role) {
                com.gencard.mobile.chat.ChatModels.Role.USER -> userBubble(m)
                else -> assistantBubble(m)
            })
        }
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun chatWelcomeView(): View = TextView(this).apply {
        text = "Ask anything — or attach a PDF / DOCX / TXT / image and ask about " +
            "it. Files are read with the right local OCR, indexed into GraphRAG, " +
            "and answered by your offline 1.5B model. Cards and posters render " +
            "right here."
        textSize = 13f
        setTextColor(ContextCompat.getColor(context, R.color.ink))
        setPadding(dp(8), dp(12), dp(8), dp(8))
    }

    /** Rounded chat bubble frame; [fromUser] picks the chat-side alignment. */
    private fun bubbleFrame(fromUser: Boolean): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.gravity = if (fromUser) Gravity.END else Gravity.START
        // keep bubbles readable without eating the whole row width
        lp.setMargins(
            if (fromUser) dp(48) else 0,
            0,
            if (fromUser) 0 else dp(48),
            dp(8)
        )
        layoutParams = lp
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            if (fromUser) {
                setColor(0xFFd1fae5.toInt()) // soft green — user side
            } else {
                setColor(0xFFFFFFFF.toInt())
                setStroke(dp(1), 0xFFe2e8f0.toInt())
            }
        }
        // clamp pathological one-word-wraps: still limited by the bubble width
        minimumWidth = dp(72)
    }

    private fun userBubble(m: com.gencard.mobile.chat.ChatModels.ChatMessage): View =
        bubbleFrame(fromUser = true).apply {
            addView(TextView(this@MainActivity).apply {
                text = m.text.ifBlank { "(attached file)" }
                textSize = 14f
                setTextColor(ContextCompat.getColor(context, R.color.ink))
            })
            if (m.attachment != null) {
                addView(TextView(this@MainActivity).apply {
                    text = "[attached: " + m.attachment.name + "]"
                    textSize = 11f
                    setTextColor(0xFF047857.toInt())
                    setPadding(0, dp(3), 0, 0)
                })
            }
        }

    private fun assistantBubble(m: com.gencard.mobile.chat.ChatModels.ChatMessage): View {
        val frame = bubbleFrame(fromUser = false)
        var stageV: TextView? = null
        if (m.isPending) {
            stageV = TextView(this).apply {
                text = m.stage + " …"
                textSize = 13f
                setTextColor(0xFF64748B.toInt())
            }
            frame.addView(stageV)
        }

        var lastTextV: TextView? = null
        if (m.segments.isNotEmpty()) {
            // ORDERED RENDER — the reply layout exactly as the model emitted it
            for (seg in m.segments) {
                when (seg.t) {
                    "text" -> if (seg.v.isNotBlank()) {
                        val tv = proseView(seg.v)
                        frame.addView(tv)
                        lastTextV = tv
                    }
                    "card" -> {
                        val c = m.cards.getOrNull(seg.cardIndex)
                        if (c != null) frame.addView(chatCardView(c))
                    }
                    "poster" -> if (seg.image.isNotBlank()) frame.addView(chatImageView(seg.image))
                    "pending" -> frame.addView(
                        tagChipView(seg.kind, "Receiving " +
                            (if (seg.kind == "poster") "poster" else "card") + "…")
                    )
                }
            }
            // nothing visible at all (fresh stream) → an (empty) prose view the
            // token stream can append into
            if (lastTextV == null && m.segments.none { it.t != "text" }) {
                val tv = proseView("")
                frame.addView(tv)
                lastTextV = tv
            }
        } else {
            // legacy flat layout (old conversations without segments)
            if (m.text.isNotBlank() && !m.isPending) {
                val tv = proseView(m.text)
                frame.addView(tv)
                lastTextV = tv
            }
            for (card in m.cards) frame.addView(chatCardView(card))
            for (img in m.images) frame.addView(chatImageView(img))
        }

        if (m.isPending) {
            liveBubbles[m.id] = LiveBubble(frame, stageV, lastTextV)
        }
        return frame
    }

    /** Selectable prose text inside an assistant bubble. */
    private fun proseView(text: String): TextView = TextView(this).apply {
        text = text
        textSize = 14f
        setTextColor(ContextCompat.getColor(context, R.color.ink))
        setTextIsSelectable(true)
    }

    /** Placeholder chip shown while a card/poster tag body streams in. */
    private fun tagChipView(kind: String, text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(0xFF475569.toInt())
        setPadding(dp(10), dp(7), dp(10), dp(7))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(8), 0, 0) }
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xFFF1F5F9.toInt())
            setStroke(dp(1), 0xFFCBD5E1.toInt())
        }
        tag = kind
    }

    // ── LIVE STREAM EVENTS (worker → UI, token granularity) ─────────────

    private fun handleStreamEvent(ev: ChatStreamBus.Ev) {
        if (ev.convId != currentConv?.id) return
        when (ev) {
            is ChatStreamBus.Ev.Stage -> {
                val live = ensureLive(ev.msgId) ?: return
                live.stageV?.visibility = View.VISIBLE
                live.stageV?.text = ev.stage + " …"
            }
            is ChatStreamBus.Ev.Token -> {
                val live = ensureLive(ev.msgId) ?: return
                live.stageV?.visibility = View.GONE
                if (live.textV == null) {
                    val tv = proseView("")
                    live.bubble.addView(tv)
                    live.textV = tv
                }
                live.textV?.append(ev.delta)
                maybeAutoscroll()
            }
            is ChatStreamBus.Ev.TagOpen -> {
                val live = ensureLive(ev.msgId) ?: return
                live.stageV?.visibility = View.GONE
                // a placeholder chip goes AFTER the currently streaming prose;
                // the prose view is "closed" — the next text token opens a new one
                val chip = tagChipView(ev.kind,
                    "Receiving " + (if (ev.kind == "poster") "poster" else "card") + "…")
                live.bubble.addView(chip)
                live.tagViews[ev.tagId] = chip
                live.textV = null
                maybeAutoscroll()
            }
            is ChatStreamBus.Ev.TagChunk -> {
                val v = liveBubbles[ev.msgId]?.tagViews?.get(ev.tagId) as? TextView ?: return
                v.text = "Chunking " + (if (ev.kind == "poster") "poster" else "card") +
                    "… ${ev.chars} chars"
            }
            is ChatStreamBus.Ev.TagDone -> {
                val live = liveBubbles[ev.msgId] ?: return
                val chip = live.tagViews.remove(ev.tagId)
                val idx = if (chip != null) live.bubble.indexOfChild(chip) else -1
                when {
                    ev.card != null -> {
                        if (chip != null) live.bubble.removeView(chip)
                        val cv = chatCardView(ev.card)
                        if (idx >= 0) live.bubble.addView(cv, idx) else live.bubble.addView(cv)
                        maybeAutoscroll()
                    }
                    ev.spec != null -> {
                        (chip as? TextView)?.text = "Rendering image…"
                    }
                    ev.failedBody != null -> {
                        if (chip != null) live.bubble.removeView(chip)
                        val tv = proseView(ev.failedBody)
                        if (idx >= 0) live.bubble.addView(tv, idx) else live.bubble.addView(tv)
                    }
                }
            }
            is ChatStreamBus.Ev.TagImage -> {
                val live = liveBubbles[ev.msgId] ?: return
                val chip = live.tagViews.remove(ev.tagId)
                val idx = if (chip != null) live.bubble.indexOfChild(chip) else -1
                if (chip != null) live.bubble.removeView(chip)
                val iv = chatImageView(ev.path)
                if (idx >= 0) live.bubble.addView(iv, idx) else live.bubble.addView(iv)
                maybeAutoscroll()
            }
            is ChatStreamBus.Ev.Finished -> {
                liveBubbles.clear()
                currentConv = currentConv?.id?.let {
                    com.gencard.mobile.chat.ChatStore.load(this, it)
                } ?: currentConv
                renderChat()
                if (ev.cancelled) {
                    tvChatStatus.text = "Answer stopped — partial reply kept. Ask your next question."
                }
            }
        }
    }

    /** The live bubble for [msgId] — re-rendering the chat if it went away. */
    private fun ensureLive(msgId: Long): LiveBubble? {
        liveBubbles[msgId]?.let { return it }
        currentConv = currentConv?.id?.let {
            com.gencard.mobile.chat.ChatStore.load(this, it)
        } ?: currentConv
        renderChat()
        return liveBubbles[msgId]
    }

    private fun maybeAutoscroll() {
        val now = System.currentTimeMillis()
        if (now - lastChatAutoscroll < 250) return
        lastChatAutoscroll = now
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** Native rendered study card (same palette as the web app / PDF sheets). */
    private fun chatCardView(c: CardSanitizer.Card): View {
        val palette = mapOf(
            "emerald" to (0xFF065f46.toInt() to 0xFFa7f3d0.toInt()),
            "teal" to (0xFF115e59.toInt() to 0xFF99f6e4.toInt()),
            "amber" to (0xFF92400e.toInt() to 0xFFfde68a.toInt()),
            "rose" to (0xFF9f1239.toInt() to 0xFFfecdd3.toInt()),
            "violet" to (0xFF5b21b6.toInt() to 0xFFddd6fe.toInt()),
            "cyan" to (0xFF155e75.toInt() to 0xFFa5f3fc.toInt()),
            "orange" to (0xFF9a3412.toInt() to 0xFFfed7aa.toInt()),
            "lime" to (0xFF3f6212.toInt() to 0xFFd9f99d.toInt())
        )
        val pair = palette[c.color] ?: (palette["teal"]!!)
        val fg = pair.first
        val bg = pair.second
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(8), 0, 0)
            layoutParams = lp
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(bg)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(2), fg)
            }
        }
        wrap.addView(TextView(this).apply {
            text = c.category.uppercase() + " · importance " + c.importance + "/5"
            textSize = 10f
            setTextColor(fg)
        })
        wrap.addView(TextView(this).apply {
            text = c.title
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(fg)
            setPadding(0, dp(2), 0, dp(2))
        })
        wrap.addView(TextView(this).apply {
            text = c.explanation
            textSize = 13f
            setTextColor(fg)
        })
        if (c.keyPoints.isNotEmpty()) {
            wrap.addView(TextView(this).apply {
                text = c.keyPoints.joinToString("\n") { "• $it" }
                textSize = 12f
                setTextColor(fg)
                setPadding(0, dp(4), 0, 0)
            })
        }
        wrap.addView(TextView(this).apply {
            text = c.summary
            textSize = 11f
            setTextColor(fg)
            setPadding(0, dp(4), 0, 0)
        })
        return wrap
    }

    /** Generated poster / extracted document image — tap to open full-size. */
    private fun chatImageView(path: String): View {
        val f2 = File(path)
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(8), 0, 0)
            layoutParams = lp
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0xFFcbd5e1.toInt())
            }
            setOnClickListener { openOutput(path) }
        }
        if (f2.exists()) {
            lifecycleScope.launch(Dispatchers.IO) {
                val bmp = decodeScaled(f2, 720)
                withContext(Dispatchers.Main) { if (bmp != null) iv.setImageBitmap(bmp) }
            }
        } else {
            iv.visibility = View.GONE
        }
        return iv
    }

    private fun decodeScaled(f2: File, maxDim: Int): android.graphics.Bitmap? = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f2.absolutePath, opts)
        var sample = 1
        val largest = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
        while (largest / sample > maxDim) sample *= 2
        BitmapFactory.decodeFile(f2.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Throwable) {
        null
    }

    /** Spinner of past conversations (newest first). */
    private fun refreshConvSpinner() {
        val convs = com.gencard.mobile.chat.ChatStore.list(this)
        chatConvIds.clear(); chatConvIds.addAll(convs.map { it.id })
        val labels = convs.map { it.title.ifBlank { "Chat" } }
        spChatConv.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            labels.ifEmpty { listOf("No chats yet") }
        )
        val pos = convs.indexOfFirst { it.id == currentConv?.id }
        if (pos >= 0) spChatConv.setSelection(pos)
    }

    private fun observeWork() {
        val wm = WorkManager.getInstance(this)

        wm.getWorkInfosForUniqueWorkLiveData(CreateJobWorker.UNIQUE_NAME).observe(this) { list ->
            val wi = list?.firstOrNull() ?: return@observe
            val msg = wi.progress.getString("msg")
            tvCreateStatus.text = when (wi.state) {
                WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING -> "Rendering… ${msg ?: ""}"
                WorkInfo.State.SUCCEEDED -> "Done — files saved (History tab / Downloads)"
                WorkInfo.State.FAILED -> "Failed — ${msg ?: "see notification"}"
                else -> ""
            }
            if (wi.state.isFinished && wi.state == WorkInfo.State.SUCCEEDED) refreshHistory()
        }

        wm.getWorkInfosForUniqueWorkLiveData(ReadJobWorker.UNIQUE_NAME).observe(this) { list ->
            val wi = list?.firstOrNull() ?: return@observe
            val msg = wi.progress.getString("msg")
            tvReadStatus.text = when (wi.state) {
                WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING -> "Reading… ${msg ?: ""}"
                WorkInfo.State.SUCCEEDED -> "Done — text saved (History tab / Downloads)"
                WorkInfo.State.FAILED -> "Failed — ${msg ?: "see notification"}"
                else -> ""
            }
            if (wi.state.isFinished) refreshHistory()
            if (wi.state == WorkInfo.State.SUCCEEDED) {
                val out = wi.outputData.getString(ReadJobWorker.KEY_OUT)
                if (out != null) showResultPreview(File(out))
            }
        }

        wm.getWorkInfosForUniqueWorkLiveData(CardsJobWorker.UNIQUE_NAME).observe(this) { list ->
            val wi = list?.firstOrNull() ?: return@observe
            val msg = wi.progress.getString("msg")
            tvCardsStatus.text = when (wi.state) {
                WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING -> "Working… ${msg ?: ""}"
                WorkInfo.State.SUCCEEDED -> "Done — cards saved (History tab / Downloads)"
                WorkInfo.State.FAILED -> "Failed — ${msg ?: "see notification"}"
                else -> ""
            }
            if (wi.state.isFinished) refreshHistory()
        }

        // Chat: any state change re-renders the conversation (pending stages,
        // parse reports, final replies all appear live inside the chat)
        wm.getWorkInfosForUniqueWorkLiveData(ChatJobWorker.UNIQUE_NAME).observe(this) { list ->
            val wi = list?.lastOrNull() ?: return@observe
            tvChatStatus.text = when (wi.state) {
                WorkInfo.State.ENQUEUED -> "Turn queued — runs after the current turn"
                WorkInfo.State.RUNNING -> wi.progress.getString("msg") ?: "Working…"
                WorkInfo.State.SUCCEEDED -> ""
                WorkInfo.State.FAILED -> "Turn failed — see the message in the chat"
                else -> ""
            }
            if (wi.state == WorkInfo.State.ENQUEUED || wi.state == WorkInfo.State.RUNNING) {
                currentConv = currentConv?.id?.let {
                    com.gencard.mobile.chat.ChatStore.load(this, it)
                } ?: currentConv
                renderChat()
            }
            if (wi.state.isFinished) {
                currentConv = currentConv?.id?.let {
                    com.gencard.mobile.chat.ChatStore.load(this, it)
                } ?: currentConv
                renderChat()
                refreshConvSpinner()
                if (wi.state == WorkInfo.State.SUCCEEDED) refreshHistory()
            }
        }

        // Model downloads: update the affected cards IN PLACE (throttled).
        // Never rebuild the list here — rebuilding on every progress tick
        // was what made the Models tab flicker and scroll-jump.
        wm.getWorkInfosByTagLiveData(ModelDownloadWorker.TAG_ALL).observe(this) { list ->
            if (list.isNullOrEmpty()) return@observe
            val touched = mutableListOf<String>()
            for (wi in list) {
                val code = wi.tags
                    .firstOrNull { it.startsWith("model-dl-") }
                    ?.removePrefix("model-dl-") ?: continue
                workStates[code] = wi
                touched.add(code)
            }
            if (touched.isNotEmpty()) requestCardUpdate(touched)
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  MODELS TAB — stable cards, serial queue, language packs, Common card
    // ══════════════════════════════════════════════════════════════════════

    /** Builds every card once. Progress updates later are IN PLACE. */
    private fun buildModelsTab() {
        llBundles.removeAllViews()
        cards.clear()

        // 1) The four AI model bundles — each with its own language section.
        for (bundle in ModelCatalog.BUNDLES) {
            buildBundleCard(bundle)
        }

        // 2) The COMMON card — language packs shared by multiple features
        //    (Tesseract OCR engine serves the Read tab AND the Cards tab),
        //    placed below every model as required.
        buildCommonCard()

        // Prime the work states once (LiveData also delivers, but priming
        // avoids a flash of stale "Not downloaded" on a running download).
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val infos = WorkManager.getInstance(this@MainActivity)
                    .getWorkInfosByTag(ModelDownloadWorker.TAG_ALL).get()
                if (infos != null) {
                    for (wi in infos) {
                        val code = wi.tags
                            .firstOrNull { it.startsWith("model-dl-") }
                            ?.removePrefix("model-dl-") ?: continue
                        workStates[code] = wi
                    }
                }
            } catch (_: Exception) {
            }
            // Cached remote sizes so cards show "~size" instantly.
            for (lang in ModelStore.LANGS) {
                val cached = ModelStore.cachedRemoteSize(this@MainActivity, lang.code)
                if (cached != null) remoteSizes[lang.code] = cached
            }
            requestCardUpdate(cards.keys.toList())
        }

        // Learn uncached language-pack sizes with HEAD requests (background,
        // sequential + spaced so we never trip the server's rate limit).
        if (!headFetched) {
            headFetched = true
            lifecycleScope.launch(Dispatchers.IO) {
                for (lang in ModelStore.LANGS) {
                    if (remoteSizes.containsKey(lang.code)) continue
                    val size = ModelStore.remoteSize(lang.url)
                    if (size != null) {
                        remoteSizes[lang.code] = size
                        ModelStore.cacheRemoteSize(this@MainActivity, lang.code, size)
                    }
                    kotlinx.coroutines.delay(300)
                }
                requestCardUpdate(ModelStore.LANGS.map { it.code })
            }
        }
    }

    /** A white rounded row used as the card container (same style as History). */
    private fun cardContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setBackgroundColor(0xFFFFFFFF.toInt())
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, 0, dp(10))
        layoutParams = lp
    }

    private fun buildBundleCard(bundle: ModelCatalog.Bundle) {
        val card = cardContainer()

        card.addView(TextView(this).apply {
            text = bundle.label
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.ink))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = bundle.note
            textSize = 11f
            setPadding(0, dp(2), dp(4), 0)
        })

        val status = TextView(this).apply { textSize = 12f; setPadding(0, dp(4), 0, 0) }
        card.addView(status)

        val bar = progressBar()
        card.addView(bar)
        val pct = TextView(this).apply {
            textSize = 11f; visibility = View.GONE; setTextColor(0xFF0d9488.toInt())
        }
        card.addView(pct)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        card.addView(buttons)

        // ── expandable language section ("put the language pack in the card
        //    that uses it") ──
        card.addView(langToggleRow(bundle.code))
        val langContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, 0, 0)
            visibility =
                if (bundle.code in expandedCodes) View.VISIBLE else View.GONE
        }
        for (lang in bundle.langs) {
            langContent.addView(TextView(this).apply {
                text = "• ${lang.label} — ${lang.note}"
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
        }
        langContent.addView(TextView(this).apply {
            text = "Shared OCR language packs (used by several features) are " +
                "listed once, in the Common card below — same download rules."
            textSize = 11f
            setPadding(0, dp(6), 0, dp(2))
            setTextColor(0xFF64748B.toInt())
        })
        card.addView(langContent)

        llBundles.addView(card)
        cards[bundle.code] = DownloadableCard(bundle.code, card, status, bar, pct, buttons)
    }

    private fun buildCommonCard() {
        val card = cardContainer()
        card.addView(TextView(this).apply {
            text = "Common — shared OCR language packs"
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.ink))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = "These language packs are used by MULTIPLE features (the Tesseract " +
                "OCR engine in the Read tab and the OCR fallback of the Cards tab), so " +
                "they live in this single Common card instead of being duplicated. Same " +
                "queue / progress / pause / cancel rules as every model. Stored in " +
                "app-local storage (filesDir/tessdata)."
            textSize = 11f
            setPadding(0, dp(2), dp(4), 0)
        })

        val downloaded = ModelStore.downloadedCodes(this).size
        card.addView(TextView(this).apply {
            text = "$downloaded of ${ModelStore.LANGS.size} packs on device"
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        })

        card.addView(langToggleRow("common"))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), 0, 0)
            visibility = if ("common" in expandedCodes) View.VISIBLE else View.GONE
        }
        // One compact card per shared language pack — each with the full
        // download / queue / progress / pause / cancel / delete cycle.
        for (lang in ModelStore.LANGS) {
            val row = cardContainer()
            row.setPadding(dp(10), dp(8), dp(10), dp(8))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, dp(6))
            row.layoutParams = lp

            row.addView(TextView(this).apply {
                text = lang.label
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.ink))
            })
            val status = TextView(this).apply { textSize = 11f; setPadding(0, dp(3), 0, 0) }
            row.addView(status)
            val bar = progressBar()
            row.addView(bar)
            val pct = TextView(this).apply {
                textSize = 11f; visibility = View.GONE; setTextColor(0xFF0d9488.toInt())
            }
            row.addView(pct)
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
            }
            row.addView(buttons)

            content.addView(row)
            cards[lang.code] = DownloadableCard(lang.code, row, status, bar, pct, buttons)
        }
        card.addView(content)
        llBundles.addView(card)
    }

    private fun langToggleRow(code: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val label = TextView(this).apply {
            text = if (code in expandedCodes) "Language packs ▾" else "Language packs ▸"
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.ink))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        row.addView(label)
        row.setOnClickListener {
            if (code in expandedCodes) expandedCodes.remove(code) else expandedCodes.add(code)
            label.text = if (code in expandedCodes) "Language packs ▾" else "Language packs ▸"
            // Flip ONLY the section belonging to this card — no list rebuild.
            val parent = row.parent as? LinearLayout ?: return@setOnClickListener
            val idx = parent.indexOfChild(row)
            val section = parent.getChildAt(idx + 1)
            if (section is LinearLayout && section != row) {
                section.visibility =
                    if (code in expandedCodes) View.VISIBLE else View.GONE
            }
        }
        return row
    }

    private fun progressBar(): ProgressBar = ProgressBar(
        this, null, android.R.attr.progressBarStyleHorizontal
    ).apply {
        max = 100
        progress = 0
        isIndeterminate = false
        visibility = View.GONE
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
        )
        lp.setMargins(0, dp(6), 0, dp(2))
        layoutParams = lp
    }

    private fun smallButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 12f
            setPadding(dp(12), dp(2), dp(12), dp(2))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(dp(4), dp(4), 0, 0)
            layoutParams = lp
            setOnClickListener { onClick() }
        }

    // ── state computation (IO thread) ─────────────────────────────────────

    private fun isItemComplete(code: String): Boolean {
        val b = ModelCatalog.byCode(code)
        return if (b != null) ModelCatalog.isComplete(this, b)
        else ModelStore.isDownloaded(this, code)
    }

    private fun storedBytesOf(code: String): Long {
        val b = ModelCatalog.byCode(code)
        return if (b != null) ModelCatalog.storedBytes(this, b)
        else ModelStore.fileFor(this, code).takeIf { it.exists() }?.length() ?: 0L
    }

    private fun partBytesOf(code: String): Long {
        val b = ModelCatalog.byCode(code)
        return if (b != null) b.files.sumOf { ModelStore.partBytes(ModelCatalog.fileFor(this, b, it)) }
        else ModelStore.partBytes(ModelStore.fileFor(this, code))
    }

    private fun totalBytesOf(code: String): Long? {
        val b = ModelCatalog.byCode(code)
        if (b != null) return b.totalBytes.takeIf { b.sizeKnown }
        return remoteSizes[code] ?: ModelStore.cachedRemoteSize(this, code)
    }

    private fun computeCardState(code: String): CardUi {
        val wi = workStates[code]
        val pstate = wi?.progress?.getString("state")
        val pPct = wi?.progress?.getInt("pct", -1) ?: -1
        val pMsg = wi?.progress?.getString("msg") ?: ""
        val ahead = wi?.progress?.getInt("ahead", 0) ?: 0
        val persisted = ModelStore.getDownloadStatus(this, code)
        val complete = isItemComplete(code)
        val stored = storedBytesOf(code)
        val parts = partBytesOf(code)
        val total = totalBytesOf(code)

        fun mb(v: Long) = ModelStore.sizeMb(v)

        return when {
            wi != null && !wi.state.isFinished && pstate == "queued" -> CardUi(
                Phase.QUEUED, -1,
                if (ahead > 0) "Queued — position ${ahead + 1} ⏳ (starts when the current download finishes)"
                else "Queued — next in line ⏳"
            )
            wi != null && !wi.state.isFinished && wi.state == WorkInfo.State.ENQUEUED -> CardUi(
                Phase.QUEUED, -1, "Queued — waiting ⏳ (one download at a time)"
            )
            wi != null && !wi.state.isFinished -> CardUi(
                Phase.DOWNLOADING, pPct,
                "Downloading… ${if (pPct >= 0) "$pPct% " else ""}${pMsg.ifBlank { "starting…" }}"
            )
            complete -> CardUi(
                Phase.DONE, -1,
                "On device — ${mb(stored)} in app-local storage ✓",
                stored = stored
            )
            persisted?.first == ModelStore.DlState.FAILED -> CardUi(
                Phase.FAILED, -1,
                "Failed — ${persisted.second.ifBlank { "network error" }} ⚠ (tap Download to retry; resumes)",
                stored = stored, parts = parts
            )
            parts > 0 || stored > 0 -> {
                val pct = total?.takeIf { it > 0 }?.let { ((stored + parts) * 100 / it).toInt() } ?: -1
                CardUi(
                    Phase.PAUSED, pct,
                    "Paused — ${mb(stored + parts)} kept on device ⏸ (tap Resume to continue)",
                    stored = stored, parts = parts
                )
            }
            else -> CardUi(
                Phase.IDLE, -1,
                if (total != null) "Not downloaded — ~${mb(total)}"
                else "Not downloaded — tap Download (size is fetched automatically)"
            )
        }
    }

    // ── applying state (Main thread, in place) ────────────────────────────

    private fun requestCardUpdate(codes: Collection<String>) {
        // Everything below runs on the Main thread (Handler.post) so that
        // pendingCodes / cards are only ever touched from one thread — even
        // when called from background coroutines.
        uiTick.post {
            pendingCodes.addAll(codes.filter { it in cards })
            if (updateScheduled) return@post
            updateScheduled = true
            uiTick.postDelayed({
                updateScheduled = false
                val snapshot = pendingCodes.toList()
                pendingCodes.clear()
                lifecycleScope.launch {
                    for (code in snapshot) {
                        val card = cards[code] ?: continue
                        val st = withContext(Dispatchers.IO) { computeCardState(code) }
                        applyCardState(card, st)
                    }
                }
            }, 400)
        }
    }

    private fun applyCardState(card: DownloadableCard, st: CardUi) {
        card.status.text = st.line
        when (st.phase) {
            Phase.DOWNLOADING -> {
                card.bar.visibility = View.VISIBLE
                card.bar.isIndeterminate = st.pct < 0
                if (st.pct >= 0) card.bar.progress = st.pct.coerceIn(0, 100)
                card.pct.visibility = if (st.pct >= 0) View.VISIBLE else View.GONE
                card.pct.text = "${st.pct.coerceAtLeast(0)}%"
            }
            Phase.PAUSED -> {
                card.bar.visibility = View.VISIBLE
                card.bar.isIndeterminate = false
                if (st.pct >= 0) card.bar.progress = st.pct.coerceIn(0, 100)
                card.pct.visibility = if (st.pct >= 0) View.VISIBLE else View.GONE
                card.pct.text = "${st.pct.coerceAtLeast(0)}%"
            }
            Phase.QUEUED -> {
                card.bar.visibility = View.VISIBLE
                card.bar.isIndeterminate = true
                card.pct.visibility = View.GONE
            }
            else -> {
                card.bar.visibility = View.GONE
                card.pct.visibility = View.GONE
            }
        }

        card.buttons.removeAllViews()
        when (st.phase) {
            Phase.IDLE, Phase.FAILED -> {
                card.buttons.addView(smallButton("Download") { startDownload(card.code) })
                if (st.parts > 0 || st.stored > 0) {
                    card.buttons.addView(smallButton("Discard") { discardPartial(card.code) })
                }
            }
            Phase.QUEUED, Phase.DOWNLOADING -> {
                card.buttons.addView(smallButton("Pause") { pauseDownload(card.code) })
                card.buttons.addView(smallButton("Cancel") { cancelDownload(card.code) })
            }
            Phase.PAUSED -> {
                card.buttons.addView(smallButton("Resume") { startDownload(card.code) })
                card.buttons.addView(smallButton("Cancel") { cancelDownload(card.code) })
            }
            Phase.DONE -> {
                card.buttons.addView(smallButton("Repair") { repair(card.code) })
                card.buttons.addView(smallButton("Delete") { deleteModel(card.code) })
            }
        }
    }

    // ── actions ───────────────────────────────────────────────────────────

    /** Download / Resume / Retry — joins the serial queue automatically. */
    private fun startDownload(code: String) {
        ModelDownloadWorker.enqueue(applicationContext, code)
        val someoneBusy = workStates.any { (c, wi) ->
            c != code && !wi.state.isFinished
        }
        toast(
            if (someoneBusy)
                "Added to queue — starts automatically when the current download finishes"
            else "Download queued — continues in background (resumable)"
        )
        requestCardUpdate(listOf(code))
    }

    /** Pause — keeps the partial files; Resume continues from them. */
    private fun pauseDownload(code: String) {
        ModelDownloadWorker.cancel(applicationContext, code, deleteParts = false)
        toast("Paused — partial files kept, tap Resume any time")
        requestCardUpdate(listOf(code))
    }

    /** Cancel — removes from queue and discards partial files. */
    private fun cancelDownload(code: String) {
        ModelDownloadWorker.cancel(applicationContext, code, deleteParts = true)
        toast("Cancelled — partial files discarded")
        requestCardUpdate(listOf(code))
    }

    /** Delete partial files of a failed/paused item (keeps completed files). */
    private fun discardPartial(code: String) {
        val b = ModelCatalog.byCode(code)
        lifecycleScope.launch(Dispatchers.IO) {
            if (b != null) {
                b.files.forEach { ModelStore.deletePart(ModelCatalog.fileFor(this@MainActivity, b, it)) }
            } else {
                ModelStore.deletePart(ModelStore.fileFor(this@MainActivity, code))
            }
            ModelStore.setDownloadStatus(this@MainActivity, code, null)
        }
        toast("Partial files discarded")
        requestCardUpdate(listOf(code))
    }

    /** Repair = re-verify every stored file, drop corrupt ones, re-download. */
    private fun repair(code: String) {
        val b = ModelCatalog.byCode(code)
        lifecycleScope.launch(Dispatchers.IO) {
            var removed = 0
            if (b != null) {
                for (f in b.files) {
                    val file = ModelCatalog.fileFor(this@MainActivity, b, f)
                    // Compare against the EFFECTIVE expected size (runtime
                    // override first, catalog constant second) so a healthy
                    // file whose upstream size drifted is not deleted forever.
                    val expected = ModelCatalog.effectiveBytes(this@MainActivity, b, f)
                    if (file.exists() && expected > 0 && file.length() != expected) {
                        file.delete()
                        removed++
                    }
                }
            } else {
                val file = ModelStore.fileFor(this@MainActivity, code)
                val expected = remoteSizes[code] ?: ModelStore.cachedRemoteSize(this@MainActivity, code)
                if (file.exists() && expected != null && file.length() != expected) {
                    file.delete()
                    removed++
                }
            }
            ModelStore.setDownloadStatus(this@MainActivity, code, null)
            val stillComplete = isItemComplete(code)
            if (!stillComplete) ModelDownloadWorker.enqueue(applicationContext, code)
            withContext(Dispatchers.Main) {
                toast(
                    if (stillComplete) "Verified — all files are intact, nothing to repair"
                    else "Repairing — $removed corrupt file(s) removed, re-downloading"
                )
                requestCardUpdate(listOf(code))
            }
        }
    }

    /** Delete a fully downloaded model (frees local storage). */
    private fun deleteModel(code: String) {
        val b = ModelCatalog.byCode(code)
        lifecycleScope.launch(Dispatchers.IO) {
            if (b != null) {
                b.files.forEach { ModelCatalog.fileFor(this@MainActivity, b, it).delete() }
                // Reset learned sizes so the next download re-verifies cleanly.
                ModelStore.clearBundleSizeOverrides(this@MainActivity, b.code)
            } else {
                ModelStore.delete(this@MainActivity, code)
            }
            ModelStore.setDownloadStatus(this@MainActivity, code, null)
            withContext(Dispatchers.Main) {
                toast("Deleted — re-download any time")
                if (b == null) buildModelsTab() // update the "N of 20 on device" line
                requestCardUpdate(listOf(code))
            }
        }
    }

    // ── History tab ───────────────────────────────────────────────────────

    private fun refreshHistory() {
        llHistory.removeAllViews()
        val items = HistoryStore.list(this)
        if (items.isEmpty()) {
            llHistory.addView(TextView(this).apply {
                text = "Nothing yet — create or read something."
                textSize = 13f
            })
            return
        }
        for (entry in items) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundColor(0xFFFFFFFF.toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, 0, dp(10))
                layoutParams = lp
            }
            card.addView(TextView(this).apply {
                text = "${entry.optString("type", "job").uppercase()}: ${entry.optString("title", "")}"
                textSize = 14f
                setTextColor(ContextCompat.getColor(context, R.color.ink))
            })
            card.addView(TextView(this).apply {
                text = entry.optString("detail", "")
                textSize = 12f
            })
            val outputs = entry.optJSONArray("outputs")
            if (outputs != null && outputs.length() > 0) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (i in 0 until minOf(outputs.length(), 4)) {
                    val path = outputs.optString(i, "")
                    if (path.isBlank()) continue
                    row.addView(Button(this).apply {
                        text = "Open ${File(path).extension.uppercase()}"
                        textSize = 11f
                        setOnClickListener { openOutput(path) }
                    })
                }
                card.addView(row)
            }
            llHistory.addView(card)
        }
    }

    private fun showResultPreview(file: File) {
        lifecycleScope.launch(Dispatchers.IO) {
            val text = try {
                if (file.exists()) file.readText().take(4000) else "(file missing)"
            } catch (_: Exception) {
                "(cannot read result)"
            }
            withContext(Dispatchers.Main) {
                tvReadResult.text = text
            }
        }
    }

    // ── misc ──────────────────────────────────────────────────────────────

    private fun openOutput(path: String) {
        val f = File(path)
        if (!f.exists()) {
            toast("File is gone (uninstall clears app storage)")
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val mime = when (f.extension.lowercase()) {
            "pdf" -> "application/pdf"
            "png" -> "image/png"
            "txt" -> "text/plain"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(i)
        } catch (_: Exception) {
            toast("No viewer app found for this file type")
        }
    }

    private fun takePersistable(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
            // Provider may not support persistable grants; the one-shot grant
            // is still valid for the current session's job.
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
