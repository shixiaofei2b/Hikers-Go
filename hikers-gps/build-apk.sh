#!/usr/bin/env bash
# Hikers Go —— Android APK 打包脚本（ASCII 路径版，规避原生 exe 的中文路径编码问题）
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
# 工具链位置可用环境变量覆盖；默认 /c/hb-build/tc（下面需要有 jdk-17.x/ 和 sdk/）
TC="${HG_TOOLCHAIN:-/c/hb-build/tc}"
JDK="${HG_JDK:-$TC/jdk-17.0.21+9}"
SDK="$TC/sdk"
BT="$SDK/build-tools/34.0.0"
PLATFORM_JAR="$SDK/platforms/android-34/android.jar"

AAPT2="$BT/aapt2.exe"
ZIPALIGN="$BT/zipalign.exe"
D8_JAR="$BT/lib/d8.jar"
APKSIGNER_JAR="$BT/lib/apksigner.jar"

SRC="$ROOT/android"                 # 源工程（中文路径，仅 cp 用）
STAGE="/c/hb-build/app"             # ASCII 中转
OUT="/c/hb-build/out"               # ASCII 输出
GEN="$OUT/gen"
CLASSES="$OUT/classes"
KS="$ROOT/release.keystore"
APK_OUT="$ROOT/Hikers_Go.apk"      # 最终产物放回工程目录
# 签名口令：默认的只适合本地调试，正式发布请用 HG_KS_PASS 换成自己的强口令，
# 并删掉自动生成的 release.keystore（或用 keytool 自己生成一个）。
KS_PASS="${HG_KS_PASS:-hikersgps2026}"

export JAVA_HOME="$JDK"
JAVA="$JDK/bin/java"
JAVAC="$JDK/bin/javac"
JAR="$JDK/bin/jar"
KEYTOOL="$JDK/bin/keytool"

echo "[1/9] 同步源码到 ASCII 中转目录"
rm -rf "$STAGE" "$OUT"; mkdir -p "$STAGE/assets" "$OUT" "$GEN" "$CLASSES"
cp -r "$SRC/res" "$STAGE/res"
cp -r "$SRC/src" "$STAGE/src"
cp "$SRC/AndroidManifest.xml" "$STAGE/AndroidManifest.xml"
cp "$ROOT/../trailmesh/index.html" "$STAGE/assets/index.html"
echo "      HTML: $(wc -c < "$STAGE/assets/index.html") bytes"

echo "[2/9] aapt2 compile 资源"
"$AAPT2" compile --dir "$STAGE/res" -o "$OUT/res.zip"

echo "[3/9] aapt2 link 生成基础 APK"
"$AAPT2" link -o "$OUT/base.apk" -I "$PLATFORM_JAR" \
  --manifest "$STAGE/AndroidManifest.xml" -R "$OUT/res.zip" \
  -A "$STAGE/assets" \
  --java "$GEN" --min-sdk-version 21 --target-sdk-version 34

echo "[4/9] javac 编译"
"$JAVAC" -encoding UTF-8 -source 1.8 -target 1.8 -cp "$PLATFORM_JAR" -d "$CLASSES" \
  "$STAGE/src/com/hikersgps/MainActivity.java" \
  "$STAGE/src/com/hikersgps/AndroidBridge.java" \
  "$STAGE/src/com/hikersgps/TileStore.java" \
  "$STAGE/src/com/hikersgps/MigServer.java" \
  "$STAGE/src/com/hikersgps/RecService.java" \
  "$STAGE/src/com/hikersgps/NetKeepService.java" \
  "$STAGE/src/com/hikersgps/RecOverlay.java" \
  "$STAGE/src/com/hikersgps/ShareProvider.java" \
  "$GEN/com/hikersgps/R.java" 2>"$OUT/javac.log" || { cat "$OUT/javac.log"; exit 1; }

echo "[5/9] d8 生成 classes.dex"
"$JAR" cf "$OUT/classes.jar" -C "$CLASSES" .
"$JAVA" -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 21 --lib "$PLATFORM_JAR" --output "$OUT" "$OUT/classes.jar"

echo "[6/9] 合并 classes.dex"
cd "$OUT"; "$JAR" uf base.apk classes.dex; cd "$ROOT"

echo "[7/9] zipalign 对齐"
"$ZIPALIGN" -f 4 "$OUT/base.apk" "$OUT/aligned.apk"

echo "[8/9] 生成 release 密钥"
if [ ! -f "$KS" ]; then
  "$KEYTOOL" -genkeypair -keystore "$KS" -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -alias hikersgps -keyalg RSA -keysize 4096 -validity 36500 \
    -dname "CN=Hikers Go, OU=Mobile, O=HikersGo, L=Chengdu, ST=Sichuan, C=CN" >/dev/null 2>&1
fi

echo "[9/9] apksigner 签名（release）"
"$JAVA" -jar "$APKSIGNER_JAR" sign --ks "$KS" --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" --ks-key-alias hikersgps \
  --out "$APK_OUT" "$OUT/aligned.apk"

echo ""
echo "=========================================="
echo "  DONE: $APK_OUT"
echo "  size: $(ls -la "$APK_OUT" | awk '{print $5}') bytes"
echo "=========================================="
"$JAVA" -jar "$APKSIGNER_JAR" verify --print-certs "$APK_OUT" 2>&1 | head -3
