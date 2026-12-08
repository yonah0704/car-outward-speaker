package com.car.talk;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

/**
 * 方向盘语音键 → 长按 PTT 车外喊话。
 *
 * 实车（2026-12-05）抓到的完整链路：
 *   QNX/CAN → InputService keyCode=1005 action=0/1/2/3
 *           → systemservices.HardKeyService → VrAdapter.toggleVR()
 *           → sendBroadcast("com.gwm.intent.action.PUI_EVENT", Uri "vr://long_press")
 *
 * 关键时序（实测）：
 *   - 短按（<500ms）：不发广播 → 本类收不到，短按完整留给原车语音助手
 *   - 长按 500ms：发一次 vr://long_press → 这里开始喊话
 *   - 松开：action=3 只走车辆数据总线、不发广播
 *
 * 松开事件的拿到方式（2026-12-08 第三次实车定稿，不再依赖 ADB）：
 *   HardKeyBinderMonitor 直接 bind 车厂 HardKeyService，注册 ISceneKeyListener，
 *   系统把每个硬键事件当 Binder 回调推来（keyCode=1005 / action=0/1/2/3），
 *   看到 action=3 且正在喊话 → 立即收尾。重启免授权、无 60 秒空窗。
 *   旧 VrKeyUpMonitor（adb logcat 流）只在 Binder 不可用时回退。
 *
 * 仍然不用 AIDL 订阅数据总线：2026-12-05 实测绑定
 * com.gwm.android.adapter.server 后松开按键直接触发系统保护、车机自动重启。
 * HardKeyService 不同：exported=true 且无 permission，实测注册 4 码均不崩。
 *
 * 兜底：两条监视都没跑起来时，喊话由「说完停顿 1.6 秒自动收尾」（见 begin 的
 * silenceAutoMs）和 SAFETY_MS 硬超时收尾；再长按也可提前结束。
 *
 * 前提：ICCOA Carlink(com.beantechs.linkfusion) 必须禁用，
 * 否则它抢先接走长按去开 Carlink，还会断掉车机热点。
 */
public class VrKeyReceiver extends BroadcastReceiver {
    private static final String TAG = "VrKeyTalk";
    static final String PREF_KEY = "vrkey_talk";
    /** 松开监视失效时的兜底硬上限（松手检测正常时用不到它） */
    static final long SAFETY_MS = 60000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable TIMEOUT = new Runnable() {
        @Override public void run() {
            /* 松开监视正常时轮不到它；跑起来 = adb 流挂了，兜底收尾 */
            Log.w(TAG, "60 秒硬超时兜底收尾（松开监视未生效）");
            BallTalk.endCurrent();
            TalkHost.setNativePtt(false, "vrkey");
            toast(APP, "喊话结束（已达上限）");
        }
    };
    private static Context APP;

    @Override public void onReceive(Context ctx, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!"com.gwm.intent.action.PUI_EVENT".equals(action)) return;
        String data = String.valueOf(intent.getData());
        /* 只认语音键的长按事件；短按不发广播，本来就不会到这里 */
        if (!"vr://long_press".equals(data)) return;

        /* 起喊仍走系统广播 vr://long_press（短按不发广播，天然只有长按到这里）。
           2026-12-08 曾试过「Binder 收到 action=2 直接起喊 + 忽略广播」以吞掉
           Carlink，但实测 ISceneKeyListener 的返回值不是吞键语义，Carlink 照开，
           反而多一套起喊逻辑。已回退：长按只由广播起喊，Binder 只负责收尾。
           Carlink 由「一键停用」保证不抢长按（见 Iccoa / 系统应用信息页）。 */
        startTalk(ctx);
    }

    /** 起喊入口：系统广播 vr://long_press 触发 */
    private static void startTalk(Context ctx) {
        APP = ctx.getApplicationContext();
        SharedPreferences sp = ctx.getSharedPreferences("cartalk", Context.MODE_PRIVATE);
        if (!sp.getBoolean(PREF_KEY, false)) {
            Log.w(TAG, "方向盘语音键未启用，长按事件交还系统");
            return;
        }

        /* 已经在喊话：再长按一次 = 提前结束。
           判断必须用 isLive()（真在采集推流）而不是 CURRENT != null——
           松手收尾是异步的，旧会话 stopFlag 已置位但 CURRENT 要等队列
           推完才清空，紧跟着再长按若看 CURRENT 会被误判成「结束」，导致
           「松手后马上再按喊不出来」（2026-12-05 用户实车反馈）。 */
        if (BallTalk.isLive()) {
            Log.w(TAG, "再次长按 → 提前结束喊话");
            MAIN.removeCallbacks(TIMEOUT);
            BallTalk.endCurrent();
            TalkHost.setNativePtt(false, "vrkey");
            toastIfBackground("喊话结束");
            return;
        }

        Log.w(TAG, "长按 → 开始喊话（按住说话 · 松手结束，60 秒上限兜底）"
                + " 松手监视=" + (HardKeyBinderMonitor.isReady()
                        ? "binder(直连)" : VrKeyUpMonitor.status()));
        /* 2026-12-07 定稿：前台时不再弹文字 toast——页面左侧圆形喊话键会同步
           变红/呼吸，用户不需要看提示。后台仍保留结束 toast（见 onKeyUp）。 */
        TalkHost.setNativePtt(true, "vrkey");
        /* 松手监视拿不到（没开 USB 调试 / 授权被清）时，用「说完停顿 1.6 秒」
           自动收尾——否则只能等 60 秒硬超时，别人车上等于每次喊话都卡满 60 秒。
           监视在线时这个参数不生效（BallTalk 自己判断），松开即停。 */
        BallTalk.begin(APP, new BallTalk.Listener() {
            @Override public void onTalkState(boolean talkingNow, String msg) {
                Log.w(TAG, "回调 talking=" + talkingNow + " msg=" + msg);
                if (!talkingNow) {
                    TalkHost.setNativePtt(false, "vrkey");
                    if (msg != null && !msg.contains("已结束")) toast(APP, msg);
                }
            }
        }, 1600);
        MAIN.removeCallbacks(TIMEOUT);
        MAIN.postDelayed(TIMEOUT, SAFETY_MS);
    }

    /** 松手回调（Binder 直连 / ADB logcat 两条监视共用，幂等）：action=3 松开且正在喊话 → 立即收尾 */
    static void onKeyUp() {
        if (BallTalk.CURRENT == null) return;
        Log.w(TAG, "松手 → 结束喊话");
        MAIN.removeCallbacks(TIMEOUT);
        BallTalk.endCurrent();
        TalkHost.setNativePtt(false, "vrkey");
        /* App 前台时按钮已经从红变回原样，再弹「喊话结束」是重复信息；
           后台看不到按钮，必须弹这一下，否则用户不知道已经停了。 */
        toastIfBackground("喊话结束");
    }

    static void stopCurrent() {
        MAIN.removeCallbacks(TIMEOUT);
        BallTalk.endCurrent();
        TalkHost.setNativePtt(false, "vrkey");
    }

    private static void toastIfBackground(String msg) {
        if (!BoardActivity.isForeground()) toast(APP, msg);
    }

    private static void toast(Context ctx, String msg) {
        if (ctx == null) return;
        try { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show(); }
        catch (Throwable ignore) { }
    }
}
