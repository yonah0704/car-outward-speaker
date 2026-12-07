#!/usr/bin/env bash
# 构建车外喊话 App（纯自研，仅车外喊话 + 预设音频播放）
#
# 依赖：
#   - Android SDK（build-tools 28.0.3 + platforms/android-28），通过 ANDROID_SDK 指定
#   - JDK 17（javac/d8/apksigner），通过 JAVA_HOME 指定或已在 PATH
# 用法：
#   ./build.sh [输出.apk 路径]   # 默认输出 out/cartalk-v<版本号>.apk
# 签名：
#   首次构建会自动用 keytool 生成本地密钥 keystore.jks（已加入 .gitignore，
#   不会提交）。想用固定签名，把 keystore.jks 放到项目根目录即可。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK:-$HOME/android-sdk}"
BT="$SDK/build-tools/28.0.3"
JAR="$SDK/platforms/android-28/android.jar"
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/opt/jdk17/Contents/Home}"
export PATH="$JAVA_HOME/bin:$BT:$PATH"
VERSION=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$ROOT/AndroidManifest.xml" | head -1)
OUT="${1:-$ROOT/out/cartalk-v${VERSION}.apk}"
KS="$ROOT/keystore.jks"
PASS="${KS_PASS:-cartalk}"
BUILD="$ROOT/build"

rm -rf "$BUILD"; mkdir -p "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$(dirname "$OUT")"

echo "[1/5] 编译资源"
aapt2 compile --dir "$ROOT/res" -o "$BUILD/res.zip" >/dev/null

echo "[2/5] 链接清单"
# macOS 自带 bash 3.2：空数组在 set -u 下会报 unbound，这里用普通字符串避免踩坑
ASSETS_FLAG=""
if [ -d "$ROOT/assets" ]; then ASSETS_FLAG="-A $ROOT/assets"; fi
aapt2 link -o "$BUILD/base.apk" -I "$JAR" --manifest "$ROOT/AndroidManifest.xml" \
    -R "$BUILD/res.zip" --java "$BUILD/gen" --auto-add-overlay $ASSETS_FLAG >/dev/null

echo "[3/5] 编译 Java"
find "$ROOT/src" -name '*.java' > "$BUILD/sources.txt"
find "$BUILD/gen" -name 'R.java' >> "$BUILD/sources.txt"
javac -source 8 -target 8 -nowarn -bootclasspath "$JAR" -d "$BUILD/obj" @"$BUILD/sources.txt" 2>&1 \
    | grep -v 'bootstrap class path' || true
# 校验：每个源码类都必须产出 class，否则中止
for src in "$ROOT"/src/com/car/talk/*.java; do
    cls=$(basename "$src" .java)
    [ -f "$BUILD/obj/com/car/talk/$cls.class" ] || { echo "编译失败：缺少 $cls.class"; exit 1; }
done

echo "[4/5] 生成 dex"
CLASSES=()
while IFS= read -r f; do CLASSES+=("$f"); done < <(find "$BUILD/obj" -name '*.class' | sort)
d8 --min-api 26 --lib "$JAR" --output "$BUILD/dex" "${CLASSES[@]}" >/dev/null
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
( cd "$BUILD" && zip -qj unsigned.apk dex/classes.dex )

echo "[5/5] 对齐 + 签名"
if [ ! -f "$KS" ]; then
    echo "未找到 ${KS}，自动生成本地签名密钥（alias=cartalk，密码=${PASS}）"
    keytool -genkeypair -keystore "$KS" -alias cartalk -keyalg RSA -keysize 2048 \
        -validity 10000 -storepass "$PASS" -keypass "$PASS" \
        -dname "CN=car-outward-speaker, OU=dev, O=dev, L=dev, S=dev, C=CN" >/dev/null
fi
zipalign -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
apksigner sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
    --out "$OUT" "$BUILD/aligned.apk"
apksigner verify --print-certs "$OUT" | head -2
echo "完成：$OUT"; ls -l "$OUT"
