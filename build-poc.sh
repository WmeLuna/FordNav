#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BT="$SDK/build-tools/35.0.1"
PLATFORM="$SDK/platforms/android-36/android.jar"
OUT="$ROOT/work/poc-build"
CLASSES="$OUT/classes"
GEN="$OUT/gen"
APKDIR="$OUT/apk"
mkdir -p "$CLASSES" "$GEN" "$APKDIR" "$OUT/dex"
rm -rf "$CLASSES"/* "$GEN"/* "$APKDIR"/* "$OUT/dex"/*
rm -f "$OUT/resources.zip" "$OUT/resources.ap_" "$OUT/poc-unsigned.apk"

"$BT/aapt2" compile -o "$OUT/resources.zip" --dir "$ROOT/app/src/main/res"

"$BT/aapt2" link -o "$OUT/resources.ap_" \
  --manifest "$ROOT/app/src/main/AndroidManifest.xml" \
  -R "$OUT/resources.zip" \
  -I "$PLATFORM" \
  --java "$GEN" \
  --min-sdk-version 26 --target-sdk-version 35 \
  --version-code 15 --version-name 0.6.1 \
  --package-id 0x7f \
  --auto-add-overlay \
  --rename-manifest-package dev.codex.fordnavdisplay

find "$ROOT/app/src/main/java" "$GEN" -name '*.java' -print0 | \
  xargs -0 /usr/lib/jvm/java-21-temurin/bin/javac \
    -source 8 -target 8 -classpath "$PLATFORM" -d "$CLASSES"

"$BT/d8" --min-api 26 --lib "$PLATFORM" --output "$OUT/dex" \
  $(find "$CLASSES" -name '*.class' -print)

cp "$OUT/resources.ap_" "$OUT/poc-unsigned.apk"
(cd "$OUT/dex" && zip -q -X -0 "$OUT/poc-unsigned.apk" classes.dex)

KEYSTORE="$OUT/poc-debug.keystore"
if [[ ! -f "$KEYSTORE" ]]; then
  /usr/lib/jvm/java-21-temurin/bin/keytool -genkeypair -keystore "$KEYSTORE" \
    -storepass android -keypass android -alias androiddebugkey \
    -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000
fi
"$BT/zipalign" -f -p 4 "$OUT/poc-unsigned.apk" "$ROOT/outputs/FordNavDisplay-POC-unsigned-aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$ROOT/outputs/FordNavDisplay-POC.apk" "$ROOT/outputs/FordNavDisplay-POC-unsigned-aligned.apk"
rm "$ROOT/outputs/FordNavDisplay-POC-unsigned-aligned.apk"
rm -f "$ROOT/outputs/FordNavDisplay-POC.apk.idsig"
"$BT/apksigner" verify --verbose "$ROOT/outputs/FordNavDisplay-POC.apk"
echo "Built $ROOT/outputs/FordNavDisplay-POC.apk"
