package com.car.talk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.Toast;

/**
 * 系统级悬浮球（真正的悬浮窗）。
 *
 * 为什么必须做成 Service + WindowManager：页面里原来那个 `.ball` 是 WebView 内的 div，
 * 它只能活在 App 自己的窗口里 —— App 一退到后台就跟着消失，「悬浮」毫无意义。
 * 要盖在桌面/其它应用之上，只能用 TYPE_APPLICATION_OVERLAY（API 26+，
 * 车机是 Android 9 = 28；21~25 退回 TYPE_PHONE 老类型）。
 *
 * 交互（用户定稿）：
 *   · 短按     → 打开 App 界面
 *   · 按住不动 → 车外实时喊话，松手即停（任何界面都可用，包括桌面）
 *   · 拖动     → 移动位置，松手吸附到左右边缘
 * 三者靠「是否移动」和「按住时长」区分：按住超过 LONG_MS 且没移动才算喊话。
 *
 * 前提是 SYSTEM_ALERT_WINDOW 这个 appop。车机没有可用的系统设置页时，
 * 用 `adb shell appops set com.car.talk SYSTEM_ALERT_WINDOW allow` 直接授权。
 * 没权限时 addView 会抛 BadTokenException，这里捕获后安静退出，
 * 由 TalkHost 把真实状态回报给页面，不假装成功。
 */
public class FloatBallService extends Service {

    private static final String TAG = "FloatBall";
    /** 给 TalkHost 查状态用：service 活着 = 球真的在屏幕上 */
    static volatile boolean running = false;
    private static volatile FloatBallService instance;
    /** App 在前台时只留 invisible 手柄收键窗，悬浮球本体隐藏 */
    private volatile boolean ballVisible = true;

    /** 球直径：58dp 在 2736×980 的屏上只有 58px，手指很难按准，放大到 100 */
    private static final int SIZE_DP = 100;
    /** 按住多久算「喊话」而不是「点击」 */
    private static final long LONG_MS = 300;

    /* 悬浮球位置记忆：用户拖到哪就存哪，开机/重启后回到上次的位置。
       连同屏幕宽高一起存 —— 换屏/改分辨率后旧坐标会跑到屏外，那时才回退默认。 */
    private static final String PREF_BALL = "cartalk_ball_pos";
    private static final String KEY_X = "x";
    private static final String KEY_Y = "y";
    private static final String KEY_W = "screen_w";
    private static final String KEY_H = "screen_h";

    private static final int C_IDLE_BG = 0xFF0C2529;
    private static final int C_IDLE_STROKE = 0xFF56E2C1;
    private static final int C_IDLE_ICON = 0xFF7DF2D8;
    private static final int C_TALK_BG = 0xFF3A1014;
    private static final int C_TALK_STROKE = 0xFFE8564F;
    private static final int C_TALK_ICON = 0xFFFF8A82;

    private WindowManager wm;
    private ImageView ball;
    /** 手柄后台收键的 1×1 透明窗口（与悬浮球独立，可聚焦） */
    private PadKeyCatchView keyCatch;
    private WindowManager.LayoutParams keyLp;

    /* ---- 焦点让渡（2026-12-05 / 2026-12-07） ----
     * 根因：手柄收键窗是常驻「可聚焦」窗口，从添加那一刻起就霸占全系统唯一焦点。
     * 行车记录仪（exdvr）被抢焦点后界面空白；其它应用点输入框时，输入法也因为
     * 焦点不在输入框而弹不出来（用户 2026-12-07 实测：关掉悬浮球就正常）。
     * 方案：三类情况立刻让出焦点——① 让渡名单里的视频应用前台；② 本车 adb
     * 查到输入法正在显示；③ 用户点了收键窗之外的任何位置（WATCH_OUTSIDE_TOUCH）。
     * 让出后输入法/原应用能正常拿焦点；条件消失后自动拿回，手柄快捷键继续可用。 */
    private static final String[] FOCUS_YIELD_PKGS = {
            "com.gwm.app.exdvr",          // 行车记录仪
            "com.gwm.app.media.usbvideo", // USB 视频
    };
    private android.app.usage.UsageStatsManager usm;
    private volatile String lastFg;
    private volatile boolean keyCatchFocusable = true;
    /** 窗口外触摸后的临时让焦截止时间；adb 离线时也要保证键盘能用 */
    private volatile long yieldUntil;
    private Thread yieldThread;
    private GradientDrawable bg;
    private WindowManager.LayoutParams lp;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 当前是否处于「按住说话」状态（含连接中） */
    private boolean talking = false;
    /** 会话代次：每次 beginTalk 递增。上一条会话的 onTalkState(false) 经 ui.post
        延迟到主线程时，必须按代次忽略 —— 否则会把新会话的 talking 置回 false，
        松手时 ACTION_UP 以为没在喊话、不调 endTalk()，会话就一直开着不退。 */
    private long talkSeq = 0;

