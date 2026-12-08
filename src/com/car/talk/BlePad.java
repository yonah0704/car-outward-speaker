package com.car.talk;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.BluetoothLeScanner;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * BLE HID（HOGP）直读通道。
 *
 * 背景（2026-12-07 实车定位）：
 *   这台车机是 Android 9，AOSP 到这个版本没有 BLE HID 主机（HOGP），只把 BR/EDR
 *   经典 HID 桥成输入设备。用户那颗「04_3MKEY」（VID 0x07D7）是 LE 配对的 BLE
 *   键盘：蓝牙层显示已连接，但系统从不创建 /dev/input 节点，键码到不了任何窗口，
 *   所以「学习快捷键」永远识别不到。
 *
 * 结论：这颗遥控只能由本 App 自己当 GATT 客户端订阅 0x1812 的 Report 特征，
 * 收到字节自己解析，再喂给 PadKeys（与 BR/EDR 路径共用同一套绑定/学习）。
 *
 * 实车踩过的坑（别回退）：
 *   1. 系统 HidHostService 会占着链路 → 由 App 自己 removeBond + createBond，
 *      绑完立刻 connectGatt 抢在前面（实测此时 HID 主机报
 *      "Failed to connect HID device"，没抢回来）。
 *   2. 同一设备**只能有一套 gatt 实例 + 一套发现循环**。连两次会让服务缓存互相
 *      覆盖，实测表现为「服务数=6 但 HID 特征 0 个」。
 *   3. 这颗遥控空闲就休眠、不答 ATT：requestMtu 无回调、discoverServices 返回
 *      0 个服务；趁按键唤醒的那几秒才拿得到服务表 → 发现必须轮询。
 *   4. 它空闲还会自己断链（约 10s），断线要自动重连。
 *
 * 日志 tag: CarTalkBle
 */
final class BlePad {

    static final String TAG = "CarTalkBle";

    private static final UUID SVC_HID = UUID.fromString("00001812-0000-1000-8000-00805f9b34fb");
    private static final UUID CH_REPORT = UUID.fromString("00002a4d-0000-1000-8000-00805f9b34fb");
    private static final UUID CH_PROTOCOL = UUID.fromString("00002a4e-0000-1000-8000-00805f9b34fb");
    private static final UUID D_REPORT_REF = UUID.fromString("00002908-0000-1000-8000-00805f9b34fb");
    private static final UUID D_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /** 用户那颗 BLE 遥控的地址（探针默认目标，可用 --es addr 覆盖） */
    static final String DEFAULT_ADDR = "DC:04:5A:00:00:38";

    private static volatile BlePad INSTANCE;

    /** 按键回调：keycode 用 Android 键码，down=true 为按下 */
    interface Listener {
        void onBleKey(int keycode, boolean down);
        void onBleState(String text);
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());

    private BluetoothGatt gatt;
    private volatile boolean probing = false;
    private boolean bondMode = false;
    private int attempts = 0;
    private Listener listener;
    private volatile String status = "未启用";

    private final List<BluetoothGattDescriptor> cccdQueue = new ArrayList<BluetoothGattDescriptor>();
    private int cccdIndex = 0;

    /** Report 特征 → Report ID（来自 Report Reference 描述符，读不到为 -1） */
    private final List<BluetoothGattCharacteristic> reportChars = new ArrayList<BluetoothGattCharacteristic>();
    private final Map<BluetoothGattCharacteristic, Integer> reportIds =
            new HashMap<BluetoothGattCharacteristic, Integer>();

    private Runnable discTick;
    private BroadcastReceiver bondRx;
    private boolean discoveryDone = false;
    /** 是否处于「已连上」状态：看门狗据此判断要不要关掉重连 */
    private volatile boolean connected = false;
    /** 连续几次发现都没服务：够次数就重连一次（首次连接常拿到空表，重连才正常） */
    private int emptyDisc = 0;
    private volatile BluetoothDevice targetDevice;

    static BlePad get(Context c) {
        if (INSTANCE == null) {
            synchronized (BlePad.class) {
                if (INSTANCE == null) INSTANCE = new BlePad(c.getApplicationContext());
            }
        }
        return INSTANCE;
    }

