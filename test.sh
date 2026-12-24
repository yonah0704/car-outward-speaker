#!/usr/bin/env bash
# 脱离车机的离线自检：编译真实的 QnxClient/WavUtil/StreamDsp/LiveTalk 到标准 JVM 并跑断言
# 不涉及 ADB、QNX、telnet、wave；车机连不上时也能验证纯逻辑是否正确
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
JDK="$HOME/.local/opt/jdk17/Contents/Home"
OUT="$ROOT/build/offline"

rm -rf "$OUT"; mkdir -p "$OUT"
"$JDK/bin/javac" -source 8 -target 8 -nowarn -d "$OUT" \
    "$ROOT/test/android/util/Log.java" \
    "$ROOT/src/com/car/talk/ChannelConfig.java" \
    "$ROOT/src/com/car/talk/QnxClient.java" \
    "$ROOT/src/com/car/talk/WavUtil.java" \
    "$ROOT/src/com/car/talk/StreamDsp.java" \
    "$ROOT/src/com/car/talk/StreamEnhancer.java" \
    "$ROOT/src/com/car/talk/EchoCancel.java" \
    "$ROOT/src/com/car/talk/LiveTalk.java" \
    "$ROOT/src/com/car/talk/QrCode.java" \
    "$ROOT/test/OfflineCheck.java"
"$JDK/bin/java" -cp "$OUT:$ROOT/test" OfflineCheck

echo
echo "=== 页面 ↔ 原生 契约 ==="
node "$ROOT/test/contract_test.js"

echo
echo "=== 桥接层契约 ==="
node "$ROOT/test/bridge_test.js"
