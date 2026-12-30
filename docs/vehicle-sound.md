# 车辆音效（点火 / 熄火 / 档位 / R 档循环）

> 分支：`feature/ignition-sounds`（基于上游 `main` `d2f8559` v1.2.24）
> 实车：坦克 400 Hi4-T（Coffee OS 2.8.11030，Android 9，`noch_sa8155_v35_p02`）
> 验证日期：2026-12-30

## 1. 功能总览

在原有「车外喊话 + 九格音效库」基础上，新增一套**车辆状态联动音效**：不修改任何系统分区、不申请额外权限，只读车厂私有适配服务 `com.beantechs.adapterservice` 的状态值，按用户绑定的音效经**车外 QNX 通道**播放。

| 功能 | 触发条件 | 说明 |
|---|---|---|
| 点火启动音效 | `power_mode` 稳定 2 且（`driving_ready_state==1` 或 `engine_state==2`）连续 1s → `ON_IGNITED` | 只通电（`ON_ONLY`）不响；从绑定的音效库选一条 |
| 熄火关闭音效 | `power_mode` 稳定 0 持续 500ms（`POWER_OFF`） | 同时写入 `pending_start_sound` |
| 冷启动补播 | 开机（`fromBoot`）或上次熄火留下 `pending_start_sound`，第一次进入 `ON_IGNITED` | 补播一次并清标记；无 pending 时手动打开 App 不补播 |
| 档位音效 P/R/N/D/M | `car.basic.gear_status` 稳定档位变化（连续 1s 去抖） | **每个档位各有独立开关 + 独立绑定音效**；换挡中间值不触发 |
| 退出档位即停 | 从 R（或任一档位）离开、`POWER_OFF` | 立即终止正在播的一次性档位音效（≤200ms 轮询 + kill 自己启动的 wave PID） |
| **R 档循环播放** | 总开关 + R 档音效开关 + **循环播放开关** 三者都开，且已绑定音效、稳定档位为 R | 循环播 R 档绑定音效；退出 R 档、关闭任一相关开关、下电或服务停止时立即停；尽量无缝衔接 |
| 通道锁定 | R 档循环期间 | PTT（页面 / 悬浮球 / 方向盘）与手动播放、其他车辆音效均被拒绝并提示 |
| 失败重试 | 循环播放中 QNX 连接或播失败 | 仍在 R 档且开关都开时每 2 秒重试 |
| 低延迟预载 | 服务/页面启动、改绑定、改音量后 | 常驻 QNX 连接 + 后台预传已绑定音效，触发时直接起播 |

不绑定时静默跳过、不弹错；总开关默认关闭，升级后不改变老用户行为。

## 2. 界面

![主界面：车辆音效入口位于音效库标题栏、音效管理右侧](images/main-2736x980.jpg)

主界面「音效库」卡片标题栏右侧新增「车辆音效」按钮（紧挨「音效管理」），点开为设置弹窗：

![车辆音效设置弹窗 2736×980](images/settings-sheet-2736x980.jpg)

- 总开关（大号 toggle）
- 点火启动音效 / 熄火关闭音效：当前绑定名 + 大按钮「选择音效」
- 档位音效 P/R/N/D/M（两列网格）：每行「选择」按钮 + **独立开关**
- **R 档行下方额外一行「循环播放」独立开关**，循环时显示「循环中」
- 底部状态行：当前点火态 + 最近一次播放结果

![选择音效弹层](images/pick-sheet-2736x980.jpg)

选择音效复用原弹层，标题按目标变化（如「R 档音效 · 选择音效」），提供「清空绑定」，选中/关闭后自动回到车辆音效弹窗。

![1368×490 缩小视口下的弹窗（可滚动）](images/settings-sheet-1368x490.jpg)

## 3. 架构与数据流

```
com.beantechs.adapterservice (事务码 3, 只读 getData)
        │ 每 250ms 读 power_mode / engine_state / driving_ready_state / gear_status
        ▼
VehicleSoundMonitor ── PowerStateMachine(500ms) ── IgnitionStateMachine(1s)
        │             └─ GearStateMachine(1s) ── VehicleSoundScheduler
        │  LOOP_R_START / LOOP_R_STOP / STOP_GEAR / PLAY_START / PLAY_STOP / PLAY_GEAR
        ▼
TalkHost（常驻 QNX 连接 + 预载音效 + 通道锁定）
        │  QnxClient.startLoopWave / isLoopWaveAlive / stopLoopWave
        ▼
车外喇叭 (QNX /bin/wave)
```

