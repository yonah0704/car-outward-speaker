# car-outward-speaker 车外喊话

一个运行在 Android 车机上的**车外喊话**应用：按住说话，声音从车外扬声器实时播出；
另带 3×3 九格预设音效库，可在行车场景一键外放。纯自研实现，不包含任何第三方
应用的代码、素材或签名校验逻辑。

> ⚠️ 免责声明：本项目用于**个人自有车辆的技术研究**。涉及的车内服务地址、包名等
> 均来自对本人车辆的观察，与任何厂商无关；请勿用于干扰他人或违反当地法律法规的
> 场景。行车时请注意安全，外放喊话不得影响正常驾驶。

## 功能

- **实时喊话（PTT）**：麦克风采集 → 8 kHz 重采样 → DSP（噪声门 / AGC / 抗混叠滤波）→
  车外通道实时播放；按住说话、松手结束（支持方向盘语音键与悬浮球长按两种触发）。
- **回声抑制**：针对「麦克风贴着外放喇叭」的强耦合场景做了噪声门 + AGC 上限 +
  环路增益守护，避免啸叫与重复播放。
- **3×3 预设音效库**：九格槽位，点格即播；支持手机扫码上传 WAV、U 盘导入、改名删除。
- **悬浮球入口**：短按进界面、长按喊话、可拖动吸边。
- **蓝牙手柄快捷键**：L1/R1 喊话、A/B/X 播放前三格预设。
- **手机上传服务**：内置 HTTP 服务器 + 纯 Java 实现的二维码生成，扫码即传。

## 架构

```
assets/ui/index.html  (WebView UI, 虚拟 https origin)
        │  bridge.js 把 /api/* 转发给原生
        ▼
   TalkHost.java       (路由 / 状态)
   ├─ LiveTalk.java    采集 + 实时推流
   ├─ StreamDsp.java   噪声门 / AGC / 滤波 / 环路守护
   ├─ QnxClient.java   车外音频通道（telnet 协议自研实现）
   ├─ SoundLib.java    九格音效库（files/lib + index.json）
   ├─ UploadServer.java 扫码上传 (:8088)
   ├─ FloatBallService.java  悬浮球 + 手柄收键窗
   └─ VrKeyReceiver / VrKeyUpMonitor  方向盘语音键 PTT（按住说话 · 松手结束）
```

- WebView 固定使用 `https://appassets.androidplatform.net/assets/` 虚拟源 +
  `shouldInterceptRequest` 回包（`file://` 源下录不了音），回包必须带
  `Cache-Control: no-store` 否则换 APK 后页面不更新。
- 采集 16 kHz → 下发 8 kHz（两级 24 dB/oct 抗混叠低通），车机 WebView 是
  Chromium 66，页面样式与 AudioContext 均按此约束实现。

## 构建

需要 Android SDK（build-tools 28.0.3、platforms/android-28）与 JDK 17：

```bash
ANDROID_SDK=你的SDK路径 JAVA_HOME=你的JDK17路径 ./build.sh
# 产物 out/cartalk.apk；首次构建自动生成本地签名 keystore.jks（不入库）
```

## 测试

```bash
./test.sh   # OfflineCheck 离线自检 + contract_test.js 合同测试 + bridge_test.js
```

## 目标设备与约束

- 面向 Android 9（minSdk 21 / targetSdk 28）的车机横屏环境（2880×1080）。
- manifest 必须声明 `uses-sdk minSdk21/targetSdk28`，否则部分车机会把窗口塞进
  810×320 小窗。
- 车机 WebView 为 Chromium 66：不支持 CSS `clamp()` / flex `gap`，需写
  vh/vw 降级；`AudioContext({sampleRate:16000})` 会被忽略，页面需自行重采样。

## License

[MIT](LICENSE)
