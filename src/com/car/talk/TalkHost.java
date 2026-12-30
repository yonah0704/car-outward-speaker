package com.car.talk;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 网页界面 ↔ 车机通道 的桥。
 *
 * 界面是 `assets/ui/index.html`（网页版原样搬入，业务代码一行未改），它照旧
 * `fetch("/api/xxx")`；`bridge.js` 把 fetch 换成这里，原生负责真正出声。
 *
 * 与网页版原工程的唯一实质差别——**外放通道**：
 *   原工程：Android root → 直接写 /usr/nfs_share/common/talk.wav → wave   （本车机无 root，不可用）
 *   本工程：Java Socket → QNX root telnet → hex 上传 → awk 还原 → wave     （已实车验证）
 *
 * 传输必须走 hex：telnet/pty 会吞掉二进制里的控制字节与 0xFF(IAC)，实测表现为
 * 「预设音正常、录音完全无声」或「有声但嘈杂」。hex 只含 0-9a-f，对 pty 完全透明。
 *
 * 线程约定：@JavascriptInterface 是**同步**调用，跑在 WebView 的 JavaBridge 线程，
 * 界面会等它返回。所以除了查状态这种微秒级操作，一律「立刻返回 id，完成后回调」，
 * 绝不在 call() 里建连接、传音频。
 */
public class TalkHost implements VehicleSoundMonitor.Listener, VehicleSoundMonitor.BusyQuery {
    public static final String NAME = "CarTalkHost";
    private static final String TAG = "TalkHost";

    /** 车外通道音源格式：实车验证 wave 只稳出 8kHz；16kHz 文件 wave 虽报播放但车外无声 */
    public static final int RATE = 8000;

    /**
     * 页面采集率：assets/ui/index.html 里 REC_RATE=16000，分片固定按这个编码。
     * 这是**页面**的属性，不是车外通道的属性，必须和 RATE 分开记——
     * 之前两者被当成同一个常量，导致「RATE==STREAM_RATE」恒成立、重采样被跳过，
     * 16 kHz 的 PCM 被贴上 8 kHz 的 WAV 头直接丢给 wave，车外是慢一倍的低沉声。
     */
    public static final int PAGE_RATE = 16000;
    /** 流式队列上界：超了丢最旧，宁可缺一句也不让延迟滚雪球 */
    private static final int FEED_QUEUE = 6;

    /**
     * 推给 QNX 的采样率。页面按 16 kHz 编码（音质好），但这台车机的瓶颈是
     * 「hex 传输 + QNX awk 逐字符还原」——16 k 一片要还原 12844 字节。
     * 若上车实测 `push[N] 上传+还原` 超过 500ms 跟不上 400ms 分片，
     * 把这里改成 8000（喊话 8 kHz 已实车验证「很清晰」），其余代码不用动。
     */
    public static final int STREAM_RATE = LiveTalk.SAMPLE_RATE;

    private static final String SAND = "sandbox";
    private static final String QNX = "qnx";

    final BoardActivity ui;
    private final SharedPreferences sp;
    /** 音效库 + 9 个槽位。第二列显示的就是它，上传通道写进去也是它 */
    private final SoundLib lib;
    /** 手机扫码上传的 HTTP 服务（按需启动，不用时不开端口） */
    private final UploadServer uploader;
    /** 二维码缓存：地址不变就不重新编码（state 每 4 秒拉一次，别每次都画） */
    private String qrUrl = "";
    private String qrData = "";

    // ---- 状态（页面每 4 秒拉一次 /api/state） ----
    private volatile String state = "IDLE";
    private volatile boolean enabled = true;
    /* 音量档位统一放在 WavUtil.volumeLevel：实时喊话 / 悬浮球 / 预设音效三条链
       共用单一数据源，避免「/api/volume 只存了 sp，播放链却没读」这种断链。 */
    private volatile int triggerCount = 0;
    private volatile String lastMode = "";
    private volatile String lastLabel = "—";
    private volatile String lastChecksum = "";
    private volatile long lastMs = 0;
    private volatile String mode = QNX;

    // ---- 流式会话 ----
    private volatile LiveTalk live;
    /** 演练模式下走车内扬声器的 AudioTrack（与车外 LiveTalk 互斥） */
    private volatile LocalSpeaker localSpeaker;
    private volatile boolean sessionOpen = false;
    /** 是否还接受新分片。松手后立刻置 false，但 sessionOpen 要等队列播完才关，
        否则 worker 会在 poll 超时时提前退出，把已入队的分片全丢掉。 */
    private volatile boolean accepting = false;
    private volatile Thread feedThread;
    /** 流式语音前端：带通 + 跨分片 AGC + 软限幅。每场会话新建，滤波器状态清零。
        之前只接在旧的原生入口 MainActivity 上，新 UI 这条链路直接推裸 PCM，
        所以车外音量偏小、也没有底噪抑制。 */
    private volatile StreamDsp dsp = null;
    /** 回声抵消。参考信号 = 真正下发的字节，所以必须在 DSP 之后登记、DSP 之前相减 */
    private volatile EchoCancel aec = null;
    /** 总开关：AEC 出问题时可以一行关掉，回到「AGC 压增益」的保守路线 */
    /* 2026-11-28 实车数据：谱指纹 AEC 完全没匹配上（匹配 0.00~0.02 / 门限 0.80，
       延迟在 -1~2320ms 之间乱跳，末片 ERLE=0.0dB）。真正解决问题的是「环路增益<1」
       + StreamDsp 的电平扩展门，AEC 只是空转，还带着偶发误触发（会收 AGC）的风险，
       因此默认关闭。代码保留，改回 true 即可复现，不要再往这个方向投入。 */
    private static final boolean ENABLE_AEC = false;
    private volatile int peakMax = 0;
    /** 会话客观诊断：麦克风输入(8k) 与真正下发(8k) 的完整 PCM，会话结束落盘。
        用来离线算真实往返延迟、以及「输出里有没有输入的延迟副本」，不靠主观听感。 */
    private java.io.ByteArrayOutputStream recIn, recOut;
    private final LinkedBlockingQueue<Feed> feedQ = new LinkedBlockingQueue<Feed>(FEED_QUEUE + 2);
    private volatile int sessionChunks = 0;
    private volatile long sessionFrames = 0;
    private volatile int sessionDropped = 0;
    private volatile long sessionStart = 0;

    private volatile int callSeq = 0;
    private volatile int chunkIn = 0;
    private final Object playLock = new Object();

    /** 预设缓存：首次用到才合成，之后直接复用 */

    TalkHost(BoardActivity ui) {
        this(ui, true);
    }

    /**
     * 无界面构造：手柄/无障碍服务在后台也要能播放预设，此时进程里可能还没有 Activity。
     * ui 允许为 null——所有 ui.xxx 调用点都做了空判定；doPlay/state 等核心链路不碰 ui。
     * @param ctx  任意 Context（传 Activity 或 application context 都行）
     * @param applyBallOnCreate 是否顺带恢复悬浮球（正常入口 true；headless 也应为 true，
     *                          因为开机只起球、不进界面，球要一直活着）
     */
    TalkHost(Context ctx, boolean applyBallOnCreate) {
        this.ui = (ctx instanceof BoardActivity) ? (BoardActivity) ctx : null;
        this.app = ctx.getApplicationContext();
        this.sp = app.getSharedPreferences("cartalk", Context.MODE_PRIVATE);
        ChannelStore.init(app);
        /* 车速/档位只读监视（直连 ICarProperty AIDL，失败静默降级，不影响喊话） */
        vehicle = new VehicleMonitor(app);
        vehicle.start();
        loadSettings();
        lib = new SoundLib(app);
        uploader = new UploadServer(app, lib);
        StreamDsp.PRIOR_DELAY = sp.getInt("aec_delay", 0);
        String sel = sp.getString("sel", "");
        selectedId = sel.length() == 0 ? null : sel;
        CURRENT = this;
        /* 悬浮球是系统级窗口，生命周期不跟 Activity 走：每次进程起来按设置恢复，
           这样只要开关是开的，退到桌面它还在。无界面构造时若 vs_enabled 且没开悬浮球，
           不要顺手把悬浮球拉起来（用户没要），只有 applyBallOnCreate=false 才跳过。 */
        if (applyBallOnCreate && sp.getBoolean("ball", true)) applyBall(true);
    }

    private final Context app;
    private final VehicleMonitor vehicle;

    /** 系统悬浮球（Service）拿不到页面状态，只能通过这个入口回调播放 */
    static volatile TalkHost CURRENT;

    /* 方向盘语音键走原生 BallTalk，不走页面录音；这里记下它正在喊话，
       用于页面左侧圆键同步点亮，以及 state 回报。 */
    private volatile boolean nativePtt;
    private volatile String nativePttSource = "";

    /** 原生 PTT（悬浮球/方向盘）也遵循演练/车外通道选择 */
    static boolean isSandbox() {
        TalkHost h = CURRENT;
        return h != null && SAND.equals(h.mode);
    }

    /** 原生 PTT（方向盘/悬浮球）结束时也记入「最近一次外放」，页面 2 秒内可见 */
    static void markLastPtt(long ms) {
        TalkHost h = CURRENT;
        if (h == null) return;
        h.lastMode = "ptt";
        h.lastLabel = "语音喊话";
        h.lastMs = ms;
        h.triggerCount++;
    }

    static void setNativePtt(boolean active, String source) {
        TalkHost h = CURRENT;
        if (h == null) return;
        h.nativePtt = active;
        h.nativePttSource = active && source != null ? source : "";
        if (h.ui != null) h.ui.notifyPtt(active, h.nativePttSource);
    }

    // ================================================================
    // 唯一入口
    // ================================================================