主要类（`src/com/car/talk/`）：

| 文件 | 作用 |
|---|---|
| `PlatformAdapterClient.java` | 只读 `com.beantechs.adapterservice` 事务码 3 `getData`，零权限、不调用任何写接口 |
| `PowerStateMachine.java` | `power_mode` 0/2 有效，500ms 去抖，首值只建基线 |
| `IgnitionStateMachine.java` | `ON_IGNITED` 需 `ready==1` 或 `engine==2` 连续 1s |
| `IgnitionEventRouter.java` | 串起两张电源状态机，输出 `FIRST_READ` / 基线 / `POWER_ON/OFF` / 点火事件 |
| `GearStateMachine.java` | `gear_status` 编码 3=P/4=R/0=N/2=D/5=M，候选档位连续 1s 才切换，下电复位 |
| `VehicleSoundScheduler.java` | 点火/熄火/冷启动补播/档位/通道忙策略（纯 Java） |
| `VehicleSoundMonitor.java` | Android 侧 250ms 轮询线程、连接失败 2s 重试、R 循环状态检测、退出档位 `STOP_GEAR` |
| `VehicleSoundService.java` | 前台服务（MIN 通知），开机 `vs_enabled` 时被 `BootReceiver` 拉起，无常驻界面也能听 |
| `TalkHost.java` | 播放、常驻 QNX 连接、预载、R 档循环线程、通道锁定、设置与状态回报 |
| `QnxClient.java` | 新增 `startLoopWave` / `isLoopWaveAlive` / `stopLoopWave` / `isConnected`，只 kill 自己启动的 wave PID |

偏好键（`SharedPreferences("cartalk")`）：
`vs_enabled`、`vs_start_id`、`vs_stop_id`、`vs_gear_<p/r/n/d/m>_id`、`vs_gear_<p/r/n/d/m>_on`、`vs_gear_r_loop`、`pending_start_sound`。

## 4. 实车测试记录

以下日志均为车机 `adb logcat -s VehicleSound:W TalkHost:W` 实测摘录（设备 `192.168.143.234:5555`，2026-12-30 23:18–23:57）。

### 4.1 监视器接入与状态识别

```
23:18:23.183 VehicleSound: 已连接 adapterservice desc=com.beantechs.adapterservice.remote.IPlatformAdapter
23:18:23.185 VehicleSound: sample t=0 pm=2 en=0 rd=0 stable=ON ign=ON_ONLY FIRST_READ
```

### 4.2 点火 / 档位事件（实车挂挡 P→R→N→P）

```
23:22:15.378 VehicleSound: gear t=232196 raw=4 stable=R held=1009ms
23:22:15.379 VehicleSound: ACTION PLAY_GEAR(gear_R) gear=R
23:22:25.712 VehicleSound: gear t=242529 raw=0 stable=N held=1010ms
```

- 档位 1s 去抖生效（held≈1009ms）；只通电不触发启动音效、`ON_IGNITED` 才触发。
- 23:20:47 `sample ... ign=ON_IGNITED IGNITE_ON` → `ACTION PLAY_START(ignite_on)`。

### 4.3 R 档循环：进入 R 开始、退出 R 立即停

```
23:28:35.511 VehicleSound: gear t=5044 raw=4 stable=R held=1010ms
23:28:35.511 VehicleSound: ACTION LOOP_R_START gear=R
23:28:35.512 TalkHost: R 档循环 开始
23:28:45.839 VehicleSound: gear t=15372 raw=3 stable=P held=1008ms
23:28:45.839 VehicleSound: ACTION LOOP_R_STOP gear=P
23:28:45.919 TalkHost: R 档循环 结束 count=1
```

循环开启条件：`vs_enabled=true`、R 档音效已绑定（`倒车请注意` 12s）、`vs_gear_r_on=true`、`vs_gear_r_loop=true`。

### 4.4 不开循环时的延迟问题与修复

修复前（23:30）：

```
23:30:03.228 VehicleSound: ACTION PLAY_GEAR(gear_R) gear=R
23:30:09.283 VehicleSound: gear t=98817 raw=3 stable=P held=1007ms
23:30:18.076 TalkHost: 车辆音效 R 结果=ok 音效=倒车请注意 耗时=14848ms   ← R→P 后仍在播
```

修复后（23:57，同场景）：

