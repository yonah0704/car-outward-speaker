package com.car.talk;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 4 路可配置快捷键：0 = 按住喊话，1/2/3 = 三个音效预设。
 *
 * 原来 A/B/X/L1/R1 是写死的，换成别的蓝牙快捷键就得重新编译。
 * 这里把「哪几个键码对应哪一路」和「每一路音效预设播哪条音效」都持久化到
 * SharedPreferences，页面上的「快捷键」卡片只跟这个单例打交道。
 *
 * 按键来源不限制：手柄（SOURCE_GAMEPAD/JOYSTICK）、蓝牙小键盘（SOURCE_KEYBOARD）、
 * 媒体键都收，只要不是系统会自己拦下来的 HOME/BACK/音量这类键。
 * 页面点「学习」后 10 秒内按一次目标键即完成绑定，系统自动重复键不算。
 */
final class PadKeys {

    static final int N = 4;
    private static final String TAG = "PadKeys";
    private static final String SP_NAME = "cartalk_padkeys";
    /** 学习窗口：10 秒够用户拿起遥控器按一下，又不会一直吞键 */
    private static final long LEARN_MS = 10000;
    /** 同一个键的 DOWN/UP 可能被 overlay 和 Activity 两条路径各收到一次，80ms 内去重 */
    private static final long DEDUP_MS = 80;
    /** 默认映射沿用已实车验证的北通手柄：L1/R1 喊话，A/B/X 播前三格 */
    private static final String[] DEFAULT_KEYS = {"102,103", "96", "97", "99"};
    private static final String[] DEFAULT_SOUND = {"", "slot:0", "slot:1", "slot:2"};

    private static volatile PadKeys INSTANCE;

    private final Context app;
    private final SharedPreferences sp;
    private final String[] keys = new String[N];
    private final String[] sounds = new String[N];

    private volatile int learnWhich = -1;
    private volatile long learnUntil = 0;
    private volatile int lastKey = -1;
    private volatile int lastAction = -1;
    private volatile long lastAt = 0;

    static PadKeys get(Context c) {
        if (INSTANCE == null) {
            synchronized (PadKeys.class) {
                if (INSTANCE == null) INSTANCE = new PadKeys(c.getApplicationContext());
            }
        }
        return INSTANCE;
    }

