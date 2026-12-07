<div align="center">

# car-outward-speaker

**车载「车外喊话」应用 —— 按住说话，车外即闻**

实时语音外放 · 九格预设音效库 · 方向盘按键 / 悬浮球 / 蓝牙手柄多种触发

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%20Car%20Head%20Unit-blue)](#目标设备与约束)
[![API](https://img.shields.io/badge/API-21%2B%20%7C%20target%2028-green)](#构建)
[![Tests](https://img.shields.io/badge/tests-148%20passing-brightgreen)](#测试)
[![Version](https://img.shields.io/badge/version-v1.2.2-blue)](#手动检查更新)

</div>

---

## 项目简介

这是一款为 Android 车机打造的开源「车外喊话」工具：

- **实时喊话（PTT）**——按住说话，你的声音实时从**车外**扬声器播出，松手即止；
- **预设音效**——3×3 九格音效槽位，点击即播，适合固定话术、提示语音等场景。

区别于市面上捆绑 activation、签名校验的闭源方案，本项目从协议分析到音频链路
全部**自研实现**，不含任何第三方应用的代码、素材或密钥，可自行构建、自由修改。

> **免责声明**：本项目用于**个人自有车辆的技术研究**。代码中涉及的车内服务
> 地址、组件包名均来自对本人车辆的观察，与任何厂商无关。请勿用于干扰他人或违反
> 当地法律法规的场景；行车使用时请以安全驾驶为先。

## 适用车型（重要）

| 车型 | 支持状态 |
|------|----------|
| 坦克400 Hi4-T（2023 / 2024 / 2025 款） | 本项目的适配目标，已在实车验证 |
| 坦克300 | **未验证** —— 车机屏幕尺寸与坦克400不同，布局/悬浮球/音频链路均需重新验证适配，可能无法正常工作 |
| 其它车型 / 其它品牌车机 | **请不要尝试** —— 音频通道依赖特定车型的车内服务地址与组件包名，其它车型上不具备这些通路，强行安装没有意义 |

> 本项目所有能力（车外扬声器播放、按键监听、语音助手兼容处理）都建立在
> 坦克400 Hi4-T 车机环境之上，换车型即全部失效，不存在「装上就能用」的巧合。

## 功能特性

| 功能 | 说明 |
|------|------|
| 实时喊话 | 长按悬浮球 / 方向盘语音键 / 手柄 L1·R1 起喊，按住说话、松手结束 |
| 九格音效库 | 3×3 预设槽位，点格即播；支持改名、删除、重新绑定 |
| 扫码上传 | 内置 HTTP 服务 + 纯 Java 二维码生成，手机扫码即可上传 WAV |
| U 盘导入 | 自动扫描 U 盘音频文件，一键导入音效库 |
| 蓝牙手柄 | L1/R1 喊话，A/B/X 播放前三格预设，按键可现场学习改绑 |
| 回声抑制 | 噪声门 + AGC 上限 + 环路增益守护，专治「麦克风贴着外放喇叭」的强耦合啸叫 |
| 车内 / 车外 | 车外模式只走车外通道；演练模式只从车内扬声器出声，互不串音 |
| 悬浮球 | 前台自动隐藏、退到后台才显示；点击开 App，长按喊话，可拖动吸边 |
| 一键兼容 | 自动处理与车机语音助手的热键冲突（经本机 ADB 一键停用/恢复） |
| 状态可见 | 松手监视、ADB 授权等关键状态在界面实时显示，离线时主动预警 |

## 系统架构

```
┌─────────────────────────────────────────────┐
│  WebView UI (assets/ui/index.html)          │
│  虚拟 https origin + shouldInterceptRequest │
└──────────────────┬──────────────────────────┘
                   │ bridge.js 把 /api/* 转发给原生
┌──────────────────▼──────────────────────────┐
│  TalkHost.java（路由 / 状态机）              │
│  ├─ LiveTalk      16kHz 采集 + 实时推流      │
│  ├─ StreamDsp     噪声门 / AGC / 滤波        │
│  ├─ QnxClient     车外音频通道（自研 telnet） │
│  ├─ SoundLib      九格音效库持久化           │
│  ├─ UploadServer  扫码上传 (:8088)           │
│  ├─ FloatBallService  悬浮球 + 手柄收键      │
│  └─ VrKeyReceiver / VrKeyUpMonitor  方向盘键 │
└─────────────────────────────────────────────┘
```

**音频链路**：AudioRecord 16kHz → 两级 24dB/oct 抗混叠低通重采样到 8kHz →
DSP（280Hz 高通 ×2 + 陷波 + 提亮）→ 噪声门 → AGC（上限耦合安全值）→ 输出音量 →
车外通道实时播放。

## 快速开始

### 构建

需要 Android SDK（build-tools 28.0.3 + platforms/android-28）和 JDK 17：

```bash
git clone https://github.com/yonah0704/car-outward-speaker.git
cd car-outward-speaker
ANDROID_SDK=$HOME/android-sdk JAVA_HOME=$HOME/jdk17 ./build.sh
# 产物：out/cartalk-v1.2.2.apk（文件名带版本；首次构建自动生成 keystore.jks，不入库）
```

### 测试

不需要车机，纯离线可跑：

```bash
./test.sh
# OfflineCheck 离线自检 + contract_test.js 合同测试 + bridge_test.js 桥接测试
```

### 安装使用

```bash
adb install -r out/cartalk.apk
```

首次打开按界面提示完成悬浮窗 / 麦克风权限申请；长按桌面悬浮球或方向盘语音键
即可开始喊话。

### 手动检查更新

应用「系统与权限」卡片显示当前版本（与 APK 文件名、AndroidManifest 同源），
点「检查更新」会查询 GitHub Releases/latest；仓库尚未发 Release 时退回读取
`version.json`。检查结果始终弹出提示框：有新版本时给出「立即更新」，
点击后由系统 DownloadManager 后台下载，下载完成拉起系统安装界面；
普通应用无法静默安装，最后一步仍需在车机上确认一次。

发布新版本流程：改 `AppVersion.java` 与 `AndroidManifest.xml` 的
`versionCode/versionName` → 构建 `out/cartalk-v<版本>.apk` → 在 GitHub 建 Release
并上传 APK → 更新 `version.json`。

> **发布资产必须用与已装版本同签名的 APK。**
> 仓库自带的 `build.sh` 会用本地开发密钥（或首次构建自动生成的密钥）签名，
> 仅供源码构建调试；直接把它当 Release 资产发布，老用户覆盖安装会因签名不一致失败。
> 官方 Release 请上传维护者本机的同签名构建产物，文件名统一为
> `cartalk-v<版本>.apk`。

## 目标设备与约束

- 适配目标：坦克400 Hi4-T（2023/2024/2025 款）的原厂 Android 9 车机，
  横屏 2880×1080，`minSdk 21 / targetSdk 28`；坦克300 需验证适配，其它车型不支持（见上文「适用车型」）；
- 车机 WebView 为 **Chromium 66**：不支持 CSS `clamp()`、flex `gap`，需写
  vh/vw 降级；`AudioContext({sampleRate})` 会被忽略，页面需自行重采样；
- WebView 必须使用 `https://appassets.androidplatform.net/assets/` 虚拟源 +
  `shouldInterceptRequest` 回包（`file://` 源下拿不到录音权限），且回包需带
  `Cache-Control: no-store`，否则换 APK 后页面缓存不更新。

这些经验对其它「WebView 壳 + 车载外设」类项目同样适用，详见源码注释。

## 目录结构

```
├── AndroidManifest.xml      # minSdk21/targetSdk28，声明权限
├── build.sh                 # aapt2 + javac + d8 + apksigner 全链路构建
├── test.sh                  # 离线自检入口（无需车机）
├── src/com/car/talk/        # 26 个 Java 类（UI/音频/通道/外设/工具/更新检查）
├── assets/ui/               # WebView 页面 + JS 桥 + 上传页
├── res/                     # 应用图标与资源
├── lib/                     # 依赖库
└── test/                    # 离线自检 + 合同测试 + 桥接测试
```

## 更新日志

### v1.2.2
- 修复预设音效播放、按住说话时波形不显示；方向盘/悬浮球原生喊话也会实时显示包络
- 方向盘语音键默认关闭，需手动开启；开启时才申请 USB 调试授权，不再每次进界面弹框
- 修复长按方向盘语音键闪退
- 演练模式只从车内扬声器发声，车外模式只走车外通道
- 应用在前台时隐藏悬浮球，退回后台再显示
- 检查更新改为结果弹窗，发现新版本可「立即更新」，下载完成自动拉起安装界面
- 音效九格点一下即播、播完取消选中；「最近一次外放」也会记录原生喊话
- 全界面字号统一为三档，最小档不小于音效名，右栏整体滚动

## 常见问题

**Q: 为什么松手有时不结束？**
松手检测依赖本机 ADB 监听车机按键日志。车机重启后授权会清空，界面会显示
「松手监视：等待USB授权」；同一条连接会等你最多 5 分钟，在车机屏幕点掉
「允许USB调试」弹框后立即恢复为「在线 · 松手即停」，不会继续误报离线。

**Q: 为什么现在打开 App 不会再弹「允许USB调试」？**
方向盘语音键默认是关闭的。需要「松手即停」时手动打开该开关，此时才会
建立 ADB 监听并弹一次授权；点「允许」后状态直接变为「在线」，不必先长按一次。
关闭开关会停掉监听，不再占用 ADB 连接。

**Q: 开了悬浮球后别的应用弹不出键盘？**
手柄收键窗必须拿焦点才能收到后台按键，但一直霸占焦点会让别的输入框拿不到输入法。
v1.1.0 起：窗口外触摸或检测到输入法显示时立即让焦，键盘收起后自动拿回；
行车记录仪等视频应用仍沿用原来的让焦名单。

**Q: 车机桌面闪一下重启是怎么回事？**
切换语音键联动时需要启用/停用车机的互联服务包，部分车机启动器对此类包状态变化
存在自身缺陷会崩溃重启（约 1 秒自动恢复，无数据损伤），属系统层问题。

**Q: 能在手机上用吗？**
不能。音频通路依赖车机的车外扬声器通道（车机内网服务），手机无此硬件路径。

## License

[MIT](LICENSE) © 2026 car-outward-speaker contributors
