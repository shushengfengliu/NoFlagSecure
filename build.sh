#!/usr/bin/env bash
#
# 不依赖 Gradle 的构建脚本。
#
# 用法：
#   ./build.sh
#
# 环境变量（都有默认值，按需覆盖）：
#   SDK        Android SDK 目录            默认 $ANDROID_HOME 或 ~/Android/Sdk
#   BUILD_TOOLS  build-tools 版本目录名    默认最新一个
#   KEYSTORE   签名用的 keystore 路径      不设则输出未签名 APK
#   KS_PASS / KEY_PASS / KS_ALIAS          默认 android / android / nfs
#
# 需要：aapt2、javac(17)、d8、zipalign、apksigner、zip
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${SDK:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BT_DIR="${BUILD_TOOLS:-$(ls -1 "$SDK/build-tools" 2>/dev/null | sort -V | tail -1)}"
BT="$SDK/build-tools/$BT_DIR"

# 编译用的 android.jar：取 SDK 里最高的平台
ANDROID_JAR="$(ls -1 "$SDK"/platforms/*/android.jar 2>/dev/null | sort -V | tail -1)"

XPOSED_JAR="${XPOSED_JAR:-}"
B="$ROOT/build"
OUT_DIR="$ROOT/dist"
VERSION_NAME="1.0.0"
VERSION_CODE=1000
OUT="$OUT_DIR/NoFlagSecure-v$VERSION_NAME"

die() { echo "错误: $*" >&2; exit 1; }

[ -n "${ANDROID_JAR:-}" ] || die "找不到 android.jar，请设置 SDK 环境变量"
[ -x "$BT/aapt2" ] || die "找不到 $BT/aapt2"
[ -n "$XPOSED_JAR" ] || die "请设置 XPOSED_JAR 指向 Xposed API jar（https://api.xposed.info/ 下载 api-82.jar）"

command -v javac >/dev/null || die "需要 JDK 17"
command -v zip   >/dev/null || die "需要 zip"

echo "SDK        = $SDK"
echo "build-tools= $BT_DIR"
echo "android.jar= $ANDROID_JAR"

rm -rf "$B/flat" "$B/gen" "$B/classes" "$B/dex" "$B/base.apk" "$B/out.apk" "$B/out.aligned.apk"
mkdir -p "$B/flat" "$B/gen" "$B/classes" "$B/dex" "$OUT_DIR"

echo "[1/6] aapt2 compile"
"$BT/aapt2" compile --dir "$ROOT/app/src/main/res" -o "$B/flat"

echo "[2/6] aapt2 link"
"$BT/aapt2" link -o "$B/base.apk" -I "$ANDROID_JAR" \
  --manifest "$ROOT/app/src/main/AndroidManifest.xml" \
  --java "$B/gen" -A "$ROOT/app/src/main/assets" \
  --min-sdk-version 29 --target-sdk-version 35 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  "$B"/flat/*.flat

echo "[3/6] javac"
javac -nowarn --release 17 -cp "$ANDROID_JAR:$XPOSED_JAR" -d "$B/classes" \
  $(find "$ROOT/app/src/main/java" "$B/gen" -name "*.java")

echo "[4/6] d8"
"$BT/d8" --min-api 29 --lib "$ANDROID_JAR" --output "$B/dex" \
  $(find "$B/classes" -name "*.class")

echo "[5/6] package"
cp "$B/base.apk" "$B/out.apk"
( cd "$B/dex" && zip -q "$B/out.apk" classes.dex )

echo "[6/6] zipalign + sign"
"$BT/zipalign" -f 4 "$B/out.apk" "$B/out.aligned.apk"

if [ -n "${KEYSTORE:-}" ]; then
  "$BT/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-pass "pass:${KS_PASS:-android}" \
    --key-pass "pass:${KEY_PASS:-android}" \
    --ks-key-alias "${KS_ALIAS:-nfs}" \
    --out "$OUT.apk" "$B/out.aligned.apk"
  "$BT/apksigner" verify "$OUT.apk" && echo "签名通过"
else
  cp "$B/out.aligned.apk" "$OUT-unsigned.apk"
  OUT="$OUT-unsigned"
  echo "未设置 KEYSTORE，输出未签名 APK"
fi

ls -lh "$OUT.apk"
sha256sum "$OUT.apk"
