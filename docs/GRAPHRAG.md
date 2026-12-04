# GraphRAG on-device — design document

*How GenCard Mobile turns a 300-page PDF into study cards with a 1.5B SLM that
could never fit the PDF in its context window — 100% offline.*

---

## 0. The problem, stated precisely

A local SLM has a hard context limit. Our runtime is
**Qwen2.5-1.5B-Instruct (q8, LiteRT `.task`)** inside MediaPipe's LLM
Inference engine, using the `ekv1280` build → **≈ 1280 tokens of KV cache**.
A scanned textbook chapter is 40 pages ≈ 15,000–30,000 tokens. A vanilla
"stuff it in the prompt" approach is impossible; plain vector RAG fixes the
context problem but **retrieves page fragments, not knowledge** — it cannot
answer "what are the main themes of this document?" or "how do X and Y
relate?" because those answers live *across* pages, in the structure of the
content, not in any single paragraph.

GenCard therefore uses **GraphRAG** (the Microsoft-GraphRAG idea, rebuilt for
a phone): while indexing, we build a **knowledge graph** of the document;
while querying, we retrieve over that graph. The graph is what makes both
*local* questions ("explain photosynthesis") and *global* questions ("summarise
chapter 3") work from the same 1280-token budget.

## 1. Architecture

```
 document (PDF / TXT / image)
        │
        ▼
 ┌───────────────── OCR engines (user choice) ─────────────────────┐
 │  PP-OCRv4 det+rec+cls   ~16 MB   printed pages (recommended)    │
 │  TrOCR-base int8        ~340 MB  handwriting (optional)         │
 │  Tesseract LSTM packs   ~1-15 MB  other languages               │
 │  PDF text layer         0 MB     digital PDFs (PDFBox)          │
 └──────────────────────────────┬──────────────────────────────────┘
                                ▼
                        full text + page markers
                                ▼
 ┌────────────────────── GraphRAG INDEX (one pass) ─────────────────┐
 │  Chunker      ~1.1k-char chunks, page-tagged, 140-char overlap   │
 │  Embedder     MiniLM-L6 int8 (384-d) → chunk vectors             │
 │  LightExtract deterministic noun-phrase/relation mining, NO SLM  │
 │  Graph merge  dedupe by name, freq++, better desc, embed nodes   │
 │  Communities  label propagation → clusters → template summaries  │
 │  Store        SQLite: chunks‖entities‖relations‖communities      │
 │  TOTAL        ~2-5 s on a phone (the SLM is NEVER loaded here)   │
 └──────────────────────────────┬──────────────────────────────────┘
                                ▼
 ┌──────────────────── GraphRAG QUERY (per card) ───────────────────┐
 │  LOCAL search: query-vec → seed entities (cosine) → 1-hop graph  │
 │                expansion → source chunks ranked by cosine        │
 │  GLOBAL layer: community summaries ranked by member-entity sim   │
 │  Pack:        [KEY CONCEPTS][RELATIONSHIPS][THEMES][PASSAGES]    │
 │               ≤ 1.9k chars ≈ 640 Qwen tokens (cited, page-tagged)│
 └──────────────────────────────┬──────────────────────────────────┘
                                ▼
                Qwen2.5-1.5B writes ONE card per call as strict JSON
                                ▼
        CardSanitizer (same limits as the web app) → cards.json,
        printable HTML study sheet → PNG + PDF (all on-device)
```

## 2. Why GraphRAG, not plain RAG (vector-only)

| Capability | Vector RAG | GenCard GraphRAG |
| --- | --- | --- |
| "Explain concept X" | OK — grabs similar paragraphs | OK — same seeds, plus the exact relations X participates in |
| "How are X and Y connected?" | Weak — needs luck | Strong — relation rows between the entities, 1-hop expansion |
| "What is this document about?" | Fails (no chunk carries it) | Strong — community summaries are literally the answer |
| Dedup across pages | No | Yes — entities merge by name, frequency tracked |
| Context efficiency | Whole paragraphs | Distilled entity facts + relation lines + only 2-4 verbatim passages |
| Hallucination control | Medium | Passages cited with page numbers; card prompt says "using ONLY the CONTEXT" |

The graph is not decoration: retrieval expands **entity → 1-hop neighbours →
chunks behind them**, so a card about "photosynthesis" can cite the passage
defining chlorophyll even if the query never contained that word.

## 3. The "vector db" — deliberately boring

The vector store is **SQLite BLOBs** (`chunks.vec`, `entities.vec` — float32,
little-endian, 384-dim) with brute-force cosine in Kotlin. Rationale:

- Typical document index: 40–200 chunks + 50–300 entities → **a few MB**, and
  a full scan is < 1 ms. FAISS/HNSW graph complexity buys nothing at this scale.
- SQLite is transactional, survives crashes, and ships with Android — no new
  native dependency, no index file corruption mode.
- Vectors are L2-normalised at write time → cosine == dot product, no sqrt in
  the hot loop.

Scale ceiling before this design needs an ANN index: ~50k vectors (~77 MB of
blobs, ~10 ms/scan) — far beyond any single study PDF.

## 4. Embeddings: all-MiniLM-L6-v2 int8

| Property | Value |
| --- | --- |
| File | `onnx/model_quantized.onnx` from `Xenova/all-MiniLM-L6-v2` |
| Size on storage | **22.97 MB** (int8) |
| Dim | 384, mean-pooled + L2-normalised |
| Tokens/seq | 256 max (WordPiece, BERT basic + lowercase) |
| Speed | ~2-6 ms per sentence on a modern phone CPU |

Chosen over bge-small/E5-small because at 23 MB it keeps >95% of their
retrieval quality on study material while being 3-4× smaller — the same
size/accuracy philosophy as the PP-OCRv4 choice.

## 5. Knowledge-graph construction WITHOUT an SLM

Indexing is **deterministic linguistics** (`graphrag/LightExtractor.kt`) —
zero model calls, milliseconds per chunk, byte-identical output for the same
document:

1. **Sentences** split on terminal punctuation (abbreviation-aware: "Dr.",
   "etc." never end a sentence).
2. **Candidate phrases** are noun-ish word n-grams (1-3) between stopwords AND
   common verb forms (a ~300-entry break list, so "Calvin cycle uses ATP"
   yields "Calvin cycle" + "ATP", not one fused string). Long CJK runs add
   character 2/3-shingles.
3. **RAKE-style scoring** — wordScore = degree/freq, phraseScore = Σ wordScore
   × boosts (mid-sentence Capitalised ×1.5, ALL-CAPS acronym ×1.6,
   sentence-initial ×1.3, single word ×1.5, repeated phrase ×1.3, early
   position ×1.25); substring candidates fold into their best longer phrase;
   top 16 per chunk.
4. **Rule-based typing** — formula (digits + operators), fact (digits + units),
   person (honorifics), place (geo nouns), term (acronyms/default), event
   (years, war/revolution vocabulary), method, concept (abstract suffixes).
5. **Relations from a pattern table** over the text BETWEEN two mentions in
   one sentence: is / defined-as / includes / causes / uses / part-of /
   depends-on / affects / has-example / alias-of / measured-in / occurs-in;
   two co-mentioned entities in a short sentence get a "co-occurs" edge.
6. **Descriptions are real sentences** from the document (definitional first)
   — factual by construction, never hallucinated.

Output shape is identical to the old SLM contract
(`{entities[{name,type,desc}], relations[{head,relation,tail,desc}]}`), so the
merge/embed/store/retrieve layers below are unchanged.

### Communities

Label propagation over the undirected relation graph (≤ 8 iterations, weight =
edge count), deterministic ordering, singletons folded into the largest
community. Each of the top 8 communities gets a **deterministic template
summary** ("Theme: A, B, C. Links: A --is--> B") — the "global index" that
lets the SLM answer document-level questions, at microseconds per theme
instead of one model call per summary.

## 6. Retrieval + the 1280-token budget

`retrieve()` = local search + global layer, packed into ≤ 1.9k chars:

```
[KEY CONCEPTS]      ≤ 8 seed entities + one-line descriptions
[RELATIONSHIPS]     ≤ 8 relation lines (head --rel--> tail — desc)
[DOCUMENT THEMES]   ≤ 3 community summaries
[SOURCE PASSAGES]   ≤ 4 verbatim chunk excerpts (≤ 450 chars, page-tagged)
```

Card generation = **one SLM call per card** on that pack (temperature 0.45),
producing the exact web schema
(`title, category, explanation, keyPoints, summary, importance, color,
visualBrief`), then the Kotlin `CardSanitizer` (mirror of the web
`sanitizeCard`) clamps every field and strips links.

Token math that keeps everything inside `ekv1280`:
card ≈ 1000 (pack 640 + JSON out ~300) — the ONLY SLM call in the whole
pipeline; indexing never touches the model.

## 7. The SLM: why ~1.5B

| Candidate | Params | On-device verdict |
| --- | --- | --- |
| SmolLM-360M class | 0.36B | Fast but JSON discipline and multi-concept synthesis collapse |
| **Qwen2.5-1.5B-Instruct (q8)** | **1.5B** | **Sweet spot: strict JSON, 2-3 sentence synthesis, ~1.5 GB RAM, usable speed** |
| Qwen2.5-3B / Gemma-2-2B | 2-3B | Better prose, but ~3 GB RAM + 2× latency; OCR+embedder sessions push low-RAM phones into LMK kills |

Numbers on a mid-range 2024 phone (8 GB): load ~6-10 s, ~4-8 tok/s CPU,
~12-20 tok/s GPU. A card (~250 out-tokens) ≈ 15-40 s. INDEXING NO LONGER USES
THE SLM at all — a 48-chunk index builds in ~2-5 s (MiniLM embeddings +
deterministic extraction), so attaching a document to chat costs seconds of
setup and the model is loaded once, only to answer. Background WorkManager
jobs with live progress, so the app can be closed and the work finishes.

## 8. OCR engines (the user chooses)

| Engine | What it's for | On-disk | Notes |
| --- | --- | --- | --- |
| **PP-OCRv4 det+rec+cls** (PaddleOCR v4 mobile, ONNX) | Printed/scanned pages — **default** | **16.2 MB** (det 4.7 + rec 10.9 + cls 0.6 + charset 0.03) | Unbeatable size/accuracy; EN+CJK+Latin; our pipeline: DBNet → padded boxes → 0/180° cls → CTC rec |
| **TrOCR-base-handwritten int8** (encoder 88 MB + merged decoder 250 MB + BPE tokenizer) | Handwriting — **optional download**, never auto-fetched | **~340 MB** | The only proven ONNX handwriting model; line segmentation (ink projection) → 384×384 → encoder → KV-cached greedy decode |
| **Tesseract LSTM packs** | Other printed languages (20 langs, hin/ben/tam/…) | ~1-15 MB each | Kept as the third option |
| PDF text layer | Digital PDFs | 0 MB | Always used when present (PDFBox) |

Every model: downloaded once into `filesDir/<dir>/` → loaded into RAM per job →
unloaded on job end / memory pressure. Nothing ships in the APK; nothing stays
resident; deleting the app is the only thing that erases a model.

## 9. Peak memory budget (8 GB phone, worst case)

| Phase | Resident |
| --- | --- |
| Read (OCR) | PP-OCRv4 sessions ~60 MB or TrOCR ~380 MB (loaded one at a time) |
| Index (embed) | MiniLM ~25 MB (OCR already unloaded) |
| Index (extract) | MiniLM (unloaded before SLM) + SLM ~1.6 GB |
| Cards | SLM ~1.6 GB only |
| Graph db | SQLite pages, ≤ a few MB |

The engines are sequenced so the **big model is never resident together with
another model** — this is what keeps the pipeline alive on 4 GB devices.

## 9.5 The Document Knowledge Representation between OCR and GraphRAG

The indexer used to consume raw OCR text. Now the flow is:

```
Document input (PDF · image · scanned page · TXT)
   │
   ▼
Visual perception  —  OcrEngine.recognizeBlocks(): text + bbox + confidence
   │                  (PP-OCRv4 det boxes · TrOCR line bounds · Tesseract line iterator · text layer)
   ▼
dkr/StructureAnalyzer  —  reading order (rows + conservative column split),
   │                      headings (box height), chapter/section subtitles,
   │                      paragraphs (geometry + lexical merge), lists, tables,
   │                      equations, footnotes, figure regions (whitespace bands)
   ▼
dkr/ContextBuilder  —  local (prev/next) · section (heading chain) ·
   │                   document (title/chapter/section) context levels
   ▼
dkr/SemanticEnricher  —  deterministic relations (caption→figure "describes",
   │                     in-text "references Figure 4.2", heading defines_scope,
   │                     labels inside figure regions)  [EXTRACTED/HEURISTIC]
   │                     + optional SLM refinement with a hard honesty gate:
   │                     every INFERRED relation must quote verbatim supporting
   │                     text from its source element, else it is dropped
   ▼
Dkr (JSON, two layers)  —  visual evidence layer + reconstructed knowledge layer
   │
   ├─► Cards tab: Chunker.chunkDkr() → section-aware chunks
   │   ("[Section: Chapter > Sub] " prefixes) → GraphRAG index;
   │   card topics seeded from the real outline
   └─► Read tab: dkr-*.json output — traceable intermediate form
```

Why this matters for retrieval quality: chunks now carry their position in
the document's hierarchy, so the embedder matches *meaningful* units ("the
light-dependent reactions inside Photosynthesis > Light reactions") instead
of floating fragments. Why it matters for correctness: the OCR evidence
(boxes, confidence, reading order) inside the DKR is never overwritten — the
SLM can only ADD annotations carrying provenance, so a bad caption→figure
association can be traced to the exact layer and fixed there without
touching OCR or retraining anything.

Code: `dkr/Dkr.kt` (model + JSON), `dkr/StructureAnalyzer.kt`,
`dkr/ContextBuilder.kt`, `dkr/SemanticEnricher.kt`, `dkr/DkrStore.kt`;
structured OCR entry `OcrEngine.recognizeBlocks()`; worked example
`android-app/samples/sample-dkr.json`; JVM smoke test
`android-app/dkr-smoke/main.kt` (20 checks, no device needed).

## 10. Code map (all under `android-app/app/src/main/java/com/gencard/mobile/`)

| File | Role |
| --- | --- |
| `ModelCatalog.kt` | Verified URL + byte-size manifest for every bundle |
| `work/ModelDownloadWorker.kt` | Multi-file resumable downloader (serial queue, pause/cancel, 429-aware backoff), size-verified atomic swap |
| `OcrBlock.kt` | One recognized unit + bbox + confidence + engine (the DKR atom); reading-order text join |
| `dkr/Dkr.kt` | Two-layer document model (visual evidence + knowledge) with provenance |
| `dkr/StructureAnalyzer.kt` | Deterministic structure reconstruction (FORM/POSITION) |
| `dkr/ContextBuilder.kt` | Element/local/section/document context levels |
| `dkr/SemanticEnricher.kt` | Evidence-anchored relations + gated SLM refinement |
| `dkr/DkrStore.kt` | filesDir/dkr persistence |
| `PaddleOcrEngine.kt` | PP-OCRv4: DBNet det → boxes (+score) → cls → CTC rec (pure Android SDK, no OpenCV) |
| `TrocrEngine.kt` | TrOCR: line segmentation (with bounds) → encoder → KV-cached decoder loop |
| `BpeTokenizer.kt` | Byte-level BPE (GPT-2/RoBERTa) from `tokenizer.json` |
| `OcrEngine.kt` | Engine facade: user choice + local-storage ⇄ RAM lifecycle + `recognizeBlocks()` |
| `LlmEngine.kt` | MediaPipe LlmInference wrapper (ChatML one-shot calls) |
| `graphrag/Chunker.kt` | Page-aware chunking + DKR element chunking (section-aware) |
| `graphrag/WordPieceTokenizer.kt` | BERT WordPiece for MiniLM |
| `graphrag/Embedder.kt` | MiniLM int8 sessions + pooling + vector/blob math |
| `graphrag/GraphStore.kt` | SQLite schema: the vector db + property graph |
| `graphrag/EntityExtractor.kt` | SLM → JSON entities/relations, lenient parsing |
| `graphrag/CommunityBuilder.kt` | Label propagation + SLM summaries |
| `graphrag/GraphRag.kt` | Index orchestration (+ optional DKR) + local/global retrieval + context packing |
| `CardSanitizer.kt` | Web-compatible card JSON sanitizer (Kotlin port) |
| `work/CardsJobWorker.kt` | End-to-end background job: doc → index → cards → JSON/PNG/PDF |
