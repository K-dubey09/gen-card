package com.gencard.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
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
    private lateinit var spLang: Spinner
    private lateinit var tvReadStatus: TextView
    private lateinit var tvReadResult: TextView
    private lateinit var llModels: LinearLayout
    private lateinit var llHistory: LinearLayout

    // ── state ─────────────────────────────────────────────────────────────
    private var pickedCreate: Uri? = null
    private var pickedRead: Uri? = null
    private var pickedReadKind: String = "pdf"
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        wireTabs()
        wireCreateTab()
        wireReadTab()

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
        spLang = findViewById(R.id.sp_lang)
        tvReadStatus = findViewById(R.id.tv_read_status)
        tvReadResult = findViewById(R.id.tv_read_result)
        llModels = findViewById(R.id.ll_models)
        llHistory = findViewById(R.id.ll_history)

        spWidth.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            arrayOf("1080 px", "1240 px", "720 px")
        )
        spWidth.setSelection(0)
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
                R.id.nav_models -> tabModels
                R.id.nav_history -> tabHistory
                else -> tabCreate
            }
            mapOf(tabCreate, tabRead, tabModels, tabHistory).forEach { it.visibility = View.GONE }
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
        findViewById<Button>(R.id.btn_read).setOnClickListener {
            val uri = pickedRead
            if (uri == null) {
                toast("Pick a PDF or image first")
                return@setOnClickListener
            }
            val wantOcr = cbOcr.isChecked
            val codes = ModelStore.downloadedCodes(this)
            val langTag: String = if (wantOcr) {
                val sel = spLang.selectedItem as? String ?: ""
                val code = sel.substringBefore(" —").trim()
                if (codes.isEmpty()) {
                    toast("No OCR model on this device yet — download one in the Models tab")
                    return@setOnClickListener
                }
                if (code in codes) code else codes.first()
            } else ""
            ReadJobWorker.enqueue(
                this, uri, pickedReadKind,
                useText = cbTextLayer.isChecked,
                useOcr = wantOcr,
                lang = langTag
            )
            toast("Job queued — runs in background even if you close the app")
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
        llModels.removeAllViews()
        lifecycleScope.launch(Dispatchers.IO) {
            val codes = ModelStore.downloadedCodes(this@MainActivity)
            // WorkInfo does not expose input data — check per-language tags instead.
            val wm = WorkManager.getInstance(this@MainActivity)
            val running = ModelStore.LANGS.map { it.code }.filter { code ->
                try {
                    wm.getWorkInfosByTag("model-dl-$code").get()
                        .any { !it.state.isFinished }
                } catch (_: Exception) {
                    false
                }
            }.toSet()

            for (lang in ModelStore.LANGS) {
                val downloaded = lang.code in codes
                val downloading = lang.code in running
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
            textSize = 15f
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

    private fun mapOf(vararg views: View): List<View> = views.toList()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
