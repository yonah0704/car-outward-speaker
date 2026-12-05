package com.car.talk;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;

/**
 * 声学回路标定（只用于排障，正式流程不调用）。
 *
 * 往车外喇叭播一段 300Hz→3000Hz 的对数扫频，同时用车内麦克风把现场原样录下来，
 * 两份 PCM（下发字节 / 麦克风原始字节）一起落盘，回电脑做匹配滤波与反卷积可得：
 *   - 真实声学延迟（wave 起播 + 空气/车身传播）
 *   - 冲激响应的能量集中度：是「一两个抽头」还是「上百毫秒混响」
 *   - 每个频段的衰减量 —— 环路增益的直接依据
 *
 * 之前四轮 AEC 全靠推演，这个测试就是为了把这些量测出来。
 */
public class TwinTest {

    private static final String TAG = "TwinTest";

    /**
     * @param dir      落盘目录
     * @param sentPcm  真正下发给喇叭的 PCM（8k 单声道 s16le）
     * @param play     播放下发内容的动作（阻塞到播完）
     * @param rate     采样率
     * @param seconds  录音总时长
     */
    public static void run(final File dir, final byte[] sentPcm,
                           final Runnable play, final int rate, final int seconds) {
        final int minBuf = AudioRecord.getMinBufferSize(rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            Log.w(TAG, "TWIN 失败：getMinBufferSize=" + minBuf);
            return;
        }

        final AudioRecord rec;
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, rate));
        } catch (Exception e) {
            Log.w(TAG, "TWIN 失败：AudioRecord 构造 " + e);
            return;
        }
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "TWIN 失败：AudioRecord 未初始化");
            try { rec.release(); } catch (Exception ignore) { }
            return;
        }

        final long t0 = System.currentTimeMillis();
        rec.startRecording();

        // 先录 1.2 秒底噪，再出声，方便后台估计噪声门与「回声尾巴」
        Thread player = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(1200); } catch (InterruptedException ignore) { }
                Log.w(TAG, "TWIN 开始播放 T=" + (System.currentTimeMillis() - t0) + "ms");
                try {
                    play.run();
                    Log.w(TAG, "TWIN 播放返回 T=" + (System.currentTimeMillis() - t0) + "ms");
                } catch (Exception e) {
                    Log.w(TAG, "TWIN 播放失败=" + e);
                }
            }
        }, "twin-play");
        player.start();

        ByteArrayOutputStream buf = new ByteArrayOutputStream(rate * 2 * seconds);
        byte[] chunk = new byte[rate * 2 / 10];      // 100ms
        final long deadline = t0 + seconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            int n = rec.read(chunk, 0, chunk.length);
            if (n > 0) buf.write(chunk, 0, n);
        }
        try { rec.stop(); } catch (Exception ignore) { }
        try { rec.release(); } catch (Exception ignore) { }
        try { player.join(15000); } catch (InterruptedException ignore) { }

        byte[] mic = buf.toByteArray();
        try {
            File m = new File(dir, "twin_mic.raw");
            File r = new File(dir, "twin_ref.raw");
            writeRaw(m, mic);
            writeRaw(r, sentPcm);
            Log.w(TAG, "TWIN 完成 麦克风=" + mic.length + "B 参考=" + sentPcm.length
                    + "B rate=" + rate + " 开始播放T=约1200ms 目录=" + dir);
        } catch (Exception e) {
            Log.w(TAG, "TWIN 落盘失败=" + e);
        }
    }

    private static void writeRaw(File f, byte[] b) throws Exception {
        FileOutputStream os = new FileOutputStream(f);
        os.write(b);
        os.close();
    }
}
