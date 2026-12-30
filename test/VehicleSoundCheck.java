import com.car.talk.GearStateMachine;
import com.car.talk.IgnitionEventRouter;
import com.car.talk.IgnitionStateMachine;
import com.car.talk.PowerStateMachine;
import com.car.talk.VehicleSoundScheduler;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 车辆音效纯逻辑自检（标准 JVM，不依赖 Android / 车机）。
 *
 *   1) 合成场景：基线不触发、ON_ONLY 不触发、ON_IGNITED 触发一次、1s 去抖、
 *      ready 或 engine 任一、OFF 去抖、冷启动补播、pending 一次后清除、
 *      手动打开无 pending 不补播、通道忙丢弃。
 *   2) 回放 power-probe 实车 CSV（250ms 重建流），核对点火/熄火事件序列。
 */
public final class VehicleSoundCheck {
    private static int pass = 0, fail = 0;

    /**
     * R 档循环纯逻辑规则（与 TalkHost / VehicleSoundMonitor 中的实现保持一致）：
     * 总开关 && R 档音效开关 && 循环开关 && 已绑定音效 && 稳定档位 == R。
     * 抽成静态函数便于离线测试三种开关的组合。
     */
    static boolean rLoopWanted(boolean vsEnabled, String stableGear, boolean rGearOn,
                               boolean rLoopOn, boolean rBound) {
        return vsEnabled && "R".equals(stableGear) && rGearOn && rLoopOn && rBound;
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("[PASS] " + name + (detail.isEmpty() ? "" : " — " + detail)); }
        else { fail++; System.out.println("[FAIL] " + name + (detail.isEmpty() ? "" : " — " + detail)); }
    }

    /** 内存 pending 标记 */
    private static final class MemStore implements VehicleSoundScheduler.PendingStore {
        boolean pending;
        @Override public boolean isPending() { return pending; }
        @Override public void setPending(boolean p) { pending = p; }
    }

    private static final class Rig {
        final IgnitionEventRouter router = new IgnitionEventRouter();
        final MemStore store = new MemStore();
        final VehicleSoundScheduler sched;
        final List<String> played = new ArrayList<String>();
        boolean busy = false;
        Rig(boolean fromBoot) { sched = new VehicleSoundScheduler(store, fromBoot); }
        VehicleSoundScheduler.Action offer(long t, String pm, String en, String rd) {
            IgnitionEventRouter.Sample s = router.offer(t, pm, en, rd);
            VehicleSoundScheduler.Action a = sched.onSample(s, busy);
            if (a.isPlay()) played.add(a.type + "@" + t + (busy ? "(busy)" : ""));
            return a;
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("[1] 合成场景");
        // 手动打开 App，车辆已 ON 且 ready=1 持续：基线建立 + 1s 后 ON_IGNITED，但未武装，不播
        Rig r = new Rig(false);
        r.offer(0, "2", "0", "1");
        r.offer(250, "2", "0", "1");
        r.offer(500, "2", "0", "1");
        r.offer(750, "2", "0", "1");
        VehicleSoundScheduler.Action a = r.offer(1000, "2", "0", "1");
        check("手动启动时已在运行：不补播", r.played.isEmpty(), "played=" + r.played + " action=" + a);

        // 真实熄火：2→0 持续 500ms → PLAY_STOP + pending
        r.offer(1250, "0", "15", "0");
        r.offer(1500, "0", "15", "0");
        a = r.offer(1750, "0", "15", "0");
        check("熄火去抖 500ms 后 PLAY_STOP", VehicleSoundScheduler.PLAY_STOP.equals(a.type) && r.played.size() == 1, "a=" + a + " played=" + r.played);
        check("熄火后 pending=true", r.store.isPending() && r.sched.pending(), "pending=" + r.store.isPending());

        // 只通电（ON_ONLY）：不播
        r.offer(2000, "2", "0", "0");
        r.offer(2250, "2", "0", "0");
        a = r.offer(2500, "2", "0", "0");
        check("只通电 ON_ONLY 不播", r.played.size() == 1 && !a.isPlay(), "played=" + r.played);
        // ready=1 只闪一下（不足 1s）又回 0：不播
        r.offer(2750, "2", "0", "1");
        r.offer(3000, "2", "0", "1");
        r.offer(3250, "2", "0", "0");
        r.offer(3500, "2", "0", "0");
        check("ready 抖动不足 1s 不播", r.played.size() == 1, "played=" + r.played);
        // ready=1 连续 1s → PLAY_START，pending 清除，且只播一次
        r.offer(3750, "2", "0", "1");
        r.offer(4000, "2", "0", "1");
        r.offer(4250, "2", "0", "1");
        r.offer(4500, "2", "0", "1");
        a = r.offer(4750, "2", "0", "1");
        check("ready=1 连续 1s → PLAY_START", VehicleSoundScheduler.PLAY_START.equals(a.type) && r.played.size() == 2, "a=" + a + " played=" + r.played);
        check("补播后 pending 清除", !r.store.isPending(), "");
        r.offer(5000, "2", "0", "1");
        r.offer(10000, "2", "0", "1");
        check("同一点火周期不重复播", r.played.size() == 2, "played=" + r.played);

        // engine_state=2 单独也能触发（ready=0）
        Rig e = new Rig(false);
        e.offer(0, "0", "15", "0");
        e.offer(250, "2", "0", "0");
        e.offer(500, "2", "0", "0");
        e.offer(750, "2", "0", "0");
        e.offer(1000, "2", "2", "0");
        e.offer(1250, "2", "2", "0");
        e.offer(1500, "2", "2", "0");
        e.offer(1750, "2", "2", "0");
        a = e.offer(2000, "2", "2", "0");
        check("engine_state=2 连续 1s → PLAY_START", VehicleSoundScheduler.PLAY_START.equals(a.type) && e.played.size() == 1, "a=" + a + " played=" + e.played);

        // 冷启动（from_boot=true）：FIRST_READ ON + 最终 ON_IGNITED → 补播一次
        Rig b = new Rig(true);
        b.offer(0, "2", "0", "0");
        b.offer(250, "2", "0", "1");
        b.offer(500, "2", "0", "1");
        b.offer(750, "2", "0", "1");
        b.offer(1000, "2", "0", "1");
        a = b.offer(1250, "2", "0", "1");
        check("冷启动 FIRST_READ=ON 点火态 → PLAY_START 一次", VehicleSoundScheduler.PLAY_START.equals(a.type) && b.played.size() == 1, "a=" + a + " played=" + b.played);
        b.offer(1500, "2", "0", "1");
        check("冷启动补播只一次", b.played.size() == 1, "played=" + b.played);

        // 冷启动后车处于 OFF：清 pending、不补播
        Rig o = new Rig(true);
        o.store.pending = true;
        o.offer(0, "0", "15", "0");
        check("冷启动 FIRST_READ=OFF 清 pending 不播", !o.store.isPending() && o.played.isEmpty(), "played=" + o.played);

        // 通道忙：熄火事件仍置 pending，但不排队重试
        Rig busy = new Rig(false);
        busy.offer(0, "2", "0", "0");
        busy.busy = true;
        busy.offer(250, "0", "15", "0");
        busy.offer(500, "0", "15", "0");
        a = busy.offer(750, "0", "15", "0");
        check("通道忙时熄火丢弃、pending 仍置位", !a.isPlay() && "busy".equals(a.reason) && busy.store.isPending(), "a=" + a + " pending=" + busy.store.isPending());
        busy.busy = false;
        busy.offer(1000, "0", "15", "0");
        check("通道恢复后不重试旧事件", busy.played.isEmpty(), "played=" + busy.played);

        // 首次基线为 OFF，随后真实 ON→ON_IGNITED：要播
        Rig off = new Rig(false);
        off.offer(0, "0", "15", "0");
        off.offer(2500, "2", "0", "0");
        off.offer(3000, "2", "0", "0");
        off.offer(5000, "2", "0", "1");
        off.offer(5500, "2", "0", "1");
        off.offer(6000, "2", "0", "1");
        off.offer(6500, "2", "0", "1");
        a = off.offer(7000, "2", "0", "1");
        check("OFF 基线 → 真实上电点火 → PLAY_START 一次", off.played.size() == 1 && off.played.get(0).startsWith(VehicleSoundScheduler.PLAY_START), "played=" + off.played);

        System.out.println("\n[1b] 档位音效（GearStateMachine + 独立开关）");
        // 编码映射
        check("gear 3=P", "P".equals(GearStateMachine.classify("3")), GearStateMachine.classify("3"));
        check("gear 4=R", "R".equals(GearStateMachine.classify("4")), GearStateMachine.classify("4"));
        check("gear 0=N", "N".equals(GearStateMachine.classify("0")), GearStateMachine.classify("0"));
        check("gear 2=D", "D".equals(GearStateMachine.classify("2")), GearStateMachine.classify("2"));
        check("gear 5=M", "M".equals(GearStateMachine.classify("5")), GearStateMachine.classify("5"));
        check("gear -1 unknown", "".equals(GearStateMachine.classify("-1")), GearStateMachine.classify("-1"));
        check("gear null unknown", "".equals(GearStateMachine.classify((String) null)), "");

        // 基线不触发；稳定换挡 1s 后触发；中间值不触发
        GearStateMachine gm = new GearStateMachine();
        GearStateMachine.Step gs = gm.offer(0, "3", PowerStateMachine.ON);
        check("gear baseline P no event", gs.baseline && gs.changed && gs.event == null && "P".equals(gs.stable), "stable=" + gs.stable);
        // P→R 直接到位：候选 1s 后触发
        gs = gm.offer(250, "4", PowerStateMachine.ON);
        check("gear P->R candidate no event", !gs.changed && gs.event == null && "P".equals(gs.stable), "stable=" + gs.stable);
        gs = gm.offer(1000, "4", PowerStateMachine.ON);
        check("gear P->R held 750ms no event", !gs.changed && gs.event == null, "held=" + gs.heldMs);
        gs = gm.offer(1250, "4", PowerStateMachine.ON);
        check("gear P->R held 1s -> GEAR_R", gs.changed && "GEAR_R".equals(gs.event) && "R".equals(gs.stable), "event=" + gs.event);
        // 中间值 0（N）只停 250ms 又到 4：不触发 N
        gs = gm.offer(1500, "0", PowerStateMachine.ON);
        gs = gm.offer(1750, "4", PowerStateMachine.ON);
        check("gear transient N 250ms no event", !gs.changed && gs.event == null && "R".equals(gs.stable), "stable=" + gs.stable);
        // 稳定 N 1s 后触发
        gs = gm.offer(2000, "0", PowerStateMachine.ON);
        gs = gm.offer(3000, "0", PowerStateMachine.ON);
        check("gear R->N held 1s -> GEAR_N", gs.changed && "GEAR_N".equals(gs.event) && "N".equals(gs.stable), "event=" + gs.event);
        // 下电复位：下次上电第一次稳定档位只建基线
        gs = gm.offer(3250, "0", PowerStateMachine.OFF);
        check("gear power OFF resets", "".equals(gs.stable) && !gs.changed, "stable=" + gs.stable);
        gs = gm.offer(3500, "3", PowerStateMachine.ON);
        check("gear after power ON baseline P no event", gs.baseline && gs.event == null && "P".equals(gs.stable), "stable=" + gs.stable);

        // 调度器：独立开关
        Rig gr = new Rig(false);
        gr.offer(0, "2", "0", "0");
        gr.offer(250, "2", "0", "0");
        gr.offer(500, "2", "0", "0");
        GearStateMachine g2 = new GearStateMachine();
        GearStateMachine.Step s1 = g2.offer(0, "3", PowerStateMachine.ON);
        VehicleSoundScheduler.Action ga = gr.sched.onGear(s1, true, false);
        check("gear baseline never plays", !ga.isPlay(), "a=" + ga);
        GearStateMachine.Step s2 = g2.offer(250, "4", PowerStateMachine.ON);
        g2.offer(1000, "4", PowerStateMachine.ON);
        GearStateMachine.Step s3 = g2.offer(1250, "4", PowerStateMachine.ON);
        ga = gr.sched.onGear(s3, false, false);
        check("gear switch off -> no play", !ga.isPlay() && "gear_disabled".equals(ga.reason), "a=" + ga);
        ga = gr.sched.onGear(s3, true, false);
        check("gear switch on -> PLAY_GEAR", VehicleSoundScheduler.PLAY_GEAR.equals(ga.type) && "gear_R".equals(ga.reason), "a=" + ga);
        ga = gr.sched.onGear(s3, true, true);
        check("gear channel busy -> dropped", !ga.isPlay() && "busy".equals(ga.reason), "a=" + ga);

        System.out.println("\n[1c] R 档循环开关组合与 QNX 循环命令");
        check("R loop all on -> loop", rLoopWanted(true, "R", true, true, true), "");
        check("R loop vs off -> no loop", !rLoopWanted(false, "R", true, true, true), "");
        check("R loop gear off -> no loop", !rLoopWanted(true, "R", false, true, true), "");
        check("R loop switch off -> no loop", !rLoopWanted(true, "R", true, false, true), "");
        check("R loop unbound -> no loop", !rLoopWanted(true, "R", true, true, false), "");
        check("D gear even with loop on -> no loop", !rLoopWanted(true, "D", true, true, true), "");
        check("P gear -> no loop", !rLoopWanted(true, "P", true, true, true), "");
        check("R loop exited R -> stops", !rLoopWanted(true, "N", true, true, true), "");

        // QNX 循环 shell 命令：语法与标记（不依赖 QNX，仅检查构造与 sh -n）
        String ls = com.car.talk.QnxClient.buildLoopStartCommand("/usr/nfs_share/common/car_talk_loop_r.wav", 7);
        check("loop start command has loop mark", ls.contains("CT\"\"LOOP_\"\"7_$!"), ls);
        check("loop start command has wave args", ls.contains("/bin/wave " + com.car.talk.QnxClient.WAVE_ARGS), ls);
        String la = com.car.talk.QnxClient.buildLoopAliveCommand(1234, 8, 4);
        check("loop alive command has ALIVE/DEAD marks", la.contains("CT\"\"ALIVE_\"\"8") && la.contains("CT\"\"DEAD_\"\"8"), la);
        String lt = com.car.talk.QnxClient.buildLoopStopCommand(1234, 9);
        check("loop stop command kills pid", lt.contains("kill 1234") && lt.contains("CT\"\"STOP_\"\"9"), lt);
        check("loop uses own wav, not car_talk.wav", "/car_talk_loop_r.wav".equals(
                com.car.talk.QnxClient.loopRemote().substring(com.car.talk.QnxClient.loopRemote().lastIndexOf('/'))), com.car.talk.QnxClient.loopRemote());
        // 用本机 sh -n 做语法检查（QNX 是 POSIX sh，语法兼容；kill -0 也能跑）
        for (String[] pair : new String[][]{
                {"start", ls}, {"alive", la}, {"stop", lt}}) {
            Process pr = new ProcessBuilder("sh", "-n", "-c", pair[1]).redirectErrorStream(true).start();
            String out = readAll(pr.getInputStream());
            int code = pr.waitFor();
            check("loop " + pair[0] + " command sh -n syntax", code == 0, "exit=" + code + " " + out);
        }

        System.out.println("\n[2] 回放实车 CSV");
        String base = args.length > 0 ? args[0] : "test/fixtures";
        if (!base.endsWith("/")) base += "/";
        replay(base + "/power_20261230_045101_live.csv", false, 2, 2);
        replay(base + "/power_20261230_042846_live.csv", false, 2, 3);
        replay(base + "/power_20261230_034851.csv", false, 1, 1);
        replay(base + "/power_20261230_025827.csv", false, 0, 1);
        replay(base + "/power_20261230_031016.csv", true, 1, 0);

        System.out.println(fail == 0 ? "\nALL PASS (" + pass + ")" : "\nFAILURES=" + fail + " / " + (pass + fail));
        if (fail != 0) System.exit(1);
    }

    /** 回放 power-probe CSV：只取 3 个 key 的变化行，按 250ms 重建连续流。 */
    private static void replay(String path, boolean fromBoot, int expectStart, int expectStop) throws Exception {
        List<long[]> times = new ArrayList<long[]>();
        List<String[]> vals = new ArrayList<String[]>();
        BufferedReader r = new BufferedReader(new FileReader(path));
        try {
            String line = r.readLine();
            String[] h = splitCsv(line);
            int iEl = col(h, "elapsed_ms"), iKey = col(h, "key"), iRaw = col(h, "raw");
            while ((line = r.readLine()) != null) {
                String[] c = splitCsv(line);
                if (c.length <= Math.max(iEl, Math.max(iKey, iRaw))) continue;
                String k = strip(c[iKey]);
                if (!"car.basic.power_mode".equals(k) && !"car.basic.engine_state".equals(k)
                        && !"car.basic.driving_ready_state".equals(k)) continue;
                times.add(new long[]{Long.parseLong(strip(c[iEl]))});
                vals.add(new String[]{k, strip(c[iRaw])});
            }
        } finally { r.close(); }
        if (times.isEmpty()) { check(path, false, "no key rows"); return; }
        long t0 = times.get(0)[0], tEnd = times.get(times.size() - 1)[0];
        Map<String, String> cur = new HashMap<String, String>();
        IgnitionEventRouter router = new IgnitionEventRouter();
        MemStore store = new MemStore();
        VehicleSoundScheduler sched = new VehicleSoundScheduler(store, fromBoot);
        List<String> played = new ArrayList<String>();
        List<String> states = new ArrayList<String>();
        int idx = 0;
        String lastIgn = null;
        for (long t = t0; t <= tEnd + 2000; t += 250L) {
            while (idx < times.size() && times.get(idx)[0] <= t) {
                cur.put(vals.get(idx)[0], vals.get(idx)[1]);
                idx++;
            }
            IgnitionEventRouter.Sample s = router.offer(t - t0, cur.get("car.basic.power_mode"),
                    cur.get("car.basic.engine_state"), cur.get("car.basic.driving_ready_state"));
            VehicleSoundScheduler.Action a = sched.onSample(s, false);
            if (a.isPlay()) played.add(a.type + "@" + ((t - t0) / 1000.0) + "s");
            if (s.ignition != null && !s.ignition.equals(lastIgn)) {
                states.add(s.ignition + "@" + ((t - t0) / 1000.0) + "s");
                lastIgn = s.ignition;
            }
        }
        int start = 0, stop = 0;
        for (String p : played) {
            if (p.startsWith(VehicleSoundScheduler.PLAY_START)) start++;
            if (p.startsWith(VehicleSoundScheduler.PLAY_STOP)) stop++;
        }
        System.out.println("  " + path.substring(path.lastIndexOf('/') + 1) + " fromBoot=" + fromBoot);
        System.out.println("    ignition: " + states);
        System.out.println("    played:   " + played);
        check(path.substring(path.lastIndexOf('/') + 1) + " 事件序列",
                start == expectStart && stop == expectStop,
                "start=" + start + "/" + expectStart + " stop=" + stop + "/" + expectStop + " played=" + played);
    }

    private static int col(String[] h, String name) {
        for (int i = 0; i < h.length; i++) if (name.equals(strip(h[i]))) return i;
        return -1;
    }

    private static String strip(String s) { return s == null ? "" : s.replace("\"", "").trim(); }

    private static String[] splitCsv(String line) {
        List<String> out = new ArrayList<String>();
        boolean q = false;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') { q = !q; sb.append(ch); }
            else if (ch == ',' && !q) { out.add(sb.toString()); sb.setLength(0); }
            else sb.append(ch);
        }
        out.add(sb.toString());
        return out.toArray(new String[0]);
    }

    private static String readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[1024];
        int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return new String(o.toByteArray(), "UTF-8");
    }
}