    @JavascriptInterface
    public String call(String req) {
        try {
            JSONObject in = new JSONObject(req == null || req.trim().length() == 0 ? "{}" : req);
            final String path = in.optString("path", "");
            /* 回调 id 必须用页面给的那个：bridge.js 的 pending 表按它索引，
               原生自己另起一套 id 的话，回调回来对不上，界面会一直等到超时。 */
            final int jsId = in.optInt("id", -1);
            JSONObject body = in.optJSONObject("body");
            /* 页面的 post() 会把 body 先 JSON.stringify 成字符串，桥按字符串塞进 body.text。
               不在这里拆开，下面所有 optString/optBoolean 读到的都是空值——
               表现为分片永远「空音频」、开关永远不生效、预设音永远回到默认。 */
            if (body != null && body.has("text")) {
                try { body = new JSONObject(body.optString("text")); }
                catch (Exception ignore) { /* 不是 JSON 就保留原样 */ }
            }
            if (body == null) body = new JSONObject();

            if ("/api/state".equals(path)) return sync(stateJson());
            /* 页面加载完主动握手：补发方向盘喊话状态，避免原生回调早于 JS 注册 */
            if ("/api/ptt/native".equals(path)) {
                if (ui != null) ui.syncPttToPage();
                JSONObject p = new JSONObject();
                p.put("active", nativePtt);
                p.put("source", nativePtt ? nativePttSource : "");
                return sync(ok().put("ptt", p));
            }

            if ("/api/play".equals(path)) {
                final String content = body.optString("content", "preset_p1");
                return async(new Task() {
                    @Override public JSONObject run() throws Exception { return doPlay(content); }
                }, jsId);
            }

            /* 页面点选音效时上报，原生记下来：系统悬浮球点击时要播「当前选中的那个」，
               而悬浮球活在 Service 里，拿不到页面的 S.sel。 */
            if ("/api/select".equals(path)) {
                String id = body.isNull("id") ? null : body.optString("id", null);
                selectedId = id;
                sp.edit().putString("sel", id == null ? "" : id).apply();
                return sync(ok());
            }

            if ("/api/talk/start".equals(path))
                return async(new Task() {
                    @Override public JSONObject run() throws Exception { return doSessionStart(); }
                }, jsId);

            /* 页面侧诊断日志：WebView 里 console.log 不进 logcat，只能借原生打出来。
               排查麦克风约束是否被车机 WebView 采纳时用得上。 */
            if ("/api/log".equals(path)) {
                Log.w(TAG, "页面: " + body.optString("msg", ""));
                return sync(ok());
            }

            if ("/api/talk/chunk".equals(path)) return enqueueChunk(body, jsId);

            if ("/api/talk/stop".equals(path))
                return async(new Task() {
                    @Override public JSONObject run() throws Exception { return doSessionStop(); }
                }, jsId);

            if ("/api/toggle".equals(path)) {
                enabled = body.optBoolean("enabled", enabled);
                sp.edit().putBoolean("enabled", enabled).apply();
                return sync(ok());
            }

            if ("/api/volume".equals(path)) {
                /* 0~10 档。直接写 WavUtil 这个单一数据源，下一片就生效。
                   以前只写 SharedPreferences，实时/悬浮球两条播放链没读它，
                   用户拖音量栏「根本没有变化」。 */
                int lv = body.optInt("level", WavUtil.volumeLevel);
                WavUtil.volumeLevel = Math.max(0, Math.min(10, lv));
                sp.edit().putInt("level", WavUtil.volumeLevel).apply();
                synchronized (vsPreloaded) { vsPreloaded.clear(); }
                preloadVehicleSounds();
                Log.w(TAG, "车外音量 档位=" + WavUtil.volumeLevel
                        + " 线性增益=" + String.format("%.2f", WavUtil.outputGain())
                        + " 软限幅上限=0.98FS（喊话响度已对齐预设口径）");
                return sync(ok());
            }

            if ("/api/settings".equals(path)) {
                final JSONObject sb = body;
                return async(new Task() {
                    @Override public JSONObject run() throws Exception { return doSettings(sb); }
                }, jsId);
            }

            /* 悬浮窗授权：SYSTEM_ALERT_WINDOW 是特殊权限，安装时声明≠拿到。
               跳转到系统「显示在其他应用上层」页；车机 ROM 没有这页时退到应用详情。 */
            if ("/api/overlay/grant".equals(path)) return sync(grantOverlay());

            /* ICCOA Carlink 的停用/启用：普通 App 无 signature|privileged 权限，
               不能在开关切换时自动改包状态。改为跳车机「应用信息」页，用户点一次
               「停用/启用」，由系统设置以 system 权限执行；页面每 4 秒 refresh，
               返回后状态块会自动更新。 */
            if ("/api/iccoa/open".equals(path)) return sync(openIccoaAppInfo());
            /* 一键修复：后台经本车 adb 切换 ICCOA（首次弹屏幕授权框）。
               页面轮询 state 里的 iccoa_fix / iccoa_fix_msg 看进度。 */
            if ("/api/iccoa/fix".equals(path)) {
                Iccoa.startFix(app, body.optBoolean("enable", true));
                return sync(ok());
            }

            /* 手动检查更新：只查 GitHub，不自动下载/安装 */
            if ("/api/update/check".equals(path))
                return async(new Task() {
                    @Override public JSONObject run() throws Exception {
                        return UpdateChecker.check(app);
                    }
                }, jsId);
            /* 用户点「后台下载」后才入队；不打开下载页、不自动安装 */
            if ("/api/update/download".equals(path))
                return sync(UpdateDownloader.enqueue(app,
                        body.optString("url", ""), body.optString("version", "")));
            if ("/api/update/status".equals(path))
                return sync(UpdateDownloader.status(app));

            /* ---- 车外通道（异地车型适配） ---- */
            if ("/api/channel/state".equals(path)) return sync(ChannelStore.toJson());
            if ("/api/channel/probe".equals(path))
                return async(new Task() {
                    @Override public JSONObject run() throws Exception {
                        return ChannelProbe.scan(app, null);
                    }
                }, jsId);
            if ("/api/channel/set".equals(path)) {
                String h = body.optString("host", "");
                int p = body.optInt("port", 23);
                String u = body.optString("user", "root");
                String pw = body.optString("pass", "");
                ChannelStore.save(app, h, p, u, pw);
                return sync(ChannelStore.toJson());
            }
            if ("/api/channel/reset".equals(path)) {
                ChannelStore.reset(app);
                return sync(ChannelStore.toJson());
            }

            /* ---- 音效库与槽位 ---- */
            if ("/api/slot".equals(path)) {
                int index = body.optInt("index", -1);
                String sid = body.isNull("id") ? null : body.optString("id", null);
                if (sid != null && sid.length() == 0) sid = null;
                boolean okBind = lib.bind(index, sid);
                JSONObject o = ok();
                o.put("ok", okBind);
                if (!okBind) o.put("error", "槽位或音效不存在");
                return sync(o);
            }

            /* ---- 多套音效方案 ---- */
            if ("/api/profile/use".equals(path)) {
                boolean ok = lib.useProfile(body.optString("id", ""));
                JSONObject o = ok(); o.put("ok", ok); return sync(o);
            }
            if ("/api/profile/save".equals(path)) {
                SoundLib.Profile p = lib.saveProfileAs(body.optString("name", ""));
                JSONObject o = ok(); o.put("ok", true); o.put("id", p.id); o.put("name", p.name);
                return sync(o);
            }
            if ("/api/profile/rename".equals(path)) {
                boolean ok = lib.renameProfile(body.optString("id", ""), body.optString("name", ""));
                JSONObject o = ok(); o.put("ok", ok); return sync(o);
            }
            if ("/api/profile/delete".equals(path)) {
                boolean ok = lib.deleteProfile(body.optString("id", ""));
                JSONObject o = ok(); o.put("ok", ok); return sync(o);
            }

            if ("/api/library/delete".equals(path)) {
                boolean okDel = lib.delete(body.optString("id", ""));
                JSONObject o = ok();
                o.put("ok", okDel);
                if (selectedId != null && selectedId.equals(body.optString("id", ""))) {
                    selectedId = null;
                    sp.edit().putString("sel", "").apply();
                }
                return sync(o);
            }

            if ("/api/library/rename".equals(path)) {
                boolean okRe = lib.rename(body.optString("id", ""), body.optString("name", ""));
                JSONObject o = ok();
                o.put("ok", okRe);
                return sync(o);
            }

            /* ---- 手机扫码上传 ---- */
            if ("/api/upload/toggle".equals(path)) {
                boolean on = body.optBoolean("on", !uploader.isRunning());
                if (on) uploader.start(); else uploader.stop();
                qrUrl = "";                      // 地址可能变了（刚连上 WiFi），下次重画
                return sync(uploadInfoJson());
            }

            /* ---- U 盘导入（扫码之外的备用路径） ---- */
            if ("/api/usb/scan".equals(path)) {
                JSONObject o = ok();
                o.put("items", UploadServer.scanUsb(3));
                return sync(o);
            }

            if ("/api/usb/import".equals(path)) {
                try {
                    File f = new File(body.optString("path", ""));
                    if (!f.isFile()) return err("文件不存在");
                    SoundLib.Sound snd = lib.add(f.getName(), UploadServer.readFile(f));
                    JSONObject o = ok();
                    o.put("id", snd.id);
                    o.put("name", snd.name);
                    o.put("duration", Math.round(snd.dur * 100) / 100.0);
                    return sync(o);
                } catch (Exception e) {
                    return err("导入失败：" + msg(e));
                }
            }

            if ("/api/import".equals(path)) {
                String b64 = body.optString("b64", "");
                String name = decodeName(in.optJSONObject("headers"));
                return importWav(b64, name);
            }

            /* 系统权限申请：页面「申请」按钮在 APK 环境走这里。
               WebView 的 getUserMedia 只解决「网页能不能用」，
               系统层的 RECORD_AUDIO 必须由 Activity 弹窗申请。 */
            if ("/api/permission".equals(path)) {
                final String perm = body.optString("perm", "mic");
                return async(new Task() {
                    @Override public JSONObject run() throws Exception {
                        if ("mic".equals(perm) && ui != null) ui.requestMicPermission();
                        JSONObject o = ok();
                        o.put("perm", perm);
                        o.put("state", micState());
                        return o;
                    }
                }, jsId);
            }

            return err("未知接口：" + path);
        } catch (Exception e) {
            Log.w(TAG, "call 失败: " + e);
            return err(msg(e));
        }
    }

    // ================================================================
    // 状态
    // ================================================================

