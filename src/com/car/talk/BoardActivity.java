package com.car.talk;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * WebView 宿主：承载「界面做得很好」的那套 HTML（assets/ui/index.html）。
 *
 * 与原工程的差别只在通道与权限前提：
 *   原工程 = Android root + 直接写 /usr/nfs_share（这台车机没有 root，也不可见该路径）
 *   本工程 = Java Socket → QNX root telnet → hex 上传 → wave（已实车验证）
 *
 * 为什么不用 file:// 直接加载（这一步很关键）：
 *   页面用 getUserMedia 录麦克风。Chromium 只允许「可信来源」采集音频，
 *   file:// 在 WebView 里既不是可信来源、localStorage 也常被当成 opaque origin，
 *   表现就是「按住说话一直提示麦克风不可用」或「悬浮球位置记不住」。
 *   所以走官方 WebViewAssetLoader 的做法：拦截一个虚拟 https 域名，
 *   把 assets 当静态站点提供——origin 是 https，采集和存储都按正常站点处理。
 */
public class BoardActivity extends Activity {
    private static final String TAG = "BoardActivity";
    /** 虚拟域名：不会真发网络请求，全部由 shouldInterceptRequest 就地回包 */
    private static final String BASE = "https://appassets.androidplatform.net/assets/";
    private static final String PAGE = BASE + "ui/index.html";

    private static final int REQ_MIC = 1001;
    private static final int REQ_FILE = 2001;

    private WebView web;
    private TalkHost host;
    /** 页面是否在前台：后台用方向盘键喊话时，松手要弹文字提示；前台只点亮按钮 */
    private static volatile boolean foreground;
    public static boolean isForeground() { return foreground; }
    /** 页面尚未加载完时先记下原生 PTT 状态，页面 handshake 时补发，避免方向键白按 */
    private volatile boolean pttPending;
    private volatile String pttSource = "";
    /** 页面 file input 的系统选择器回调，选完必须回吐，否则下次点击无响应 */
    private android.webkit.ValueCallback<android.net.Uri[]> fileCb;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // 不隐藏状态栏/dock：车机左侧 dock(144px) 与顶部状态栏是系统 UI，
        // 沉浸式全屏会把它们盖掉，用户看不到车机状态。保持普通窗口让系统正常布局。
        // 状态栏在车机上是浅色底白图标，与暗色界面冲突；这里改成深色底 + 浅色图标。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP)
            getWindow().setStatusBarColor(0xFF070E11);

        ensureMicPermission();

