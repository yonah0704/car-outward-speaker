package com.car.talk;

import android.content.Context;
import android.util.Log;
import android.view.KeyEvent;
import android.view.InputDevice;
import android.view.View;

/**
 * 手柄后台收键的 1×1 透明窗口。
 *
 * 背景：车机 ROM 禁用了 AccessibilityService 的 FLAG_REQUEST_FILTER_KEY_EVENTS
 * （onKeyEvent 零调用），而 Activity.dispatchKeyEvent 只在 App 前台才有。
 * 用户实际是「开机只留悬浮球、不进界面」，所以需要一个常驻的可聚焦小窗口
 * 在系统分发按键前拿到手柄事件。
 *
 * 只处理 gamepad/joystick 源的手柄键；其它键（BACK/HOME/音量等）一律返回 false，
 * 交回系统正常处理，不干扰车机。
 */
final class PadKeyCatchView extends View {

    private static final String TAG = "PadKeyCatch";

    /** 探测开关：true 只打 log 不动作；正式版 false */
    static volatile boolean PROBE = false;

    /** 收到窗口外触摸时通知宿主：用户点了别的输入框，立刻让出键盘焦点 */
    interface OutsideListener { void onOutside(); }
    private OutsideListener outside;

    void setOutsideListener(OutsideListener l) { outside = l; }

    PadKeyCatchView(Context c) {
        super(c);
    }

    /**
     * 窗口带 NOT_TOUCH_MODAL|WATCH_OUTSIDE_TOUCH，用户点别的界面时这里会收到
     * ACTION_OUTSIDE（触摸本身仍交给后面的应用）。这是「键盘优先」判定的最快信号：
     * 一旦发生，立刻把收键窗改成 NOT_FOCUSABLE，输入法才能被输入框拿走焦点。
     */
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (e.getActionMasked() == android.view.MotionEvent.ACTION_OUTSIDE && outside != null) {
            outside.onOutside();
        }
        return super.dispatchTouchEvent(e);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int src = e.getSource();
        int key = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        Log.w(TAG, "KEY src=" + src + " dev=" + e.getDeviceId() + " key=" + key
                + "(" + KeyEvent.keyCodeToString(key) + ")"
                + " act=" + (down ? "DOWN" : "UP") + " rep=" + e.getRepeatCount());

        if (PROBE) return true;   // 探测期消费，避免 BACK 之类影响界面

        /* 2026-12-03：按键映射不再写死。手柄、蓝牙键盘、媒体键统一交给
           PadKeys 查表决定，学习模式下也由它收下目标键。
           未绑定的键返回 false，系统照常处理（BACK/HOME/音量由 PadKeys 直接放行）。 */
        return PadKeys.get(getContext()).handle(e);
    }
}