```
23:57:35.311 VehicleSound: ACTION PLAY_GEAR(gear_R) gear=R
23:57:37.826 VehicleSound: gear t=30504 raw=3 stable=P held=1006ms
23:57:37.826 VehicleSound: ACTION STOP_GEAR gear=R
23:57:37.826 TalkHost: 车辆音效 退出 R 档，停止正在播放的档位音效
23:57:37.979 TalkHost: 车辆音效 R 结果=ok 音效=倒车请注意 耗时=2668ms
```

- 从 R 挂回 P 后约 150ms 终止（原 12–15 秒自然播完）。
- 另一次：`23:57:48.662 ACTION STOP_GEAR gear=R` → `23:57:48.739 结果=ok 耗时=6881ms`。
- 根因：`VehicleSoundMonitor` 先更新 `lastGear` 再取 `prevGear`，导致 `STOP_GEAR` 永不触发；已改为先保存上一档位再更新（commit `17f7241`）。

### 4.5 延迟优化：QNX 连接复用 + 预载音效

修复前每次触发都重新建连（telnet 握手 ~1.3s）+ 现场上传 192KB（~2.7s），实测 `耗时=14848ms`、`15143ms`。
修复后车机日志：

```
23:47:07.271 TalkHost: 车辆音效预载完成 start 84140B
23:47:08.057 TalkHost: 车辆音效预载完成 stop 66284B
23:47:09.473 TalkHost: 车辆音效预载完成 R 192044B
```

预载在服务/页面启动时后台完成；触发时直接起播；改绑定或改音量会清除缓存并重新预载。

### 4.6 结论与遗留

- 已实车验证：适配服务读取、点火/熄火三态判定（1s 去抖）、档位 P/R/N/D 变化 1s 去抖、R 挂挡循环启动与 R→P 停止、非循环档位音效退出即停、常驻 QNX 预载。
- 未完成/需继续关注：
  - 冷启动过夜补播（需次日上车后再验证一次；逻辑与离线回放测试已覆盖）。
  - 熄火后熄火音效完整性（`POWER_OFF`→`ACTION_SHUTDOWN` 约 188s 窗口内有足够余量，但未在本次实车留到终点确认）。
  - 循环开关在车机上的最终状态以界面为准（实测中曾打开并确认生效；后续通过 `vs:loop:R:off` 关闭）。
  - R 档循环进行期间会锁定车外通道：PTT（页面/悬浮球/方向盘）与手动播放被拒绝，需退出 R 档（或关闭循环开关）后恢复。
  - 循环进行中修改 R 档绑定或音量不会中断当前已在播的那一遍，新绑定/音量从下一次触发生效（预载缓存会同时刷新）。

## 5. 调试与自检入口

```bash
adb shell am start -n com.car.talk/.BoardActivity --es test vs:state
adb shell am start -n com.car.talk/.BoardActivity --es test vs:on      # 或 vs:off
adb shell am start -n com.car.talk/.BoardActivity --es test vs:start:<音效id>
adb shell am start -n com.car.talk/.BoardActivity --es test vs:stop:<音效id>
adb shell am start -n com.car.talk/.BoardActivity --es test vs:gear:R:<音效id>
adb shell am start -n com.car.talk/.BoardActivity --es test vs:gear:R:on   # 或 off
adb shell am start -n com.car.talk/.BoardActivity --es test vs:loop:R:on   # 或 off
adb shell am start -n com.car.talk/.BoardActivity --es test vs:loop:state
adb shell am start -n com.car.talk/.BoardActivity --es test vs:sim:start   # 调试：直接走播放路径
adb shell am start -n com.car.talk/.BoardActivity --es test vs:sim:gear:R
```

离线测试（无需车机）：

```bash
JAVA_HOME=<jdk17> ./test.sh
# OfflineCheck 67 项、VehicleSoundCheck 55 项、contract_test 191 项、bridge_test 10 项，全部通过
```

## 6. 兼容性与约束

- 仅针对坦克 400 Hi4-T 的 GWM `adapterservice` 信号源；其它车型该服务/编码不同，不保证可用。
- 仅读 `getData`，不调用任何写接口、不使用 root、不修改系统分区。
- 播放走现有车外 QNX 通道（`/bin/wave`）；循环控制只 `kill` 自己启动的 wave PID。
- 演练模式下车辆音效走车内 `LocalSpeaker`，不占用 QNX。
- 不影响现有 PTT / 手动音效 / 九格 / 上传等原有功能；R 档循环期间会用状态提示阻止 PTT 与手动播放。
