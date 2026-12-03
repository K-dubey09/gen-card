package com.gencard.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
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
import com.gencard.mobile.work.CardsJobWorker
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
    private lateinit var tabCreate: ScrollView
    private lateinit var tabRead: ScrollView
    private lateinit var tabCards: ScrollView
    private lateinit var tabModels: ScrollView
    private lateinit var tabHistory: ScrollView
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
    private lateinit var rowLang: LinearLayout
    private lateinit var spLang: Spinner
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
        refreshLangSpinner()
        observeWork()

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
        rowLang = findViewById(R.id.row_lang)
        spLang = findViewById(R.id.sp_lang)
        tvReadStatus = findViewById(R.id.tv_read_status)
        tvReadResult = findViewById(R.id.tv_read_result)
        tvPickedCards = findViewById(R.id.tv_picked_cards)
        etTopic = findViewById(R.id.et_topic)
        spCount = findViewById(R.id.sp_count)
        tvCardsStatus = findViewById(R.id.tv_cards_status)
        llBundles = findViewById(R.id.ll_bundles)
        llHistory = findViewById(R.id.ll_history)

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
        val nav = findViewById<com.google.android.material.bottomnavigation.BottomNavigationView>(R.id.bottom_nav)
        // NOTE: menu + label visibility are set programmatically instead of via
        // `app:` XML attributes — some aapt2 builds fail to resolve res-auto
        // layout attributes at link time; programmatic setup is equivalent.
        nav.inflateMenu(R.menu.bottom_nav)
        nav.labelVisibilityMode =
            com.google.android.material.bottomnavigation.LabelVisibilityMode.LABEL_VISIBILITY_LABELED
        nav.setOnItemSelectedListener { item ->
            val target = when (item.itemId) {
                R.id.nav_create -> tabCreate
                R.id.nav_read -> tabRead
                R.id.nav_cards -> tabCards
                R.id.nav_models -> tabModels
                R.id.nav_history -> tabHistory
                else -> tabCreate
            }
            listOf(tabCreate, tabRead, tabCards, tabModels, tabHistory).forEach {
                it.visibility = View.GONE
            }
            target.visibility = View.VISIBLE
            when (item.itemId) {
                R.id.nav_models -> buildModelsTab()
                R.id.nav_history -> refreshHistory()
            }
            true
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
        spEngine.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val engine = OcrEngine.Engine.entries[pos]
                rowLang.visibility = if (engine == OcrEngine.Engine.TESS) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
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
                val codes = ModelStore.downloadedCodes(this)
                if (codes.isEmpty()) {
                    toast("No Tesseract pack on this device — download one in the Models tab (Common card)")
                    return@setOnClickListener
                }
                val sel = spLang.selectedItem as? String ?: ""
                val code = sel.substringBefore(" —").trim()
                ReadJobWorker.enqueue(
                    this, uri, pickedReadKind,
                    useText = cbTextLayer.isChecked,
                    useOcr = wantOcr,
                    lang = if (code in codes) code else codes.first(),
                    engine = engine
                )
            } else {
                ReadJobWorker.enqueue(
                    this, uri, pickedReadKind,
                    useText = cbTextLayer.isChecked,
                    useOcr = wantOcr,
                    lang = "eng",
                    engine = engine
                )
            }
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
                if (wi.state.isFinished) refreshLangSpinner()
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
                    if (file.exists() && f.expectedBytes > 0 && file.length() != f.expectedBytes) {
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
            } else {
                ModelStore.delete(this@MainActivity, code)
            }
            ModelStore.setDownloadStatus(this@MainActivity, code, null)
            withContext(Dispatchers.Main) {
                toast("Deleted — re-download any time")
                refreshLangSpinner()
                if (b == null) buildModelsTab() // update the "N of 20 on device" line
                requestCardUpdate(listOf(code))
            }
        }
    }

    // ── Read tab language spinner ─────────────────────────────────────────

    private fun refreshLangSpinner() {
        val codes = ModelStore.downloadedCodes(this)
        val labels = codes.map { c ->
            "${c} — ${ModelStore.langByCode(c).label}"
        }.ifEmpty {
            listOf("no packs — open Models tab → Common card")
        }
        spLang.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, labels
        )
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
