#!/usr/bin/env bash
#
# 构建截图靶子 APK。和主模块一样不依赖 Gradle。
#
#   SDK=/opt/android-sdk KEYSTORE=/tmp/nfs.ks ./probe/build.sh
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${SDK:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BT_DIR="${BUILD_TOOLS:-$(ls -1 "$SDK/build-tools" 2>/dev/null | sort -V | tail -1)}"
BT="$SDK/build-tools/$BT_DIR"
ANDROID_JAR="$(ls -1 "$SDK"/platforms/*/android.jar 2>/dev/null | sort -V | tail -1)"
B="$ROOT/build"
OUT="$ROOT/dist/NFSProbe-v1.0.apk"

die() { echo "错误: $*" >&2; exit 1; }
[ -n "${ANDROID_JAR:-}" ] || die "找不到 android.jar"
[ -x "$BT/aapt2" ] || die "找不到 aapt2"

rm -rf "$B"; mkdir -p "$B/classes" "$B/dex" "$ROOT/dist"

echo "[1/5] link"
"$BT/aapt2" link -o "$B/base.apk" -I "$ANDROID_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --min-sdk-version 29 --target-sdk-version 35 \
  --version-code 1 --version-name "1.0"

echo "[2/5] javac"
javac -nowarn --release 17 -cp "$ANDROID_JAR" -d "$B/classes" \
  $(find "$ROOT/src" -name "*.java")

echo "[3/5] d8"
"$BT/d8" --min-api 29 --lib "$ANDROID_JAR" --output "$B/dex" \
  $(find "$B/classes" -name "*.class")

echo "[4/5] package"
cp "$B/base.apk" "$B/out.apk"
( cd "$B/dex" && zip -q "$B/out.apk" classes.dex )
"$BT/zipalign" -f 4 "$B/out.apk" "$B/out.aligned.apk"

echo "[5/5] sign"
if [ -n "${KEYSTORE:-}" ]; then
  "$BT/apksigner" sign --ks "$KEYSTORE" \
    --ks-pass "pass:${KS_PASS:-android}" --key-pass "pass:${KEY_PASS:-android}" \
    --ks-key-alias "${KS_ALIAS:-nfs}" --out "$OUT" "$B/out.aligned.apk"
  "$BT/apksigner" verify "$OUT" && echo "签名通过"
else
  cp "$B/out.aligned.apk" "${OUT%.apk}-unsigned.apk"
fi

ls -lh "$OUT" 2>/dev/null || true