        web = new WebView(this);
        web.setBackgroundColor(0xFF070E11);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);   // 车外测试音不需要先点一下才能响
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setAllowFileAccess(false);                    // 页面不再从 file:// 读，收紧一点
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);      // 改完 html 重装即生效，不吃旧缓存
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP)
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        WebView.setWebContentsDebuggingEnabled(true);   // 上车排障用 chrome://inspect

        host = new TalkHost(this);
        web.addJavascriptInterface(host, TalkHost.NAME);
        /* 车辆音效：开关开着就确保前台服务在跑（进程被回收/重启后也能恢复监视器）。 */
        if (host.vsEnabled()) VehicleSoundService.sync(this, true);

        /* 绝不在这里启动 ADB 监视器：本 ROM 每条新 adb 连接都会弹一次
           「允许USB调试」，进主界面就弹是严重 bug。监视器改为真正按下
           方向盘/悬浮球 PTT 时才在 BallTalk.begin 里懒启动。 */

        // 后台预热两条 QNX telnet 连接：一次握手要 2.7 秒，不能算在用户按下之后
        LiveTalk.warmup();

        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(final PermissionRequest r) {
                // 只授予音频采集（页面用 getUserMedia + ScriptProcessor 录车外喊话）
                boolean audio = false;
                for (String res : r.getResources())
                    if ("android.webkit.resource.AUDIO_CAPTURE".equals(res)) audio = true;
                if (audio) {
                    Log.w(TAG, "授予网页音频采集权限");
                    r.grant(new String[]{"android.webkit.resource.AUDIO_CAPTURE"});
                } else {
                    r.deny();
                }
            }

            @Override public boolean onShowFileChooser(WebView v,
                    android.webkit.ValueCallback<android.net.Uri[]> cb,
                    FileChooserParams params) {
                return pickAudioFile(cb);
            }

            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                Log.w(TAG, "JS " + m.message() + " @" + m.sourceId() + ":" + m.lineNumber());
                return true;
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                return serve(req.getUrl().toString());
            }

            @SuppressWarnings("deprecation")
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, String url) {
                return serve(url);
            }
        });

        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        /* 换 APK 后必须从 assets 重新取页面。Cache-Control:no-store 在部分车机 WebView
           上仍会用旧 disk cache（实测换包后界面毫无变化，排查极费时间），
           给 URL 带一个随进程启动变化的版本号，让缓存 key 必然不同。
           serve() 里已剥掉 query，不影响资源定位。 */
        /* 每次冷启动清 WebView HTTP 缓存：换 APK 后不能显示旧页面。
           只清 WebView 缓存，绝不动 SharedPreferences / 音效库数据。 */
        web.clearCache(true);
        web.loadUrl(PAGE + "?v=" + android.os.Process.myPid());

        // adb 自检入口：am start -n com.car.talk/.BoardActivity --es test play
        // 绕开 WebView 缩放导致的坐标点击错位，直接调原生播放，用于车上排障。
        String test = getIntent() == null ? null : getIntent().getStringExtra("test");

        /* 车辆音效自检：--es test vs:on / vs:off / vs:start:<id> / vs:stop:<id> / vs:state
           vs:sim:start / vs:sim:stop 直接调播放路径（不依赖实车信号）。 */
        if (test != null && test.startsWith("vs:")) {
            try {
                if ("vs:on".equals(test) || "vs:off".equals(test)) {
                    org.json.JSONObject b = new org.json.JSONObject();
                    b.put(VehicleSoundMonitor.K_ENABLED, test.endsWith(":on"));
                    org.json.JSONObject req = new org.json.JSONObject();
                    req.put("id", 91); req.put("path", "/api/settings"); req.put("body", b);
                    Log.w(TAG, "VS test " + host.call(req.toString()));
                } else if (test.startsWith("vs:start:")) {
                    org.json.JSONObject b = new org.json.JSONObject();
                    b.put(VehicleSoundMonitor.K_START_ID, test.substring("vs:start:".length()));
                    org.json.JSONObject req = new org.json.JSONObject();
                    req.put("id", 92); req.put("path", "/api/settings"); req.put("body", b);
                    Log.w(TAG, "VS test " + host.call(req.toString()));
                } else if (test.startsWith("vs:stop:")) {
                    org.json.JSONObject b = new org.json.JSONObject();
                    b.put(VehicleSoundMonitor.K_STOP_ID, test.substring("vs:stop:".length()));
                    org.json.JSONObject req = new org.json.JSONObject();
                    req.put("id", 93); req.put("path", "/api/settings"); req.put("body", b);
                    Log.w(TAG, "VS test " + host.call(req.toString()));
                } else if ("vs:state".equals(test)) {
                    Log.w(TAG, "VS test " + host.call("{\"id\":94,\"path\":\"/api/state\",\"body\":{}}"));
                } else if ("vs:sim:start".equals(test) || "vs:sim:stop".equals(test)) {
                    String kind = test.endsWith("start") ? "start" : "stop";
                    new Thread(new Runnable() {
                        @Override public void run() {
                            Log.w(TAG, "VS sim " + kind + " result=" + host.playVehicleSound(kind));
                        }
                    }, "vs-sim").start();
                } else if (test.startsWith("vs:loop:R:")) {
                    /* vs:loop:R:on / vs:loop:R:off */
                    org.json.JSONObject b = new org.json.JSONObject();
                    String v = test.substring("vs:loop:R:".length());
                    b.put(VehicleSoundMonitor.gearLoopKey("R"), "on".equals(v) || "true".equals(v));
                    org.json.JSONObject req = new org.json.JSONObject();
                    req.put("id", 96); req.put("path", "/api/settings"); req.put("body", b);
                    Log.w(TAG, "VS test " + host.call(req.toString()));
                } else if ("vs:loop:state".equals(test)) {
                    Log.w(TAG, "VS loop running=" + host.isRLoopRunning());
                } else if (test.startsWith("vs:sim:gear:")) {
                    final String gear = test.substring("vs:sim:gear:".length());
                    new Thread(new Runnable() {
                        @Override public void run() {
                            Log.w(TAG, "VS sim gear " + gear + " result=" + host.playVehicleSound(gear));
                        }
                    }, "vs-sim-gear").start();
                } else if (test.startsWith("vs:gear:")) {
                    /* vs:gear:P:<id> 或 vs:gear:P:on / vs:gear:P:off */
                    String[] sp = test.split(":", 4);
                    if (sp.length == 4) {
                        org.json.JSONObject b = new org.json.JSONObject();
                        if ("on".equals(sp[3]) || "off".equals(sp[3])) {
                            b.put(VehicleSoundMonitor.gearOnKey(sp[2]), "on".equals(sp[3]));
                        } else {
                            b.put(VehicleSoundMonitor.gearIdKey(sp[2]), sp[3]);
                        }
                        org.json.JSONObject req = new org.json.JSONObject();
                        req.put("id", 95); req.put("path", "/api/settings"); req.put("body", b);
                        Log.w(TAG, "VS test " + host.call(req.toString()));
                    }
                }
            } catch (Throwable t) { Log.w(TAG, "VS test 异常: " + t); }
        }

        /* 冷启动兜底：下载已完成、但没收到 DOWNLOAD_COMPLETE（部分 ROM 会拦跨应用广播）。
           只在本版本还没自动装过时补一次，避免每次开 App 都弹安装器。 */
        catchupInstall();

        /* 更新链路自检：am start -n com.car.talk/.BoardActivity --es test update:download
           走和界面按钮完全相同的路径（check → enqueue），用于车上排查下载/安装。
           跑完看 CarTalkUpdate 的 CHECK= / DOWNLOAD= 以及 DownloadManager 日志。 */
        if (test != null && "update:download".equals(test)) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        org.json.JSONObject r = UpdateChecker.check(getApplicationContext());
                        Log.w("CarTalkUpdate", "CHECK=" + r);
                        String url = r.optString("url", "");
                        String ver = r.optString("latest", "");
                        /* 诊断用：加唯一后缀，绕开「同版本已在下载」的去重，
                           方便反复验证下载链路本身。 */
                        ver = (ver.isEmpty() ? "probe" : ver) + "-probe"
                                + (System.currentTimeMillis() / 1000);
                        Log.w("CarTalkUpdate", "DOWNLOAD="
                                + UpdateDownloader.enqueue(getApplicationContext(), url, ver));
                    } catch (Throwable t) {
                        Log.w("CarTalkUpdate", "DOWNLOAD_FAIL=" + t);
                    }
                }
            }, "update-download").start();
            finish();
        }

        // 探索下一版 V8 声浪：验证 Car API 能否读到油门开度（只读，不接播放链）
        if (test != null && "pedal".equals(test)) {
            final PedalProbe probe = new PedalProbe(this);
            probe.start();
        }
        // 车速/档位联动自检：启动 VehicleMonitor 并每 1 秒回报一次读数（15 秒）
        if (test != null && "vehicle".equals(test)) {
            final VehicleMonitor vm = new VehicleMonitor(this);
            vm.start();
            web.postDelayed(new Runnable() {
                final int[] n = {0};
                @Override public void run() {
                    Log.w("VehicleMonitor", "自检 #" + n[0] + " 车速="
                            + String.format(java.util.Locale.US, "%.1f", VehicleMonitor.speedKmh())
                            + "km/h 档位=" + VehicleMonitor.gear()
                            + " 可用=" + VehicleMonitor.isAvailable()
                            + " 距今=" + (System.currentTimeMillis() - VehicleMonitor.lastEventMs()) + "ms");
                    if (++n[0] < 15) web.postDelayed(this, 1000);
                    else vm.stop();
                }
            }, 1500);
        }
        // 探索 GwmAdapter 旁路：验证普通 App 能否读到油门开度
        if (test != null && "adapter".equals(test)) {
            new AdapterProbe(this).start();
        }
        // 开机自启验收：完全走 BootReceiver 的那条路（前台服务 + 静默通知）起球，
        // 然后立刻 finish 掉界面，模拟「桌面上只有悬浮球」的最终状态。
        if (test != null && "bootfg".equals(test)) {
            android.content.Intent it = new android.content.Intent(this, FloatBallService.class);
            it.putExtra("boot_fg", true);
            startService(it);
            finish();
        }
        // 悬浮球位置记忆验收：清掉记忆 → 重新起球应回到默认位置。
        if (test != null && "ballreset".equals(test)) {
            getSharedPreferences("cartalk_ball_pos", MODE_PRIVATE).edit().clear().apply();
            stopService(new android.content.Intent(this, FloatBallService.class));
            startService(new android.content.Intent(this, FloatBallService.class));
            finish();
        }
        if (test != null && test.startsWith("play:")) {
            final String content = test.substring(5);
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    host.rawPlay(content);
                }
            }, 800);
        }
        if (test != null && "live".equals(test)) {
            // 6 秒：等后台预热把两条 telnet 连接建好（实测约 2.7 秒），
            // 这样测到的才是「用户按下时」的真实首片延迟，而不是冷启动最坏值
            web.postDelayed(new Runnable() {
                @Override public void run() { host.rawLive(); }
            }, 6000);
        }
        /* 方向盘语音键的实车自检入口：走和界面开关相同的 /api/settings（含 Binder 注册），
           绕开 WebView 缩放导致的点击坐标不可信 */
        /* 现场 JS 自检入口：--es test eval:<js>（仅 adb 本地调试用，免为每次验证改包） */
        if (test != null && test.startsWith("eval:")) {
            final String js = test.substring(5);
            web.postDelayed(new Runnable() {
                @Override public void run() { evalJs(js); }
            }, 2500);
        }
        /* 现场槽位自检：--es test slot:3:01_麻烦  按名称片段把指定音效绑到某格 */
        if (test != null && test.startsWith("slot:")) {
            String[] sp = test.split(":", 3);
            if (sp.length == 3) {
                try {
                    final int idx = Integer.parseInt(sp[1]);
                    final String key = sp[2].replace("'", "");
                    web.postDelayed(new Runnable() {
                        @Override public void run() {
                            evalJs("fetch('/api/state').then(function(r){return r.json();})"
                                    + ".then(function(st){var hit=st.presets.find(function(x)"
                                    + "{return x.label.indexOf('" + key + "')>=0;});"
                                    + "if(hit) post('/api/slot',{index:" + idx + ",id:hit.id})"
                                    + ".then(refresh);});");
                        }
                    }, 2500);
                } catch (Exception ignored) { }
            }
        }
        if (test != null && test.startsWith("vrkey:")) {
            boolean on = test.endsWith(":on");
            Log.w("BoardActivity", "方向盘语音键开关 = " + on);
            host.call("{\"path\":\"/api/settings\",\"body\":{\"vrkey\":" + on + "},\"id\":999}");
            finish();
        }
        /* 检查更新自检：am start ... --es test update:check，抓 App 内真实错误 */
        if (test != null && "update:check".equals(test)) {
            new Thread(new Runnable() {
                @Override public void run() {
                    Log.w("CarTalkUpdate", "CHECK=" + UpdateChecker.check(getApplicationContext()));
                }
            }, "update-check").start();
            finish();
        }
        /* 通道探测自检：am start ... --es test channel:scan
           异地车型（坦克500/300）拿不到车时，让车主跑这一条把结果发回来 */
        if (test != null && "channel:scan".equals(test)) {
            new Thread(new Runnable() {
                @Override public void run() {
                    Log.w("CarTalkChannel", "SCAN=" + ChannelProbe.scan(getApplicationContext(), null));
                }
            }, "channel-scan").start();
            finish();
        }
        /* 一键修复自检：直接走 Iccoa.startFix（系统 API → 本车 adb → 屏幕授权）。
           首次会在车机屏幕弹「允许USB调试」，勾「一律允许」后永久生效。 */
        if (test != null && (test.equals("iccoa:on") || test.equals("iccoa:off"))) {
            boolean enable = test.endsWith(":on");
            Log.w("BoardActivity", "一键修复自检：目标 enabled=" + enable);
            Iccoa.startFix(this, enable);
            finish();
        }
        /* 实车自检：普通 App 到底有没有权限切换 ICCOA 包状态。
           这决定「关掉语音键开关能否自动恢复原车长按」。测完翻转再还原，
           不改变用户当前状态，只看 logcat 里的 API/pm 结果。 */
        if (test != null && "iccoa".equals(test)) {
            final boolean before = Iccoa.isEnabled(this);
            Log.w(TAG, "ICCOA 自检 before=" + before);
            boolean a = Iccoa.setEnabled(this, !before);
            Log.w(TAG, "ICCOA 自检 flip→" + (!before) + " ok=" + a
                    + " now=" + Iccoa.isEnabled(this));
            boolean b = Iccoa.setEnabled(this, before);
            Log.w(TAG, "ICCOA 自检 还原→" + before + " ok=" + b
                    + " now=" + Iccoa.isEnabled(this));
            finish();
        }
        /* 语音增强自检：--es test enh:on / enh:off（同时切 nr+vb），
           方便现场 A/B 跑 loop2 而不必点屏；页面开关走同一份 sp 键。 */
        if (test != null && test.startsWith("enh:")) {
            String mode = test.substring(4);
            boolean nr = "on".equals(mode) || "nr".equals(mode);
            boolean vb = "on".equals(mode) || "vb".equals(mode);
            getSharedPreferences("cartalk", MODE_PRIVATE).edit()
                    .putBoolean("nr", nr).putBoolean("vb", vb).apply();
            Log.w(TAG, "语音增强自检 nr=" + nr + " vb=" + vb);
            finish();
        }
        if (test != null && "loop".equals(test)) {
            // 真实声学环路：麦克风当输入源跑完整链路，片 0 注入激发音，量回声衰减
            web.postDelayed(new Runnable() {
                @Override public void run() { host.rawLoop(); }
            }, 6000);
        }
        if (test != null && "loop2".equals(test)) {
            // 同上，但**每片都注入**激发音：麦克风电平一直高于门阈值，门不会关，
            // 测的是「用户连续说话时」的环路增益（这是真正危险的那个场景）
            web.postDelayed(new Runnable() {
                @Override public void run() { host.rawLoop(true); }
            }, 6000);
        }
        if (test != null && "twin".equals(test)) {
            // 声学回路标定：播扫频 + 录麦克风，两份 PCM 落盘后回电脑算冲激响应。
            // 不依赖页面、不需要人说话，可以自己跑。
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    final int rate = LiveTalk.SAMPLE_RATE;
                    final byte[] chirp = sweep(rate, 3.0, 300.0, 3000.0);
                    final byte[] wav = WavUtil.pcmToWav(chirp, rate);
                    TwinTest.run(getExternalFilesDir(null), chirp, new Runnable() {
                        @Override public void run() {
                            QnxClient q = null;
                            try {
                                q = new QnxClient();
                                q.connect();
                                q.drainInput();
                                q.uploadAndPlayOnce(wav, null);
                            } catch (Exception e) {
                                Log.w(TAG, "TWIN 播放异常=" + e);
                            } finally {
                                if (q != null) q.close();
                            }
                        }
                    }, rate, 9);
                }
            }, 3000);
        }
        /* 通道面板自检：打开「车外通道」弹层并跑一次探测，再截图 */
        if (test != null && "chsheet".equals(test)) {
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    web.evaluateJavascript("openChSheet && openChSheet()", null);
                }
            }, 2500);
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    web.evaluateJavascript("runChannelProbe && runChannelProbe()", null);
                }
            }, 3500);
            web.postDelayed(new Runnable() {
                @Override public void run() { dumpShot(); }
            }, 9000);
        }
        /* BLE 按键探针：`am start --es test bleprobe [--ei secs 45]`
           连上已配对的 LE 设备、订阅 0x1812 的 Report，把服务/特征/报告字节打进
           logcat（tag CarTalkBle），用来确认这台车机的 GATT 多客户端是否可用。
           探针只读，不改任何按键行为。 */
        if (test != null && "bleprobe".equals(test)) {
            final long secs = getIntent().getIntExtra("secs", 45);
            final boolean kick = getIntent().getIntExtra("kick", 0) == 1;
            final boolean bond = getIntent().getIntExtra("bond", 0) == 1;
            final boolean unbond = getIntent().getIntExtra("unbond", 0) == 1;
            final boolean rebond = getIntent().getIntExtra("rebond", 1) == 1;
            String a = getIntent().getStringExtra("addr");
            final String addr = (a == null || a.length() == 0) ? BlePad.DEFAULT_ADDR : a;
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    Log.w(TAG, "BLEPROBE 启动 " + secs + "s kick=" + kick + " bond=" + bond + " addr=" + addr);
                    if (bond) BlePad.get(BoardActivity.this).bondProbe(secs * 1000L, addr, unbond, rebond);
                    else BlePad.get(BoardActivity.this).probe(secs * 1000L, kick);
                }
            }, 2500);
        }
        /* 冷启动也补一次：用户可能不开机自启，而是直接点开 App */
        AdbGuard.ensureAdbOn(this);

        if (test != null && "shot".equals(test)) {
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    Log.w(TAG, "SCALE 报告=" + web.getScale() + " webW=" + web.getWidth()
                            + " webH=" + web.getHeight()
                            + " decorW=" + getWindow().getDecorView().getWidth()
                            + " decorH=" + getWindow().getDecorView().getHeight()
                            + " density=" + getResources().getDisplayMetrics().density
                            + " metrics=" + getResources().getDisplayMetrics().widthPixels
                            + "x" + getResources().getDisplayMetrics().heightPixels);
                    dumpShot();
                }
            }, 4000);
        }
        /* 音效管理弹层的实拍入口：冷启动后自动打开并截图。
           页面开着时 adb 再发 intent 会被系统当作「已经在前台」吞掉，
           所以验证弹层必须走冷启动这一条路。 */
        if (test != null && "manage".equals(test)) {
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    evalJs("renderManage();showSheet('#libSheet');");
                }
            }, 4000);
            web.postDelayed(new Runnable() {
                @Override public void run() { dumpShot(); }
            }, 6500);
        }
        /* 上传服务 + 二维码的实拍入口：打开管理弹层并真正把服务启起来 */
        if (test != null && "upload".equals(test)) {
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    evalJs("post('/api/upload/toggle',{on:true}).then(function(){"
                            + "return refresh();}).then(function(){"
                            + "renderManage();showSheet('#libSheet');});");
                }
            }, 4000);
            web.postDelayed(new Runnable() {
                @Override public void run() { dumpShot(); }
            }, 7500);
        }
        /* 槽位绑定自检：把库里第一条绑到第 1 格，再把状态打进 logcat 并截图 */
        if (test != null && "bind".equals(test)) {
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    evalJs("fetch('/api/state').then(function(r){return r.json();})"
                            + ".then(function(st){var id=st.presets[0].id;"
                            + "return post('/api/slot',{index:0,id:id})"
                            + ".then(function(){return refresh();})"
                            + ".then(function(){console.log('BINDTEST slots='"
                            + "+JSON.stringify(S.slots)+' lib='+JSON.stringify(S.lib"
                            + ".map(function(x){return x.id;})));});});");
                }
            }, 4000);
            web.postDelayed(new Runnable() {
                @Override public void run() { dumpShot(); }
            }, 7000);
        }
        if (test != null && "ballloop".equals(test) && !ballLoopOnce) {
            ballLoopOnce = true;   // Activity 可能重建两次，避免开两条会话互相抢连接
            /* 悬浮球喊话链路的环路测试：走 BallTalk（原生采集→DSP→推车外），
               第 1 片注入多频点激发音，之后每片记采集/输出电平。
               电平持续上升 = 环路增益 > 1（啸叫），必须回头压 DSP。 */
            new Thread(new Runnable() {
                @Override public void run() {
                    BallTalk.TEST_EXCITE_PIECE = 1;
                    BallTalk t = BallTalk.begin(BoardActivity.this, new BallTalk.Listener() {
                        @Override public void onTalkState(boolean talking, String msg) {
                            Log.w(TAG, "BALLLOOP state=" + talking + " " + msg);
                        }
                    });
                    try { Thread.sleep(11000); } catch (InterruptedException ignore) { }
                    if (t != null) t.end();
                }
            }, "ballloop").start();
        }
        if (test != null && "ball".equals(test)) {
            /* 系统悬浮窗盖在别的窗口上，WebView.draw 截不到它。
               这里用与 FloatBallService 完全相同的构造（同尺寸、同配色、
               同 padding、同 vector）画成 PNG，验证图标资源真能渲染出来。 */
            web.postDelayed(new Runnable() {
                @Override public void run() { dumpBallPreview(); }
            }, 2500);
        }
        if (test != null && "wave".equals(test)) {
            // 选中一条预设，让波形图渲染真实包络后截图；用于对比「默认空曲线」
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    web.evaluateJavascript("try{S.sel='preset_p1';paintSel();}catch(e){}", null);
                }
            }, 3000);
            web.postDelayed(new Runnable() {
                @Override public void run() { dumpShot(); }
            }, 4600);
        }
        if (test != null && "livewave".equals(test)) {
            /* 第三态渲染自检：直接往实时波形喂模拟包络。真实路径是采集回调 pushLive，
               但 adb 点不到 WebView 里的按钮，所以这里只验绘制，不验采集。 */
            web.postDelayed(new Runnable() {
                @Override public void run() {
                    web.evaluateJavascript("try{S.recording=true;resetLive();var t=0;"
                            + "var id=setInterval(function(){pushLive(Math.abs(Math.sin(t+=.42))*.85+.05);},40);"
                            + "setTimeout(function(){clearInterval(id);},1500);}catch(e){}", null);
                }
            }, 3000);
            web.postDelayed(new Runnable() {
                @Override public void run() { dumpShot(); }
            }, 4700);
        }
    }

    private static volatile boolean ballLoopOnce = false;


    /** 对数扫频 300→3000Hz，200ms 静音包头包尾，幅度 0.45 避免喇叭过载削波 */
    private static byte[] sweep(int rate, double seconds, double f0, double f1) {
        int pad = rate / 5;
        int n = pad * 2 + (int) Math.round(rate * seconds);
        byte[] pcm = new byte[n * 2];
        double amp = 0.45 * 32767;
        double k = Math.log(f1 / f0);
        int body = n - pad * 2;
        for (int i = 0; i < body; i++) {
            double t = i / (double) rate;
            double ph = 2 * Math.PI * f0 * seconds / k * (Math.exp(t * k / seconds) - 1);
            short v = (short) Math.round(amp * Math.sin(ph));
            int at = pad + i;
            pcm[at * 2] = (byte) (v & 0xFF);
            pcm[at * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return pcm;
    }

    /** 按 1:1 画出悬浮球的两种状态（常态 / 按住喊话），验证图标与配色 */
    private void dumpBallPreview() {
        try {
            int s = 100, gap = 14, pad = 12;
            int w = pad * 2 + s * 2 + gap, h = pad * 2 + s;
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(
                    w, h, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(b);
            c.drawColor(0xFF1A2224);
            int[] fill = {0xFF0C2529, 0xFF3A1014};
            int[] stroke = {0xFF56E2C1, 0xFFE8564F};
            int[] tint = {0xFF7DF2D8, 0xFFFF8A82};
            for (int i = 0; i < 2; i++) {
                int l = pad + i * (s + gap), t = pad;
                android.graphics.drawable.GradientDrawable g =
                        new android.graphics.drawable.GradientDrawable();
                g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                g.setColor(fill[i]);
                g.setStroke(2, stroke[i]);
                g.setBounds(l, t, l + s, t + s);
                g.draw(c);

                android.graphics.drawable.Drawable d =
                        getResources().getDrawable(R.drawable.ic_ball_mic);
                int ip = s * 27 / 100;
                d.setBounds(l + ip, t + ip, l + s - ip, t + s - ip);
                d.setColorFilter(tint[i], android.graphics.PorterDuff.Mode.SRC_IN);
                d.draw(c);
            }
            java.io.File f = new java.io.File(getExternalFilesDir(null), "ball.png");
            java.io.OutputStream os = new java.io.FileOutputStream(f);
            b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, os);
            os.close();
            Log.w(TAG, "BALL 预览=" + f.getAbsolutePath() + " " + w + "x" + h);
        } catch (Exception e) {
            Log.w(TAG, "BALL 预览失败=" + e);
        }
    }

    /** adb 自检：把 WebView 当前画面存成 PNG，pull 出来看真实渲染（uiautomator 坐标在 density 覆盖下不可信） */
    /**
     * 页面已经开着时再发一次 `am start --es test shot`，Intent 会走这里而不是 onCreate。
     * 之前只在 onCreate 处理，导致想截「弹层打开后」的状态必须冷启动，弹层就没了。
     */
    @Override protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && "shot".equals(intent.getStringExtra("test")) && web != null) {
            web.postDelayed(new Runnable() {
                @Override public void run() { dumpShot(); }
            }, 600);
        }
    }

    private void dumpShot() {
        try {
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(
                    web.getWidth(), web.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
            web.draw(new android.graphics.Canvas(b));
            java.io.File f = new java.io.File(getExternalFilesDir(null), "shot.png");
            java.io.OutputStream os = new java.io.FileOutputStream(f);
            b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, os);
            os.close();
            Log.w(TAG, "SHOT 保存=" + f.getAbsolutePath() + " " + b.getWidth() + "x" + b.getHeight());
        } catch (Exception e) {
            Log.w(TAG, "SHOT 失败=" + e);
        }
    }

    /** 把 /assets 下的文件就地回给页面；域名之外的请求一律放行走网络（本工程不会发生） */
    private WebResourceResponse serve(String url) {
        if (url == null || !url.startsWith(BASE)) return null;
        String rel = url.substring(BASE.length());
        int q = rel.indexOf('?');
        if (q >= 0) rel = rel.substring(0, q);
        if (rel.length() == 0) rel = "ui/index.html";

        try {
            InputStream in = getAssets().open(rel);
            /* 这里必须用带 headers 的那个构造函数。之前用 3 参数版本 + 一个 Map，
               Map 压根没传进去，Cache-Control 从来没生效 —— 换 APK 后 WebView 还在用
               旧页面的缓存，界面上看不到任何改动，排查时会误以为「代码没编译进去」。 */
            Map<String, String> h = new HashMap<String, String>();
            h.put("Cache-Control", "no-store, no-cache, must-revalidate");
            h.put("Pragma", "no-cache");
            return new WebResourceResponse(mime(rel), "utf-8", 200, "OK", h, in);
        } catch (Exception e) {
            Log.w(TAG, "资源不存在: " + rel);
            return new WebResourceResponse("text/plain", "utf-8",
                    new ByteArrayInputStream("not found".getBytes()));
        }
    }

    private static String mime(String path) {
        if (path.endsWith(".html") || path.endsWith(".htm")) return "text/html";
        if (path.endsWith(".js")) return "application/javascript";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".json")) return "application/json";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".jpg") || path.endsWith(".jpeg")) return "image/jpeg";
        if (path.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    /** TalkHost 的异步结果回吐给页面：window.__carTalkEvent({...}) */
    void pushEvent(String json) {
        evalJs("window.__carTalkEvent && window.__carTalkEvent(" + json + ")");
    }

    /**
     * 桥接回调：window.__carTalkResolve(id, json)。
     * 必须在 UI 线程执行 evaluateJavascript，否则 WebView 会抛 «Calling thread must be looper»。
     */
    void evalJs(final String js) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (web != null) web.evaluateJavascript(js, null);
            }
        });
    }

    /**
     * 麦克风是运行时权限：manifest 里有 RECORD_AUDIO 还不够，API 23+ 必须运行时申请。
     * WebView 的 onPermissionRequest 只解决「网页能不能用」，系统层没授权照样拿不到音轨。
     */
    private void ensureMicPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        String[] need = {"android.permission.RECORD_AUDIO",
                         "android.permission.READ_EXTERNAL_STORAGE"};
        java.util.List<String> ask = new java.util.ArrayList<String>();
        for (String p : need)
            if (checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                ask.add(p);
        if (ask.isEmpty()) return;
        requestPermissions(ask.toArray(new String[0]), REQ_MIC);
    }

    /** 页面「申请」按钮 → 原生系统权限弹窗（targetSdk 28 必须走这一层） */
    void requestMicPermission() {
        runOnUiThread(new Runnable() {
            @Override public void run() { ensureMicPermission(); }
        });
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(code, perms, grants);
        if (code == REQ_MIC && host != null) {
            boolean granted = grants != null && grants.length > 0
                    && grants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            Log.w(TAG, "麦克风权限结果=" + granted);
            host.onPermissionResult();
        }
    }

    /**
     * 页面「导入 WAV」是 <input type=file>，WebView 默认不处理，点了没反应。
     * 从 WebChromeClient 转给系统文件选择器（SAF），拿到 Uri 回给页面；页面自己读字节流。
     */
    private boolean pickAudioFile(android.webkit.ValueCallback<android.net.Uri[]> cb) {
        if (fileCb != null) fileCb.onReceiveValue(null);
        fileCb = cb;
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_GET_CONTENT);
            i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            i.setType("audio/*");
            i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(android.content.Intent.createChooser(i, "选择 WAV 音频"), REQ_FILE);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "文件选择器打不开: " + t);
            fileCb = null;
            return false;
        }
    }

    /**
     * 下载已完成但安装器没拉起来时的兜底：冷启动 + 每次从后台/设置页回到前台都补一次。
     *
     * 2026-12-08 实车 bug：从 1.2.19 在线更新到 1.2.20，下载完成弹「安装未知应用」
     * 授权页，用户勾选后返回就没有下文了——launch() 在无权限时 return false，
     * 授权完成后没有任何东西重新触发安装，只能靠用户再点一次通知（而通知可能已被清掉）。
     * 这里在 onResume 补拉：用户从授权页返回 App 时权限已授予，自动续上安装器。
     * launch() 自身用 K_DONE 幂等，成功拉起后写 installed_ver，不会重复弹。
     */
    private void catchupInstall() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    /* 残余安装包清理（广播被 ROM 拦时的兜底）：内部会核版本，
                       「下载了但还没装」绝不会删 —— 当前版本 < 下载版本就保留。 */
                    UpdateCleanup.cleanup(getApplicationContext(), false);

                    org.json.JSONObject st = UpdateDownloader.status(getApplicationContext());
                    if (!"completed".equals(st.optString("status"))) return;
                    android.content.SharedPreferences sp = getApplicationContext()
                            .getSharedPreferences(UpdateDownloader.SP, MODE_PRIVATE);
                    String v = sp.getString(UpdateInstallReceiver.K_VER, "");
                    if (v.isEmpty()
                            || v.equals(sp.getString(UpdateInstallReceiver.K_DONE, ""))) return;
                    Log.w("CarTalkUpdate", "发现已完成未安装，补拉安装器 " + v);
                    UpdateInstallReceiver.launch(getApplicationContext());
                } catch (Throwable ignore) { }
            }
        }, "update-catchup").start();
    }

    /**
     * 从系统「悬浮窗授权」页返回时补一次起球。
     * 用户在设置页把开关打开后直接按返回，不需要再回 App 里把悬浮球开关重拨一遍。
     * 同时兜底在线更新：从「安装未知应用」授权页返回时自动续拉安装器。
     */
    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        FloatBallService.setBallVisible(false);
        if (host != null) host.onHostResume();
        catchupInstall();
        /* 每次从后台回到前台静默查一次版本更新：无更新无任何提示，
           有更新由页面把「检查更新」按钮标成「可更新」（2026-12-24） */
        if (web != null) {
            try {
                web.evaluateJavascript("window.onAppResume && window.onAppResume()", null);
            } catch (Throwable ignored) { }
        }
    }

    @Override protected void onPause() {
        foreground = false;
        FloatBallService.setBallVisible(true);
        super.onPause();
    }

    /**
     * 方向盘语音键在原生层起喊/收尾时，同步点亮（或熄灭）页面左侧圆形按键。
     * 走 evaluateJavascript 而不是页面轮询：500ms 起喊、松手即停都要即时反馈。
     */
    void notifyPtt(final boolean active, final String source) {
        pttPending = active;
        pttSource = source == null ? "" : source;
        runOnUiThread(new Runnable() {
            @Override public void run() { pushPttToPage(); }
        });
    }

    /** 页面加载完/从后台回来时主动拉一次原生 PTT 状态，补上 evaluateJavascript 的时机缺口 */
    void syncPttToPage() {
        runOnUiThread(new Runnable() {
            @Override public void run() { pushPttToPage(); }
        });
    }

    private void pushPttToPage() {
        if (web == null) return;
        String src = pttSource.replace("\\", "\\\\").replace("\"", "\\\"");
        try {
            web.evaluateJavascript("window.onNativePtt && window.onNativePtt("
                    + pttPending + ",\"" + src + "\")", null);
        } catch (Throwable t) {
            Log.w(TAG, "同步方向盘喊话状态失败: " + t);
        }
    }

    @Override protected void onActivityResult(int req, int res, android.content.Intent data) {
        if (req == REQ_FILE) {
            android.net.Uri[] out = null;
            if (res == RESULT_OK && data != null && data.getData() != null)
                out = new android.net.Uri[]{data.getData()};
            if (fileCb != null) { fileCb.onReceiveValue(out); fileCb = null; }
            return;
        }
        super.onActivityResult(req, res, data);
    }

    @Override protected void onDestroy() {
        foreground = false;
        FloatBallService.setBallVisible(true);
        super.onDestroy();
        if (host != null) host.shutdown();
        if (web != null) {
            web.removeJavascriptInterface(TalkHost.NAME);
            web.destroy();
            web = null;
        }
    }
}
