package com.car.talk;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.AsyncTask;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 车外喊话：按住按钮开始说话 → 约 1 秒后车外同步播放 → 按住期间持续播 → 松开即停。
 *
 * 与旧的「点击录 2.5 秒再整段上传播放」区别：
 *   - 录音线程连续采集，按 CHUNK_MS 切片，DSP 处理后入有界队列
 *   - 流水线线程串行把每片送 QNX 播放，积压时丢最旧分片（保实时，不越拖越久）
 *   - 松手清空队列并立即收尾，不等待整段回放
 *   - 若实时通道连不上，自动降级为「松开后一次性上传播放」的已验证批量链路
 *
 * 只保留「车外喊话」与「播放预设音」两个功能。
 */
public class MainActivity extends Activity {
    private static final String TAG = "MainActivity";
    private static final int REQ_RECORD = 1;
    private static final int SAMPLE_RATE = LiveTalk.SAMPLE_RATE;
    private static final int MODE_BATCH = 3;
    private static final byte[] END = new byte[0];
    private static final int COLOR_NORMAL = 0xFF2196F3;
    private static final int COLOR_PRESSED = 0xFF1565C0;

    private TextView status;
    private Button btnTalk, btnPreset;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(LiveTalk.MAX_QUEUE);
    private final ByteArrayOutputStream batch = new ByteArrayOutputStream();

