# GenCard Mobile — offline Android app

A fully **local** Android app for the GenCard project:

* **Create** — HTML or a JSON card spec → **PNG image** and/or **PDF**, rendered
  entirely on-device (offscreen WebView for HTML, native Canvas for JSON).
* **Read** — **PDF → text** (embedded text layer via PDFBox) and
  **image/scanned-PDF → text** via an **OCR model** (Tesseract LSTM packs).
* **Background** — every job runs as a WorkManager foreground-service job:
  it keeps running and saves results even if you close the app.
* **History** — past jobs and their saved files (PNG / PDF / TXT) are listed;
  tapping opens them with any viewer.

Everything except the *one-time* model download is 100% offline — no cloud,
no API keys, no telemetry.

---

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
| **Read** | Pick a PDF or image → extract text. Pages with a digital text layer use it; the rest go through the local OCR model. Result shown live + saved as `.txt`. |
| **Models** | Download/delete OCR language packs (English recommended first). Shows exact size stored on local storage. |
| **History** | All background jobs with their output files; `Open PNG/PDF/TXT` buttons. |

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
│   ├── App.kt                   ← PDFBox init, channels, RAM-pressure hook
│   ├── MainActivity.kt          ← Create / Read / Models / History tabs
│   ├── ModelStore.kt            ← local-storage model catalogue + integrity
│   ├── OcrEngine.kt             ← local-storage ⇄ RAM load/unload lifecycle
│   ├── PdfTools.kt              ← text-layer extraction + page rasteriser
│   ├── HtmlRenderer.kt          ← offscreen WebView → bitmap
│   ├── CardSpec.kt              ← JSON spec → canvas bitmap (web palettes)
│   ├── PdfWriter.kt             ← bitmaps → PDF (A4 paginated / exact size)
│   ├── Outputs.kt, HistoryStore.kt, Query.kt, Notifications.kt
│   └── work/
│       ├── ModelDownloadWorker.kt
│       ├── CreateJobWorker.kt
│       └── ReadJobWorker.kt
├── samples/                     ← sample-card.html / sample-card.json
└── (Gradle project files)
```

### Moving it to its own repository later

The folder has no references outside itself: its own `settings.gradle.kts`,
`.gitignore`, wrapper and CI workflow (`.github/workflows/android.yml` at the
*parent* repo — copy it alongside the folder). `git subtree split -P android-app`
or a plain folder copy both work; nothing to rewrite.

## Dependencies

| Library | Purpose | Licence |
| --- | --- | --- |
| `cz.adaptech.tesseract4android:tesseract4android:4.9.0` (JitPack) | Tesseract 5 OCR + native libs | Apache-2.0 |
| `com.tom-roush:pdfbox-android:2.0.27.0` | PDF text layer extraction | Apache-2.0 |
| AndroidX (appcompat, material, work-runtime, core-ktx) | UI + background jobs | Apache-2.0 |
| kotlinx-coroutines-android | async jobs | Apache-2.0 |
| `tesseract-ocr/tessdata_fast` language packs | OCR models (downloaded to local storage) | Apache-2.0 |
