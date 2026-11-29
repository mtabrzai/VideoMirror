#!/usr/bin/env bash
# verify-apks.sh <repo-root> <owner/repo> <branch>
# Full audit of a Fire TV + phone-remote project (see VERIFY.md):
#   A. static source/technology checks
#   B. APK signature + badging + dex version + bundled assets (needs the sandbox
#      JDK/SDK produced by scripts/build-apks.sh, or JDK17+build-tools on PATH)
#   C. server smoke tests (Node + JVM MiniServer), UDP discovery probe, jsdom page E2E
#   D. APKs committed on the branch and downloadable (raw URL 200 + git blob sha match)
set -u

ROOT="$(cd "${1:-.}" && pwd)"
OWNER_REPO="${2:?usage: verify-apks.sh <repo-root> <owner/repo> <branch>}"
BRANCH="${3:?usage: verify-apks.sh <repo-root> <owner/repo> <branch>}"
cd "$ROOT"

PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "  PASS $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  FAIL $1"; }
check(){ if [ "$2" = "0" ]; then ok "$1"; else bad "$1"; fi; }
has()  { grep -q "$2" "$1" 2>/dev/null; }
lacks(){ ! grep -q "$2" "$1" 2>/dev/null; }

# --- locate JDK + build-tools (prefer the sandbox toolchain from build-apks.sh) ---
if [ -x "$ROOT/scripts/.sandbox/jdk17/bin/java" ]; then
  export JAVA_HOME="$ROOT/scripts/.sandbox/jdk17"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