    private BlePad(Context ctx) {
        this.app = ctx;
    }

    String statusText() { return status; }

    void setListener(Listener l) { listener = l; }

    private void setStatus(String s) {
        status = s;
        Log.w(TAG, "状态=" + s);
        if (listener != null) listener.onBleState(s);
    }

    // ================================================================
    // 探针 A：直接连已配对的 LE 设备（与系统 HID 并存，用于对照）
    // ================================================================

    void probe(final long millis) { probe(millis, false); }

    void probe(final long millis, final boolean kickHid) {
        if (probing) { Log.w(TAG, "探针已在跑，忽略重复请求"); return; }
        BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
        if (ba == null || !ba.isEnabled()) { setStatus("蓝牙不可用"); return; }
        probing = true;
        setStatus("探针启动");

        BluetoothDevice target = pickTarget(ba);
        if (target == null) { probing = false; setStatus("没找到已配对的 LE 设备"); return; }
        Log.w(TAG, "探针目标=" + target.getAddress() + " " + target.getName()
                + " 配对状态=" + target.getBondState());

        if (kickHid) {
            Log.w(TAG, "先踢系统 HID");
            kickSystemHid(target);
        }
        endLater(millis, "探测结束");
        main.postDelayed(new Runnable() {
            @Override public void run() { connect(target); }
        }, kickHid ? 1500 : 0);
    }

    // ================================================================
    // 探针 B：由 App 自己配对（方案 A），绑完立刻抢 GATT
    // ================================================================

    void bondProbe(final long millis, final String addr, final boolean unbond) {
        bondProbe(millis, addr, unbond, true);
    }