    private volatile boolean holding = false;
    private volatile boolean stopFlag = false;
    private volatile int mode = 0;            // 0=连接中 1/2=实时 3=批量降级
    private volatile long downMs;
    private volatile long upMs;
    private volatile StreamDsp dsp;
    private volatile LiveTalk live;
    private volatile Thread recThread, pipeThread, startThread;
    private volatile boolean timerRunning = false;
    private volatile int sessionId = 0;      // 防止快速连按时旧会话的线程污染新会话

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main);
        status = (TextView) findViewById(R.id.status);
        btnTalk = (Button) findViewById(R.id.btnTalk);
        btnPreset = (Button) findViewById(R.id.btnPreset);

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD);
        }

        btnTalk.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                int action = e.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) { onPressDown(); return true; }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    onPressUp(); return true;
                }
                return true;   // 消费全部事件，避免退化成 click
            }
        });

        btnPreset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!holding) new TalkTask().execute(buildPresetWav());
            }
        });
    }

    // ------------------------------------------------------------------
    // 长按交互
    // ------------------------------------------------------------------

    private void onPressDown() {
        if (holding) return;
        holding = true;
        stopFlag = false;
        mode = 0;
        queue.clear();
        synchronized (batch) { batch.reset(); }
        dsp = new StreamDsp(SAMPLE_RATE);
        live = null;
        downMs = System.currentTimeMillis();

        btnTalk.setBackgroundColor(COLOR_PRESSED);
        btnPreset.setEnabled(false);
        setStatus("● 正在喊话 0.0s · 连接中…");
        startTimer();

        // 连接 QNX（可能耗时 1~2 秒），成功后再启动流水线消费
        final int sid = ++sessionId;
        startThread = new Thread(new Runnable() {
            @Override public void run() {
                LiveTalk s = new LiveTalk();
                try {
                    mode = s.start();
                    // 若这段时间内用户已松手或又按了一次，不要再开播，直接收掉连接
                    if (stopFlag || sid != sessionId) { s.stop(); return; }
                    live = s;
                    pipeThread = new Thread(new Runnable() {
                        @Override public void run() { pipelineLoop(); }
                    }, "cartalk-pipe");
                    pipeThread.start();
                } catch (Exception e) {
                    Log.w(TAG, "实时通道不可用，降级批量: " + e.getMessage());
                    mode = MODE_BATCH;
                    s.stop();
                    postStatus("实时通道未就绪，已切换为松手后播放");
                }
            }
        }, "cartalk-start");
        startThread.start();

        // 录音不等连接，立刻开始，避免丢掉用户开口的第一句
        recThread = new Thread(new Runnable() {
            @Override public void run() { recordLoop(); }
        }, "cartalk-rec");
        recThread.start();
    }

    private void onPressUp() {
        if (!holding) return;
        holding = false;
        stopFlag = true;
        upMs = System.currentTimeMillis();
        stopTimer();
        btnTalk.setBackgroundColor(COLOR_NORMAL);
        final double seconds = (upMs - downMs) / 1000.0;
        postStatus("已松开 (" + String.format("%.1f", seconds) + "s) · 正在收尾…");

        // 收尾放后台，避免阻塞 UI 触摸响应
        new Thread(new Runnable() {
            @Override public void run() { finishSession(); }
        }, "cartalk-finish").start();
    }

    private void finishSession() {
        joinQuiet(recThread, 4000);
        joinQuiet(startThread, 6000);   // 连接可能还在建立，等它给出结论
        if (mode == MODE_BATCH) {
            byte[] raw;
            synchronized (batch) { raw = batch.toByteArray(); }
            if (raw.length == 0) {
                postStatus("未录到声音");
                ui.post(new Runnable() {
                    @Override public void run() { btnPreset.setEnabled(true); }
                });
                return;
            }
            final byte[] pcm = WavUtil.enhance(raw, SAMPLE_RATE, WavUtil.LEVEL_STD);
            final byte[] wav = WavUtil.pcmToWav(pcm, SAMPLE_RATE);
            saveDiag(raw, "/sdcard/cartalk_raw.wav");
            saveDiag(pcm, "/sdcard/cartalk_enh.wav");
            ui.post(new Runnable() {
                @Override public void run() {
                    setStatus("已松开 · 正在上传播放…");
                    new TalkTask().execute(wav);
                }
            });
        } else {
            // 松手不再接收新分片，但已录到的分片全部推完再停（保住最后半句）
            while (!queue.offer(END)) queue.poll();
            joinQuiet(pipeThread, 20000);
            LiveTalk s = live;
            if (s != null) s.stop();              // 幂等：确保连接一定被关掉
            String tail = (s == null) ? "通道未就绪" : s.stats();
            postStatus("✓ 喊话结束（按住 " + String.format("%.1f", (upMs - downMs) / 1000.0)
                    + "s）· " + tail);
            ui.post(new Runnable() {
                @Override public void run() { btnPreset.setEnabled(true); }
            });
        }
    }

    // ------------------------------------------------------------------
    // 录音：连续采集 → 定长分片 → 流式 DSP → 有界队列
    // ------------------------------------------------------------------

    private void recordLoop() {
        AudioRecord rec = null;
        try {
            int bufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (bufSize <= 0) bufSize = 640;
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 4);
            rec.startRecording();
            byte[] buf = new byte[Math.max(640, bufSize)];
            ByteArrayOutputStream acc = new ByteArrayOutputStream();
            final int need = LiveTalk.chunkBytes();

            while (!stopFlag) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;

                // 无论实时还是降级，都留一份整段 PCM，保证降级时数据完整
                synchronized (batch) { batch.write(buf, 0, n); }
                acc.write(buf, 0, n);

                while (acc.size() >= need) {
                    byte[] all = acc.toByteArray();
                    byte[] chunk = Arrays.copyOf(all, need);
                    acc.reset();
                    if (all.length > need) acc.write(all, need, all.length - need);
                    StreamDsp d = dsp;
                    enqueue(d == null ? chunk : d.process(chunk));
                }
            }
            rec.stop();

            // 尾片不足一片：补静音成完整片，避免最后半句尾巴被丢
            if (acc.size() > 0 && mode != MODE_BATCH) {
                byte[] chunk = Arrays.copyOf(acc.toByteArray(), LiveTalk.chunkBytes());
                StreamDsp d = dsp;
                enqueue(d == null ? chunk : d.process(chunk));
            }
        } catch (Exception e) {
            Log.e(TAG, "录音异常 " + e);
        } finally {
            if (rec != null) { try { rec.stop(); } catch (Exception ignore) {} rec.release(); }
        }
    }

    /** 队列满时丢最旧分片：宁可漏一点，也不让车外越拖越久 */
    private void enqueue(byte[] chunk) {
        while (!queue.offer(chunk)) {
            queue.poll();
        }
    }

    private void pipelineLoop() {
        LiveTalk s = live;
        while (true) {
            byte[] c;
            try { c = queue.take(); }
            catch (InterruptedException e) { break; }
            if (c.length == 0) break;             // END 哨兵 → 松手立即停
            if (s == null) break;
            try { s.push(c); }
            catch (Exception e) { Log.w(TAG, "流水线中断: " + e.getMessage()); break; }
        }
        if (s != null) s.stop();
    }

    // ------------------------------------------------------------------
    // 状态显示
    // ------------------------------------------------------------------

    private void setStatus(String s) { status.setText(s); }

    private void postStatus(final String s) {
        ui.post(new Runnable() {
            @Override public void run() { setStatus(s); }
        });
    }

    private void startTimer() {
        timerRunning = true;
        ui.post(new Runnable() {
            @Override public void run() {
                if (!timerRunning) return;
                double t = (System.currentTimeMillis() - downMs) / 1000.0;
                String m = mode == 0 ? "连接中" : (mode == MODE_BATCH ? "降级模式"
                        : (mode == LiveTalk.MODE_LIVE_ESCAPE ? "实时·紧凑" : "实时·保真"));
                int backlog = queue.size();
                LiveTalk s = live;
                setStatus("● 正在喊话 " + String.format("%.1f", t) + "s · " + m
                        + (backlog > 1 ? " · 积压" + backlog : "")
                        + " · 已播" + (s == null ? 0 : s.playedCount()) + "片");
                ui.postDelayed(this, 200);
            }
        });
    }

    private void stopTimer() { timerRunning = false; }

    // ------------------------------------------------------------------
    // 内置 1 秒测试音 + 降级用的批量链路（沿用已实车验证的实现）
    // ------------------------------------------------------------------

    private byte[] buildPresetWav() {
        int frames = SAMPLE_RATE;
        byte[] pcm = new byte[frames * 2];
        int idx = 0;
        int[][] seg = {{880, (int)(SAMPLE_RATE*0.35)}, {0, (int)(SAMPLE_RATE*0.15)},
                       {660, (int)(SAMPLE_RATE*0.35)}, {0, frames-(int)(SAMPLE_RATE*0.85)}};
        for (int[] s : seg) {
            int freq = s[0], count = Math.max(0, s[1]);
            for (int i = 0; i < count && idx < frames; i++, idx++) {
                short v = freq == 0 ? 0 : (short)(9000 * Math.sin(2*Math.PI*freq*i/SAMPLE_RATE));
                pcm[idx*2] = (byte)(v & 0xFF);
                pcm[idx*2+1] = (byte)((v >> 8) & 0xFF);
            }
        }
        return WavUtil.pcmToWav(pcm, SAMPLE_RATE);
    }

    private void saveDiag(byte[] pcm, String path) {
        try {
            java.io.FileOutputStream o = new java.io.FileOutputStream(path);
            o.write(WavUtil.pcmToWav(pcm, SAMPLE_RATE));
            o.close();
        } catch (Exception e) { Log.w(TAG, "诊断保存失败 " + e); }
    }

    /** 连接 QNX → 整段 hex 上传 → 车外播放（降级路径 / 预设音） */
    private class TalkTask extends AsyncTask<byte[], String, String> {
        @Override protected void onPreExecute() {
            btnPreset.setEnabled(false);
            setStatus("连接 QNX…");
        }

        @Override protected String doInBackground(byte[]... params) {
            QnxClient q = new QnxClient();
            try {
                q.connect();
                q.uploadAndPlayOnce(params[0], new QnxClient.Progress() {
                    @Override public void onProgress(String msg) { publishProgress(msg); }
                });
                q.close();
                return "OK";
            } catch (Exception e) {
                q.close();
                return "失败: " + e.getMessage();
            }
        }

        @Override protected void onProgressUpdate(String... v) { setStatus(v[0]); }

        @Override protected void onPostExecute(String r) {
            btnPreset.setEnabled(true);
            setStatus(r.equals("OK") ? "✓ 已播放，请听车外" : r);
        }
    }

    private static void joinQuiet(Thread t, long ms) {
        if (t == null) return;
        try { t.join(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        if (code == REQ_RECORD && (grants.length == 0 || grants[0] != PackageManager.PERMISSION_GRANTED))
            Toast.makeText(this, "需要录音权限", Toast.LENGTH_LONG).show();
    }
}
