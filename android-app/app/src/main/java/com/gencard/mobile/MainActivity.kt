package com.gencard.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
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
    private lateinit var llModels: LinearLayout
    private lateinit var llHistory: LinearLayout

    // ── state ─────────────────────────────────────────────────────────────
    private var pickedCreate: Uri? = null
    private var pickedRead: Uri? = null
    private var pickedReadKind: String = "pdf"
    private var pickedCards: Uri? = null
    private var pickedCardsKind: String = "pdf"
    private val remoteSizes = mutableMapOf<String, Long>() // code → bytes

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

        refreshModels()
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
        llModels = findViewById(R.id.ll_models)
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
                R.id.nav_models -> refreshModels()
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
                    toast("No Tesseract pack on this device — download one in the Models tab")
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

        wm.getWorkInfosByTagLiveData(ModelDownloadWorker.TAG_ALL).observe(this) { list ->
            val finished = list?.any { it.state.isFinished } ?: false
            if (finished) {
                refreshModels()
                refreshLangSpinner()
            }
        }
    }

    // ── Models tab ────────────────────────────────────────────────────────

    private fun refreshModels() {
        llBundles.removeAllViews()
        llModels.removeAllViews()
        lifecycleScope.launch(Dispatchers.IO) {
            val codes = ModelStore.downloadedCodes(this@MainActivity)
            // WorkInfo does not expose input data — check per-code tags instead.
            val wm = WorkManager.getInstance(this@MainActivity)
            fun isDownloading(code: String): Boolean = try {
                wm.getWorkInfosByTag("model-dl-$code").get().any { !it.state.isFinished }
            } catch (_: Exception) {
                false
            }

            for (bundle in ModelCatalog.BUNDLES) {
                val downloaded = ModelCatalog.isComplete(this@MainActivity, bundle)
                val downloading = isDownloading(bundle.code)
                var remote: Long? = remoteSizes[bundle.code]
                if (!downloaded && remote == null && bundle.sizeKnown) {
                    remote = bundle.totalBytes
                    remoteSizes[bundle.code] = remote
                }
                withContext(Dispatchers.Main) {
                    addBundleRow(bundle, downloaded, downloading, remote)
                }
            }

            for (lang in ModelStore.LANGS) {
                val downloaded = lang.code in codes
                val downloading = isDownloading(lang.code)
                var remote: Long? = remoteSizes[lang.code]
                if (!downloaded && remote == null) {
                    remote = ModelStore.remoteSize(lang.url)
                    if (remote != null) remoteSizes[lang.code] = remote
                }
                withContext(Dispatchers.Main) {
                    addModelRow(lang.code, lang.label, downloaded, downloading, remote)
                }
            }
        }
    }

    private fun addBundleRow(
        bundle: ModelCatalog.Bundle,
        downloaded: Boolean,
        downloading: Boolean,
        remote: Long?
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = bundle.label
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.ink))
        })
        val note = TextView(this).apply {
            text = bundle.note
            textSize = 11f
            setPadding(0, dp(2), dp(8), 0)
        }
        texts.addView(note)
        val stored = ModelCatalog.storedBytes(this@MainActivity, bundle)
        texts.addView(TextView(this).apply {
            text = when {
                downloading -> "Downloading… (stored to local storage when done)"
                downloaded -> "On device — ${ModelStore.sizeMb(stored)} in local storage"
                remote != null -> "Not downloaded (~${ModelStore.sizeMb(remote)})"
                else -> "Not downloaded — check internet"
            }
            textSize = 12f
        })
        row.addView(texts)

        if (downloaded) {
            row.addView(Button(this).apply {
                text = "Delete"
                setOnClickListener {
                    bundle.files.forEach { ModelCatalog.fileFor(applicationContext, bundle, it).delete() }
                    toast("Deleted — re-download any time")
                    refreshModels()
                }
            })
        } else if (!downloading) {
            row.addView(Button(this).apply {
                text = "Download"
                setOnClickListener {
                    ModelDownloadWorker.enqueue(applicationContext, bundle.code)
                    toast("Download queued — continues in background (resumable)")
                    refreshModels()
                }
            })
        }
        llBundles.addView(row)
    }

    private fun addModelRow(
        code: String,
        label: String,
        downloaded: Boolean,
        downloading: Boolean,
        remote: Long?
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.ink))
        })
        texts.addView(TextView(this).apply {
            text = when {
                downloading -> "Downloading… (stored to local storage when done)"
                downloaded -> {
                    val bytes = ModelStore.fileFor(context, code).length()
                    "On device — ${ModelStore.sizeMb(bytes)} in local storage"
                }
                remote != null -> "Not downloaded (~${ModelStore.sizeMb(remote)})"
                else -> "Not downloaded"
            }
            textSize = 12f
        })
        row.addView(texts)

        if (downloaded) {
            row.addView(Button(this).apply {
                text = "Delete"
                setOnClickListener {
                    ModelStore.delete(applicationContext, code)
                    toast("Deleted — re-download any time")
                    refreshModels()
                    refreshLangSpinner()
                }
            })
        } else if (!downloading) {
            row.addView(Button(this).apply {
                text = "Download"
                setOnClickListener {
                    ModelDownloadWorker.enqueue(applicationContext, code)
                    toast("Download queued — continues in background")
                    refreshModels()
                }
            })
        }
        llModels.addView(row)
    }

    private fun refreshLangSpinner() {
        val codes = ModelStore.downloadedCodes(this)
        val labels = codes.map { c ->
            "${c} — ${ModelStore.langByCode(c).label}"
        }.ifEmpty {
            listOf("no models — open Models tab")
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
