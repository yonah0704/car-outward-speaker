<div align="center">

# car-outward-speaker

**车载「车外喊话」应用 —— 按住说话，车外即闻**

实时语音外放 · 九格预设音效库 · 方向盘语音键 / 悬浮球 / 扫码上传多种触发

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%20Car%20Head%20Unit-blue)](#目标设备与约束)
[![API](https://img.shields.io/badge/API-21%2B%20%7C%20target%2028-green)](#构建)
[![Tests](https://img.shields.io/badge/tests-249%20passing-brightgreen)](#测试)
[![Version](https://img.shields.io/badge/version-v1.2.24-blue)](#手动检查更新)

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
| 坦克400 Hi4-T（2023 / 2024 / 2025 款） | ✅ 适配目标，已实车验证 |
| 坦克300 | ⚠️ **待适配** —— 车机屏幕与音频通道均未验证，装上可能布局错位或车外无声 |
| 坦克500 | ⚠️ **待适配** —— 2026-12-07 实车装机：界面已能自适应分辨率，但车外通道 `root` 登录未成功（`未获得 root shell`），车外无声 |
| 其它车型 / 其它品牌车机 | ❌ **不支持** —— 音频通道依赖特定车型的内网服务，强行安装没有意义 |

> 本项目所有能力（车外扬声器播放、按键监听、语音助手兼容处理）都建立在
> 具体车型的车机环境之上，换车型需要逐项验证，不存在「装上就能用」的巧合。
> v1.2.3 起界面按**实测视口**自动选择布局与字号，不再依赖某一款车的固定分辨率；
> 车外通道也改为**可探测、可配置**，为 300 / 500 这类同平台车型留出了适配入口。

### 多车型适配清单（300 / 500 等）

1. **装好后先看界面**：界面已自适应，若仍有裁切/重叠，进入「系统与权限 → 车外通道」
   把面板底部的**适配信息**（屏幕、视口、DPR、UA）截图留存。
2. **点「自动探测」**：程序会读本机路由表、扫描内网 23 端口并测试 `root` 登录。
   - 出现 `root 可用` → 点「使用」，直接重试喊话；
   - 出现 `需密码` → 在面板里填写该车型的 root 密码后保存；
   - 一个都没有 / 仅端口开放 → 该车型大概率不走 QNX telnet，需要单独适配音频通路。
3. **拿不到结果时收集日志**（不需要 root）：
   ```bash
   adb logcat -c
   adb shell am start -n com.car.talk/.BoardActivity --es test channel:scan
   sleep 25
   adb logcat -d -s CarTalkChannel:W
   ```
   把输出连同适配信息截图一起反馈。
4. **开发者侧**：按反馈结果确认目标地址/登录方式；若车型改用了 Android 侧音频设备
   而不是 QNX `wave`，则需要新增一条播放链路，而不是继续改地址。

## 功能特性

| 功能 | 说明 |
|------|------|
| 实时喊话 | 长按悬浮球 / 方向盘语音键起喊，按住说话、松手结束 |
| 九格音效库 | 3×3 预设槽位，点格即播；支持改名、删除、重新绑定 |
| 扫码上传 | 内置 HTTP 服务 + 纯 Java 二维码生成，手机扫码即可上传 WAV |
| U 盘导入 | 自动扫描 U 盘音频文件，一键导入音效库 |
| 回声抑制 | 噪声门 + AGC 上限 + 环路增益守护，专治「麦克风贴着外放喇叭」的强耦合啸叫 |
| 车内 / 车外 | 车外模式只走车外通道；演练模式只从车内扬声器出声，互不串音 |
| 通道探测 | 换车型后可在界面扫描内网 23 端口、验证 root 登录并保存通道；也可查看分辨率/视口/UA 供适配 |
| 悬浮球 | 前台自动隐藏、退到后台才显示；点击开 App，长按喊话，可拖动吸边 |
| 一键兼容 | Binder 双通道接管语音键：短按放行原车语音助手，长按吞键起喊，零 ADB、重启免授权 |
| 状态可见 | 松手监视、ADB 授权等关键状态在界面实时显示，离线时主动预警 |
| 车辆音效 | 点火自动播放启动音效、熄火播放关闭音效；P/R/N/D/M 档位音效各自独立开关；R 档支持独立循环播放开关（详见 [docs/vehicle-sound.md](docs/vehicle-sound.md)） |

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
│  ├─ FloatBallService  悬浮球（长按喊话）      │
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
# 产物：out/cartalk-v1.2.24.apk（文件名带版本；首次构建自动生成 keystore.jks，不入库）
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
后台开启时自动静默检查 GitHub Releases/latest（不可用时退回读取
`version.json`），无更新不打扰；发现新版本只在版本行按钮处显示「可更新」，
点击后展开结果弹层并可「立即更新」。APK 由应用内 `HttpURLConnection` 自行下载到
私有目录，下载完成经 `ApkProvider` 拉起系统安装器；普通应用无法静默安装，
最后一步仍需在车机上确认一次。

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
├── src/com/car/talk/        # 38 个 Java 类（UI/音频/通道/外设/工具/更新检查）
├── assets/ui/               # WebView 页面 + JS 桥 + 上传页
├── res/                     # 应用图标与资源
├── lib/                     # 依赖库
└── test/                    # 离线自检 + 合同测试 + 桥接测试
```

## 更新日志

### feature/ignition-sounds（车辆音效，进行中）
- **点火 / 熄火自动音效**：通过 GWM 私有 `adapterservice` 只读 `power_mode` / `engine_state` / `driving_ready_state`，稳定 `ON_IGNITED` 播启动音效、`POWER_OFF` 播关闭音效；冷启动 `FIRST_READ` 补播（pending 标记）。
- **档位音效 P/R/N/D/M**：`gear_status` 1s 去抖，换挡中间值不触发；每个档位独立绑定音效与独立开关；退出档位立即停止已播的档位音。详见 [docs/vehicle-sound.md](docs/vehicle-sound.md)。
- **R 档循环播放**：独立「循环播放」开关，与总开关、R 档开关同时开启时才循环；退出 R 档/关开关/改绑定立即停；循环期间锁定通道禁止 PTT 与手动播放；失败每 2s 重试。
- **设置界面**：「车辆音效」入口移到音效库标题栏「音效管理」旁；设置弹窗改为大按钮/大开关，支持 2736×980 与 1368×490。
- **低延迟**：车辆音效 QNX 连接常驻复用、启动时后台预载已绑定音效，触发直接起播。
- **离线测试**：新增 `VehicleSoundCheck`（55 项）、5 份实车 CSV 回放、合同测试（191 项）与桥接测试（10 项）。
- 实车验证记录见 [docs/vehicle-sound.md](docs/vehicle-sound.md) 第 4 节。

### v1.2.24
- **删除「快捷键学习」整条链路**：用户实测行车时外接按键按住说话不如方向盘语音键安全，移除主界面快捷键卡片/二级菜单、按键学习与改绑、九格快捷键徽标，以及原生 `PadKeys` / `PadActions` / `PadKeyCatchView`、相关 API、Activity 收键和悬浮球 1×1 收键窗（连带不再需要输入法焦点让渡与 `PACKAGE_USAGE_STATS` 权限）。方向盘语音键的 Binder 吞键闭环、悬浮球长按喊话保持不变。
- **后台开启自动静默检查更新**：冷启动、原生 `onResume`、页面 `visibilitychange` 三路触发；无更新/网络失败完全不提示；发现新版只在「检查更新」按钮位置显示高亮的「可更新」，点击才展开结果弹层；10 分钟节流防 GitHub API 限流。

### v1.2.23
- **可选语音增强（默认关）**：新增「风噪抑制」（跨片 OLA 短时谱减）与「虚拟低音」（100–200Hz 谐波搬到 200–400Hz，不抬高易自激的低频），页面可随时 A/B 切换；已定稿的 `AGC_MAX=3` / 门 / AEC / 音量基线逐字节不变，实车 `loop2` 连续说话闭环无发散。
- **多套九格音效方案**：「音效管理」顶部可「另存当前」为多套方案并一键切换、长按改名或留空删除；老版本 `slot0..8` 自动迁移成「默认方案」，绑定不丢。
- **手机上传一步到位**：扫码上传页新增「自动依次填入空格子 / 指定格」，传完即自动转成 8k/16bit/mono 并绑定，无需回主界面逐格点选；也可保持「仅入库」。
- **车速/档位只读接入**：直连车机 `ICarProperty` AIDL 订阅 SPEED/GEAR，仅作状态回报与后续功能数据源，不干预任何音频增益。

### v1.2.22
- **方向盘语音键不再需要停用 Carlink**：从车厂 `HardKeyService` 反汇编出 `code=1` 可吞键的 `registerDefaultKeyListener` + `code=6` 全量 `ISceneKeyListener`，双通道闭环：短按放行原车语音助手、长按起喊并吞键（车手互联不弹）、松手结束；短按唤起原车语音助手抢占通道后，按下时自动重注册夺回。全程零 ADB、重启免授权。
- 修正 `ISceneKeyListener` 回调包比 `IHardKeyListener` 多一个场景字符串的 Parcel 布局差异；离线自检 249 项全过。

### v1.2.21
- **修复在线更新「勾了授权没下文」**：下载完无安装未知应用权限时，改为拉透明桥接 Activity，用 `startActivityForResult` 打开授权页；用户勾选返回后立即续拉安装器，不再依赖回 App 或点通知。实车验证全程通。
- **装完自动清理残余安装包**：安装成功广播（`MY_PACKAGE_REPLACED`）即时删除 `files/update/` 下的 APK/.part，冷启动再做版本比较兜底（未安装的不删）；不碰音效库和设置。
- 注意：v1.2.20 的 Release 资产是「授权桥修复前」构建，从 GitHub 在线更新到 1.2.20 仍会卡授权；请直接使用本版。

### v1.2.20
- **方向盘语音键松手改为 Binder 直连**：不再依赖 adb logcat 抓 `InputService` 的 `action=3`，彻底根治「车机重启关 USB 调试 / 授权弹窗 / 拿不到等 60 秒」。绑定车厂 `HardKeyService`（exported=true 无权限），注册 `ISceneKeyListener`（code=6），回调收到语音键 `action=3` 立即收尾；Binder 不可用时回退旧 ADB 监视，代次号防旧连接迟到回调。
- 实车验证：按住 7.2s 松手即停，全程零 ADB。
- 说明：长按若同时唤起「车手互联/Carlink」，需先在系统应用信息页**一键停用 Carlink**（沿用既定前提；`ISceneKeyListener` 返回值不控制吞键，故不接管起喊）。

### v1.2.19
- Binder 直连松手首版（含吞键尝试，实测无效已在 1.2.20 回退）。

### v1.2.18
- **修「下载完永远不弹安装」**（实车定位到三处，缺一不可）：
  - 系统 DownloadManager 在本 ROM 上永远不开始下载——两处限制：
    1. `DownloadProvider.Helpers.isFilenameValid()` 要求目标文件落在某个可写
       `StorageVolume` 之下，而本车机卷是 `path=/storage/emulated`（没有 `/0` 层），
       `setDestinationInExternalPublicDir(DOWNLOADS, ...)` 直接被判
       `Path appears to be invalid`，记录建了却不再推进；
    2. 下载任务由 JobScheduler 执行，要求 `CONNECTIVITY` 约束，本 ROM 以太网
       `NetworkCapabilities` 缺 `NOT_ROAMING` 位，`dumpsys jobscheduler` 永远显示
       `Unsatisfied constraints: CONNECTIVITY`，`total_bytes=-1 / current_bytes=0`。
  - 改为 **App 内 `HttpURLConnection` 自下载**到私有目录（`files/update/`），
    完成后再交给系统安装器；整条链路不碰 DownloadProvider 的路径校验，
    也不依赖 JobScheduler 网络约束。
  - 新增 `ApkProvider`（只读、只放行 `update/` 下纯文件名 APK），把 `content://`
    交给安装器——安装器读不了 App 私有目录；本项目无 support/androidx 依赖，
    自写 80 行替代 `FileProvider`。
  - `UpdateInstallReceiver` 的 `exported` 改 `true`：`DOWNLOAD_COMPLETE` 由
    独立 uid 的系统下载器发出，`false` 会在投递阶段被丢掉。
  - 冷启动兜底：打开 App 时若检测到「已下载未安装」，主动补拉安装器
    （部分 ROM 会拦跨应用广播）。
  - 下载看门狗：线程已死或 90 秒无进展即报失败，不再让界面永远停在「下载中」。

### v1.2.16
- 新增 `AdbGuard`：部分 ROM 每次重启会关掉 USB 调试，导致方向盘喊话「松开」拿不到（只能等 60 秒硬超时）。开机广播与冷启动各补一次——**只有拿到 `WRITE_SECURE_SETTINGS` 才写 `adb_enabled`**，没授权只记日志，绝不假装成功
- 一次性授权（电脑执行）后重启不丢：`pm grant com.car.talk android.permission.WRITE_SECURE_SETTINGS`
- 配套 `install-for-friend.sh`：扫网段找车机 → 装包 → 授权 → 停 Carlink（停用别人的包需要系统权限，UI 里点不动）

### v1.2.15
- 无 ADB 兜底：`BallTalk` 新增「说完停顿 1.6 秒自动收尾」，仅在松手监视离线时启用（在线时走 `action=3` 即时收尾，不猜静音，避免切断说话中途停顿）
- `VrKeyUpMonitor` 增加 `adbEnabled` 门：USB 调试关闭时不连 adbd，避免每次喊话弹「允许 USB 调试」

### v1.2.14
- 撤销 v1.2.3 的「按视口强制换字号/换布局」：那套逻辑让非 400 比例的屏出现间隙不齐、比例一会一变；布局一律回归 CSS `aspect-ratio` 断点（超宽三列 / 窄横屏两列 / 近方形单列）
- 判断依据来自 2736×980 实车截图像素对比：卡片位置与间距与 v1.2.2 完全一致，只是「车外通道」行与波形区不同
- 新增 BLE 按键诊断探针 `--es test bleprobe`（车机 Android 9 无 HOGP 主机时的排查工具，只在 `--es test` 下运行，不影响正常喊话/音效/手柄）
- 目标设备约束的验证结论写进代码注释：方向盘按键由车厂 `HardKeyService` 分发、不走标准 `KeyEvent`

### v1.2.3
- 车外通道改为可探测、可配置：读本机路由表发现内网网段，扫 23 端口并验证 root 登录，结果可保存
- QNX 登录支持「Password:」分支，错误信息带远端真实提示，不再只说「未获得 root shell」
- 界面按实测视口短边计算三档字号，并自动切换单列/双列/原超宽布局，换分辨率不再裁切重叠
- 新增「车外通道」面板：显示屏幕/视口/DPR/UA、一键探测、手动填地址与密码
- 新增 `--es test channel:scan` 诊断口，便于异地车主反馈
- 适配说明：坦克500 已实测界面自适应，但车外通道 root 登录未通；坦克300 未验证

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