    /**
     * @param unbond 已配对时是否先反射解绑
     * @param rebond 解绑后是否再自己配对；false = 以未配对身份直接连（用来判定
     *               “拿不到服务”到底是被系统 HID 主机抢占，还是这颗遥控 ATT 本身不通）
     */
    void bondProbe(final long millis, final String addr, final boolean unbond, final boolean rebond) {
        if (probing) { Log.w(TAG, "探针已在跑，忽略重复请求"); return; }
        BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
        if (ba == null || !ba.isEnabled()) { setStatus("蓝牙不可用"); return; }
        probing = true;
        bondMode = true;
        setStatus("配对探针启动");

        Set<BluetoothDevice> bonded = ba.getBondedDevices();
        Log.w(TAG, "配对前已配对设备 " + (bonded == null ? 0 : bonded.size()) + " 个");
        if (bonded != null) {
            for (BluetoothDevice x : bonded) {
                Log.w(TAG, "  " + x.getAddress() + " " + x.getName() + " type=" + x.getType());
            }
        }

        final BluetoothDevice d;
        try {
            d = ba.getRemoteDevice(addr);
        } catch (Throwable t) {
            probing = false; bondMode = false; setStatus("地址无效：" + addr); return;
        }
        Log.w(TAG, "目标 " + addr + " 当前配对状态=" + d.getBondState() + "（10=无 11=配 12=已配）");
        registerBondRx();
        startScanLogger();
        endLater(millis, "配对探测结束");

        if (d.getBondState() == BluetoothDevice.BOND_BONDED) {
            if (unbond) {
                Log.w(TAG, "已配对 → 按要求先解除");
                boolean rm = tryRemoveBond(d);
                Log.w(TAG, "removeBond=" + rm + "，等 2.5s 再处理");
                main.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (!probing) return;
                        Log.w(TAG, "解除后状态=" + d.getBondState());
                        if (d.getBondState() == BluetoothDevice.BOND_BONDED) {
                            Log.w(TAG, "解除没生效 → 直接连（对照）");
                            connect(d);
                        } else if (rebond) {
                            startBond(d, 0);
                        } else {
                            Log.w(TAG, "不重绑 → 以未配对身份直连");
                            setStatus("未配对直连");
                            connect(d);
                        }
                    }
                }, 2500);
            } else {
                Log.w(TAG, "已配对 → 直接连");
                connect(d);
            }
            return;
        }
        startBond(d, 0);
    }

    private BluetoothDevice pickTarget(BluetoothAdapter ba) {
        Set<BluetoothDevice> bonded = ba.getBondedDevices();
        if (bonded == null) return null;
        for (BluetoothDevice d : bonded) {
            String n = d.getName() == null ? "" : d.getName().toUpperCase();
            if (n.contains("3M") || n.contains("KEY") || n.contains("REMOTE")) return d;
        }
        for (BluetoothDevice d : bonded) {
            if (d.getType() == BluetoothDevice.DEVICE_TYPE_LE) return d;
        }
        return null;
    }

    /** 诊断用：扫一遍广播，看这颗遥控按键时到底有没有在广播（★=目标） */
    private void startScanLogger() {
        BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
        if (ba == null) return;
        if (Build.VERSION.SDK_INT < 21) { Log.w(TAG, "系统太旧，不支持 BLE 扫描"); return; }
        BluetoothLeScanner sc = ba.getBluetoothLeScanner();
        if (sc == null) { Log.w(TAG, "扫描器不可用（蓝牙没开？）"); return; }
        final int[] hits = {0};
        ScanCallback scb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                BluetoothDevice d = r.getDevice();
                hits[0]++;
                boolean t = DEFAULT_ADDR.equalsIgnoreCase(d.getAddress());
                Log.w(TAG, "SCAN " + d.getAddress() + " " + d.getName() + " rssi=" + r.getRssi()
                        + (t ? "  ★目标" : ""));
            }
            @Override public void onBatchScanResults(java.util.List<ScanResult> rs) { }
            @Override public void onScanFailed(int code) { Log.w(TAG, "扫描失败 code=" + code); }
        };
        try {
            sc.startScan(scb);
            Log.w(TAG, "BLE 扫描已启动（要定位权限才有结果）");
        } catch (Throwable t) { Log.w(TAG, "扫描启动失败 " + t); }
    }

    // ================================================================
    // 连接：全 App 只允许一个 gatt 实例
    // ================================================================

    private void connect(final BluetoothDevice d) {
        if (gatt != null) {
            Log.w(TAG, "已有 gatt 实例，跳过重复连接（避免服务缓存互相覆盖）");
            return;
        }
        /* 这颗遥控空闲就休眠、不广播：autoConnect=true 让栈挂一个后台连接，
           等它一按键唤醒广播时立刻连上；false 直连只会在超时后报 133。 */
        /* 注意：这台车机的控制器不支持后台连接白名单（autoConnect=true 实测挂上去
           毫无反应），只能用 autoConnect=false 直连；设备休眠时直连会一直排队不回调，
           所以每次 connect 都挂一个 5s 看门狗，超时就关掉重连。 */
        final boolean auto = false;
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                gatt = d.connectGatt(app, auto, cb, BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = d.connectGatt(app, auto, cb);
            }
            targetDevice = d;
            Log.w(TAG, "connectGatt 返回 " + (gatt == null ? "null（栈拒绝）" : "实例 ok")
                    + " autoConnect=" + auto + " 目标=" + d.getAddress());
            armConnectWatchdog(d);
        } catch (Throwable t) {
            Log.w(TAG, "connectGatt 失败: " + t);
            setStatus("连接失败：" + t);
        }
    }

    /** 清掉栈里的 GATT 服务缓存：有些 ROM 缓存一份空表，导致 discoverServices 永远返回 0 */
    private void refreshGattCache(BluetoothGatt g) {
        try {
            java.lang.reflect.Method m = BluetoothGatt.class.getMethod("refresh");
            m.setAccessible(true);
            Object r = m.invoke(g);
            Log.w(TAG, "refresh()=" + r + "（清服务缓存）");
        } catch (Throwable t) {
            Log.w(TAG, "refresh() 不可用: " + t);
        }
    }

    /** 5 秒还没连上就关掉重连：遥控休眠时 connectGatt 会静默排队，不重试就永远等 */
    private void armConnectWatchdog(final BluetoothDevice d) {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (!probing) return;
                if (gatt == null) return;
                if (connected) return;
                Log.w(TAG, "5s 没连上 → 关掉重连（等按键唤醒）");
                closeGatt();
                if (probing) connect(d);
            }
        }, 5000);
    }

    private void closeGatt() {
        try {
            if (gatt != null) { gatt.disconnect(); gatt.close(); }
        } catch (Throwable ignore) { }
        connected = false;
        emptyDisc = 0;
        gatt = null;
        if (discTick != null) { main.removeCallbacks(discTick); discTick = null; }
        discoveryDone = false;
    }

    void stop() {
        closeGatt();
        cccdQueue.clear();
        cccdIndex = 0;
        reportChars.clear();
        reportIds.clear();
    }

    private void endLater(long millis, final String text) {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                Log.w(TAG, "探针到时，收尾");
                stop();
                unregisterBondRx();
                probing = false;
                bondMode = false;
                setStatus(text);
            }
        }, millis);
    }

    // ================================================================
    // 配对
    // ================================================================

    private void startBond(final BluetoothDevice d, final int attempt) {
        if (!probing) return;
        int st = d.getBondState();
        if (st == BluetoothDevice.BOND_BONDED) {
            Log.w(TAG, "已有配对 → 直接连");
            connect(d);
            return;
        }
        if (st == BluetoothDevice.BOND_BONDING) {
            Log.w(TAG, "正在配对中，等系统回调");
            return;
        }
        try {
            boolean ok = d.createBond();
            Log.w(TAG, "createBond#" + (attempt + 1) + "=" + ok + " 状态=" + d.getBondState()
                    + (ok ? "" : "（遥控没在广播，按键唤醒它）"));
            setStatus(ok ? "已发起配对，等待遥控应答" : "等遥控唤醒中(第" + (attempt + 1) + "次)");
        } catch (Throwable t) {
            Log.w(TAG, "createBond 异常: " + t);
        }
        if (attempt < 20) {
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!probing) return;
                    int s2 = d.getBondState();
                    if (s2 == BluetoothDevice.BOND_BONDED) {
                        Log.w(TAG, "配对成功(重试循环检测到)");
                        connect(d);
                    } else if (s2 == BluetoothDevice.BOND_BONDING) {
                        main.postDelayed(this, 2000);
                    } else {
                        BlePad.this.startBond(d, attempt + 1);
                    }
                }
            }, 3000);
        }
    }

    /** 反射 removeBond（实测这台 Android 9 车机可用，未被隐藏 API 名单拦） */
    private boolean tryRemoveBond(BluetoothDevice d) {
        try {
            java.lang.reflect.Method m = BluetoothDevice.class.getMethod("removeBond");
            m.setAccessible(true);
            return Boolean.TRUE.equals(m.invoke(d));
        } catch (Throwable t) {
            Log.w(TAG, "removeBond 反射失败: " + t);
            return false;
        }
    }

    /** 反射 disconnect：让系统 HID 松手（Android 9 上被拦，仅留存） */
    private boolean kickSystemHid(BluetoothDevice d) {
        try {
            java.lang.reflect.Method m = d.getClass().getMethod("disconnect");
            m.setAccessible(true);
            return Boolean.TRUE.equals(m.invoke(d));
        } catch (Throwable t) {
            Log.w(TAG, "disconnect 反射失败: " + t);
            return false;
        }
    }

    private void registerBondRx() {
        if (bondRx != null) return;
        bondRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                final BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int st = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                int prev = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1);
                Log.w(TAG, "配对广播 " + prev + " → " + st
                        + " " + (d == null ? "-" : d.getAddress() + " " + d.getName()));
                if (st == BluetoothDevice.BOND_BONDED && d != null) {
                    setStatus("配对成功，立刻抢 GATT");
                    main.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (probing && gatt == null) connect(d);
                        }
                    }, 120);
                } else if (st == BluetoothDevice.BOND_NONE) {
                    Log.w(TAG, "配对失败/被解除");
                }
            }
        };
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        try { app.registerReceiver(bondRx, f); } catch (Throwable t) { Log.w(TAG, "注册配对广播失败: " + t); }
    }

    private void unregisterBondRx() {
        if (bondRx == null) return;
        try { app.unregisterReceiver(bondRx); } catch (Throwable ignore) { }
        bondRx = null;
    }

    // ================================================================
    // 服务发现轮询（这颗遥控睡着就不答 ATT，只能趁按键唤醒时试）
    // ================================================================

    private void startDiscoveryLoop() {
        if (discTick != null) { main.removeCallbacks(discTick); discTick = null; }
        final int[] n = {0};
        discTick = new Runnable() {
            @Override public void run() {
                discTick = null;
                if (!probing || gatt == null) return;
                if (discoveryDone) { Log.w(TAG, "服务已就绪，停止轮询"); return; }
                n[0]++;
                boolean ok = false;
                try { ok = gatt.discoverServices(); } catch (Throwable t) { Log.w(TAG, "发现异常 " + t); }
                int cnt = gatt.getServices() == null ? 0 : gatt.getServices().size();
                Log.w(TAG, "轮询发现#" + n[0] + "=" + ok + " services=" + cnt
                        + (cnt == 0 ? "（遥控休眠中/不答 ATT，按键唤醒它）" : ""));
                discTick = this;
                main.postDelayed(this, 1600);
            }
        };
        main.postDelayed(discTick, 1500);
    }

    // ================================================================
    // GATT 回调
    // ================================================================

    private final BluetoothGattCallback cb = new BluetoothGattCallback() {

        @Override public void onConnectionStateChange(final BluetoothGatt g, int st, int newState) {
            Log.w(TAG, "连接状态 status=" + st + " state=" + newState
                    + (newState == BluetoothProfile.STATE_CONNECTED ? " (已连接)" : "")
                    + (newState == BluetoothProfile.STATE_DISCONNECTED ? " (已断开)" : ""));
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                attempts = 0;
                connected = true;
                refreshGattCache(g);
                setStatus("已连接，开始发现服务");
                main.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (gatt == null) return;
                        boolean mt;
                        try { mt = gatt.requestMtu(185); } catch (Throwable t) { mt = false; }
                        Log.w(TAG, "requestMtu(185)=" + mt + "（无回调=遥控没应答）");
                    }
                }, 500);
                startDiscoveryLoop();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false;
                setStatus("已断开(status=" + st + ")");
                final BluetoothDevice d = g.getDevice();
                closeGatt();
                if (probing && attempts < 5) {
                    attempts++;
                    Log.w(TAG, "断线重连 第 " + attempts + " 次（按键唤醒它）");
                    main.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (probing && gatt == null) connect(d);
                        }
                    }, 1200);
                }
            }
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int st) {
            Log.w(TAG, "MTU mtu=" + mtu + " status=" + st + "（收到即 ATT 通道可用）");
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int st) {
            List<BluetoothGattService> svcs = g.getServices();
            int cnt = svcs == null ? 0 : svcs.size();
            Log.w(TAG, "服务发现 status=" + st + " 服务数=" + cnt);
            boolean noChars = cnt > 0;
            if (noChars && svcs != null) {
                for (BluetoothGattService x : svcs) {
                    if (x.getCharacteristics() != null && !x.getCharacteristics().isEmpty()) { noChars = false; break; }
                }
            }
            if (st != BluetoothGatt.GATT_SUCCESS || cnt == 0 || noChars) {
                emptyDisc++;
                Log.w(TAG, "本次服务不可用（服务数=" + cnt + (noChars ? " 且特征全空" : "")
                        + "，第 " + emptyDisc + " 次），继续轮询");
                /* 实测：刚连上那一次常拿到空表/空特征，断开重连一次就能拿到完整服务表 */
                if (emptyDisc >= 2 && emptyDisc <= 6 && targetDevice != null) {
                    Log.w(TAG, "空表连续 " + emptyDisc + " 次 → 断开重连");
                    closeGatt();
                    if (probing) main.postDelayed(new Runnable() {
                        @Override public void run() { if (probing && gatt == null) connect(targetDevice); }
                    }, 600);
                }
                return;
            }
            emptyDisc = 0;
            BluetoothGattService hid = null;
            for (BluetoothGattService s : svcs) {
                int cc = s.getCharacteristics() == null ? 0 : s.getCharacteristics().size();
                Log.w(TAG, "  服务 " + s.getUuid() + " 特征=" + cc);
                if (s.getUuid().equals(SVC_HID)) hid = s;
            }
            if (hid == null) { Log.w(TAG, "没有 HID 服务(0x1812)"); return; }
            List<BluetoothGattCharacteristic> chars = hid.getCharacteristics();
            Log.w(TAG, "HID 特征 " + (chars == null ? 0 : chars.size()) + " 个");
            if (chars == null || chars.isEmpty()) {
                Log.w(TAG, "HID 特征为空（服务缓存被抢），继续轮询");
                return;
            }
            cccdQueue.clear();
            reportChars.clear();
            reportIds.clear();
            for (BluetoothGattCharacteristic ch : chars) {
                int props = ch.getProperties();
                Log.w(TAG, "  特征 " + ch.getUuid() + " props=0x" + Integer.toHexString(props));
                if (ch.getUuid().equals(CH_PROTOCOL)) {
                    try {
                        ch.setValue(new byte[]{0x01});
                        g.writeCharacteristic(ch);
                        Log.w(TAG, "  写协议模式=Report(0x01)");
                    } catch (Throwable t) { Log.w(TAG, "  写协议模式失败 " + t); }
                }
                if (ch.getUuid().equals(CH_REPORT)) {
                    reportChars.add(ch);
                    BluetoothGattDescriptor ref = ch.getDescriptor(D_REPORT_REF);
                    if (ref != null) { try { g.readDescriptor(ref); } catch (Throwable ignore) { } }
                    BluetoothGattDescriptor cccd = ch.getDescriptor(D_CCCD);
                    if (cccd != null) {
                        boolean notify = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
                        boolean indicate = (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
                        if (notify || indicate) cccdQueue.add(cccd);
                    }
                }
            }
            Log.w(TAG, "待订阅 CCCD " + cccdQueue.size() + " 个");
            cccdIndex = 0;
            writeNextCccd(g);
        }

        @Override public void onDescriptorRead(BluetoothGatt g, BluetoothGattDescriptor d, int st) {
            if (!D_REPORT_REF.equals(d.getUuid()) || st != BluetoothGatt.GATT_SUCCESS) return;
            byte[] v = d.getValue();
            if (v == null || v.length < 2) return;
            BluetoothGattCharacteristic ch = d.getCharacteristic();
            if (ch != null) reportIds.put(ch, v[0] & 0xFF);
            Log.w(TAG, "ReportReference id=" + (v[0] & 0xFF) + " type=" + (v[1] & 0xFF)
                    + (v[1] == 0x01 ? " (Input)" : ""));
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int st) {
            Log.w(TAG, "CCCD 写入 status=" + st);
            writeNextCccd(g);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            byte[] v = ch.getValue();
            if (v == null) return;
            StringBuilder sb = new StringBuilder();
            for (byte b : v) sb.append(String.format("%02X ", b));
            Integer id = reportIds.get(ch);
            Log.w(TAG, "报告 id=" + (id == null ? "?" : id) + " [" + sb.toString().trim() + "]");
        }
    };

    private void writeNextCccd(BluetoothGatt g) {
        if (g == null) return;
        if (cccdIndex >= cccdQueue.size()) {
            discoveryDone = !cccdQueue.isEmpty();
            setStatus(discoveryDone ? "已订阅，等按键" : "没有可订阅的 Report");
            return;
        }
        BluetoothGattDescriptor cccd = cccdQueue.get(cccdIndex++);
        try {
            BluetoothGattCharacteristic ch = cccd.getCharacteristic();
            int props = ch.getProperties();
            boolean notify = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
            g.setCharacteristicNotification(ch, true);
            cccd.setValue(notify
                    ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
            boolean ok = g.writeDescriptor(cccd);
            Log.w(TAG, "CCCD 写请求=" + ok + " 特征=" + ch.getUuid());
        } catch (Throwable t) {
            Log.w(TAG, "CCCD 异常: " + t);
        }
    }
}
