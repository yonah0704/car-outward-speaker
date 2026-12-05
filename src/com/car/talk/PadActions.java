package com.car.talk;

import android.content.Context;
import android.util.Log;
import android.widget.Toast;

/**
 * 手柄按键 → 喊话/播放 的动作层。
 * 与悬浮球共用同一套 BallTalk（实时喊话）和 TalkHost（预设播放），音色、音量、门控一致。
 */
final class PadActions {

    private static final String TAG = "PadKey";

    /** L1/R1 按下开始喊话；BallTalk.begin 会复用正在跑的会话，重复按下不会开多条 */
    static void startTalk(Context ctx) {
        /* begin() 内部已处理「复用正在跑的会话」与「旧会话收尾时开新会话」，
           外层不拦重复 DOWN：无障碍服务的 e.getRepeatCount() 也已挡住系统自动重复。 */
        BallTalk t = BallTalk.begin(ctx, new BallTalk.Listener() {
            @Override public void onTalkState(boolean talkingNow, String msg) {
                if (!talkingNow) {
                    // BallTalk 的收尾回调里，「已结束」「通道未就绪」是快速连按时
                    // 旧会话正常结束的通知，不是失败，别弹 Toast 打扰行车。
                    // 真正的启动失败（如没麦克风权限）才提示。
                    boolean normalEnd = msg != null
                            && (msg.contains("已结束") || msg.contains("通道未就绪"));
                    Log.w(TAG, "手柄喊话回调: " + msg + (normalEnd ? "（正常收尾，忽略）" : ""));
                    if (!normalEnd) {
                        try { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show(); }
                        catch (Throwable ignore) { }
                    }
                } else {
                    Log.w(TAG, "手柄喊话已开始");
                }
            }
        });
        if (t == null) Log.w(TAG, "手柄喊话 begin 返回 null");
    }

    /** L1/R1 松开停止；BallTalk.end 有 stopFlag 防重入，多调一次无害 */
    static void endTalk() {
        BallTalk t = BallTalk.CURRENT;
        if (t != null) {
            Log.w(TAG, "手柄喊话松手收尾");
            t.end();
        }
    }

    /** A/B/X 点按播放第 0/1/2 格预设（兼容旧的自检入口） */
    static void playSlot(Context ctx, int slot) {
        playSound(ctx, "slot" + slot);
    }

    /**
     * 可配置音效键：content 既可以是 "slot:N"（跟随第 N 格），也可以是音效库里的 id。
     * 具体映射由 PadKeys 从 SharedPreferences 读，这里只负责执行。
     */
    static void playSound(Context ctx, String content) {
        if (content == null || content.length() == 0) {
            Log.w(TAG, "音效键未选音效，忽略");
            return;
        }
        /* 配置里写的是 "slot:N"（跟页面徽标同一套写法），doPlay 认的是 "slotN" */
        String target = content.startsWith("slot:")
                ? "slot" + content.substring(5) : content;
        Log.w(TAG, "快捷键播放预设 " + target);
        TalkHost.playPadContent(ctx, target);
    }

    private PadActions() { }
}
