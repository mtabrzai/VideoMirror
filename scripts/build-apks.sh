#!/usr/bin/env bash
# Builds and signs both VideoMirror APKs in a bare sandbox (no Android Studio):
#   apk/videomirror-tv.apk     Fire TV display app (hosts the mirror server)
#   apk/videomirror-remote.apk phone camera app
# Downloads Temurin JDK 17, Android cmdline-tools, Gradle 8.7 into scripts/.sandbox/
# (gitignored). Network downloads use `node fetch` (curl may be blocked).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SB="$ROOT/scripts/.sandbox"
JDK="$SB/jdk17"
SDK="$SB/android-sdk"
GRADLE="$SB/gradle-8.7"
KS_DIR="$ROOT/scripts/.keystore"
KS="$KS_DIR/videomirror.jks"
PASS_FILE="$KS_DIR/ks.pass"
OUT="$ROOT/apk"

mkdir -p "$SB" "$KS_DIR" "$OUT"

dl() { # dl <url> <out>
  local url="$1" out="$2"
  if [ -s "$out" ]; then echo "have $out"; return 0; fi
  echo "downloading $url"
  node -e '
    const fs = require("fs");
    (async () => {
      const r = await fetch(process.argv[1]);
      if (!r.ok) throw new Error("HTTP " + r.status);
      const ab = await r.arrayBuffer();
      fs.writeFileSync(process.argv[2], Buffer.from(ab));
    })().catch((e) => { console.error(e.message); process.exit(1); });
  ' "$url" "$out"
}

# ---------- 1. JDK 17 ----------
if [ ! -x "$JDK/bin/java" ]; then
  echo "== JDK 17 =="
  dl "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse" "$SB/jdk17.tar.gz"
  mkdir -p "$JDK.tmp" && tar -xzf "$SB/jdk17.tar.gz" -C "$JDK.tmp"
  mv "$JDK.tmp"/jdk-17* "$JDK" && rmdir "$JDK.tmp"
fi
export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"
java -version

# ---------- 2. Android SDK ----------
if [ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then
  echo "== Android cmdline-tools =="
  dl "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" "$SB/cmdline-tools.zip"
  mkdir -p "$SDK/cmdline-tools"
  unzip -q -o "$SB/cmdline-tools.zip" -d "$SDK/cmdline-tools"
  mv "$SDK/cmdline-tools/cmdline-tools" "$SDK/cmdline-tools/latest"
fi
if [ ! -d "$SDK/platforms/android-34" ]; then
  echo "== SDK packages =="
  yes 2>/dev/null | "$SDK/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null || true
  "$SDK/cmdline-tools/latest/bin/sdkmanager" \
    "platforms;android-34" "build-tools;34.0.0" "platform-tools"
fi
printf 'sdk.dir=%s\n' "$SDK" > "$ROOT/android/local.properties"

# ---------- 3. Gradle 8.7 ----------
if [ ! -x "$GRADLE/bin/gradle" ]; then
  echo "== Gradle 8.7 =="
  dl "https://services.gradle.org/distributions/gradle-8.7-bin.zip" "$SB/gradle-8.7-bin.zip"
  mkdir -p "$SB/gradle-tmp" && unzip -q -o "$SB/gradle-8.7-bin.zip" -d "$SB/gradle-tmp"
  mv "$SB/gradle-tmp/gradle-8.7" "$GRADLE" && rmdir "$SB/gradle-tmp"
fi

# ---------- 4. Build both flavors ----------
echo "== gradle assemble =="
cd "$ROOT/android"
"$GRADLE/bin/gradle" --no-daemon -q :app:assembleTvRelease :app:assembleRemoteRelease

TV_UNSIGNED="$ROOT/android/app/build/outputs/apk/tv/release/app-tv-release-unsigned.apk"
RM_UNSIGNED="$ROOT/android/app/build/outputs/apk/remote/release/app-remote-release-unsigned.apk"
[ -f "$TV_UNSIGNED" ] || { echo "tv apk missing"; exit 1; }
[ -f "$RM_UNSIGNED" ] || { echo "remote apk missing"; exit 1; }

# ---------- 5. Sign ----------
BT="$SDK/build-tools/34.0.0"
if [ ! -f "$KS" ]; then
  echo "== new signing key =="
  node -e 'require("fs").writeFileSync(process.argv[1], require("crypto").randomBytes(24).toString("hex"))' "$PASS_FILE"
  chmod 600 "$PASS_FILE"
  keytool -genkeypair -keystore "$KS" -alias videomirror -keyalg RSA -keysize 2048 \
    -validity 10950 -storepass "$(cat "$PASS_FILE")" -keypass "$(cat "$PASS_FILE")" \
    -dname "CN=VideoMirror, OU=dev, O=mtabrzai, C=US"
fi
export KS_PASS="$(cat "$PASS_FILE")"

sign() { # sign <unsigned> <out>
  local tmp="$SB/aligned.apk"
  "$BT/zipalign" -f 4 "$1" "$tmp"
  "$BT/apksigner" sign --ks "$KS" --ks-pass env:KS_PASS --key-pass env:KS_PASS --out "$2" "$tmp"
  "$BT/apksigner" verify "$2"
}

echo "== sign =="
sign "$TV_UNSIGNED" "$OUT/videomirror-tv.apk"
sign "$RM_UNSIGNED" "$OUT/videomirror-remote.apk"

# ---------- 6. Verify ----------
echo "== verify =="
"$BT/aapt2" dump badging "$OUT/videomirror-tv.apk" | grep -E "^package|leanback" | head -5
"$BT/aapt2" dump badging "$OUT/videomirror-remote.apk" | grep -E "^package" | head -2
echo "-- tv manifest requires leanback, remote must not --"
"$BT/aapt2" dump xmltree --file AndroidManifest.xml "$OUT/videomirror-tv.apk" | grep -c leanback || true
"$BT/aapt2" dump xmltree --file AndroidManifest.xml "$OUT/videomirror-remote.apk" | grep -c leanback || true
echo "-- dex version (must be 037 for minSdk 24) --"
dexmagic() { unzip -p "$1" classes.dex 2>/dev/null | head -c 8 | od -c | head -1 || true; }
dexmagic "$OUT/videomirror-tv.apk"
dexmagic "$OUT/videomirror-remote.apk"
echo "-- bundled web assets in tv apk --"
unzip -l "$OUT/videomirror-tv.apk" | grep "assets/web/" | head -8 || true
ls -la "$OUT"
echo "DONE: $OUT/videomirror-tv.apk  $OUT/videomirror-remote.apk"
