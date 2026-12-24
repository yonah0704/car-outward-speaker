package com.car.talk;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 音效库：车机上存的所有「已上传音效」+ 第二列的 9 个槽位。
 *
 * 为什么单独一个类：TalkHost 已经够长了（1200 行），而这里是一条独立的数据管线 ——
 * 「音频文件进 → 统一成 8k/单声道/16bit PCM → 落盘 → 出现在界面 → 绑到某个格子」。
 * 上传通道（HTTP）和界面（WebView）都只是它的两个入口，不该混在通道代码里。
 *
 * 存储布局（全部在 App 私有目录，不需要任何存储权限）：
 *   files/lib/&lt;id&gt;.pcm      统一格式后的裸 PCM（8k/16bit/mono）
 *   files/lib/index.json     [{id,name}, ...]，顺序即界面顺序
 *   SharedPreferences("slots")  slot0..slot8 → 音效 id
 *
 * 为什么不存原始 WAV：车外通道固定 8k，存原件每次播放都要重采样 + 解析；
 * 而且原始 WAV 动辄几 MB，9 个槽位的库很容易把车机存储撑爆。
 * 统一转一次，播放时是纯字节拷贝，也顺便把「导入时的格式错误」挡在门外。
 */
public class SoundLib {
    private static final String TAG = "SoundLib";
    /** 槽位数量 = 第二列的格子数（3×3） */
    public static final int SLOTS = 9;
    /** 单条时长上限（秒）。喊话音效不是音乐，超过 60 秒没有实际用途，还会拖慢上传 */
    private static final double MAX_SEC = 60.0;

