#!/usr/bin/env bash
# GenCard Mobile — Kotlin JVM verification harness (runs on CI and locally).
#
#   1. FULL-TREE COMPILE — every app source (+ a stub set for the Android
#      framework, mirroring real signatures) with the SAME kotlinc the
#      project uses. This is the net that catches whole-tree breakage
#      before Gradle/CI does.
#   2. BEHAVIOUR TESTS — pure-logic tests of the chat pipeline (OCR router
#      decision table, tag protocol, DOCX reader, history budgets…).
#
# Requirements: JDK 11+, curl, unzip. kotlinc + jars are downloaded once
# into $HOME/.cache/gencard-verify and reused.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$HERE/../app/src/main/java"
CACHE="${HOME}/.cache/gencard-verify"
KOTLINC_VERSION=1.9.24
JSON_URL="https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar"
CORO_URL="https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.1/kotlinx-coroutines-core-jvm-1.8.1.jar"

mkdir -p "$CACHE"

# ── toolchain ─────────────────────────────────────────────────────────────
# KOTLINC_BIN can point to an existing kotlinc (e.g. the local sandbox);
# otherwise kotlinc is downloaded once into the cache.
KOTLINC="${KOTLINC_BIN:-$CACHE/kotlinc-$KOTLINC_VERSION/bin/kotlinc}"
if [ ! -x "$KOTLINC" ]; then
  echo "Downloading kotlinc $KOTLINC_VERSION…"
  curl -sSL -o "$CACHE/kotlin-compiler.zip" \
    "https://github.com/JetBrains/kotlin/releases/download/v${KOTLINC_VERSION}/kotlin-compiler-${KOTLINC_VERSION}.zip"
  unzip -q -o "$CACHE/kotlin-compiler.zip" -d "$CACHE/kc-$KOTLINC_VERSION"
  mv "$CACHE/kc-$KOTLINC_VERSION/kotlinc" "$CACHE/kotlinc-$KOTLINC_VERSION"
  rm -rf "$CACHE/kc-$KOTLINC_VERSION" "$CACHE/kotlin-compiler.zip"
fi

JSON_JAR="$CACHE/json.jar"
[ -f "$JSON_JAR" ] || curl -sSL -o "$JSON_JAR" "$JSON_URL"
CORO_JAR="$CACHE/coroutines.jar"
[ -f "$CORO_JAR" ] || curl -sSL -o "$CORO_JAR" "$CORO_URL"

CP="$JSON_JAR:$CORO_JAR"
FAILED=0

# ── 1. full-tree compile (stubs + all app sources minus CardSpec stack) ───
echo "── [1/4] full-tree compile (kotlinc $KOTLINC_VERSION) ──"
FILES=()
while IFS= read -r f; do
  case "$f" in
    */CardSpec.kt|*/work/CardsJobWorker.kt|*/work/CreateJobWorker.kt) continue ;;
  esac
  FILES+=("$f")
done < <(find "$APP" -name '*.kt' | sort)

OUT=$("$KOTLINC" -J-Xmx3g $(find "$HERE/stubs" -name '*.kt') "${FILES[@]}" \
      -cp "$CP" -d "$CACHE/app-verify.jar" 2>&1)
KEXIT=$?
if echo "$OUT" | grep -q "error: "; then
  echo "$OUT" | grep "error: " | head -40
  echo "FULL-TREE COMPILE: FAILED"
  FAILED=1
elif [ "$KEXIT" -ne 0 ]; then
  # compiler crashed (OOM/kill) without emitting Kotlin errors — NEVER treat
  # an empty log as success
  echo "$OUT" | tail -5
  echo "FULL-TREE COMPILE: CRASHED (kotlinc exit $KEXIT, no error lines)"
  FAILED=1
else
  echo "FULL-TREE COMPILE: OK ($(echo "$OUT" | grep -c 'warning' || true) warnings)"
fi