    /** 系统麦克风权限：granted / prompt（未授权）。API 23 以下安装即授予。 */
    String micState() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return "granted";
            if (ui == null) return app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED
                    ? "granted" : "prompt";
            return ui.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED
                    ? "granted" : "prompt";
        } catch (Throwable t) {
            return "prompt";
        }
    }

    /** 系统权限弹窗有结果后，让页面立即刷新状态（下一次 /api/state 就会读到新值） */
    void onPermissionResult() {
        if (ui != null) ui.evalJs("window.refresh && window.refresh()");
    }

    private JSONObject stateJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("state", state);
        o.put("enabled", enabled);
        o.put("volume", WavUtil.volumeLevel);
        o.put("trigger_count", triggerCount);
        o.put("last_mode", lastMode);

        /* 音效库：全部是用户自己上传的，字段名沿用页面原来的约定
           （id/label/kind/duration/wave），这样界面渲染逻辑不用重写。 */
        JSONArray arr = new JSONArray();
        for (SoundLib.Sound s : lib.all()) {
            JSONObject p = new JSONObject();
            p.put("id", s.id);
            p.put("label", s.name);
            p.put("kind", "cloud");
            p.put("duration", Math.round(s.dur * 100) / 100.0);
            p.put("wave", s.wave == null ? new JSONArray() : s.wave);
            arr.put(p);
        }
        o.put("presets", arr);
        o.put("slots", lib.slotsJson());
        o.put("profiles", lib.profilesJson());
        o.put("active_profile", lib.activeProfileId());
        o.put("upload", uploadInfoJson());

        JSONObject s = new JSONObject();
        s.put("ball", sp.getBoolean("ball", true));
        s.put("autostart", sp.getBoolean("autostart", false));
        s.put("vrkey", sp.getBoolean(VrKeyReceiver.PREF_KEY, false));
        s.put("theme", sp.getString("theme", "mint"));
        s.put("mode", mode);
        o.put("settings", s);
        o.put("vs", vehicleSoundStateJson());

        /* 麦克风系统权限的真实状态。页面原来用 navigator.permissions.query 查，
           WebView 里永远回 prompt（即使 pm grant 已给），会误显示「未授权」。 */
        o.put("mic", micState());
        /* 悬浮球真实状态：system=球真的在屏幕上；off=有权限但没开；
           denied=缺 SYSTEM_ALERT_WINDOW（车机无系统设置页，只能 adb appops 授）。 */
        boolean canDraw = FloatBallService.canDraw(app);
        o.put("overlay", FloatBallService.running ? "system" : (canDraw ? "off" : "denied"));
        o.put("overlay_allowed", canDraw);
        /* ICCOA Carlink 是否仍启用：开着会抢方向盘语音键并断车机热点。
           单一数据源 Iccoa.isEnabled()，与开关切换后的回报口径一致。 */
        o.put("iccoa", Iccoa.isEnabled(app));
        /* 一键修复进度：running=进行中（可能等屏幕授权）、ok/fail=已完成 */
        o.put("iccoa_fix", Iccoa.fixStatus);
        o.put("iccoa_fix_msg", Iccoa.fixMsg);
        /* 松手监视：Binder 直连优先（不碰 ADB），失败才回退 logcat 流。
           四态 binder=直连在线（最优，重启/授权都不影响）；
           online=ADB 流在线；auth=等用户点「允许USB调试」；offline=都不可用。 */
        boolean binderReady = HardKeyBinderMonitor.isReady();
        boolean swallowReady = HardKeyBinderMonitor.isSwallowReady();
        o.put("vrmon", binderReady || VrKeyUpMonitor.isOnline());
        o.put("vrmon_status", binderReady ? "binder" : VrKeyUpMonitor.status());
        o.put("vrmon_binder", binderReady);
        o.put("vrmon_swallow", swallowReady);
        /* 可选音质增强开关：默认关，打开后按分片流式生效（风噪抑制 / 虚拟低音） */
        o.put("nr", app.getSharedPreferences("cartalk", android.content.Context.MODE_PRIVATE).getBoolean("nr", false));
        o.put("vb", app.getSharedPreferences("cartalk", android.content.Context.MODE_PRIVATE).getBoolean("vb", false));
        /* 车速/档位只读回报（不参与任何音频增益干预） */
        o.put("speed", VehicleMonitor.speedKmh() < 0 ? -1 : (int) Math.round(VehicleMonitor.speedKmh()));
        o.put("gear", VehicleMonitor.gear());
        o.put("vlink", VehicleMonitor.isAvailable());
        o.put("native_ptt", nativePtt ? nativePttSource : JSONObject.NULL);
        o.put("version", AppVersion.NAME);
        o.put("version_code", AppVersion.CODE);
        /* 车外通道：地址 + 最近一次远端提示（异地车型适配时直接看这里） */
        o.put("channel", ChannelStore.toJson());

        /* AVAS（行人提示音）由车机系统负责，本 App 只做喊话，不做低速区间判断。
           这里只回报「喊话时是否处于抑制状态」，供界面显示，不参与任何音频处理。 */
        JSONObject av = new JSONObject();
        av.put("suppressed", "PLAYING".equals(state));
        o.put("avas", av);

        JSONObject lr = new JSONObject();
        lr.put("label", lastLabel);
        lr.put("checksum", lastChecksum);
        lr.put("ms", lastMs);
        o.put("last_run", lr);

        o.put("ptt", JSONObject.NULL);
        o.put("selected", selectedId == null ? JSONObject.NULL : selectedId);
        return o;
    }

    /**
     * 上传服务的状态：开关、地址、二维码、已入库条数。
     *
     * 二维码是 PNG 转 data URL 直接塞进 state 的。为什么不用「页面自己画」：
     * 车机 WebView 是 Chromium 66，没有 BarcodeDetector、也不能引外网 CDN，
     * 而原生这边反正已经手写好了编码器，编一次 20ms 的事。
     * 地址不变就不重编（state 每 4 秒拉一次，每次重编要多花 20ms 主线程）。
     */
    private JSONObject uploadInfoJson() {
        JSONObject o = new JSONObject();
        try {
            boolean on = uploader.isRunning();
            String url = on ? UploadServer.url() : "";
            o.put("on", on);
            o.put("port", UploadServer.PORT);
            o.put("url", url);
            o.put("count", lib.all().size());
            if (on && url.length() > 0) {
                if (!url.equals(qrUrl) || qrData.length() == 0) {
                    byte[] png = UploadServer.qrPng(url, 6);
                    qrUrl = url;
                    qrData = png == null ? ""
                            : "data:image/png;base64," + Base64.encodeToString(png, Base64.NO_WRAP);
                }
                o.put("qr", qrData);
            } else {
                o.put("qr", "");
            }
            /* 有服务但没地址 = 车机没连 WiFi/热点，手机根本到不了，得先把这句告诉用户，
               否则界面上只显示一个空地址，人会以为是 App 坏了 */
            o.put("reason", !on ? "off" : (url.length() == 0 ? "nonet" : "ok"));
        } catch (Exception e) {
            Log.w(TAG, "uploadInfoJson 失败: " + e);
        }
        return o;
    }

    // ================================================================
    // 整段播放（音效库 ▶ / 悬浮球 / 空格）
    // ================================================================

    // ================================================================
    // 车辆音效（点火启动 / 熄火关闭）：由 VehicleSoundMonitor 在采样线程回调
    // ================================================================

    private volatile String vsLastResult = "";
    private volatile String vsLastKind = "";
    private volatile long vsLastMs = 0L;

    boolean vsEnabled() { return sp.getBoolean(VehicleSoundMonitor.K_ENABLED, false); }

    /** R 档循环音效是否正在循环（锁定通道，PTT/手动播放/其他车辆音效都不抢占）。 */
    private volatile boolean rLoopRunning = false;
    private volatile boolean rLoopStop = false;
    private volatile Thread rLoopThread;
    private volatile int rLoopCount = 0;
    private final Object rLoopLock = new Object();

    /** 车辆音效专用 QNX 连接：常驻复用，避免每次触发都重新握手（~1.3s）+ 上传（~2.7s）。 */
    private QnxClient vsQnx;
    private final Object vsQnxLock = new Object();
    /** 已预传到远端（kind → cksum 校验过的 wav 字节长度），绑定变更或预传失败时作废。 */
    private final java.util.HashMap<String, Integer> vsPreloaded = new java.util.HashMap<String, Integer>();
    /** 当前正在播的一次性档位音效 kind（退出该档位时立即终止 wave）。 */
    private volatile String vsPlayingGear = "";
    /** 退出档位时置为该档位字母，播放线程看到后自行终止 wave（避免跨线程操作同一 QNX 连接）。 */
    private volatile String vsCancelGear = "";

    public boolean isRLoopRunning() { return rLoopRunning; }

    /** 通道是否正被 PTT / 手动播放 / R 档循环占用。监视器采样线程调用。 */
    @Override public boolean isChannelBusy() {
        return !"IDLE".equals(state) || sessionOpen || BallTalk.isLive() || rLoopRunning;
    }

    @Override public void onVehicleSoundAction(final String actionType, String reason) {
        if ("LOOP_R_START".equals(actionType)) { startRLoop(); return; }
        if ("LOOP_R_STOP".equals(actionType)) { stopRLoop(); return; }
        if ("STOP_GEAR".equals(actionType)) {
            String g = reason != null && reason.startsWith("gear_") ? reason.substring(5) : "";
            stopGearSound(g);
            return;
        }
        final String kind;
        if (VehicleSoundScheduler.PLAY_START.equals(actionType)) kind = "start";
        else if (VehicleSoundScheduler.PLAY_STOP.equals(actionType)) kind = "stop";
        else if (VehicleSoundScheduler.PLAY_GEAR.equals(actionType)) {
            /* reason = "gear_P" / "gear_R" ... */
            kind = reason != null && reason.startsWith("gear_") ? reason.substring(5) : "";
        } else kind = "";
        if (kind.length() == 0) return;
        /* 回调在监视器采样线程：不能在里面阻塞 QNX 上传，另起线程播。 */
        new Thread(new Runnable() {
            @Override public void run() { playVehicleSound(kind); }
        }, "cartalk-vs-" + kind).start();
    }

    /** R 档循环开始：后台线程循环播放 vs_gear_r_id；退出 R 档/开关关闭/出错重试都由线程处理。 */
    private void startRLoop() {
        /* 若此刻还在播一次性 R 档音效（刚进 R 时的 PLAY_GEAR），先让它停，避免两路 wave 叠着响。 */
        if ("R".equals(vsPlayingGear)) vsCancelGear = "R";
        synchronized (rLoopLock) {
            if (rLoopRunning) return;
            rLoopRunning = true;
            rLoopStop = false;
            rLoopCount = 0;
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() { rLoopRun(); }
        }, "cartalk-r-loop");
        rLoopThread = t;
        t.start();
        Log.w(TAG, "R 档循环 开始");
    }

    private void rLoopRun() {
        try {
            while (!rLoopStop) {
                if (!rLoopWanted()) break;
                String id = sp.getString(VehicleSoundMonitor.gearIdKey("R"), "");
                SoundLib.Sound snd = lib.byId(id);
                if (snd == null) {
                    vsLastKind = "R"; vsLastResult = "no_sound"; vsLastMs = System.currentTimeMillis();
                    Log.w(TAG, "R 档循环：未绑定音效，退出");
                    break;
                }
                byte[] pcm = normalize(snd.pcm, WavUtil.volumeLevel / 10.0, 1.0);
                byte[] wav = WavUtil.pcmToWav(pcm, RATE);
                if (QNX.equals(mode)) {
                    QnxClient q = null;
                    int pid = -1;
                    try {
                        q = new QnxClient();
                        q.connect();
                        q.drainInput();
                        q.upload(wav, QnxClient.loopRemote(), null);
                        while (!rLoopStop && rLoopWanted()) {
                            pid = q.startLoopWave(QnxClient.loopRemote());
                            rLoopCount++;
                            while (!rLoopStop && rLoopWanted()
                                    && q.isLoopWaveAlive(pid, 200)) { /* 等这一遍播完 */ }
                            if (rLoopStop || !rLoopWanted()) break;
                            /* wave 自然结束：立即开始下一遍，尽量无缝 */
                        }
                    } catch (Throwable e) {
                        Log.w(TAG, "R 档循环异常，2s 后重试: " + e);
                    } finally {
                        try { if (q != null && pid > 0) q.stopLoopWave(pid); } catch (Throwable ignore) { }
                        if (q != null) q.close();
                    }
                } else {
                    /* 演练模式：LocalSpeaker 循环，200ms 检查一次是否该停 */
                    try {
                        while (!rLoopStop && rLoopWanted()) {
                            LocalSpeaker.playOnce(pcm, RATE);
                            rLoopCount++;
                        }
                    } catch (Throwable e) { Log.w(TAG, "R 档循环（演练）异常: " + e); }
                }
                if (rLoopStop || !rLoopWanted()) break;
                /* 失败或中断：保持 R 档且开关仍开时每 2 秒重试 */
                try { Thread.sleep(2000L); } catch (InterruptedException e) { break; }
            }
        } finally {
            synchronized (rLoopLock) { rLoopRunning = false; }
            vsLastKind = "R"; vsLastResult = "loop_end"; vsLastMs = System.currentTimeMillis();
            Log.w(TAG, "R 档循环 结束 count=" + rLoopCount);
        }
    }

    /** 是否仍应继续循环：总开关 + R 档开关 + 循环开关都开，且稳定档位仍是 R。 */
    private boolean rLoopWanted() {
        VehicleSoundMonitor m = VehicleSoundMonitor.peek();
        return sp.getBoolean(VehicleSoundMonitor.K_ENABLED, false)
                && sp.getBoolean(VehicleSoundMonitor.gearOnKey("R"), false)
                && sp.getBoolean(VehicleSoundMonitor.gearLoopKey("R"), false)
                && m != null && "R".equals(m.lastGear());
    }

    /** 退出 R 档 / 关闭开关 / 服务停止：立即终止循环（线程 200ms 内 kill 掉 wave 并退出）。 */
    void stopRLoop() {
        rLoopStop = true;
        Thread t = rLoopThread;
        if (t != null) { try { t.join(1500L); } catch (InterruptedException ignore) { } }
        Log.w(TAG, "R 档循环 停止请求");
    }

    @Override public void onVehicleState(String ignition, int powerStable, String engineRaw, String readyRaw) {
        /* 采样线程只更新缓存，stateJson 会读 VehicleSoundMonitor 的 volatile 字段。 */
    }

    /**
     * 播放车辆音效。与 doPlay 的区别：
     *   - 不受「喊话开关」enabled 约束（车辆音效是独立开关 vs_enabled）；
     *   - 未绑定音效 / 通道忙时静默跳过并记录 vs_last_result，不弹错；
     *   - 复用同一条 QNX 车外通道与音量归一化；演练模式走 LocalSpeaker。
     */
    public String playVehicleSound(String kind) {
        if (rLoopRunning) {
            vsLastKind = kind; vsLastResult = "busy"; vsLastMs = System.currentTimeMillis();
            Log.w(TAG, "车辆音效 " + kind + " R 档循环中，通道已锁定");
            return "busy";
        }
        String key;
        if ("start".equals(kind)) key = VehicleSoundMonitor.K_START_ID;
        else if ("stop".equals(kind)) key = VehicleSoundMonitor.K_STOP_ID;
        else key = VehicleSoundMonitor.gearIdKey(kind);
        String id = sp.getString(key, "");
        SoundLib.Sound snd = lib.byId(id);
        if (snd == null) {
            vsLastKind = kind; vsLastResult = "no_sound"; vsLastMs = System.currentTimeMillis();
            Log.w(TAG, "车辆音效 " + kind + " 未绑定音效，跳过");
            return "no_sound";
        }
        final boolean isGear = !"start".equals(kind) && !"stop".equals(kind);
        synchronized (playLock) {
            if (!"IDLE".equals(state) || sessionOpen || BallTalk.isLive()) {
                vsLastKind = kind; vsLastResult = "busy"; vsLastMs = System.currentTimeMillis();
                Log.w(TAG, "车辆音效 " + kind + " 通道忙，放弃");
                return "busy";
            }
            long t0 = System.currentTimeMillis();
            String result = "ok";
            byte[] pcm = normalize(snd.pcm, WavUtil.volumeLevel / 10.0, 1.0);
            byte[] wav = WavUtil.pcmToWav(pcm, RATE);
            state = "MUTE_PREP";
            if (isGear) { vsPlayingGear = kind; vsCancelGear = ""; }
            try {
                if (QNX.equals(mode)) {
                    synchronized (vsQnxLock) {
                        syncVsPreload(kind, wav);
                        QnxClient q = vsQnxLocked();
                        if (!vsPreloaded.containsKey(kind)) {
                            q.upload(wav, QnxClient.vsRemote(kind), null);
                            vsPreloaded.put(kind, wav.length);
                        }
                        state = "TALK_MUTED";
                        state = "MUTE_APPLY";
                        state = "PLAYING";
                        int pid = q.startLoopWave(QnxClient.vsRemote(kind));
                        /* 等这一遍播完；退出档位时 vsCancelGear 置位，提前终止并 kill 掉 PID */
                        while (q.isLoopWaveAlive(pid, 200)) {
                            if (isGear && kind.equals(vsCancelGear)) break;
                        }
                        try { q.stopLoopWave(pid); } catch (Throwable ignore) { }
                    }
                } else {
                    state = "TALK_MUTED";
                    state = "MUTE_APPLY";
                    state = "PLAYING";
                    LocalSpeaker.playOnce(pcm, RATE);
                }
                state = "RESTORING";
            } catch (Throwable e) {
                synchronized (vsPreloaded) { vsPreloaded.remove(kind); }
                vsQnxClose();
                result = "error:" + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
                Log.w(TAG, "车辆音效 " + kind + " 播放失败: " + result);
            } finally {
                state = "IDLE";
                triggerCount++;
                lastMode = "vs_" + kind;
                lastLabel = snd.name;
                if (isGear) vsPlayingGear = "";
            }
            lastMs = System.currentTimeMillis() - t0;
            vsLastKind = kind; vsLastResult = result; vsLastMs = System.currentTimeMillis();
            Log.w(TAG, "车辆音效 " + kind + " 结果=" + result + " 音效=" + snd.name + " 耗时=" + lastMs + "ms");
            return result;
        }
    }

    /** 退出档位时通知播放线程终止正在播的一次性档位音效（线程轮询 200ms 内生效）。 */
    private void stopGearSound(String gear) {
        if (gear == null || gear.length() == 0) return;
        if (!gear.equals(vsPlayingGear)) return;
        vsCancelGear = gear;
        Log.w(TAG, "车辆音效 退出 " + gear + " 档，停止正在播放的档位音效");
    }

    // ---------------- 车辆音效 QNX 连接常驻 & 预载 ----------------
    private QnxClient vsQnxLocked() throws Exception {
        synchronized (vsQnxLock) {
            if (vsQnx != null) {
                try {
                    if (vsQnx.isConnected()) return vsQnx;
                } catch (Throwable ignore) { }
                vsQnxClose();
            }
            QnxClient q = new QnxClient();
            q.connect();
            q.drainInput();
            vsQnx = q;
            return q;
        }
    }

    private void vsQnxClose() {
        synchronized (vsQnxLock) {
            if (vsQnx != null) { try { vsQnx.close(); } catch (Throwable ignore) { } vsQnx = null; }
        }
    }

    /**
     * 预载已绑定的车辆音效到 QNX（后台线程，不阻塞触发）。
     * 绑定变化或总开关打开时调用；触发时若已预载则直接起播，延迟从 ~3s 降到 ~50ms。
     */
    void preloadVehicleSounds() {
        synchronized (vsQnxLock) {
            if (vsPreloading) { vsPreloadAgain = true; return; }
            vsPreloading = true;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    do {
                        vsPreloadAgain = false;
                        if (!QNX.equals(mode)) break;
                        String[] kinds = {"start", "stop", "P", "R", "N", "D", "M"};
                        for (String kind : kinds) {
                            String key = "start".equals(kind) ? VehicleSoundMonitor.K_START_ID
                                    : "stop".equals(kind) ? VehicleSoundMonitor.K_STOP_ID
                                    : VehicleSoundMonitor.gearIdKey(kind);
                            String id = sp.getString(key, "");
                            SoundLib.Sound snd = lib.byId(id);
                            if (snd == null) continue;
                            byte[] pcm = normalize(snd.pcm, WavUtil.volumeLevel / 10.0, 1.0);
                            byte[] wav = WavUtil.pcmToWav(pcm, RATE);
                            synchronized (vsQnxLock) {
                                if (vsPreloaded.containsKey(kind) && vsPreloaded.get(kind) == wav.length) continue;
                                /* 播放中不抢连接：等状态空闲再传（下一轮或触发时现传兜底） */
                                if (!"IDLE".equals(state) || rLoopRunning) continue;
                                QnxClient q = vsQnxLocked();
                                q.upload(wav, QnxClient.vsRemote(kind), null);
                                vsPreloaded.put(kind, wav.length);
                            }
                            Log.w(TAG, "车辆音效预载完成 " + kind + " " + wav.length + "B");
                        }
                    } while (vsPreloadAgain);
                } catch (Throwable t) {
                    Log.w(TAG, "车辆音效预载失败（触发时会现传）: " + t);
                    vsQnxClose();
                } finally {
                    synchronized (vsQnxLock) { vsPreloading = false; }
                }
            }
        }, "cartalk-vs-preload").start();
    }
    private volatile boolean vsPreloading = false;
    private volatile boolean vsPreloadAgain = false;

    /** 同步校验预载：若 wav 长度变了（改绑定/改音量）就作废旧预载并在触发路径现传。 */
    private void syncVsPreload(String kind, byte[] wav) {
        Integer cached = vsPreloaded.get(kind);
        if (cached == null || cached != wav.length) vsPreloaded.remove(kind);
    }

    private JSONObject vehicleSoundStateJson() throws Exception {
        JSONObject o = new JSONObject();
        VehicleSoundMonitor m = VehicleSoundMonitor.peek();
        o.put("enabled", sp.getBoolean(VehicleSoundMonitor.K_ENABLED, false));
        o.put("start_id", sp.getString(VehicleSoundMonitor.K_START_ID, ""));
        o.put("stop_id", sp.getString(VehicleSoundMonitor.K_STOP_ID, ""));
        o.put("running", m != null && m.isRunning());
        o.put("ignition", m == null ? "" : m.lastIgnition());
        o.put("power_stable", m == null ? PowerStateMachine.UNKNOWN : m.lastPowerStable());
        o.put("pending", m != null ? m.pending() : sp.getBoolean(VehicleSoundMonitor.K_PENDING, false));
        o.put("last_kind", vsLastKind);
        o.put("last_result", vsLastResult);
        o.put("last_ms", vsLastMs);
        o.put("gear", m == null ? "" : m.lastGear());
        o.put("gear_raw", m == null ? "" : m.lastGearRaw());
        JSONObject gears = new JSONObject();
        for (String g : GearStateMachine.GEARS) {
            JSONObject go = new JSONObject();
            go.put("id", sp.getString(VehicleSoundMonitor.gearIdKey(g), ""));
            go.put("on", sp.getBoolean(VehicleSoundMonitor.gearOnKey(g), false));
            if ("R".equals(g)) go.put("loop", sp.getBoolean(VehicleSoundMonitor.gearLoopKey(g), false));
            gears.put(g, go);
        }
        o.put("gears", gears);
        o.put("loop_running", rLoopRunning);
        o.put("loop_count", rLoopCount);
        return o;
    }


    private JSONObject doPlay(String content) throws Exception {
        if (!enabled) return errObj("喊话音效已关闭");
        if (rLoopRunning) return errObj("R 档循环音效播放中，退出 R 档后再手动播放");

        synchronized (playLock) {
            if (rLoopRunning) return errObj("R 档循环音效播放中，退出 R 档后再手动播放");
            if (!"IDLE".equals(state)) return errObj("上一次喊话尚未恢复现场");

            byte[] wav, pcm;
            String label;
            /* content 有两种写法：
                 "slot3" → 播第 3 格绑定的音效（界面点格子走这条）
                 其它     → 音效库里的 id（悬浮球、空格键走这条） */
            SoundLib.Sound snd;
            if (content != null && content.startsWith("slot")) {
                snd = lib.soundOfSlot(parseSlot(content));
            } else {
                snd = lib.byId(content);
            }
            if (snd == null) return errObj("这一格还没选音效，或者音效已被删除");
            /* 预设音效是一次性播放、不成闭环，可以用 peakTarget 直接定绝对电平。
               档位 0~10 → 峰值 0~1.0，与实时链路每档的 dB 斜率一致。 */
            pcm = normalize(snd.pcm, WavUtil.volumeLevel / 10.0, 1.0);
            wav = WavUtil.pcmToWav(pcm, RATE);
            label = snd.name;

            long t0 = System.currentTimeMillis();
            String checksum = String.valueOf(QnxClient.posixCksum(wav));

            state = "MUTE_PREP";
            QnxClient q = null;
            String error = null;
            try {
                if (QNX.equals(mode)) {
                    state = "TALK_MUTED";
                    q = new QnxClient();
                    q.connect();
                    q.drainInput();
                    state = "MUTE_APPLY";
                    state = "PLAYING";
                    q.uploadAndPlayOnce(wav, null);
                } else {
                    /* 演练：只从车内扬声器出声，绝不下发 QNX（车外静音） */
                    state = "TALK_MUTED";
                    state = "MUTE_APPLY";
                    state = "PLAYING";
                    LocalSpeaker.playOnce(pcm, RATE);
                }
                state = "RESTORING";
            } catch (Exception e) {
                error = msg(e);
                Log.w(TAG, "播放失败: " + error);
            } finally {
                if (q != null) q.close();
                state = "IDLE";
                triggerCount++;
                lastMode = content;
                lastLabel = label;
            }

            lastMs = System.currentTimeMillis() - t0;
            if (error == null) lastChecksum = checksum;

            JSONObject o = error == null ? ok() : errObj(error);
            o.put("content", content);
            o.put("checksum", checksum);
            o.put("ms", lastMs);
            o.put("native_played", error == null && QNX.equals(mode));
            o.put("final_state", state);
            o.put("trace", stateTrace());
            return o;
        }
    }

    /**
     * 系统悬浮球点击播放。悬浮球活在 FloatBallService 里，拿不到页面的 S.sel，
     * 所以用页面每次点选时上报、并持久化下来的 selectedId。
     */
    public JSONObject playSelectedFromBall() {
        String id = selectedId;
        if (id == null || id.length() == 0 || lib.byId(id) == null) {
            /* 没选过、或选中的音效已经被删掉：播第一个已绑定的槽位 */
            SoundLib.Sound s = lib.firstBound();
            if (s == null) return errObj("音效库是空的，先上传并放置音效");
            id = s.id;
        }
        try {
            return doPlay(id);
        } catch (Exception e) {
            return errObj(msg(e));
        }
    }

    /**
     * 打开系统的悬浮窗授权页。SYSTEM_ALERT_WINDOW 是 special access，
     * Manifest 里声明了也不会随安装授予——别人装上没球就是因为这个。
     * 车机 ROM 常把这一页藏起来，所以做了两级回退：
     *   悬浮窗管理页 → 应用详情页 → 如实报错（界面再给出 adb 命令）。
     */
    JSONObject grantOverlay() {
        try {
            Intent it = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + app.getPackageName()));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (it.resolveActivity(app.getPackageManager()) == null) {
                it = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + app.getPackageName()));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            if (it.resolveActivity(app.getPackageManager()) == null)
                return errObj("这台车机没有悬浮窗设置页，请用 adb 授权");
            app.startActivity(it);
            return ok();
        } catch (Exception t) {
            return errObj("打不开授权页: " + msg(t));
        }
    }

    /**
     * 打开 ICCOA Carlink 的系统「应用信息」页，让用户点一次「停用 / 启用」。
     *
     * 普通 App 无 CHANGE_COMPONENT_ENABLED_STATE(signature|privileged)，实测
     * setApplicationEnabledSetting 抛 SecurityException、pm 命令 exit=255；
     * 但系统设置页的「停用/启用」按钮由 Settings(system uid) 执行，可以生效。
     * 页面每 4 秒 refresh()，从设置页返回后状态块自动更新为最新 enabled 值。
     * 不在开关切换时自动调它：自动翻转成 enabled 会让下次开启又撞上 Carlink。
     */
    JSONObject openIccoaAppInfo() {
        try {
            Intent it = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + Iccoa.PKG));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (it.resolveActivity(app.getPackageManager()) == null) {
                it = new Intent(Settings.ACTION_APPLICATION_SETTINGS);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            app.startActivity(it);
            return ok();
        } catch (Exception t) {
            return errObj("打不开应用信息页: " + msg(t));
        }
    }

    /**
     * 从系统授权页返回时补一次：用户刚把开关打开，就直接把球加上，
     * 不用再回 App 里把悬浮球开关关一次再开一次。
     */
    public void onHostResume() {
        try {
            if (sp.getBoolean("ball", false) && FloatBallService.canDraw(app)
                    && !FloatBallService.running) applyBall(true);
        } catch (Throwable ignore) { }
    }

    /** 开关系统悬浮球。没有 appop 时不硬来：如实记录，由 state 回报给页面 */
    void applyBall(boolean on) {
        boolean allowed = FloatBallService.canDraw(app);
        if (on && !allowed) {
            Log.w(TAG, "悬浮球开启失败：缺少 SYSTEM_ALERT_WINDOW");
            return;
        }
        Intent it = new Intent(app, FloatBallService.class);
        try {
            if (on) app.startService(it);
            else app.stopService(it);
        } catch (Exception e) {
            Log.w(TAG, "悬浮球启停失败: " + e);
        }
    }

    // ================================================================
    // 流式会话：页面录音 → 这里分片送车外
    // ================================================================

    private JSONObject doSessionStart() throws Exception {
        if (!enabled) return errObj("喊话音效已关闭");
        if (rLoopRunning) return errObj("R 档循环音效播放中，退出 R 档后再按住说话");
        if (sessionOpen) return errObj("已有一个喊话会话在进行");

        state = "MUTE_PREP";
        LiveTalk s = null;
        if (QNX.equals(mode)) {
            s = new LiveTalk();
            try {
                state = "TALK_MUTED";
                s.start();
                state = "MUTE_APPLY";
            } catch (Exception e) {
                state = "IDLE";
                try { s.stop(); } catch (Exception ignore) {}
                return errObj("车外通道接管失败：" + msg(e));
            }
        } else {
            /* 演练：车内扬声器出声，不建 QNX 会话，车外绝不响 */
            state = "TALK_MUTED";
            try {
                localSpeaker = new LocalSpeaker(STREAM_RATE);
                state = "MUTE_APPLY";
            } catch (Exception e) {
                state = "IDLE";
                return errObj("车内扬声器不可用：" + msg(e));
            }
        }

        live = s;
        android.content.SharedPreferences dspSp = app.getSharedPreferences("cartalk", android.content.Context.MODE_PRIVATE);
        StreamDsp.NR_ON = dspSp.getBoolean("nr", false);
        StreamDsp.VB_ON = dspSp.getBoolean("vb", false);
        dsp = new StreamDsp(STREAM_RATE);
        /* 回声抵消：车外喇叭 → 车内麦克风的回授延迟约 1.2s，链路增益≈1，
           不处理就会「按住一直有回声」。拿播出的 PCM 当参考减掉它，
           这样 AGC 不必为了压回声而降增益（音量能保住）。 */
        aec = ENABLE_AEC ? new EchoCancel(STREAM_RATE) : null;
        recIn = new java.io.ByteArrayOutputStream();
        recOut = new java.io.ByteArrayOutputStream();
        peakMax = 0;
        sessionChunks = 0;
        chunkIn = 0;
        sessionFrames = 0;
        sessionDropped = 0;
        sessionStart = System.currentTimeMillis();
        feedQ.clear();
        sessionOpen = true;
        accepting = true;
        state = "PLAYING";

        feedThread = new Thread(new Runnable() {
            @Override public void run() { feedLoop(); }
        }, "cartalk-feed");
        feedThread.start();

        JSONObject o = ok();
        o.put("mode", mode);
        o.put("state", state);
        return o;
    }

    /** chunk 走队列 + 单线程消费：上传必须串行，否则分片顺序会乱 */
    private String enqueueChunk(JSONObject body, int jsId) {
        if (!accepting || !sessionOpen || live == null) {
            Log.w(TAG, "拒收分片 accepting=" + accepting + " open=" + sessionOpen + " live=" + (live != null));
            return err("会话尚未建立或已收尾");
        }
        String b64 = body.optString("pcm_base64", "");
        if (b64.length() == 0) {
            Log.w(TAG, "拒收分片：pcm_base64 为空（检查桥是否拆开了 body.text）");
            return err("空音频分片");
        }

        byte[] pcm;
        try {
            pcm = Base64.decode(b64, Base64.DEFAULT);
        } catch (Exception e) {
            return err("分片解码失败");
        }
        if (pcm.length < 2 || (pcm.length & 1) != 0) return err("分片字节数非法:" + pcm.length);
        if (++chunkIn == 1) Log.w(TAG, "收到页面首片 " + pcm.length + "B");

        final int id = jsId > 0 ? jsId : ++callSeq;
        Feed f = new Feed(pcm, id);
        if (!feedQ.offer(f)) {
            feedQ.poll();                 // 丢最旧，保持「喇叭里是刚说的话」
            sessionDropped++;
            feedQ.offer(f);
        }
        return "{\"sync\":false,\"id\":" + id + "}";
    }

    private void feedLoop() {
        // 会话专属引用：收尾时 live 会被置空，用字段会 NPE 并让线程莫名其妙死掉
        final LiveTalk s = live;
        final LocalSpeaker spk = localSpeaker;
        while (true) {
            Feed f;
            try {
                f = feedQ.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) { break; }
            if (f == null) {
                if (!sessionOpen) break;
                continue;
            }
            if (f.pcm == null) break;                      // END 哨兵
            if (s == null) { deliver(f.id, errObj("通道已关闭")); continue; }

            try {
                // 页面按 PAGE_RATE(16k) 发，车外只认 STREAM_RATE(8k)，这里降采样
                byte[] in8 = PAGE_RATE == STREAM_RATE ? f.pcm : resample(f.pcm, PAGE_RATE, STREAM_RATE);
                byte[] out = in8;
                /* 回声判定必须在 DSP 之前：参考要用**AGC 之前**的原始信号。
                   若拿 AGC 之后的字节当参考（放大 20 倍），「本片/参考」的能量比
                   会被彻底搅乱 —— 判据就失效了。process() 只做判定、不改样本，
                   真正的压制在 StreamDsp 里（见 setEchoHold）。 */
                EchoCancel a = aec;
                if (a != null) a.process(out);
                // 带通滤波 + AGC + 软限幅。必须放在降采样之后：DSP 系数按 8k 算的。
                StreamDsp d = dsp;
                if (d != null) {
                    // 回声片禁止 AGC 放大：否则减掉的残响会被原样推回去，环路增益回到 1
                    d.setEchoHold(a != null && a.isEchoHold());
                    out = d.process(out);
                }
                /* DSP 之后统一套用户音量：音量栏对实时喊话生效的关键一环。
                   必须在 AGC/门之后，否则增益会被 AGC 拉平、等于没调。 */
                out = WavUtil.applyOutputVolume(out);
                // 登记本片真正下发的内容（增益后的才是真正播出去的），作为回声判定参考
                if (a != null) a.pushPlayed(out);
                int pk = peakOf(out);
                if (pk > peakMax) peakMax = pk;
                if (recIn != null) {
                    try { recIn.write(in8); recOut.write(out); } catch (Exception ignore) {}
                }
                if (s != null) s.push(out, STREAM_RATE);
                else if (spk != null) spk.write(out);   // 演练：车内扬声器
                sessionChunks++;
                sessionFrames += f.pcm.length / 2;
                if (sessionChunks % 2 == 1) {  // 别每片都刷，日志会淹
                    Log.w(TAG, "push#" + sessionChunks + " 峰值=" + dbfs(pk) + " 会话峰值=" + dbfs(peakMax)
                            + " 门=" + String.format("%.2f", d == null ? 1.0 : d.gate())
                            + (a == null ? "" : " 延迟=" + a.delayMs() + "ms 匹配="
                            + String.format("%.2f", a.lastCorr()) + " 入="
                            + String.format("%.0f", a.lastInRms())
                            + (a.isEchoHold() ? " 压制" : "")));
                }
                JSONObject o = ok();
                o.put("pending", feedQ.size());
                o.put("frames", sessionFrames);
                o.put("chunks", sessionChunks);
                deliver(f.id, o);
            } catch (Exception e) {
                Log.w(TAG, "分片推送失败: " + msg(e));
                deliver(f.id, errObj(msg(e)));
            }
        }
    }

    private JSONObject doSessionStop() throws Exception {
        if (!sessionOpen || live == null) {
            state = "IDLE";
            return errObj("没有进行中的喊话会话");
        }
        accepting = false;                 // 拒绝新片，但 sessionOpen 先留着让 worker 把队列吐完

        // 已入队的分片要全部播完再收尾，否则最后半句被切掉。
        // 队列满时必须「腾一格再放」，直接 poll 一次就放弃会让 worker 永远等不到哨兵。
        Feed end = new Feed(null, -1);
        int guard = 0;
        while (!feedQ.offer(end)) {
            if (feedQ.poll() == null) break;
            if (++guard > FEED_QUEUE + 4) break;
        }
        // 上限 8 秒：单片最坏要 5 秒（上传超时），再多等就是界面卡「正在收尾」了
        final long stopWait = System.currentTimeMillis();
        joinQuiet(feedThread, 8000L);
        if (feedThread != null && feedThread.isAlive()) {
            Log.w(TAG, "分片线程未按时退出，强制收尾（等 " + (System.currentTimeMillis() - stopWait) + "ms）");
            feedThread.interrupt();
        }
        sessionOpen = false;
        feedThread = null;

        long dur = (System.currentTimeMillis() - sessionStart);
        int chunks = sessionChunks;
        long frames = sessionFrames;
        int dropped = sessionDropped;
        LiveTalk s = live;
        live = null;
        LocalSpeaker spk = localSpeaker;
        localSpeaker = null;
        /* 把本场标定出的往返延迟留给下一次会话（同一台车是常数）。
           没有它，每次按下后的头 1.2 秒 AEC 都是关的 —— 那正好是第一圈回声
           回来的时候，听起来就是「按一下总能听到一点点」。 */
        StreamDsp d = dsp;
        if (d != null && d.delaySamples() > 0) {
            StreamDsp.PRIOR_DELAY = d.delaySamples();
            sp.edit().putInt("aec_delay", d.delaySamples()).apply();
        }
        dsp = null;
        dumpRec();
        EchoCancel a = aec;
        aec = null;
        Log.w(TAG, "语音会话结束 片=" + chunks + " 帧=" + frames
                + " 峰值=" + dbfs(peakMax) + " 时长=" + dur + "ms"
                + (a == null ? "" : " 回声延迟=" + a.delayMs() + "ms 末片ERLE="
                + String.format("%.1f", a.erleDb()) + "dB"));

        String error = null;
        try {
            if (s != null) s.stop();
        } catch (Exception e) {
            error = msg(e);
        }
        try {
            if (spk != null) spk.stop();
        } catch (Exception e) {
            Log.w(TAG, "车内扬声器收尾失败: " + msg(e));
        }

        state = "RESTORING";
        state = "IDLE";
        triggerCount++;
        lastMode = "ptt";
        lastLabel = "语音喊话";
        lastMs = dur;

        JSONObject o = error == null ? ok() : errObj(error);
        o.put("duration_s", Math.round(frames * 1000.0 / RATE) / 1000.0);
        o.put("chunks", chunks);
        o.put("final_state", state);
        o.put("native_played", error == null);
        o.put("trace", stateTrace());
        if (dropped > 0) o.put("warning", "通道追不上，丢弃 " + dropped + " 片");
        if (dropped > 0) o.put("dropped", dropped);
        return o;
    }

    /** 把最近一次会话的两条 PCM 写到外部 files 目录，供 adb pull 后离线分析。
        覆盖式只留最后一次；一次会话约 2×(秒数×16000)B，开销可忽略。
        adb: pull /sdcard/Android/data/com.car.talk/files/rec_in.pcm (与 rec_out.pcm) */
    private void dumpRec() {
        final java.io.ByteArrayOutputStream ri = recIn, ro = recOut;
        recIn = null;
        recOut = null;
        if (ri == null || ro == null || ri.size() == 0) return;
        java.io.File dir = app.getExternalFilesDir(null);
        if (dir == null) return;
        try {
            java.io.File fi = new java.io.File(dir, "rec_in.pcm");
            java.io.File fo = new java.io.File(dir, "rec_out.pcm");
            java.io.FileOutputStream oi = new java.io.FileOutputStream(fi);
            ri.writeTo(oi);
            oi.close();
            java.io.FileOutputStream oo = new java.io.FileOutputStream(fo);
            ro.writeTo(oo);
            oo.close();
            Log.w(TAG, "会话PCM落盘 " + ri.size() + "B / " + ro.size() + "B → " + dir);
        } catch (Exception e) {
            Log.w(TAG, "会话PCM落盘失败: " + msg(e));
        }
    }

    // ================================================================
    // 设置 / 导入
    // ================================================================

    private static boolean vsHasGearChange(JSONObject body) {
        for (String g : GearStateMachine.GEARS) {
            if (body.has(VehicleSoundMonitor.gearIdKey(g))) return true;
        }
        return false;
    }

    private JSONObject doSettings(JSONObject body) throws Exception {
        SharedPreferences.Editor e = sp.edit();
        /* ICCOA 不再随开关自动翻转，见下方 vrkey 分支说明 */
        if (body.has("ball")) {
            boolean b = body.optBoolean("ball");
            e.putBoolean("ball", b);
            applyBall(b);          // 真正去加/移除系统悬浮窗
        }
        if (body.has("autostart")) e.putBoolean("autostart", body.optBoolean("autostart"));
        if (body.has("vrkey")) {
            boolean on = body.optBoolean("vrkey");
            e.putBoolean(VrKeyReceiver.PREF_KEY, on);
            if (!on) VrKeyReceiver.stopCurrent();  // 关掉时顺手收尾
            /* 2026-12-08：开启方向盘键即 bind Binder 监视（不碰 ADB、不弹授权），
               状态立刻显示「直连在线」；只有 Binder 不可用才回退老的 ADB 流。 */
            if (on) HardKeyBinderMonitor.start(app); else HardKeyBinderMonitor.stop();
            /* ICCOA 不随开关自动翻转：那条修复路也走 adb，别再额外弹框。 */
        }
        if (body.has("theme")) e.putString("theme", body.optString("theme"));
        if (body.has("nr")) { e.putBoolean("nr", body.optBoolean("nr")); StreamDsp.NR_ON = body.optBoolean("nr"); }
        if (body.has("vb")) { e.putBoolean("vb", body.optBoolean("vb")); StreamDsp.VB_ON = body.optBoolean("vb"); }
        boolean vsChanged = false;
        boolean vsNow = sp.getBoolean(VehicleSoundMonitor.K_ENABLED, false);
        if (body.has(VehicleSoundMonitor.K_ENABLED)) {
            vsNow = body.optBoolean(VehicleSoundMonitor.K_ENABLED);
            e.putBoolean(VehicleSoundMonitor.K_ENABLED, vsNow);
            vsChanged = true;
        }
        if (body.has(VehicleSoundMonitor.K_START_ID)) {
            String id = body.optString(VehicleSoundMonitor.K_START_ID, "");
            e.putString(VehicleSoundMonitor.K_START_ID, lib.byId(id) == null ? "" : id);
        }
        if (body.has(VehicleSoundMonitor.K_STOP_ID)) {
            String id = body.optString(VehicleSoundMonitor.K_STOP_ID, "");
            e.putString(VehicleSoundMonitor.K_STOP_ID, lib.byId(id) == null ? "" : id);
        }
        for (String g : GearStateMachine.GEARS) {
            String idKey = VehicleSoundMonitor.gearIdKey(g);
            String onKey = VehicleSoundMonitor.gearOnKey(g);
            if (body.has(idKey)) {
                String id = body.optString(idKey, "");
                e.putString(idKey, lib.byId(id) == null ? "" : id);
            }
            if (body.has(onKey)) e.putBoolean(onKey, body.optBoolean(onKey));
            String loopKey = VehicleSoundMonitor.gearLoopKey(g);
            if (body.has(loopKey)) e.putBoolean(loopKey, body.optBoolean(loopKey));
        }
        e.apply();
        if (vsChanged) VehicleSoundService.sync(app, vsNow);
        if (body.has(VehicleSoundMonitor.K_START_ID) || body.has(VehicleSoundMonitor.K_STOP_ID) || vsHasGearChange(body)) {
            synchronized (vsPreloaded) { vsPreloaded.clear(); }
            preloadVehicleSounds();
        }

        if (body.has("mode")) {
            String next = body.optString("mode");
            if (!QNX.equals(next) && !SAND.equals(next)) return errObj("未知通道模式：" + next);
            if (QNX.equals(next)) {
                // 切真机前先验一次通道，避免界面显示「真机」却播不出去
                QnxClient probe = new QnxClient();
                try {
                    probe.connect();
                    probe.drainInput();
                } catch (Exception ex) {
                    return errObj("车外通道连不上：" + msg(ex));
                } finally {
                    probe.close();
                }
            }
            mode = next;
            sp.edit().putString("mode", mode).apply();
        }
        JSONObject o = ok();
        o.put("iccoa", Iccoa.isEnabled(app));   // 只读回报，绝不在这里改包状态
        return o;
    }

    /**
     * 页面 file input 导入（备用入口，车机上 SAF 未必打得开）。
     * 统一走音效库：加一条记录，然后返回它的 id 让页面绑到当前槽位。
     */
    private String importWav(String b64, String name) {
        try {
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            SoundLib.Sound s = lib.add(name, raw);
            JSONObject o = ok();
            o.put("id", s.id);
            o.put("name", s.name);
            o.put("duration_s", Math.round(s.dur * 100) / 100.0);
            o.put("sample_rate", RATE);
            o.put("bits", 16);
            o.put("size", s.pcm.length);
            return o.toString();
        } catch (Exception e) {
            return err("导入失败：" + msg(e));
        }
    }

    // ================================================================
    // 音频工具
    // ================================================================

    /**
     * 把 PCM 压成 bars 点归一化包络（0~1），供页面画「真实波形」。
     *
     * 用每段的**峰值**而不是 RMS：波形图看的是轮廓，RMS 会把削顶的段压平，
     * 看上去像断音；峰值能如实反映「这段到底有没有声」。整段再统一归一化到
     * 最大值为 1，所以页面不需要知道原始电平。
     */
    private static org.json.JSONArray envelope(byte[] pcm, int bars) throws Exception {
        org.json.JSONArray a = new org.json.JSONArray();
        int n = pcm == null ? 0 : pcm.length / 2;
        if (n <= 0) return a;
        int per = Math.max(1, n / bars);
        int[] peak = new int[bars];
        int max = 1;
        for (int b = 0; b < bars; b++) {
            int from = b * per;
            int to = Math.min(n, from + per);
            int pk = 0;
            for (int i = from; i < to; i++) {
                int v = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
                if (v < 0) v = -v;
                if (v > pk) pk = v;
            }
            peak[b] = pk;
            if (pk > max) max = pk;
        }
        for (int b = 0; b < bars; b++) {
            a.put(Math.round(peak[b] * 100.0 / max) / 100.0);
        }
        return a;
    }

    /** 当前选中的音效（页面每次点选都上报，悬浮球点击时用它） */
    private volatile String selectedId = null;

    /** 先归一化到基准电平，再套用户音量——顺序反了会让归一化把音量设置抵消掉 */
    private static byte[] normalize(byte[] pcm, double peakTarget, double gain) {
        int peak = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            if (v < 0) v = -v;
            if (v > peak) peak = v;
        }
        double k = peak < 64 ? gain : (peakTarget * 32767.0 / peak) * gain;
        byte[] out = new byte[pcm.length];
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int s = (int) Math.round(v * k);
            if (s > 32767) s = 32767;
            else if (s < -32768) s = -32768;
            out[i] = (byte) (s & 0xFF);
            out[i + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }

    static byte[] stereoToMono(byte[] pcm) {
        int n = pcm.length / 4;
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            int l = (short) ((pcm[i * 4] & 0xFF) | (pcm[i * 4 + 1] << 8));
            int r = (short) ((pcm[i * 4 + 2] & 0xFF) | (pcm[i * 4 + 3] << 8));
            short m = (short) ((l + r) / 2);
            out[i * 2] = (byte) (m & 0xFF);
            out[i * 2 + 1] = (byte) ((m >> 8) & 0xFF);
        }
        return out;
    }

    /** PCM16 单声道采样绝对值峰值，用来判断车外音量够不够 */
    private static int peakOf(byte[] pcm) {
        int pk = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (pcm[i] & 0xFF) | (pcm[i + 1] << 8);
            if (v >= 0x8000) v -= 0x10000;
            if (v < 0) v = -v;
            if (v > pk) pk = v;
        }
        return pk;
    }

    static String dbfs(int peak) {
        if (peak <= 0) return "-inf";
        return String.format(java.util.Locale.US, "%.1fdB", 20 * Math.log10(peak / 32768.0));
    }

    /** 线性插值重采样（导入的 WAV 可能是 44.1k/48k；悬浮球喊话也要 16k→8k）。
     *  2026-11-29：降采样前先做抗混叠低通。原来 48k→16k→8k 两级都是纯
     *  线性插值，4k~8k（16k→8k 时）、8k~24k（48k→16k 时）会整段折叠进
     *  通带，变成一层「沙沙」的糊 —— 实车反馈「不清晰、像吞了频段」的
     *  另一半原因。低通只在 from>to 时加，升采样不受影响。 */
    static byte[] resample(byte[] pcm, int from, int to) {
        if (from == to) return pcm;
        int inN = pcm.length / 2;
        int outN = (int) ((long) inN * to / from);
        if (outN < 1) return new byte[0];
        double[] src = new double[inN];
        for (int i = 0; i < inN; i++)
            src[i] = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
        if (from > to) {
            double fc = to * 0.45;                 // 留 10% 过渡带给插值自身
            double w = 2 * Math.PI * fc / from;
            double cs = Math.cos(w), al = Math.sin(w) / (2 * 0.707), a0 = 1 + al;
            double b0 = ((1 - cs) / 2) / a0, b1 = (1 - cs) / a0, b2 = ((1 - cs) / 2) / a0;
            double a1 = (-2 * cs) / a0, a2 = (1 - al) / a0;
            /* 两级级联 = 24dB/oct。单级对 6kHz 只压 -18dB、48k→16k 的
               12kHz 只压 -12dB，折叠进通带还是能听见；两级分别到 -36dB /
               -24dB，且离线验证 1kHz 通带 -0.0dB（不会把声音变闷）。 */
            double z1 = 0, z2 = 0, z1b = 0, z2b = 0;
            for (int i = 0; i < inN; i++) {
                double y = b0 * src[i] + z1;
                z1 = b1 * src[i] - a1 * y + z2;
                z2 = b2 * src[i] - a2 * y;
                double y2 = b0 * y + z1b;
                z1b = b1 * y - a1 * y2 + z2b;
                z2b = b2 * y - a2 * y2;
                src[i] = y2;
            }
        }
        byte[] out = new byte[outN * 2];
        double ratio = (double) from / to;
        for (int i = 0; i < outN; i++) {
            double x = i * ratio;
            int i0 = (int) x;
            int i1 = Math.min(inN - 1, i0 + 1);
            double t = x - i0;
            short v = (short) Math.round(src[i0] * (1 - t) + src[i1] * t);
            out[i * 2] = (byte) (v & 0xFF);
            out[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return out;
    }

    /** 读 WAV 的 fmt/data：返回 {rate, bits, channels, dataOffset, dataLen} */
    public static int[] parseWav(byte[] w) {
        int rate = 16000, bits = 16, ch = 1, off = -1, len = 0;
        int p = 12;
        while (p + 8 <= w.length) {
            String id = "" + (char) w[p] + (char) w[p + 1] + (char) w[p + 2] + (char) w[p + 3];
            int size = (w[p + 4] & 0xFF) | ((w[p + 5] & 0xFF) << 8)
                     | ((w[p + 6] & 0xFF) << 16) | ((w[p + 7] & 0xFF) << 24);
            if ("fmt ".equals(id) && p + 24 <= w.length) {
                ch = (w[p + 10] & 0xFF) | ((w[p + 11] & 0xFF) << 8);
                rate = (w[p + 12] & 0xFF) | ((w[p + 13] & 0xFF) << 8)
                     | ((w[p + 14] & 0xFF) << 16) | ((w[p + 15] & 0xFF) << 24);
                bits = (w[p + 22] & 0xFF) | ((w[p + 23] & 0xFF) << 8);
            } else if ("data".equals(id)) {
                off = p + 8;
                len = Math.min(size, w.length - off);
                break;
            }
            if (size < 0) break;
            p += 8 + size + (size & 1);
        }
        if (off < 0) { off = 44; len = Math.max(0, w.length - 44); }
        return new int[]{rate, bits, ch, off, len};
    }

    // ================================================================
    // 状态机轨迹（页面的时序图按这个走）
    // ================================================================

    private static JSONArray stateTrace() throws Exception {
        String[] pairs = {
                "MUTE_PREP --> TALK_MUTED",
                "TALK_MUTED --> MUTE_APPLY",
                "MUTE_APPLY --> PLAYING",
                "PLAYING --> RESTORING",
                "RESTORING --> IDLE",
        };
        JSONArray a = new JSONArray();
        for (int i = 0; i < pairs.length; i++) {
            JSONObject e = new JSONObject();
            e.put("tag", "State");
            e.put("msg", pairs[i]);
            a.put(e);
        }
        return a;
    }

    // ================================================================
    // 桥接基础设施
    // ================================================================

    private interface Task { JSONObject run() throws Exception; }

    private String async(final Task t, int jsId) {
        final int id = jsId > 0 ? jsId : ++callSeq;
        new Thread(new Runnable() {
            @Override public void run() {
                JSONObject r;
                try { r = t.run(); }
                catch (Exception e) { r = errObj(msg(e)); }
                deliver(id, r);
            }
        }, "cartalk-api").start();
        return "{\"sync\":false,\"id\":" + id + "}";
    }
    private void deliver(int id, JSONObject data) {
        if (id < 0 || ui == null) return;
        ui.evalJs("window.__carTalkResolve(" + id + "," + JSONObject.quote(data.toString()) + ")");
    }

    private static String sync(JSONObject data) {
        try {
            JSONObject o = new JSONObject();
            o.put("sync", true);
            o.put("data", data);
            return o.toString();
        } catch (Exception e) {
            return "{\"sync\":true,\"data\":{\"ok\":false}}";
        }
    }

    static JSONObject ok() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    static JSONObject errObj(String m) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", m == null ? "" : m);
            return o;
        } catch (Exception e) { return new JSONObject(); }
    }

    private static String err(String m) { return errObj(m).toString(); }

    private static String msg(Exception e) {
        String s = e.getMessage();
        return e.getClass().getSimpleName() + (s == null ? "" : ": " + s);
    }

    /** "slot3" → 3；解析不了给 -1 */
    private static int parseSlot(String content) {
        try { return Integer.parseInt(content.substring(4)); }
        catch (Exception e) { return -1; }
    }

    private static String decodeName(JSONObject headers) {
        if (headers == null) return "";
        String raw = headers.optString("X-Filename", "");
        try { return java.net.URLDecoder.decode(raw, "UTF-8"); }
        catch (Exception e) { return raw; }
    }

    private void loadSettings() {
        enabled = sp.getBoolean("enabled", true);
        /* 2026-11-29 一次性迁移：本版本之前 /api/volume 对实时/悬浮球链路完全
           无效（只写 sp，播放链没读），而 AGC 上限又从 10 降到 3，默认音量
           明显偏小。旧 sp 里停在默认 5 的值不是用户调出来的真实偏好，
           抬到新默认 7；用户自己拖到其它档位的值则原样保留。 */
        int saved = sp.getInt("level", WavUtil.VOLUME_DEFAULT);
        if (saved == 5 && !sp.getBoolean("vol_v2_migrated", false)) {
            saved = WavUtil.VOLUME_DEFAULT;
            sp.edit().putInt("level", saved).apply();
        }
        sp.edit().putBoolean("vol_v2_migrated", true).apply();
        WavUtil.volumeLevel = saved;
        /* 首次进入/老版本升级：方向盘语音键默认关闭，必须由用户手动开启。
           开启时才初始化松手监视（那会弹一次 USB 调试授权，用户明确要求）。 */
        if (!sp.getBoolean("vrkey_default_off_v2", false)) {
            sp.edit().putBoolean(VrKeyReceiver.PREF_KEY, false)
                    .putBoolean("vrkey_default_off_v2", true).apply();
            HardKeyBinderMonitor.stop();
        }
        mode = sp.getString("mode", QNX);
        Log.w(TAG, "设置恢复 车外音量档位=" + WavUtil.volumeLevel
                + " 线性增益=" + String.format("%.2f", WavUtil.outputGain())
                + " 软限幅上限=0.98FS");
    }

    private static final class Feed {
        final byte[] pcm;
        final int id;
        Feed(byte[] p, int i) { pcm = p; id = i; }
    }

    private static void joinQuiet(Thread t, long ms) {
        if (t == null) return;
        try { t.join(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /**
     * adb 自检专用：不经过页面，直接播放一段预设音并把结果打进 logcat。
     * am start -n com.car.talk/.BoardActivity --es test play:alert_01
     */
    void rawPlay(final String content) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject r = doPlay(content);
                    Log.w(TAG, "RAWPLAY 结果=" + r.toString());
                } catch (Exception e) {
                    Log.w(TAG, "RAWPLAY 异常=" + msg(e));
                }
            }
        }, "cartalk-rawplay").start();
    }

    /**
     * adb 自检专用：**真实声学环路**测试，不需要人说话。
     *
     * 用麦克风当输入源跑完整的实时链路：第 0 片里注入一段 400ms 500Hz 单音，
     * 这段声音会被送到车外喇叭，然后被车内麦克风拾回来，再被送出去 —— 就是用户按着
     * 不放时那条自激环路的完整复现。之后每一片都是纯麦克风，逐片记录 RMS 就能量出
     * 「回声每绕一圈衰减多少 dB」，这是判断 AEC/AGC 方案能不能成立的唯一硬指标。
     *
     * am start -n com.car.talk/.BoardActivity --es test loop
     */
    void rawLoop() { rawLoop(false); }

    /**
     * @param everyPiece true = 每片都注入激发音，麦克风电平始终高于门阈值，
     *                   门一直开着 —— 这样才能量出「用户连续说话时」的环路增益。
     *                   片 0 注入那次测的是门关闭后的收敛速度，两个场景都要看。
     */
    void rawLoop(final boolean everyPiece) {
        new Thread(new Runnable() {
            @Override public void run() {
                android.media.AudioRecord rec = null;
                try {
                    Log.w(TAG, "RAWLOOP start=" + call("{\"id\":1,\"path\":\"/api/talk/start\",\"body\":{}}"));
                    final int rate = 16000;
                    final int frames = rate * 960 / 1000;      // 与页面一致：960ms 一片
                    int minBuf = android.media.AudioRecord.getMinBufferSize(rate,
                            android.media.AudioFormat.CHANNEL_IN_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT);
                    rec = new android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC,
                            rate, android.media.AudioFormat.CHANNEL_IN_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT,
                            Math.max(minBuf * 2, frames * 2));
                    rec.startRecording();
                    Log.w(TAG, "RAWLOOP 麦克风已开 minBuf=" + minBuf);

                    byte[] pcm = new byte[frames * 2];
                    java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream(frames * 2 * 14);
                    for (int k = 0; k < 14; k++) {
                        long t0 = System.currentTimeMillis();
                        int off = 0;
                        while (off < pcm.length) {
                            int n = rec.read(pcm, off, pcm.length - off);
                            if (n <= 0) break;
                            off += n;
                        }
                        double rms = 0;
                        for (int i = 0; i + 1 < pcm.length; i += 2) {
                            short v = (short) ((pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8));
                            rms += (double) v * v;
                        }
                        rms = Math.sqrt(rms / (pcm.length / 2));
                        Log.w(TAG, "RAWLOOP 片" + k + " 麦克风RMS=" + dbfs((int) rms)
                                + "(" + Math.round(rms) + ")");
                        all.write(pcm, 0, pcm.length);

                        byte[] send = pcm.clone();
                        if (k == 0 || everyPiece) {
                            // 激发音：400ms 多频点（300/400/500/700/1000Hz），幅度各 2000。
                            // 多频点是为了看清「哪个频段还在自激」，单一 500Hz 会漏掉别的振型。
                            int st = rate / 10, len = rate * 400 / 1000;
                            double[] fs = {300, 400, 500, 700, 1000};
                            for (int i = 0; i < len && st + i < frames; i++) {
                                double acc = 0;
                                for (double f : fs) acc += 2000 * Math.sin(2 * Math.PI * f * i / rate);
                                short v = (short) Math.max(-32000, Math.min(32000, acc));
                                send[(st + i) * 2] = (byte) (v & 0xFF);
                                send[(st + i) * 2 + 1] = (byte) ((v >> 8) & 0xFF);
                            }
                            Log.w(TAG, "RAWLOOP 片" + k + " 已注入多频点激发音");
                        }
                        String b64 = android.util.Base64.encodeToString(send, android.util.Base64.DEFAULT);
                        call("{\"id\":" + (10 + k) + ",\"path\":\"/api/talk/chunk\",\"body\":{\"pcm_base64\":\""
                                + b64 + "\"}}");
                        long dt = 960 - (System.currentTimeMillis() - t0);
                        if (dt > 0) Thread.sleep(dt);
                    }
                    Thread.sleep(800);
                    Log.w(TAG, "RAWLOOP stop=" + call("{\"id\":99,\"path\":\"/api/talk/stop\",\"body\":{}}"));
                    try {
                        java.io.File f = new java.io.File(
                                android.os.Environment.getExternalStorageDirectory()
                                        + "/Android/data/com.car.talk/files/loopmic.raw");
                        java.io.FileOutputStream os = new java.io.FileOutputStream(f);
                        os.write(all.toByteArray());
                        os.close();
                        Log.w(TAG, "RAWLOOP 麦克风已落盘 " + f.length() + "B " + f.getAbsolutePath());
                    } catch (Exception e) {
                        Log.w(TAG, "RAWLOOP 落盘失败=" + e);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "RAWLOOP 异常=" + msg(e));
                } finally {
                    if (rec != null) {
                        try { rec.stop(); } catch (Exception ignore) { }
                        try { rec.release(); } catch (Exception ignore) { }
                    }
                }
            }
        }, "cartalk-rawloop").start();
    }

    /** adb 自检专用：模拟一次长按喊话（start → 15 片 HTTP chunk → stop）。
     * 用 440Hz 正弦当"话音"，验证实时链路与首片延迟，绕开 WebView 坐标点击。
     * am start -n com.car.talk/.BoardActivity --es test live
     */
    void rawLive() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Log.w(TAG, "RAWLIVE start=" + call("{\"id\":1,\"path\":\"/api/talk/start\",\"body\":{}}"));
                    // 按页面的真实格式造分片：16 kHz、960ms = 15360 帧 = 30720B。
                    // 原生随后会重采样到 8 kHz 推给车外，所以这里必须是 16k 数据。
                    final int framesPerChunk = 15360;
                    byte[] pcm = new byte[framesPerChunk * 2];
                    for (int k = 0; k < 12; k++) {
                        for (int i = 0; i < pcm.length; i += 2) {
                            short v = (short) (8000 * Math.sin(2 * Math.PI * 440
                                    * (k * framesPerChunk + i / 2) / 16000));
                            pcm[i] = (byte) (v & 0xFF);
                            pcm[i + 1] = (byte) ((v >> 8) & 0xFF);
                        }
                        String b64 = android.util.Base64.encodeToString(pcm, android.util.Base64.DEFAULT);
                        String r = call("{\"id\":" + (10 + k)
                                + ",\"path\":\"/api/talk/chunk\",\"body\":{\"pcm_base64\":\""
                                + b64 + "\"}}");
                        if (r != null && r.contains("sync")) { /* 异步 chunk，结果走回调 */ }
                        Thread.sleep(960);
                    }
                    Thread.sleep(600);
                    Log.w(TAG, "RAWLIVE stop=" + call("{\"id\":99,\"path\":\"/api/talk/stop\",\"body\":{}}"));
                    Log.w(TAG, "RAWLIVE 统计=" + (live == null ? "no live" : live.stats()));
                } catch (Exception e) {
                    Log.w(TAG, "RAWLIVE 异常=" + msg(e));
                }
            }
        }, "cartalk-rawlive").start();
    }

    /** 页面销毁/Activity 结束：停流、断连，别把车外通道占着 */
    void shutdown() {
        accepting = false;
        sessionOpen = false;
        dsp = null;
        try { feedQ.offer(new Feed(null, -1)); } catch (Exception ignore) {}
        LiveTalk s = live;
        live = null;
        if (s != null) { try { s.stop(); } catch (Exception ignore) {} }
        vsQnxClose();
    }
}