    public static boolean canDraw(Context c) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Settings.canDrawOverlays(c);
        }
        return true;
    }

    /** App 前台隐藏悬浮球本体，退到后台再显示；手柄收键窗不受影响 */
    public static void setBallVisible(boolean show) {
        FloatBallService s = instance;
        if (s == null) return;
        s.ui.post(new Runnable() {
            @Override public void run() {
                FloatBallService self = instance;
                if (self == null || self.ball == null) return;
                self.ballVisible = show;
                self.ball.setVisibility(show ? View.VISIBLE : View.GONE);
                self.ball.setEnabled(show);
                Log.w(TAG, show ? "App 已退后台：悬浮球显示" : "App 在前台：悬浮球隐藏");
            }
        });
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    /**
     * 开机自启专用：MIN 重要度的常驻通知。状态栏不显示图标，只在通知栏下拉里留一条，
     * 换取 Android 8+ 允许后台起服务；服务一停通知自动消失。
     */
    private void startBootForeground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(
                    "cartalk_ball", "车外喊话悬浮球", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            Notification n = new Notification.Builder(this, "cartalk_ball")
                    .setSmallIcon(R.drawable.ic_ball_mic)
                    .setContentTitle("车外喊话悬浮球")
                    .setContentText("短按进界面 · 长按喊话")
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .setPriority(Notification.PRIORITY_MIN)
                    .build();
            startForeground(20261129, n);
            Log.w(TAG, "开机自启：前台服务已登记");
        } catch (Throwable t) {
            Log.w(TAG, "前台服务登记失败: " + t);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        /* 开机自启走 startForegroundService，必须在 5 秒内 startForeground，
           否则系统直接杀服务。手动从界面开球仍走普通 startService，不弹通知。 */
        if (intent != null && intent.getBooleanExtra("boot_fg", false)) {
            startBootForeground();
        }
        return START_STICKY;
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        if (!canDraw(this)) {
            Log.w(TAG, "skip: 没有 SYSTEM_ALERT_WINDOW");
            stopSelf();
            return;
        }
        try {
            addBall();
        } catch (Exception e) {
            Log.w(TAG, "addView 失败: " + e);
            stopSelf();
            return;
        }
        startFocusYield();
    }

    /* ---- 焦点让渡的实现 ---- */

    /** 每 2 秒查一次前台应用，决定收键窗是否让焦（不再用 adb 查输入法）。 */
    private void startFocusYield() {
        try {
            usm = (android.app.usage.UsageStatsManager)
                    getSystemService(Context.USAGE_STATS_SERVICE);
        } catch (Throwable t) {
            usm = null;
        }
        yieldThread = new Thread(new Runnable() {
            @Override public void run() {
                boolean warnedNoPerm = false;
                while (running) {
                    String fg = pollForeground();
                    if (fg == null && usm != null && !warnedNoPerm) {
                        warnedNoPerm = true;
                        Log.w(TAG, "读不到前台应用（需 appops GET_USAGE_STATS），只用窗口外触摸让焦");
                    }
                    /* 不再用 adb 查输入法：那条路每开连接都会弹
                       USB 授权框。键盘优先改由 ACTION_OUTSIDE 即时让焦。 */
                    boolean yield = System.currentTimeMillis() < yieldUntil
                            || (fg != null && inYieldList(fg));
                    setKeyCatchFocusable(!yield);
                    try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
                }
            }
        }, "focus-yield");
        yieldThread.setDaemon(true);
        yieldThread.start();
        Log.w(TAG, "焦点让渡线程已启动（输入法/视频应用/窗口外触摸），名单="
                + java.util.Arrays.toString(FOCUS_YIELD_PKGS));
    }

    /** 用 UsageEvents 的 MOVE_TO_FOREGROUND/ACTIVITY_RESUMED（type=1）追踪前台包名。
        无权限或查询失败返回 null（保持可聚焦，宁可手柄键失效也不能白屏）。 */
    private String pollForeground() {
        try {
            long now = System.currentTimeMillis();
            android.app.usage.UsageEvents ev = usm.queryEvents(now - 8000, now);
            android.app.usage.UsageEvents.Event e = new android.app.usage.UsageEvents.Event();
            String fg = lastFg;
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                if (e.getEventType() == 1) fg = e.getPackageName(); // 1=MOVE_TO_FOREGROUND/ACTIVITY_RESUMED
            }
            lastFg = fg;
            return fg;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean inYieldList(String pkg) {
        for (String p : FOCUS_YIELD_PKGS) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    /** 切换收键窗的聚焦性：让出=NOT_FOCUSABLE（焦点自动归前台应用），拿回=清标志+requestFocus。
        窗口操作必须在创建它的主线程做，一律 ui.post。 */
    private void setKeyCatchFocusable(final boolean focusable) {
        if (keyCatch == null || keyLp == null || focusable == keyCatchFocusable) return;
        ui.post(new Runnable() { @Override public void run() {
            if (keyCatch == null || keyLp == null || focusable == keyCatchFocusable) return;
            try {
                if (focusable) {
                    keyLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
                } else {
                    keyLp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
                }
                wm.updateViewLayout(keyCatch, keyLp);
                keyCatchFocusable = focusable;
                if (focusable) keyCatch.requestFocus();
                Log.w(TAG, focusable ? "收键窗拿回焦点（视频应用已退出）"
                                     : "收键窗让出焦点给视频应用：" + lastFg);
            } catch (Throwable t) {
                Log.w(TAG, "切换收键窗聚焦性失败: " + t);
            }
        }});
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 读取上次的位置。屏幕尺寸变了（换屏/改分辨率）就返回 null 用默认位置 */
    private int[] loadSavedPos(int screenW, int screenH, int size) {
        try {
            android.content.SharedPreferences sp = getSharedPreferences(PREF_BALL, MODE_PRIVATE);
            if (sp.getInt(KEY_W, 0) != screenW || sp.getInt(KEY_H, 0) != screenH) {
                Log.w(TAG, "位置记忆失效：屏幕尺寸变了 " + sp.getInt(KEY_W, 0) + "x" + sp.getInt(KEY_H, 0)
                        + " → " + screenW + "x" + screenH);
                return null;
            }
            int x = sp.getInt(KEY_X, -1);
            int y = sp.getInt(KEY_Y, -1);
            if (x < 0 || y < 0) return null;
            /* 兜底钳制：即使 sp 被写坏，也不让球飞到屏外找不回来。 */
            x = Math.max(0, Math.min(x, screenW - size));
            y = Math.max(0, Math.min(y, screenH - size));
            return new int[]{x, y};
        } catch (Throwable t) {
            Log.w(TAG, "读取位置记忆失败: " + t);
            return null;
        }
    }

    /** 拖动松手后把最终位置持久化，下次开机直接回到这里 */
    private void savePos(int x, int y) {
        try {
            getSharedPreferences(PREF_BALL, MODE_PRIVATE).edit()
                    .putInt(KEY_X, x).putInt(KEY_Y, y)
                    .putInt(KEY_W, getResources().getDisplayMetrics().widthPixels)
                    .putInt(KEY_H, getResources().getDisplayMetrics().heightPixels)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "保存位置失败: " + t);
        }
    }

    private void addBall() {
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        final int size = dp(SIZE_DP);

        ball = new ImageView(this);
        bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(C_IDLE_BG);
        bg.setStroke(dp(2), C_IDLE_STROKE);
        ball.setBackground(bg);
        ball.setImageResource(R.drawable.ic_ball_mic);
        ball.setColorFilter(C_IDLE_ICON);
        /* 图标占球的 46%，四周留白才像「圆里的一个麦克风」而不是撑满 */
        ball.setPadding(size * 27 / 100, size * 27 / 100, size * 27 / 100, size * 27 / 100);
        ball.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ball.setAlpha(0.96f);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        lp = new WindowManager.LayoutParams(
                size, size, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        /* 注意：addView 之后这个 ROM 会把越界的 x 归位（实测 2658 被改成 10，
           球跑到左上角挡住音效库）。所以初始位置不用「屏宽-偏移」算，
           而是在 add 之后用 updateViewLayout 再摆一次，并以实际 frame 为准。 */
        lp.x = dp(12);
        lp.y = getResources().getDisplayMetrics().heightPixels / 2;

        ball.setOnTouchListener(new Touch());

        wm.addView(ball, lp);
        running = true;
        Log.w(TAG, "悬浮球已添加(请求) x=" + lp.x + " y=" + lp.y + " type=" + type + " size=" + size);
        /* add 之后再摆一次并报告系统最终采纳的坐标：这个 ROM 会改写越界值，
           只有 add 之后的 updateViewLayout 才稳。 */
        ball.post(new Runnable() {
            @Override public void run() {
                int w = getResources().getDisplayMetrics().widthPixels;
                int h = getResources().getDisplayMetrics().heightPixels;
                int[] saved = loadSavedPos(w, h, size);
                if (saved != null) {
                    lp.x = saved[0];
                    lp.y = saved[1];
                    Log.w(TAG, "悬浮球回到上次位置 x=" + lp.x + " y=" + lp.y);
                } else {
                    lp.x = w - size - dp(14);
                    lp.y = h / 2;
                    Log.w(TAG, "悬浮球用默认位置 x=" + lp.x + " y=" + lp.y + " 屏宽=" + w);
                }
                try { wm.updateViewLayout(ball, lp); } catch (Exception ignore) { }
                Log.w(TAG, "悬浮球已就位 x=" + lp.x + " y=" + lp.y + " 屏宽=" + w);
                if (BoardActivity.isForeground()) setBallVisible(false);
            }
        });

        /* 手柄后台收键窗口：1×1 透明、可聚焦、不拦触摸。
           悬浮球本体保持 FLAG_NOT_FOCUSABLE 不影响拖动，收键交给这个独立窗口。
           2026-12-07：不能加 FLAG_NOT_TOUCHABLE，否则 WATCH_OUTSIDE_TOUCH
           收不到「用户点了别的输入框」这个让焦信号。 */
        addKeyCatch(type);
    }

    private void addKeyCatch(int type) {
        try {
            keyCatch = new PadKeyCatchView(this);
            keyCatch.setFocusable(true);
            keyCatch.setFocusableInTouchMode(true);
            keyCatch.setOutsideListener(new PadKeyCatchView.OutsideListener() {
                @Override public void onOutside() {
                    /* 用户点了其它界面（尤其是输入框）：马上让焦 60 秒，
                       adb 查到输入法仍在显示时会继续让，直到键盘收起。 */
                    yieldUntil = System.currentTimeMillis() + 60_000L;
                    setKeyCatchFocusable(false);
                    Log.w(TAG, "窗口外触摸 → 收键窗让焦 60 秒（键盘优先）");
                }
            });
            keyLp = new WindowManager.LayoutParams(
                    1, 1, type,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                    PixelFormat.TRANSPARENT);
            keyLp.gravity = Gravity.TOP | Gravity.LEFT;
            keyLp.x = 0;
            keyLp.y = 0;
            wm.addView(keyCatch, keyLp);
            keyCatch.requestFocus();
            Log.w(TAG, "手柄收键窗口已添加 focusable=" + keyCatch.isFocusable());
        } catch (Exception e) {
            Log.w(TAG, "手柄收键窗口添加失败: " + e);
            keyCatch = null;
        }
    }

    /**
     * 触摸判定：拖动 / 短按 / 长按喊话。
     * 关键顺序：先看有没有移动（移动即进入拖动，取消长按定时器），
     * 再看定时器有没有把「喊话」立起来，最后才落到「短按打开界面」。
     */
    private final class Touch implements View.OnTouchListener {
        float downX, downY;
        int startX, startY;
        boolean moved;
        boolean longFired;

        private final Runnable longPress = new Runnable() {
            @Override public void run() {
                if (moved || talking) return;
                longFired = true;
                beginTalk();
            }
        };

        @Override public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    moved = false;
                    longFired = false;
                    v.setAlpha(0.78f);
                    ui.postDelayed(longPress, LONG_MS);
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    if (talking) return true;            // 喊话中不挪位置，避免手抖乱跑
                    float dx = e.getRawX() - downX;
                    float dy = e.getRawY() - downY;
                    if (!moved && (Math.abs(dx) > dp(9) || Math.abs(dy) > dp(9))) {
                        moved = true;
                        ui.removeCallbacks(longPress);   // 拖动就不该再触发喊话
                    }
                    if (moved) {
                        lp.x = startX + (int) dx;
                        lp.y = startY + (int) dy;
                        try { wm.updateViewLayout(ball, lp); } catch (Exception ignore) { }
                    }
                    return true;
                }

                case MotionEvent.ACTION_UP:
                    ui.removeCallbacks(longPress);
                    v.setAlpha(0.96f);
                    /* 不能只看 talking：它可能被上一条会话的延迟回调置成 false。
                       只要这次按触摸发过喊话、或还有会话在跑，就无条件收尾；
                       BallTalk.end() 有 stopFlag 防重入，多调一次无害。 */
                    if (longFired || talking || BallTalk.CURRENT != null) {
                        endTalk();
                    } else if (moved) {
                        snapToEdge();
                    } else {
                        openApp();
                    }
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    ui.removeCallbacks(longPress);
                    v.setAlpha(0.96f);
                    if (longFired || talking || BallTalk.CURRENT != null) endTalk();
                    else if (moved) snapToEdge();
                    return true;

                default:
                    return false;
            }
        }
    }

    /** 松手吸到最近的左右边缘，避免球卡在屏幕中间挡住信息 */
    private void snapToEdge() {
        int w = getResources().getDisplayMetrics().widthPixels;
        int size = dp(SIZE_DP);
        lp.x = (lp.x + size / 2 > w / 2) ? w - size - dp(10) : dp(10);
        try { wm.updateViewLayout(ball, lp); } catch (Exception ignore) { }
        /* 记下吸边后的最终坐标，下次开机/重启直接回到这里 */
        savePos(lp.x, lp.y);
        Log.w(TAG, "位置已记忆 x=" + lp.x + " y=" + lp.y);
    }

    // ------------------------------------------------------------------
    // 长按喊话
    // ------------------------------------------------------------------

    private void beginTalk() {
        final long seq = ++talkSeq;
        talking = true;
        paint(true);
        BallTalk t = BallTalk.begin(this, new BallTalk.Listener() {
            @Override public void onTalkState(final boolean talkingNow, final String msg) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (seq != talkSeq) return;   // 上一条会话的迟到回调，别碰新会话的状态
                        if (!talkingNow) {
                            /* 起不来（无权限/通道未就绪）：把球恢复原样并说明原因，
                               不能让用户以为已经在喊了 */
                            talking = false;
                            paint(false);
                            Toast.makeText(FloatBallService.this, msg, Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
        if (t == null) {
            talking = false;
            paint(false);
        }
    }

    private void endTalk() {
        Log.w(TAG, "松手收尾 talking=" + talking + " 有会话=" + (BallTalk.CURRENT != null));
        talking = false;
        paint(false);
        BallTalk t = BallTalk.CURRENT;
        if (t != null) t.end();
    }

    private void paint(boolean talk) {
        if (bg == null || ball == null) return;
        bg.setColor(talk ? C_TALK_BG : C_IDLE_BG);
        bg.setStroke(dp(2), talk ? C_TALK_STROKE : C_IDLE_STROKE);
        ball.setColorFilter(talk ? C_TALK_ICON : C_IDLE_ICON);
    }

    /** 短按 = 进软件界面（界面可能已在后台，用 REORDER_TO_FRONT 拎回来而不是新开一份） */
    private void openApp() {
        try {
            Intent it = new Intent(this, BoardActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(it);
        } catch (Exception e) {
            Log.w(TAG, "打开界面失败: " + e);
            Toast.makeText(this, "打开界面失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        running = false;
        if (yieldThread != null) yieldThread.interrupt();
        ui.removeCallbacksAndMessages(null);
        /* Service 被关掉时不能留一条在跑的喊话会话：那样车外会一直响着停不下来 */
        if (talking) {
            talking = false;
            BallTalk t = BallTalk.CURRENT;
            if (t != null) t.end();
        }
        if (ball != null && wm != null) {
            try { wm.removeView(ball); } catch (Exception ignore) { }
        }
        ball = null;
        if (keyCatch != null && wm != null) {
            try { wm.removeView(keyCatch); } catch (Exception ignore) { }
        }
        keyCatch = null;
        Log.w(TAG, "悬浮球已移除");
        super.onDestroy();
    }
}