    public static class Sound {
        public String id;
        public String name;
        public byte[] pcm;
        public double dur;
        /** 64 点归一化包络，state 每 4 秒拉一次，不能每次重算 */
        public JSONArray wave;

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("duration", Math.round(dur * 100) / 100.0);
            o.put("wave", wave == null ? new JSONArray() : wave);
            return o;
        }
    }

    /** 一套九格方案：可保存多套（如「日常 / 停车场 / 高速」）一键切换 */
    public static class Profile {
        public String id;
        public String name;
        public String[] slots = new String[SLOTS];
    }

    private final File dir;
    private final SharedPreferences sp;
    private final List<Sound> list = new ArrayList<Sound>();
    private final List<Profile> profiles = new ArrayList<Profile>();
    private String activeId = "default";
    private int seq = 0;

    public SoundLib(Context c) {
        dir = new File(c.getFilesDir(), "lib");
        if (!dir.exists()) dir.mkdirs();
        sp = c.getSharedPreferences("slots", Context.MODE_PRIVATE);
        loadProfiles();
        load();
    }

    private Profile active() {
        for (Profile p : profiles) if (p.id.equals(activeId)) return p;
        if (profiles.isEmpty()) {
            Profile p = new Profile();
            p.id = "default"; p.name = "默认方案";
            profiles.add(p);
        }
        activeId = profiles.get(0).id;
        return profiles.get(0);
    }

    // ================================================================
    // 读
    // ================================================================

    public synchronized List<Sound> all() { return list; }

    public synchronized Sound byId(String id) {
        if (id == null) return null;
        for (Sound s : list) if (s.id.equals(id)) return s;
        return null;
    }

    public synchronized String slotOf(int i) {
        return (i < 0 || i >= SLOTS) ? null : active().slots[i];
    }

    /** 槽位对应的音效；槽位空着或音效已被删除都返回 null */
    public synchronized Sound soundOfSlot(int i) {
        return byId(slotOf(i));
    }

    /** 第一个非空槽位的音效，悬浮球「没选就播一个」时用 */
    public synchronized Sound firstBound() {
        String[] cur = active().slots;
        for (int i = 0; i < SLOTS; i++) {
            Sound s = byId(cur[i]);
            if (s != null) return s;
        }
        return null;
    }

    public synchronized JSONArray libraryJson() {
        JSONArray a = new JSONArray();
        for (Sound s : list) {
            try { a.put(s.toJson()); } catch (Exception ignore) { }
        }
        return a;
    }

    public synchronized JSONArray slotsJson() {
        JSONArray a = new JSONArray();
        for (int i = 0; i < SLOTS; i++) a.put(byId(slotOf(i)) == null ? JSONObject.NULL : slotOf(i));
        return a;
    }

    // ================================================================
    // 写
    // ================================================================

    /** 绑定当前方案的槽位。id 为 null 或空 = 清空该格 */
    public synchronized boolean bind(int index, String id) {
        if (index < 0 || index >= SLOTS) return false;
        if (id != null && byId(id) == null) return false;
        active().slots[index] = id;
        mirrorActiveSlots();
        saveProfiles();
        return true;
    }

    // ================================================================
    // 多套方案（一键切换九格绑定，音效库本体共用）
    // ================================================================

    public synchronized JSONArray profilesJson() {
        JSONArray a = new JSONArray();
        for (Profile p : profiles) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("name", p.name);
                o.put("active", p.id.equals(activeId));
                JSONArray sl = new JSONArray();
                for (int i = 0; i < SLOTS; i++) sl.put(byId(p.slots[i]) == null ? JSONObject.NULL : p.slots[i]);
                o.put("slots", sl);
                a.put(o);
            } catch (Exception ignore) { }
        }
        return a;
    }

    public synchronized String activeProfileId() { return active().id; }

    public synchronized boolean useProfile(String id) {
        for (Profile p : profiles) {
            if (p.id.equals(id)) {
                activeId = id;
                mirrorActiveSlots();
                sp.edit().putString("active_profile", activeId).apply();
                return true;
            }
        }
        return false;
    }

    /** 把当前九格另存为新方案并立即切过去 */
    public synchronized Profile saveProfileAs(String name) {
        Profile p = new Profile();
        p.id = "p" + System.currentTimeMillis() + "_" + (seq++);
        p.name = cleanProfileName(name);
        System.arraycopy(active().slots, 0, p.slots, 0, SLOTS);
        profiles.add(p);
        activeId = p.id;
        saveProfiles();
        mirrorActiveSlots();
        sp.edit().putString("active_profile", activeId).apply();
        return p;
    }

    public synchronized boolean renameProfile(String id, String name) {
        for (Profile p : profiles) {
            if (p.id.equals(id)) { p.name = cleanProfileName(name); saveProfiles(); return true; }
        }
        return false;
    }

    /** 删除方案；至少保留一套，且不允许删当前激活的唯一方案 */
    public synchronized boolean deleteProfile(String id) {
        if (profiles.size() <= 1) return false;
        Profile target = null;
        for (Profile p : profiles) if (p.id.equals(id)) { target = p; break; }
        if (target == null) return false;
        profiles.remove(target);
        if (activeId.equals(id)) {
            activeId = profiles.get(0).id;
            mirrorActiveSlots();
            sp.edit().putString("active_profile", activeId).apply();
        }
        saveProfiles();
        return true;
    }

    /**
     * 导入一个 WAV（原始字节）。已经是 8k/16bit/mono 的直接存，其余统一转换。
     *
     * @param name 原始文件名，用来做显示名（去掉扩展名、限长）
     */
    public synchronized Sound add(String name, byte[] wav) throws Exception {
        if (wav == null || wav.length < 44) throw new Exception("文件太小，不是 WAV");
        if (wav[0] != 'R' || wav[1] != 'I' || wav[2] != 'F' || wav[3] != 'F')
            throw new Exception("不是 WAV 文件（只支持 WAV / PCM）");

        int[] info = TalkHost.parseWav(wav);          // {rate, bits, ch, off, len}
        int rate = info[0], bits = info[1], ch = info[2], off = info[3], len = info[4];
        if (len <= 0) throw new Exception("WAV 里没有音频数据");
        if (bits != 16) throw new Exception("只支持 16-bit PCM（当前 " + bits + " bit）");

        byte[] pcm = new byte[len];
        System.arraycopy(wav, off, pcm, 0, len);
        if (ch == 2) pcm = TalkHost.stereoToMono(pcm);
        else if (ch != 1) throw new Exception("只支持单/双声道（当前 " + ch + "）");
        if (rate != TalkHost.RATE) pcm = TalkHost.resample(pcm, rate, TalkHost.RATE);

        double dur = pcm.length / 2.0 / TalkHost.RATE;
        if (dur < 0.15) throw new Exception("太短了（" + String.format(java.util.Locale.US, "%.2f", dur) + "s）");
        if (dur > MAX_SEC) throw new Exception("太长了（"
                + String.format(java.util.Locale.US, "%.0f", dur) + "s，上限 " + (int) MAX_SEC + "s）");

        Sound s = new Sound();
        s.id = newId();
        s.name = cleanName(name);
        s.pcm = pcm;
        s.dur = dur;
        s.wave = envelope(pcm, 64);

        writePcm(s.id, pcm);
        list.add(s);
        saveIndex();
        Log.w(TAG, "导入音效 " + s.id + " " + s.name + " " + String.format(java.util.Locale.US, "%.2fs", dur));
        return s;
    }

    public synchronized boolean delete(String id) {
        Sound s = byId(id);
        if (s == null) return false;
        list.remove(s);
        for (Profile p : profiles) {
            for (int i = 0; i < SLOTS; i++) {
                if (id.equals(p.slots[i])) p.slots[i] = null;
            }
        }
        mirrorActiveSlots();
        saveProfiles();
        new File(dir, id + ".pcm").delete();
        saveIndex();
        return true;
    }

    public synchronized boolean rename(String id, String name) {
        Sound s = byId(id);
        if (s == null) return false;
        s.name = cleanName(name);
        saveIndex();
        return true;
    }

    // ================================================================
    // 落盘
    // ================================================================

    private String newId() {
        /* 时间戳 + 序号：同一毫秒内连传两个文件也不会撞 */
        return "s" + System.currentTimeMillis() + "_" + (seq++);
    }

    private static String cleanName(String raw) {
        String n = raw == null ? "" : raw.trim();
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) n = n.substring(slash + 1);
        int dot = n.lastIndexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        n = n.replaceAll("[\\r\\n\\t]", " ").trim();
        if (n.length() == 0) n = "未命名音效";
        if (n.length() > 24) n = n.substring(0, 24);
        return n;
    }

    private void writePcm(String id, byte[] pcm) throws Exception {
        File f = new File(dir, id + ".pcm");
        FileOutputStream fo = new FileOutputStream(f);
        try { fo.write(pcm); } finally { fo.close(); }
    }

    private static String cleanProfileName(String raw) {
        String n = raw == null ? "" : raw.replaceAll("[\\r\\n\\t]", " ").trim();
        if (n.length() == 0) n = "新方案";
        if (n.length() > 12) n = n.substring(0, 12);
        return n;
    }

    /** 兼容旧版：把当前生效方案的九格镜像写回 slot0..8 */
    private void mirrorActiveSlots() {
        String[] cur = active().slots;
        SharedPreferences.Editor e = sp.edit();
        for (int i = 0; i < SLOTS; i++) e.putString("slot" + i, cur[i] == null ? "" : cur[i]);
        e.apply();
    }

    private void loadProfiles() {
        String raw = sp.getString("profiles", "");
        if (raw != null && raw.length() > 0) {
            try {
                JSONArray a = new JSONArray(raw);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o == null) continue;
                    Profile p = new Profile();
                    p.id = o.optString("id", "");
                    if (p.id.length() == 0) continue;
                    p.name = cleanProfileName(o.optString("name", "方案"));
                    JSONArray sl = o.optJSONArray("slots");
                    if (sl != null) {
                        for (int k = 0; k < SLOTS && k < sl.length(); k++) {
                            String v = sl.optString(k, "");
                            p.slots[k] = (v == null || v.length() == 0) ? null : v;
                        }
                    }
                    profiles.add(p);
                }
            } catch (Exception e) {
                Log.w(TAG, "解析方案失败: " + e);
                profiles.clear();
            }
        }
        if (profiles.isEmpty()) {
            /* 老版本迁移：slot0..8 变成「默认方案」，老用户绑定不丢 */
            Profile p = new Profile();
            p.id = "default";
            p.name = "默认方案";
            for (int i = 0; i < SLOTS; i++) {
                String v = sp.getString("slot" + i, "");
                p.slots[i] = (v == null || v.length() == 0) ? null : v;
            }
            profiles.add(p);
            activeId = "default";
            saveProfiles();
        } else {
            String aid = sp.getString("active_profile", "");
            boolean found = false;
            for (Profile p : profiles) if (p.id.equals(aid)) { found = true; break; }
            activeId = found ? aid : profiles.get(0).id;
        }
    }

    private void saveProfiles() {
        try {
            JSONArray a = new JSONArray();
            for (Profile p : profiles) {
                JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("name", p.name);
                JSONArray sl = new JSONArray();
                for (int i = 0; i < SLOTS; i++) sl.put(p.slots[i] == null ? "" : p.slots[i]);
                o.put("slots", sl);
                a.put(o);
            }
            sp.edit().putString("profiles", a.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "保存方案失败: " + e);
        }
    }

    private void saveIndex() {
        try {
            JSONArray a = new JSONArray();
            for (Sound s : list) {
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("name", s.name);
                a.put(o);
            }
            File f = new File(dir, "index.json");
            FileOutputStream fo = new FileOutputStream(f);
            try { fo.write(a.toString().getBytes("UTF-8")); } finally { fo.close(); }
        } catch (Exception e) {
            Log.w(TAG, "保存索引失败: " + e);
        }
    }

    private void load() {
        try {
            File idx = new File(dir, "index.json");
            if (!idx.exists()) return;
            byte[] b = readAll(idx);
            JSONArray a = new JSONArray(new String(b, "UTF-8"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                File f = new File(dir, id + ".pcm");
                if (id.length() == 0 || !f.exists()) continue;
                byte[] pcm = readAll(f);
                Sound s = new Sound();
                s.id = id;
                s.name = o.optString("name", "未命名音效");
                s.pcm = pcm;
                s.dur = pcm.length / 2.0 / TalkHost.RATE;
                s.wave = envelope(pcm, 64);
                list.add(s);
            }
            Log.w(TAG, "载入音效库 " + list.size() + " 条");
        } catch (Exception e) {
            Log.w(TAG, "载入音效库失败: " + e);
        }
    }

    private static byte[] readAll(File f) throws Exception {
        long n = f.length();
        if (n <= 0 || n > 32L * 1024 * 1024) throw new Exception("文件大小异常: " + n);
        byte[] out = new byte[(int) n];
        InputStream in = new FileInputStream(f);
        try {
            int off = 0;
            while (off < out.length) {
                int r = in.read(out, off, out.length - off);
                if (r < 0) break;
                off += r;
            }
        } finally { in.close(); }
        return out;
    }

    /** 每段峰值归一化到 0~1，供页面画真实波形（与 TalkHost.envelope 同口径） */
    static JSONArray envelope(byte[] pcm, int bars) {
        JSONArray a = new JSONArray();
        int n = pcm == null ? 0 : pcm.length / 2;
        if (n <= 0) return a;
        int per = Math.max(1, n / bars);
        int[] peak = new int[bars];
        int max = 1;
        for (int b = 0; b < bars; b++) {
            int from = b * per;
            int to = Math.min(n, from + per);
            int pk = 0;
            for (int i = from; i < to; i++) {
                int v = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
                if (v < 0) v = -v;
                if (v > pk) pk = v;
            }
            peak[b] = pk;
            if (pk > max) max = pk;
        }
        /* Android 的 JSONArray.put(double) 声明了 JSONException，这里逐个 put 包一层；
           出问题就把该点写成 0，波形画出来是平的，不影响播放 */
        for (int b = 0; b < bars; b++) {
            try { a.put(Math.round(peak[b] * 100.0 / max) / 100.0); }
            catch (Exception e) { try { a.put(0.0); } catch (Exception ignore) { } }
        }
        return a;
    }
}
