# GenCard Mobile — offline Android app

A fully **local** Android app for the GenCard project:

* **Create** — HTML or a JSON card spec → **PNG image** and/or **PDF**, rendered
  entirely on-device (offscreen WebView for HTML, native Canvas for JSON).
* **Read** — **PDF → text** (embedded text layer via PDFBox) and
  **image/scanned-PDF → text** via your choice of local OCR engines:
  **PP-OCRv4** det+rec+cls (~16 MB, printed — recommended),
  **TrOCR-base-handwritten int8** (~340 MB, handwriting — optional download),
  or **Tesseract LSTM packs** (20 languages).
* **Cards** — new: turns a long PDF into **study cards** with on-device
  **GraphRAG** (MiniLM embeddings + a SQLite knowledge graph + deterministic
  template community summaries). The GRAPH is built without any SLM
  (deterministic extractor, ~seconds); the **Qwen2.5-1.5B-Instruct** SLM is
  used only to WRITE the cards. See [`../docs/GRAPHRAG.md`](../docs/GRAPHRAG.md).
* **Background** — every job runs as a WorkManager foreground-service job:
  it keeps running and saves results even if you close the app.
* **History** — past jobs and their saved files (PNG / PDF / TXT / JSON) are
  listed; tapping opens them with any viewer.

Everything except the *one-time* model downloads is 100% offline — no cloud,
no API keys, no telemetry.

---

## AI model catalogue (Models tab — user chooses what to put on-device)

| Bundle | Purpose | Size (verified bytes) | Required for |
| --- | --- | --- | --- |
| PP-OCRv4 det+rec+cls + charset | printed-text OCR (default engine) | ~16.2 MB | scanned-page reading, Cards from scans |
| TrOCR-base-handwritten int8 | handwriting OCR (optional, never auto-downloaded) | ~340 MB | handwritten notes |
| all-MiniLM-L6-v2 int8 | 384-d sentence embeddings (the GraphRAG "vector db" math) | ~23.7 MB | Cards (indexing) |
| Qwen2.5-1.5B-Instruct q8 `.task` | the ~1.5B SLM: card writing + chat answers (NOT graph building — indexing is SLM-free) | ~1.5 GB | Cards, Chat |
| Tesseract language packs | extra printed languages | ~1-15 MB each | optional |

All of them follow the same local-storage lifecycle described below — one-time
download into app-local storage, loaded into RAM only while a job runs,
unloaded immediately after (and on memory pressure). The multi-hundred-MB
downloads are resumable (`Range` requests) and byte-size-verified before the
atomic swap into place.

## Model storage: "local memory", not RAM (the requirement, spelled out)

The OCR language packs ("models") follow a strict local-storage lifecycle:

```
        DEVICE LOCAL STORAGE  (filesDir/tessdata/<lang>.traineddata)
        ▲ persistent — survives app close, reboot, anything short of uninstall
        │
        │ ① download ONCE   (Models tab → Download, background job)
        │ ② load: TessBaseAPI.init() — from local storage into RAM,
        │      only when a recognition job actually starts
        ▼
        RAM (model in memory)
        │ ③ unload: recycle() as soon as the job ends, or automatically
        │      when Android signals memory pressure (App.onTrimMemory)
        ▼
        DEVICE LOCAL STORAGE (untouched — next job reloads from disk,
        never re-downloads, never needs the network again)
```