# ── 2. behaviour tests (pure chat logic, no framework) ────────────────────
echo "── [2/5] behaviour tests (chat pipeline) ──"
TESTOUT=$("$KOTLINC" "$HERE/tests/VerifyChatLogic.kt" \
  "$APP/com/gencard/mobile/CardSanitizer.kt" \
  "$APP/com/gencard/mobile/chat/StreamHarness.kt" \
  "$APP/com/gencard/mobile/chat/ChatModels.kt" \
  "$APP/com/gencard/mobile/chat/ChatTags.kt" \
  "$APP/com/gencard/mobile/chat/OcrRouter.kt" \
  "$APP/com/gencard/mobile/chat/DocxReader.kt" \
  "$APP/com/gencard/mobile/chat/ChatEngine.kt" \
  "$APP/com/gencard/mobile/graphrag/Chunker.kt" \
  "$APP/com/gencard/mobile/graphrag/ExtractionJson.kt" \
  "$APP/com/gencard/mobile/dkr/Dkr.kt" \
  -cp "$JSON_JAR" -d "$CACHE/test-classes" 2>&1)
if echo "$TESTOUT" | grep -q "error: "; then
  echo "$TESTOUT" | grep "error: " | head -20
  echo "TEST COMPILE: FAILED"
  FAILED=1
else
  # stdlib lives next to the kotlinc we actually used (works for both the
  # downloaded copy and a KOTLINC_BIN override)
  KLIB="$(cd "$(dirname "$KOTLINC")/.." && pwd)/lib/kotlin-stdlib.jar"
  java -cp "$CACHE/test-classes:$JSON_JAR:$KLIB" \
    VerifyChatLogicKt || FAILED=1
fi

# ── 3. behaviour tests (FAST GraphRAG build — SLM-free pipeline) ──────────
echo "── [3/5] behaviour tests (fast GraphRAG) ──"
GROUT=$("$KOTLINC" "$HERE/tests/VerifyLightGraph.kt" \
  "$APP/com/gencard/mobile/graphrag/LightExtractor.kt" \
  "$APP/com/gencard/mobile/graphrag/CommunityBuilder.kt" \
  "$APP/com/gencard/mobile/graphrag/GraphRows.kt" \
  "$APP/com/gencard/mobile/graphrag/Chunker.kt" \
  "$APP/com/gencard/mobile/graphrag/ExtractionJson.kt" \
  "$APP/com/gencard/mobile/dkr/Dkr.kt" \
  -cp "$JSON_JAR" -d "$CACHE/graph-test-classes" 2>&1)
if echo "$GROUT" | grep -q "error: "; then
  echo "$GROUT" | grep "error: " | head -20
  echo "GRAPH TEST COMPILE: FAILED"
  FAILED=1
else
  KLIB2="$(cd "$(dirname "$KOTLINC")/.." && pwd)/lib/kotlin-stdlib.jar"
  java -cp "$CACHE/graph-test-classes:$JSON_JAR:$KLIB2" \
    VerifyLightGraphKt || FAILED=1
fi

# ── 4. behaviour tests (STREAMING pipeline — tag harness + segments) ──
echo "── [4/5] behaviour tests (streaming pipeline) ──"
STROUT=$("$KOTLINC" "$HERE/tests/VerifyStream.kt" \
  "$APP/com/gencard/mobile/CardSanitizer.kt" \
  "$APP/com/gencard/mobile/chat/StreamHarness.kt" \
  "$APP/com/gencard/mobile/chat/ChatModels.kt" \
  "$APP/com/gencard/mobile/chat/ChatTags.kt" \
  "$APP/com/gencard/mobile/chat/ChatEngine.kt" \
  -cp "$JSON_JAR" -d "$CACHE/stream-test-classes" 2>&1)
if echo "$STROUT" | grep -q "error: "; then
  echo "$STROUT" | grep "error: " | head -20
  echo "STREAM TEST COMPILE: FAILED"
  FAILED=1
else
  KLIB3="$(cd "$(dirname "$KOTLINC")/.." && pwd)/lib/kotlin-stdlib.jar"
  java -cp "$CACHE/stream-test-classes:$JSON_JAR:$KLIB3" \
    VerifyStreamKt || FAILED=1
fi

# ── 5. structural guards — the fast path must stay SLM-free ────────────
echo "── [5/5] structural guards ──"
if grep -rn "LlmEngine" "$APP/com/gencard/mobile/graphrag/" >/dev/null 2>&1; then
  echo "GUARD FAILED: SLM referenced inside graphrag/ (GraphRAG build must stay SLM-free):"
  grep -rn "LlmEngine" "$APP/com/gencard/mobile/graphrag/"
  FAILED=1
else
  echo "GUARD OK: graphrag/ has zero SLM references"
fi

if [ "$FAILED" -ne 0 ]; then
  echo "VERIFY RESULT: FAILED"
  exit 1
fi
echo "VERIFY RESULT: OK"
