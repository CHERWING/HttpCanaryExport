#!/usr/bin/env bash
# 手工构建 LSPosed 模块 APK（不用 Gradle / Android Studio）
#
# 前置：JDK 17+ 和 Android SDK（platforms;android-34 + build-tools）。
# 脚本会自动探测 JAVA_HOME / ANDROID_HOME，也可手动指定：
#   JAVA_HOME=/path/to/jdk ANDROID_HOME=/path/to/sdk ./build_apk.sh
#
# Xposed API 用 stubs/ 里的编译期桩（只含本模块用到的签名），
# 桩类不会打进 dex，运行时由 LSPosed 提供真实实现。
set -euo pipefail
cd "$(dirname "$0")"

VERSION_NAME="${VERSION_NAME:-1.5.2}"
VERSION_CODE="${VERSION_CODE:-18}"
MIN_SDK=24
TARGET_SDK=34

# ---- 探测 JDK ----
if [ -z "${JAVA_HOME:-}" ]; then
    for cand in "$HOME/workspace/tools/jdk17" /usr/lib/jvm/java-17-openjdk-amd64; do
        if [ -x "$cand/bin/javac" ]; then JAVA_HOME="$cand"; break; fi
    done
fi
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
command -v javac >/dev/null || { echo "找不到 javac，请装 JDK 17+ 或设置 JAVA_HOME"; exit 1; }

# ---- 探测 Android SDK ----
if [ -z "${ANDROID_HOME:-}" ]; then
    for cand in "$HOME/workspace/tools/android-sdk" "$HOME/Android/Sdk" \
                "$HOME/Library/Android/sdk"; do
        if [ -d "$cand/platforms" ]; then ANDROID_HOME="$cand"; break; fi
    done
fi
ANDROID_JAR="${ANDROID_HOME:-}/platforms/android-34/android.jar"
[ -f "$ANDROID_JAR" ] || {
    echo "找不到 $ANDROID_JAR"
    echo "请装 Android SDK 的 platforms;android-34 和 build-tools，并设置 ANDROID_HOME"
    exit 1
}
BUILD_TOOLS="$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)"
BUILD_TOOLS="${BUILD_TOOLS%/}"
echo "JDK:        $(javac -version 2>&1)"
echo "android.jar: $ANDROID_JAR"
echo "build-tools: $BUILD_TOOLS"

BUILD=build
rm -rf "$BUILD"
mkdir -p "$BUILD/stubs" "$BUILD/classes" "$BUILD/dex" "$BUILD/gen"

echo "== 编译 Xposed API 桩 =="
find stubs -name '*.java' > "$BUILD/stub-sources.txt"
javac -bootclasspath "$ANDROID_JAR" -source 8 -target 8 -encoding UTF-8 -d "$BUILD/stubs" @"$BUILD/stub-sources.txt"

echo "== aapt2 编译资源 =="
"$BUILD_TOOLS/aapt2" compile --dir app/src/main/res -o "$BUILD/res.zip"
"$BUILD_TOOLS/aapt2" link \
    -o "$BUILD/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest app/src/main/AndroidManifest.xml \
    -A app/src/main/assets \
    --java "$BUILD/gen" \
    --min-sdk-version "$MIN_SDK" \
    --target-sdk-version "$TARGET_SDK" \
    --version-code "$VERSION_CODE" \
    --version-name "$VERSION_NAME" \
    "$BUILD/res.zip"

echo "== 编译模块代码 =="
find app/src/main/java "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
javac -bootclasspath "$ANDROID_JAR" -classpath "$BUILD/stubs" \
    -source 8 -target 8 -encoding UTF-8 \
    -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "== d8 转 dex（只含模块类，不含桩） =="
find "$BUILD/classes" -name '*.class' > "$BUILD/classes.txt"
"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api "$MIN_SDK" \
    --output "$BUILD/dex" @"$BUILD/classes.txt"

echo "== 打包 / 对齐 / 签名 =="
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
(cd "$BUILD/dex" && zip -q ../unsigned.apk classes.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

# debug 签名：首次构建自动生成 debug.keystore（已 gitignore 语义，勿外传）
# 换机器重建会生成新 key，覆盖安装前需先卸载旧模块。
if [ ! -f debug.keystore ]; then
    keytool -genkeypair -keystore debug.keystore -alias androiddebugkey \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass android -keypass android \
        -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
    echo "已生成 debug.keystore"
fi

OUT="HttpCanaryExport-lsposed-v${VERSION_NAME}.apk"
"$BUILD_TOOLS/apksigner" sign \
    --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
    --out "$OUT" "$BUILD/aligned.apk"
"$BUILD_TOOLS/apksigner" verify "$OUT"

echo
echo "构建完成: $(pwd)/$OUT"
ls -lh "$OUT"
unzip -l "$OUT"