    private PadKeys(Context ctx) {
        this.app = ctx;
        this.sp = ctx.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE);
        for (int i = 0; i < N; i++) {
            keys[i] = sp.getString("key" + i, DEFAULT_KEYS[i]);
            sounds[i] = sp.getString("sound" + i, DEFAULT_SOUND[i]);
        }
    }

    // ================================================================
    // 按键分发
    // ================================================================

    /**
     * 把一条按键事件交给快捷键层。
     * @return true 表示已消费（外层不要再传给系统/WebView）；false 表示与本 App 无关。
     */
    boolean handle(KeyEvent e) {
        if (e == null) return false;
        int key = e.getKeyCode();
        int action = e.getAction();
        int repeat = e.getRepeatCount();
        if (!isSafe(key)) return false;             // HOME/BACK/音量等归还系统

        long now = System.currentTimeMillis();
        if (key == lastKey && action == lastAction && now - lastAt < DEDUP_MS) return true;
        lastKey = key;
        lastAction = action;
        lastAt = now;

        if (learnWhich >= 0) {
            /* 学习期：任何安全键的第一次 DOWN 都用来绑定，其它键全吞掉，
               避免误触 BACK 退出界面 / 误触音效键当场播放。 */
            if (action == KeyEvent.ACTION_DOWN && repeat == 0 && now <= learnUntil) {
                int w = learnWhich;
                learnWhich = -1;
                learnUntil = 0;
                String ks = String.valueOf(key);
                keys[w] = ks;
                sp.edit().putString("key" + w, ks).apply();
                Log.w(TAG, "学习完成：快捷键" + (w + 1) + " → " + key + "(" + label(key) + ")");
                refreshPage();
            }
            return true;
        }

        int which = match(key);
        if (which < 0) return false;                // 没绑这个键，交回系统正常处理
        if (repeat != 0) return true;               // 长按系统自动重复：吞掉，不连发

        boolean down = action == KeyEvent.ACTION_DOWN;
        if (which == 0) {
            if (down) PadActions.startTalk(app);
            else PadActions.endTalk();
        } else {
            if (down) PadActions.playSound(app, sounds[which]);
        }
        return true;
    }

    /** 某一路是否绑定了指定键码（逗号分隔，兼容 L1+R1 双键喊话） */
    private int match(int key) {
        for (int i = 0; i < N; i++) {
            String[] parts = keys[i].split(",");
            for (String p : parts) {
                try {
                    if (Integer.parseInt(p.trim()) == key) return i;
                } catch (Exception ignore) { }
            }
        }
        return -1;
    }

    /** 系统会自己处理的键不收，否则蓝牙键盘的 HOME/BACK 会被我们劫持 */
    private static boolean isSafe(int key) {
        if (key <= 0 || key > 300) return false;
        switch (key) {
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_SLEEP:
            case KeyEvent.KEYCODE_WAKEUP:
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_MUTE:
            case KeyEvent.KEYCODE_CALL:
            case KeyEvent.KEYCODE_ENDCALL:
            case 187:                                // KEYCODE_RECENT_APPS
                return false;
            default:
                return true;
        }
    }

    // ================================================================
    // 页面 API
    // ================================================================

    JSONObject stateJson() throws Exception {
        JSONArray items = new JSONArray();
        for (int i = 0; i < N; i++) {
            JSONObject o = new JSONObject();
            o.put("which", i);
            o.put("keys", keys[i]);
            o.put("label", labelOf(keys[i]));
            o.put("sound", sounds[i]);
            items.put(o);
        }
        JSONObject o = new JSONObject();
        o.put("items", items);
        o.put("learn", learnWhich);
        o.put("learnLeft", learnWhich < 0 ? 0 : Math.max(0, learnUntil - System.currentTimeMillis()));
        return o;
    }

    JSONObject learn(int which) throws Exception {
        if (which < 0 || which >= N) return TalkHost.errObj("快捷键序号不合法");
        learnWhich = which;
        learnUntil = System.currentTimeMillis() + LEARN_MS;
        Log.w(TAG, "开始学习：快捷键" + (which + 1) + "，10 秒内按下目标键");
        JSONObject o = TalkHost.ok();
        o.put("which", which);
        o.put("timeout", LEARN_MS);
        return o;
    }

    JSONObject cancelLearn() throws Exception {
        learnWhich = -1;
        learnUntil = 0;
        return TalkHost.ok();
    }

    JSONObject setKey(int which, String raw) throws Exception {
        if (which < 0 || which >= N) return TalkHost.errObj("快捷键序号不合法");
        String clean = cleanKeys(raw);
        keys[which] = clean;
        sp.edit().putString("key" + which, clean).apply();
        learnWhich = -1;
        learnUntil = 0;
        JSONObject o = TalkHost.ok();
        o.put("keys", clean);
        o.put("label", labelOf(clean));
        return o;
    }

    JSONObject setSound(int which, String raw) throws Exception {
        if (which <= 0 || which >= N) return TalkHost.errObj("只有三个音效快捷键能选音效");
        String clean = cleanSound(raw);
        sounds[which] = clean;
        sp.edit().putString("sound" + which, clean).apply();
        JSONObject o = TalkHost.ok();
        o.put("sound", clean);
        return o;
    }

    /** 只留数字和逗号，最多 4 个键码，避免 sp 里塞进脏数据 */
    private static String cleanKeys(String raw) {
        if (raw == null) return "";
        StringBuilder b = new StringBuilder();
        String[] parts = raw.split(",");
        int n = 0;
        for (String p : parts) {
            String s = p.trim().replaceAll("[^0-9]", "");
            if (s.length() == 0) continue;
            try {
                int v = Integer.parseInt(s);
                if (v <= 0 || v > 300 || !isSafe(v)) continue;
            } catch (Exception ignore) {
                continue;
            }
            if (b.length() > 0) b.append(',');
            b.append(s);
            if (++n >= 4) break;
        }
        return b.toString();
    }

    /** sound 只有三种合法形态：空 / slot:N / 音效库 id */
    private static String cleanSound(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() > 64) return "";
        if (s.matches("slot:[0-8]")) return s;
        if (s.matches("[A-Za-z0-9_-]+")) return s;
        return "";
    }

    // ================================================================
    // 展示用键名
    // ================================================================

    private static String labelOf(String raw) {
        if (raw == null || raw.trim().length() == 0) return "未设置";
        StringBuilder b = new StringBuilder();
        for (String p : raw.split(",")) {
            try {
                if (b.length() > 0) b.append(" / ");
                b.append(label(Integer.parseInt(p.trim())));
            } catch (Exception ignore) { }
        }
        return b.length() == 0 ? "未设置" : b.toString();
    }

    static String label(int key) {
        switch (key) {
            case KeyEvent.KEYCODE_BUTTON_A: return "A";
            case KeyEvent.KEYCODE_BUTTON_B: return "B";
            case KeyEvent.KEYCODE_BUTTON_X: return "X";
            case KeyEvent.KEYCODE_BUTTON_Y: return "Y";
            case KeyEvent.KEYCODE_BUTTON_L1: return "L1";
            case KeyEvent.KEYCODE_BUTTON_R1: return "R1";
            case KeyEvent.KEYCODE_BUTTON_L2: return "L2";
            case KeyEvent.KEYCODE_BUTTON_R2: return "R2";
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return "L3";
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return "R3";
            case KeyEvent.KEYCODE_BUTTON_START: return "START";
            case KeyEvent.KEYCODE_BUTTON_SELECT: return "SELECT";
            case KeyEvent.KEYCODE_DPAD_UP: return "↑";
            case KeyEvent.KEYCODE_DPAD_DOWN: return "↓";
            case KeyEvent.KEYCODE_DPAD_LEFT: return "←";
            case KeyEvent.KEYCODE_DPAD_RIGHT: return "→";
            case KeyEvent.KEYCODE_DPAD_CENTER: return "OK";
            case KeyEvent.KEYCODE_ENTER: return "回车";
            case KeyEvent.KEYCODE_SPACE: return "空格";
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: return "播放/暂停";
            case KeyEvent.KEYCODE_MEDIA_NEXT: return "下一曲";
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: return "上一曲";
            default: break;
        }
        if (key >= KeyEvent.KEYCODE_A && key <= KeyEvent.KEYCODE_Z)
            return String.valueOf((char) ('A' + key - KeyEvent.KEYCODE_A));
        if (key >= KeyEvent.KEYCODE_0 && key <= KeyEvent.KEYCODE_9)
            return String.valueOf((char) ('0' + key - KeyEvent.KEYCODE_0));
        if (key >= KeyEvent.KEYCODE_F1 && key <= KeyEvent.KEYCODE_F12)
            return "F" + (key - KeyEvent.KEYCODE_F1 + 1);
        return "键码 " + key;
    }

    /** 学习完成/手动改键后让页面立刻重画，不用等 4 秒轮询 */
    private void refreshPage() {
        try {
            TalkHost h = TalkHost.CURRENT;
            if (h != null && h.ui != null) h.ui.evalJs("window.refresh && window.refresh()");
        } catch (Throwable ignore) { }
    }
}