* Nothing is bundled in the APK — packs come from
  [`tesseract-ocr/tessdata_fast`](https://github.com/tesseract-ocr/tessdata_fast)
  (Apache-2.0) into app-local storage.
* Closing the application **never erases** a model.
* RAM usage stays flat: the model is resident only while a job runs.

The only permission that touches the network is `INTERNET`, used solely for
that one-time pack download (and it works with airplane-mode-free offline
usage afterwards).

## What each tab does

| Tab | Purpose |
| --- | --- |
| **Create** | Paste HTML/JSON or pick a `.html`/`.json` file → render PNG and/or PDF at 720/1080/1240 px width. |
| **Read** | Pick a PDF or image → extract text. Pages with a digital text layer use it; the rest go through the OCR engine you picked: **PP-OCRv4** (printed), **TrOCR** (handwriting) or **Tesseract** (language packs). Result shown live + saved as `.txt` **and** as a Document Knowledge Representation (`.json`) — see below. |
| **Cards** | Pick a PDF/TXT/image (+ optional topic, 4-12 cards) → **DKR** (structure + context reconstruction) → GraphRAG index (structure-aware chunks → embed → deterministic entity/relation extraction, NO SLM → communities) → one SLM call per card over ≤1.9k chars of cited context → **cards `.json`** (GenCard-web compatible) + printable study sheet as PNG + PDF. |
| **Models** | Every model as a stable card with Download / Pause / Cancel / Resume / Repair / Delete, a **serial download queue** (one at a time, rest show "Queued ⏳"), live percentage progress, and per-model language-pack sections. Packs shared by several features sit in the **Common** card below the AI models. |
| **History** | All background jobs with their output files; `Open PNG/PDF/TXT/JSON` buttons. |

## Document Knowledge Representation (DKR) — document intelligence, not just OCR

GenCard Mobile does not treat a document as a bag of characters. Between the
OCR engines and GraphRAG sits a **Document Knowledge Representation** layer
(`com.gencard.mobile.dkr`) that reconstructs the page the way a reader
understands it — while keeping the original evidence intact:

* **Visual layer** (`visual.pages[].blocks`) — every recognized text unit with
  page, bounding box, reading order, OCR confidence and the engine that
  produced it (`ppocr` / `trocr` / `tess` / `text-layer`). Pure evidence,
  never overwritten.
* **Knowledge layer** (`document_context` + `elements` + `relationships` +
  `outline`) — reconstructed structure: headings (by box height), chapter /
  section subtitles, paragraphs (geometric + lexical merging), lists, tables,
  equations, footnotes, **figure regions** (large whitespace bands — recorded
  as regions, never interpreted), captions; section heading chains per
  element; local/section/document context; and typed relations.

Six dimensions per the product spec — content, form, position, context,
relationships, intent — map onto: `content` (element text), `type` (form),
`bbox`+`page`+`reading_order` (position), `section_path`+`local_context`+
`document_context` (context), `relationships` (connections), `role`
(intent: definition / conceptual_explanation / evidence / example / …).

**Provenance discipline** (context must never be invented to fill gaps):

| Provenance | Meaning | Example |
| --- | --- | --- |
| `EXTRACTED` | read off the document by pattern/geometry | caption "Figure 4.2" adjacent to a figure region; paragraph text citing "Figure 4.2" |
| `HEURISTIC` | deterministic analyzer rule | heading detected by box height; heading defines_scope |
| `INFERRED` | local SLM judgment — **must quote verbatim supporting text**, dropped otherwise | "this paragraph gives_example that paragraph (quote: …)" |

Every element points back to its evidence blocks (`evidence_block_ids`), so a
wrong association can be traced to the layer that introduced it and fixed
there — OCR, structure, or semantics are independently improvable.

Where it is built and used:

* **Read tab** — after OCR, `StructureAnalyzer → ContextBuilder →
  SemanticEnricher` runs deterministically (no SLM needed); the DKR JSON is
  stored in `filesDir/dkr/` and shared to outputs as `dkr-*.json`.
* **Cards tab** — if the SLM (Qwen2.5-1.5B) is downloaded, the DKR is refined
  with evidence-verified roles/relations (≤6 SLM calls), then
  `Chunker.chunkDkr` feeds **section-aware chunks** into the GraphRAG index
  (`[Section: Chapter > Subsection]` prefixes give retrieval real context),
  and card topics are seeded from the real outline instead of word frequency.

A worked example lives in [`samples/sample-dkr.json`](samples/sample-dkr.json)
(the photosynthesis textbook page) and a JVM smoke test that verifies the
whole deterministic pipeline in [`dkr-smoke/main.kt`](dkr-smoke/main.kt)
(compile with `kotlinc` + run — no Android device needed).

## JSON card spec

Rendered natively (no WebView) with the same palette names as the GenCard web
app (`teal`, `cyan`, `amber`, `rose`, `violet`, `orange`, `lime`, `slate`).
See [`samples/sample-card.json`](samples/sample-card.json) — every key is
optional:

```json
{
  "theme": "teal",
  "width": 1080, "height": 1350, "radius": 40,
  "background": {"type": "linear", "colors": ["#0d9488", "#134e4a"]},
  "accent": "#2dd4bf", "logo": "GC",
  "title": "Membership Card", "subtitle": "GenCard",
  "body": ["Holder: Jane Doe", "ID: GC-0007"],
  "footer": "Issued on-device",
  "titleSize": 96, "subtitleSize": 48, "bodySize": 42, "footerSize": 32,
  "padding": 96, "titleColor": "#ffffff", "textColor": "#ccfbf1"
}
```

Outputs land in:

* `Android/data/com.gencard.mobile/files/outputs/` (always), and
* `Downloads/GenCard/` via the public media collection (Android 10+).

## Build the APK

Three options:

1. **GitHub Actions (easiest, no local tools)** — push any change under
   `android-app/`; the `Android APK` workflow builds and publishes a
   `gencard-mobile-debug-apk` artifact on the workflow run page.
2. **Android Studio** — *File → Open* → select this `android-app` folder → Run.
3. **CLI**:

   ```bash
   cd android-app
   ./gradlew assembleDebug          # needs JDK 17+; ANDROID_HOME set or local.properties
   # APK: app/build/outputs/apk/debug/app-debug.apk
   ```

A signed release APK: set your own keystore in `app/build.gradle.kts`
(`signingConfigs`) and run `./gradlew assembleRelease` — or simply
`apksigner sign` the debug artifact with your key.

## Project layout

```
android-app/                     ← fully self-contained (copy anywhere)
├── app/src/main/java/com/gencard/mobile/
│   ├── App.kt                   ← PDFBox init, channels, RAM-pressure hook (all engines)
│   ├── MainActivity.kt          ← Create / Read / Cards / Models / History tabs
│   ├── ModelStore.kt            ← Tesseract pack catalogue + integrity
│   ├── ModelCatalog.kt          ← verified URL/size manifest for AI bundles
│   ├── OcrEngine.kt             ← engine facade (PP-OCRv4 / TrOCR / Tesseract)
│   ├── PaddleOcrEngine.kt       ← PP-OCRv4: DBNet det → boxes → cls → CTC rec (no OpenCV)
│   ├── TrocrEngine.kt           ← TrOCR: line seg → encoder → KV-cached decode
│   ├── BpeTokenizer.kt          ← byte-level BPE for TrOCR
│   ├── LlmEngine.kt             ← Qwen2.5-1.5B via MediaPipe LLM Inference
│   ├── CardSanitizer.kt         ← web-compatible card JSON sanitizer (Kotlin port)
│   ├── chat/                    ← the chat page pipeline: ChatEngine (ChatML
│   │                              prompts + budgets), StreamHarness (tag-aware
│   │                              token-stream state machine), ChatStreamBus
│   │                              (worker → UI live events), ChatTags, ChatIngest,
│   │                              ChatStore, OcrRouter, DocxReader
│   ├── graphrag/                ← Chunker, WordPieceTokenizer, Embedder,
│   │                              GraphStore (SQLite vector db + graph),
│   │                              LightExtractor (deterministic, SLM-free),
│   │                              CommunityBuilder, GraphRag
│   ├── PdfTools.kt              ← text-layer extraction + page rasteriser
│   ├── HtmlRenderer.kt          ← offscreen WebView → bitmap
│   ├── CardSpec.kt              ← JSON spec → canvas bitmap (web palettes)
│   ├── PdfWriter.kt             ← bitmaps → PDF (A4 paginated / exact size)
│   ├── Outputs.kt, HistoryStore.kt, Query.kt, Notifications.kt
│   └── work/
│       ├── ModelDownloadWorker.kt   (resumable multi-file bundles + tess packs)
│       ├── CreateJobWorker.kt
│       ├── ReadJobWorker.kt         (OCR engine choice)
│       ├── ChatJobWorker.kt         (chat turn: ingest → GraphRAG → streamed
│       │                             KV-session answer → tag placeholders →
│       │                             parallel poster PNG rendering)
│       └── CardsJobWorker.kt        (doc → GraphRAG index → cards)
├── samples/                     ← sample-card.html / sample-card.json
└── (Gradle project files)
```

The GraphRAG design (why not plain RAG, embeddings choice, vector-store math,
memory budget) is documented in [`../docs/GRAPHRAG.md`](../docs/GRAPHRAG.md).

### Chat latency & streaming architecture

Why a follow-up question now answers in ~1 s instead of repeating the
first-question latency — and how the reply is rendered live:

1. **Warm model** — the SLM stays mapped in RAM for 10 idle minutes
   (`LlmEngine.attach` watchdog) instead of being unloaded after every turn,
   so no turn pays the ~10-30 s model load again.
2. **Persistent KV session** — one native `LlmInferenceSession` per
   conversation: history is *cached tokens*, not re-sent text. Each turn
   prefills only the new user chunk; when the ekv1280 window overflows the
   session rebuilds transparently from a compact digest.
3. **Token streaming** — `generateResponseAsync(ProgressListener)` decodes
   token-by-token into the chat bubble via `ChatStreamBus`; nothing blocks
   on the full reply.
4. **Tag harness** — `StreamHarness` splits the stream: prose streams,
   `<card>`/`<poster>` bodies become placeholder chips (with chunking
   progress) and are parsed on completion — unclosed/truncated tags are
   salvaged (balanced-JSON completion), never dumped as raw text.
5. **Parallel rendering** — poster PNGs render in a WebView pool (max 2)
   while prose keeps streaming; each image replaces its placeholder in place.
6. **Interruptible** — the Stop button flips a cancel flag; the native
   decode is cancelled within ~200 ms, everything decoded so far is kept,
   and the next question can be asked immediately.

### Moving it to its own repository later

The folder has no references outside itself: its own `settings.gradle.kts`,
`.gitignore`, wrapper and CI workflow (`.github/workflows/android.yml` at the
*parent* repo — copy it alongside the folder). `git subtree split -P android-app`
or a plain folder copy both work; nothing to rewrite.

## Dependencies

| Library | Purpose | Licence |
| --- | --- | --- |
| `cz.adaptech.tesseract4android:tesseract4android:4.9.0` (JitPack) | Tesseract 5 OCR + native libs | Apache-2.0 |
| `com.microsoft.onnxruntime:onnxruntime-android:1.32.0` | PP-OCRv4 / TrOCR / MiniLM on-device inference | MIT |
| `com.google.mediapipe:tasks-genai:0.10.24` | Qwen2.5-1.5B `.task` runtime (LLM Inference) | Apache-2.0 |
| `com.tom-roush:pdfbox-android:2.0.27.0` | PDF text layer extraction | Apache-2.0 |
| AndroidX (appcompat, material, work-runtime, core-ktx) | UI + background jobs | Apache-2.0 |
| kotlinx-coroutines-android | async jobs | Apache-2.0 |
| `tesseract-ocr/tessdata_fast` language packs | OCR models (downloaded to local storage) | Apache-2.0 |
| PP-OCRv4 ONNX (SWHL/RapidOCR), TrOCR int8 ONNX (Xenova), MiniLM int8 ONNX (Xenova), Qwen2.5-1.5B `.task` (litert-community) | AI model bundles (downloaded to local storage) | Apache-2.0 |
