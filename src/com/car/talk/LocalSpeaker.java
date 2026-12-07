package com.car.talk;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

/**
 * 演练模式的车内扬声器播放（2026-12-07）。
 *
 * 与车外通道互斥：切到演练只走这里（车内响、车外不响），
 * 切到车外只走 QnxClient（车外响、车内不响）。
 */
final class LocalSpeaker {
    private final AudioTrack track;

    LocalSpeaker(int rate) {
        int min = AudioTrack.getMinBufferSize(rate,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) min = rate / 2;
        track = new AudioTrack(AudioManager.STREAM_MUSIC, rate,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(min, rate), AudioTrack.MODE_STREAM, 0);
        track.play();
    }

    /** 流式分片：AudioTrack.write 是阻塞写，正好当背压，别丢片 */
    void write(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        int off = 0;
        while (off < pcm.length) {
            int n = track.write(pcm, off, pcm.length - off);
            if (n <= 0) break;
            off += n;
        }
    }

    /** 一次性播完整段 PCM（预设音效演练） */
    static void playOnce(byte[] pcm, int rate) {
        if (pcm == null || pcm.length == 0) return;
        LocalSpeaker s = new LocalSpeaker(rate);
        try {
            s.write(pcm);
            // 写完再等播放完，避免 AudioTrack 被提前释放造成尾音截断
            int ms = pcm.length * 1000 / (rate * 2);
            try { Thread.sleep(Math.max(50, ms)); } catch (InterruptedException ignore) { }
        } finally {
            s.stop();
        }
    }

    void stop() {
        try { track.stop(); } catch (Throwable ignore) { }
        try { track.release(); } catch (Throwable ignore) { }
    }
}