BT=""
for d in "$ROOT"/scripts/.sandbox/android-sdk/build-tools/*/; do BT="$d"; done
if [ -z "$BT" ] && command -v aapt2 >/dev/null 2>&1; then BT="$(dirname "$(command -v aapt2)")/"; fi
if [ -z "$BT" ]; then echo "no Android build-tools found (run scripts/build-apks.sh first)"; exit 1; fi
echo "build-tools: $BT"

echo "== A. static source/technology audit =="
BG="$ROOT/android/app/build.gradle"
has "$BG" "productFlavors";                                        check "build.gradle has productFlavors" $?
has "$BG" "applicationId 'com.videomirror.tv'";                    check "tv flavor applicationId" $?
has "$BG" "applicationId 'com.videomirror.remote'";                check "remote flavor applicationId" $?
has "$BG" "compileSdk 34";                                         check "compileSdk 34" $?
has "$BG" "minSdk 24";                                             check "minSdk 24" $?
has "$BG" "targetSdk 34";                                          check "targetSdk 34" $?
has "$BG" "VERSION_17";                                            check "jvmTarget 17 (AGP 8.x)" $?
has "$BG" "copyWebAssets";                                         check "web app copied into tv assets" $?
TVM="$ROOT/android/app/src/tv/AndroidManifest.xml"
has "$TVM" "LEANBACK_LAUNCHER";                                    check "tv manifest: LEANBACK_LAUNCHER" $?
has "$TVM" 'android.software.leanback';                            check "tv manifest: leanback feature" $?
has "$TVM" 'required="true"';                                      check "tv manifest: leanback required" $?
RVM="$ROOT/android/app/src/remote/AndroidManifest.xml"
has "$RVM" "tools:replace";                                        check "remote manifest: tools:replace orientation" $?
lacks "$RVM" "software.leanback";                                  check "remote manifest: no leanback requirement" $?
SM="$ROOT/android/app/src/main/AndroidManifest.xml"
has "$SM" "android.permission.INTERNET";                           check "shared manifest: INTERNET" $?
has "$SM" 'usesCleartextTraffic="true"';                           check "shared manifest: usesCleartextTraffic" $?
has "$SM" 'android.hardware.touchscreen';                          check "shared manifest: touchscreen declared" $?
has "$SM" 'android:required="false"';                              check "shared manifest: touchscreen required=false" $?
has "$SM" 'android:exported="true"';                               check "shared manifest: activity exported" $?
has "$SM" "banner";                                                check "shared manifest: banner set" $?
[ -f "$ROOT/android/app/src/main/java/com/videomirror/tv/MiniServer.java" ]; check "in-TV MiniServer exists" $?
[ -f "$ROOT/android/app/src/main/java/com/videomirror/tv/Discovery.java" ];  check "UDP Discovery exists" $?
[ -f "$ROOT/android/app/src/main/java/com/videomirror/tv/WsClient.java" ];   check "WsClient exists" $?
has "$ROOT/public/style.css" '\[hidden\]';                         check "web CSS: [hidden] rule present" $?
has "$ROOT/public/style.css" 'display: none !important';           check "web CSS: [hidden] forced display:none" $?
CSS_BAD="$(sed 's:/\*.*\*/::g' "$ROOT"/public/*.css "$ROOT"/public/*.html | grep -nE 'inset:|100dvh|clamp\(|(^|[^a-z-])gap:' || true)"
if [ -n "$CSS_BAD" ]; then
  bad "web CSS: no inset/100dvh/clamp()/gap (found: $(echo "$CSS_BAD" | head -1))"
else
  ok "web CSS: no inset/100dvh/clamp()/gap"
fi
has "$ROOT/.gitignore" "android/local.properties";                 check ".gitignore covers local.properties" $?
has "$ROOT/.gitignore" "android/app/build/";                       check ".gitignore covers build outputs" $?

echo "== B. APK signature / badging / dex / assets =="
TMPD="$(mktemp -d)"
for apk in "$ROOT"/apk/*.apk; do
  base="$(basename "$apk")"
  [ -f "$apk" ] || { bad "apk/$base exists"; continue; }
  ok "apk/$base exists ($(stat -c%s "$apk") bytes)"
  "$BT/apksigner" verify "$apk" >/dev/null 2>&1;                  check "apk/$base: apksigner verify" $?
  "$BT/aapt2" dump badging "$apk" > "$TMPD/badging.txt" 2>/dev/null
  has "$TMPD/badging.txt" "^package: name=";                       check "apk/$base: badging parses" $?
  unzip -p "$apk" classes.dex > "$TMPD/classes.dex" 2>/dev/null
  magic="$(od -An -tx1 -N8 "$TMPD/classes.dex" | tr -d ' \n')"
  [ "$magic" = "6465780a30333700" ]
  check "apk/$base: dex header 037 (minSdk 24) [got $magic]" $?
  case "$base" in
    *tv*)
      has "$TMPD/badging.txt" "leanback-launchable-activity";     check "tv apk: leanback-launchable-activity" $?
      has "$TMPD/badging.txt" "android.software.leanback";         check "tv apk: requires leanback" $?
      n=$(unzip -l "$apk" 2>/dev/null | grep -c 'assets/web/')
      [ "$n" -ge 5 ];                                              check "tv apk: assets/web bundled ($n files)" $?
      ;;
    *remote*|*phone*)
      has "$TMPD/badging.txt" "launchable-activity";               check "remote apk: plain launchable-activity" $?
      lacks "$TMPD/badging.txt" "leanback";                        check "remote apk: no leanback" $?
      grep -a -q "VIDEOMIRROR_DISCOVER" "$TMPD/classes.dex";       check "remote apk: dex contains discovery protocol" $?
      ;;
  esac
done

echo "== C. server smoke + UDP discovery + page E2E =="
node test/smoke.js > "$TMPD/smoke-node.txt" 2>&1; rc=$?
check "node test/smoke.js (Node server): $(tail -1 "$TMPD/smoke-node.txt")" $rc

CLASSES="$TMPD/classes"
mkdir -p "$CLASSES"
javac -d "$CLASSES" android/app/src/main/java/com/videomirror/tv/*.java 2>"$TMPD/javac.txt"; rc=$?
check "javac compiles pure-Java server classes" $rc
JAVA_HOME="${JAVA_HOME:-}" node test/smoke.js --java "$CLASSES" > "$TMPD/smoke-java.txt" 2>&1; rc=$?
check "node test/smoke.js --java (JVM MiniServer): $(tail -1 "$TMPD/smoke-java.txt")" $rc

# UDP discovery against a live JVM MiniServer (retry: the smoke-test server may
# still be releasing UDP 8772 right before this)
java -cp "$CLASSES" com.videomirror.tv.MiniServer public 0 > "$TMPD/miniserver.txt" 2>&1 &
MSPID=$!
UDP_RC=1
for i in 1 2 3 4 5; do
  sleep 2
  node test/udp-probe.js 8772 > "$TMPD/udp.txt" 2>&1 && { UDP_RC=0; break; }
done
check "UDP discovery probe: $(tail -1 "$TMPD/udp.txt")" $UDP_RC
kill $MSPID 2>/dev/null

# jsdom page E2E (install jsdom on demand)
if ! node -e "require('jsdom')" >/dev/null 2>&1; then
  npm install --no-save jsdom >/dev/null 2>&1
fi
if node -e "require('jsdom')" >/dev/null 2>&1; then
  node test/page-e2e.js > "$TMPD/e2e.txt" 2>&1; rc=$?
  check "jsdom page E2E: $(tail -1 "$TMPD/e2e.txt")" $rc
else
  bad "jsdom page E2E: jsdom not installable"
fi

echo "== D. APKs downloadable from the branch =="
for apk in "$ROOT"/apk/*.apk; do
  base="$(basename "$apk")"
  meta="$(gh api "repos/$OWNER_REPO/contents/apk/$base?ref=$BRANCH" --jq '[.sha, .size, .download_url] | @tsv' 2>/dev/null)"
  rsha="$(echo "$meta" | cut -f1)"; rsize="$(echo "$meta" | cut -f2)"; rurl="$(echo "$meta" | cut -f3)"
  lsha="$(git hash-object "$apk")"; lsize="$(stat -c%s "$apk")"
  [ -n "$rsha" ] && [ "$rsha" = "$lsha" ]; rc=$?
  check "apk/$base: on branch $BRANCH, git blob sha matches ($rsha)" $rc
  [ "$rsize" = "$lsize" ]; rc=$?
  check "apk/$base: size matches ($rsize bytes)" $rc
  # HTTP check via the API's download_url (tokenized raw URL; the bare
  # raw.githubusercontent.com path may be blocked by sandbox egress proxies)
  code="$(node -e "fetch(process.argv[1],{method:'HEAD'}).then(r=>console.log(r.status+' '+(r.headers.get('content-length')||''))).catch(e=>console.log('ERR '+e.message))" "$rurl")"
  case "$code" in
    "200 $rsize") ok "apk/$base: download URL HTTP 200, $rsize bytes";;
    200\ *)       ok "apk/$base: download URL HTTP 200 ($code)";;
    *)            bad "apk/$base: download URL failed ($code)";;
  esac
  echo "       raw link (public repos): https://raw.githubusercontent.com/$OWNER_REPO/$BRANCH/apk/$base"
  echo "       private repo: download via gh api download_url or the branch's apk/ folder while signed in"
done

echo
echo "VERIFY RESULT: $PASS passed, $FAIL failed"
rm -rf "$TMPD"
[ "$FAIL" = "0" ]
