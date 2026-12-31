#!/bin/bash
# 需要自备 JDK17 + Android SDK 36 + build-tools 35，并设置 TOOLCHAIN 与 KEYSTORE_PASS
# 工具链复用 ../doubao-game/toolchain (JDK17 + Android SDK 36 + build-tools 35.0.0)
set -e
export LC_ALL=C.utf8 LANG=C.utf8
cd "$(dirname "$0")"
TOOLCHAIN="${TOOLCHAIN:-$HOME/android-toolchain}"
export JAVA_HOME="$TOOLCHAIN/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TOOLCHAIN/android-sdk/build-tools/35.0.0"
ANDROID_JAR="$TOOLCHAIN/android-sdk/platforms/android-36/android.jar"
OUT="$PWD/build"
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/res-compiled" "$OUT/gen"

echo "== 编译资源 =="
"$BT/aapt2" compile --dir app/res -o "$OUT/res-compiled"
"$BT/aapt2" link -o "$OUT/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest app/AndroidManifest.xml \
  --java "$OUT/gen" \
  "$OUT/res-compiled"/*.flat \
  --auto-add-overlay

echo "== 编译 Java =="
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 17 -target 17 \
  -classpath "$ANDROID_JAR" -d "$OUT/classes" \
  app/src/com/nihao/ai/*.java "$OUT/gen/com/nihao/ai/R.java"

echo "== R8 混淆压缩转 dex (min-api 33, 全模式) =="
R8_JAR="$TOOLCHAIN/android-sdk/cmdline-tools/latest/lib/r8.jar"
"$JAVA_HOME/bin/java" -cp "$R8_JAR" com.android.tools.r8.R8 --release --min-api 33 \
  --lib "$ANDROID_JAR" \
  --pg-conf proguard-rules.pro \
  --output "$OUT/dex" \
  $(find "$OUT/classes" -name "*.class")

echo "== 打包 =="
cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex && cd "$OLDPWD"
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ ! -f nihao-ai.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore nihao-ai.keystore \
    -alias nihaoai -keyalg RSA -keysize 2048 -validity 10950 \
    -storepass "$KEYSTORE_PASS" -keypass "$KEYSTORE_PASS" \
    -dname "CN=Nihao AI, O=Nihao, C=CN" >/dev/null 2>&1
  echo "已生成签名密钥 nihao-ai.keystore"
fi
"$BT/apksigner" sign --ks nihao-ai.keystore --ks-pass "pass:$KEYSTORE_PASS" \
  --key-pass "pass:$KEYSTORE_PASS" --out "$OUT/妳好AI.apk" "$OUT/aligned.apk"

mkdir -p "$PWD/dist" && cp "$OUT/"*.apk "$PWD/dist/" 2>/dev/null || true

echo "== 验证 =="
"$BT/apksigner" verify --verbose "$OUT/妳好AI.apk" | head -4
"$BT/aapt2" dump badging "$OUT/妳好AI.apk" | head -8
ls -lh "$OUT/妳好AI.apk" "$HOME/workspace/your_files/妳好AI.apk"
