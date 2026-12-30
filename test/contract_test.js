/*
 * 页面 ↔ 原生 契约一致性自检（纯 Node）。
 *
 * 目的：界面是从资料库搬来的，它随时可能再更新。原生漏实现一个接口、
 * 或 state 少给一个字段，装到车上才发现的话排查成本极高——这里静态比对，
 * 页面新增了 /api/xxx 或新读了 st.yyy，构建前就报出来。
 */
const fs = require("fs");
const path = require("path");

const ROOT = path.join(__dirname, "..");
const html = fs.readFileSync(path.join(ROOT, "assets/ui/index.html"), "utf8");
const host = fs.readFileSync(path.join(ROOT, "src/com/car/talk/TalkHost.java"), "utf8");
const bridge = fs.readFileSync(path.join(ROOT, "assets/ui/bridge.js"), "utf8");
const dsp = fs.readFileSync(path.join(ROOT, "src/com/car/talk/StreamDsp.java"), "utf8");
const wav = fs.readFileSync(path.join(ROOT, "src/com/car/talk/WavUtil.java"), "utf8");
const ball = fs.readFileSync(path.join(ROOT, "src/com/car/talk/BallTalk.java"), "utf8");
const ballSvc = fs.readFileSync(path.join(ROOT, "src/com/car/talk/FloatBallService.java"), "utf8");
const padFileGone = ["PadKeys.java", "PadActions.java", "PadKeyCatchView.java"]
    .every(f => !fs.existsSync(path.join(ROOT, "src/com/car/talk", f)));
const board = fs.readFileSync(path.join(ROOT, "src/com/car/talk/BoardActivity.java"), "utf8");
const manifest = fs.readFileSync(path.join(ROOT, "AndroidManifest.xml"), "utf8");
const binderMon = fs.readFileSync(path.join(ROOT, "src/com/car/talk/HardKeyBinderMonitor.java"), "utf8");

let pass = 0, fail = 0;
const check = (ok, name, detail) => {
  if (ok) { pass++; console.log("[PASS] " + name + (detail ? " — " + detail : "")); }
  else { fail++; console.log("[FAIL] " + name + (detail ? " — " + detail : "")); }
};

/* ---------- 1. 接口集合一致 ---------- */
const pageApis = new Set();
(html.match(/["']\/api\/[a-z/]+["']/g) || []).forEach(s => pageApis.add(s.replace(/["']/g, "")));

const nativeApis = new Set();
(host.match(/"\/api\/[a-z/]+"/g) || []).forEach(s => nativeApis.add(s.replace(/"/g, "")));

const missing = [...pageApis].filter(a => !nativeApis.has(a));
check(missing.length === 0, "页面调用的每个 /api 原生都实现了",
  missing.length ? "缺: " + missing.join(", ") : [...pageApis].sort().join(" "));

/* ---------- 2. state 字段覆盖 ---------- */
const stateBlock = html.slice(html.indexOf("function renderState"), html.indexOf("function renderLastRun"));
const used = new Set();
(stateBlock.match(/\bst\.[a-zA-Z_]+/g) || []).forEach(s => used.add(s.slice(3)));

const stateFn = host.slice(host.indexOf("private JSONObject stateJson"), host.indexOf("private JSONObject doPlay"));
const provided = new Set();
(stateFn.match(/o\.put\("([a-zA-Z_]+)"/g) || []).forEach(s => provided.add(s.match(/"([a-zA-Z_]+)"/)[1]));

const lack = [...used].filter(k => !provided.has(k));
check(lack.length === 0, "renderState 读的字段原生都给了",
  lack.length ? "缺: " + lack.join(", ") : [...used].sort().join(" "));

/* ---------- 3. 嵌套对象字段（settings / avas / upload / last_run） ---------- */
const nested = [
  ["settings", ["ball", "autostart", "theme", "mode"]],
  ["vs", ["enabled", "start_id", "stop_id", "ignition", "running", "gear", "gears"]],
  ["avas", ["suppressed"]],
  ["upload", ["on", "url", "port", "count", "qr", "reason"]],
  ["last_run", ["label", "checksum", "ms"]],
];
nested.forEach(([obj, keys]) => {
  const bad = keys.filter(k => !new RegExp("\\." + "put\\(\"" + k + "\"").test(stateFn)
                            && !stateFn.includes('"' + k + '"'));
  check(bad.length === 0, "state." + obj + " 字段齐全", bad.length ? "缺: " + bad.join(",") : keys.join("/"));
});

/* ---------- 3b. 车辆音效：页面 DOM / 接口 / 原生键名一致 ---------- */
["vsOpen","vsToggle","vsStartName","vsStopName","vsStartPick","vsStopPick","vsSheet","vsSheetStatus"].forEach(id => {
  check(html.includes('id="' + id + '"'), "页面包含车辆音效元素 #" + id);
});
check(/function openPick\(index\)/.test(html) && /function openPickVs\(kind\)/.test(html),
  "九格空槽位 openPick 与车辆音效 openPickVs 都存在");
check(/#vsSheet/.test(html) && /\.vsbigbtn\{/.test(html) && /\.vsbigtoggle\{/.test(html),
  "车辆音效设置弹层使用大按钮/大开关样式");
check(/openPickVs\("start"\)/.test(html) && /openPickVs\("stop"\)/.test(html),
  "车辆音效选择按钮走 openPickVs(start/stop)");
check(/vs_start_id/.test(html) && /vs_stop_id/.test(html) && /vs_enabled/.test(html),
  "页面提交 vs_enabled / vs_start_id / vs_stop_id");
check(host.includes('K_ENABLED') && host.includes('K_START_ID') && host.includes('K_STOP_ID'),
  "TalkHost 读同一组车辆音效键名");
const vsMon = fs.readFileSync(path.join(ROOT, "src/com/car/talk/VehicleSoundMonitor.java"), "utf8");
check(/id="libManage"[^>]*>[^<]*音效管理<\/button><button[^>]*id="vsOpen"/.test(html),
  "车辆音效入口按钮紧挨音效管理（音效库卡片标题栏）");
/* 档位音效：5 个档位各自独立开关 + 绑定，页面/原生键名一致 */
check(/vsGearList/.test(html) && /renderGearSounds/.test(html) && /data-gear-toggle/.test(html),
  "车辆音效弹层包含档位音效列表与独立开关");
check(/vs_gear_/.test(html) && /_on/.test(html) && /_id/.test(html),
  "页面提交 vs_gear_<档位>_on / _id");
check(/data-gear-loop/.test(html) && /_loop/.test(html) && /循环播放/.test(html),
  "R 档包含独立的循环播放开关");
check(/K_GEAR_LOOP_SUFFIX/.test(vsMon) && /gearLoopKey/.test(vsMon) && /gearLoopKey/.test(host),
  "R 档循环开关键名 vs_gear_r_loop");
check(/LOOP_R_START/.test(host) && /LOOP_R_STOP/.test(host) && /rLoopRunning/.test(host) && /isRLoopRunning/.test(host),
  "TalkHost 实现 R 档循环与通道锁定");
check(/startLoopWave/.test(fs.readFileSync(path.join(ROOT, "src/com/car/talk/QnxClient.java"), "utf8"))
      && /stopLoopWave/.test(fs.readFileSync(path.join(ROOT, "src/com/car/talk/QnxClient.java"), "utf8")),
  "QnxClient 支持循环启动与立即停止");
check(/isRLoopRunning/.test(fs.readFileSync(path.join(ROOT, "src/com/car/talk/BallTalk.java"), "utf8")),
  "R 档循环期间 PTT 被拦截");
check(/GearStateMachine/.test(host) && /GearStateMachine/.test(
  fs.readFileSync(path.join(ROOT, "src/com/car/talk/VehicleSoundMonitor.java"), "utf8")),
  "档位状态机接入监视器与播放");
check(/VehicleSoundService/.test(manifest), "Manifest 注册 VehicleSoundService");
check(/VehicleSoundService\.sync/.test(board) && /VehicleSoundService/.test(board),
  "BoardActivity 接入车辆音效前台服务");

/* ---------- 4. 槽位数量三方一致（页面 / 数据层 / 状态数组长度） ---------- */
const libSrc = fs.readFileSync(path.join(ROOT, "src/com/car/talk/SoundLib.java"), "utf8");
const slotPage = html.match(/SLOT_N\s*=\s*(\d+)/);
const slotJava = libSrc.match(/SLOTS\s*=\s*(\d+)/);
check(slotPage && slotJava && +slotPage[1] === +slotJava[1],
  "页面 SLOT_N 与 SoundLib.SLOTS 一致",
  "页面=" + (slotPage ? slotPage[1] : "?") + " 原生=" + (slotJava ? slotJava[1] : "?"));
check(/slotsJson/.test(host) && /o\.put\("slots"/.test(host), "state.slots 由 slotsJson 提供");

/* 音效格渲染必须同时读 slots 与 lib：只读 slots 拿不到名字和时长 */
const tileRender = html.slice(html.indexOf("function renderLibrary"), html.indexOf("function paintSel"));
check(/S\.slots\.join/.test(tileRender) && /soundOf\(S\.slots\[i\]\)/.test(tileRender),
  "九格渲染同时依赖 slots 与 lib");
check(/SLOT_N/.test(tileRender), "九格按 SLOT_N 循环，不随库大小变化");

/* ---------- 5. 加载顺序与离线资源 ---------- */
const bridgeAt = html.indexOf('src="bridge.js"');
const mainScriptAt = html.indexOf("const S = { sel:");
check(bridgeAt > 0 && bridgeAt < mainScriptAt, "bridge.js 在页面主体脚本之前加载",
  "bridge@" + bridgeAt + " < main@" + mainScriptAt);
check(!html.includes("page_comm/inject.js"), "已移除离线不存在的 inject.js");
check(bridge.includes("window.Native = true"), "bridge 设置 window.Native，页面走 APK 分支");
check(/<meta[^>]+viewport/.test(html), "保留 viewport（车机按 2736×980 命中超宽布局）");

/* ---------- 6. 流式三段与页面参数一致 ---------- */
check(html.includes('post("/api/talk/chunk"'), "页面每片立即推送（不等松手）");
check(/MAX_INFLIGHT\s*=\s*4/.test(html), "页面在途分片上限 4（背压，2 在车机上会误丢片）");
check(/r\.pieces < 2/.test(html), "前两片都用短片长（首片后不留 600ms 空白）");
check(/REC汇总/.test(html), "收尾时上报采集时长与送出音频时长的差值（丢音频可量化）");
check(/createScriptProcessor\(4096/.test(html), "采集缓冲 4096 帧（2048 在车机上会丢回调）");
check(/REC_RATE\s*=\s*16000/.test(html), "页面按 16 kHz 编码");
/* 实车验证：wave 收 16kHz 车外无声、8kHz 清晰。原生整段音源与推流均固定 8kHz，
   TalkHost 把页面 16kHz 分片重采样到 STREAM_RATE 后再推，属预期契约。 */
const rateMatch = host.match(/public static final int RATE\s*=\s*(\d+)/);
const liveRateMatch = (fs.readFileSync(path.join(ROOT, "src/com/car/talk/LiveTalk.java"), "utf8"))
    .match(/SAMPLE_RATE\s*=\s*(\d+)/);
check(rateMatch && +rateMatch[1] === 8000, "原生整段音源按 8 kHz 生成（实车 wave 只出 8 kHz）");
check(liveRateMatch && +liveRateMatch[1] === 8000, "推流采样率 8 kHz（页面 16k 重采样下来）");

/* ---------- 7. 分片字节数与页面 CHUNK_MS 对齐 ----------
   片长必须是车外 wave 缓冲周期的整数倍。周期由播放命令的 `-f 768` 决定 = 48ms；
   不传 -f 时 wave 默认按 904ms 一个 frag 配设备，任何短于它的分片都会被静音补满，
   播放吞吐掉到推流的 43%，队列只能丢片 → 车外断续失真。 */
const liveSrc = fs.readFileSync(path.join(ROOT, "src/com/car/talk/LiveTalk.java"), "utf8");
const qnxSrc = fs.readFileSync(path.join(ROOT, "src/com/car/talk/QnxClient.java"), "utf8");
const m = html.match(/CHUNK_MS\s*=\s*(\d+)/);
const chunkMs = m ? +m[1] : 0;
const mL = html.match(/CHUNK_MS_LONG\s*=\s*(\d+)/);
const chunkLong = mL ? +mL[1] : 0;
check(chunkMs > 0 && chunkMs % 48 === 0,
      "首片 " + chunkMs + "ms（须为 48ms 周期整数倍，短才起播快）");
check(chunkLong > chunkMs && chunkLong % 48 === 0,
      "后续片 " + chunkLong + "ms（须为 48ms 周期整数倍，长才摊薄 wave 启停空洞）");
const liveChunk = liveSrc.match(/int CHUNK_MS\s*=\s*(\d+)/);
check(liveChunk && +liveChunk[1] === chunkLong,
      "原生 CHUNK_MS 取最长片",
      "原生=" + (liveChunk ? liveChunk[1] : "?") + "ms 页面长片=" + chunkLong + "ms");
check(/-f 768/.test(qnxSrc) && /WAVE_ARGS/.test(liveSrc),
      "播放命令带 -f 768（把 wave 默认 904ms 缓冲周期压到 48ms）");

/* ---------- 7b. 无缝排程：两条播放连接 + 后台 wave ----------
   逐片串行时每片要等 wave 退出（音频 + 约 55ms 启停），播放吞吐永远低于推流节拍，
   队列只能丢片 → 车外断续、听起来还像重复。改成后台启动 + 按音频时长推进时间表。 */
check(/buildPlayCommandBg/.test(liveSrc) && /& echo CT/.test(liveSrc),
      "无缝排程用后台 wave（命令立即返回，才能提前下发下一条）");
check(/QnxClient pl2/.test(liveSrc) && /boolean seamless/.test(liveSrc),
      "两条播放连接轮转（每条 1920ms 才复用一次，长于一次 wave 实际占用）");
const launchFn = liveSrc.match(/private void launch\(Piece p\)[\s\S]{0,2200}?nextLaunchAt = sentAt \+ p\.durMs/);
check(!!launchFn, "时间表按本片真实音频时长推进并按真实发出时刻重新锚定（首片 480 / 后续 960）");
check(/nextLaunchTime\(lastLaunchAt, lastDurMs, arriveAt\)/.test(liveSrc)
      && /long earliest = lastSentAt \+ lastDurMs/.test(liveSrc),
      "播放命令有硬下限：相邻片间隔不小于上一片音频时长（不重叠）");

/* ---------- 8. 页面 body 经 JSON.stringify 后必须被原生拆包 ----------
   页面的 post() 是 fetch(url, {body: JSON.stringify(obj)})，桥把它放进 body.text。
   原生若不拆这一层，所有参数都是空值：分片永远「空音频」、开关永远不生效、
   预设音永远回到默认。这个 bug 曾让整条实时链路一片都推不出去，务必锁住。 */
check(/JSON\.stringify\(body/.test(html), "页面 post 把 body 序列化成字符串");
check(host.includes('body.has("text")') && host.includes("new JSONObject(body.optString(\"text\"))"),
      "原生把 body.text 拆回参数对象");
check(/PAGE_RATE\s*=\s*16000/.test(host), "页面采集率单独记 PAGE_RATE，不与会话常量混用");
check(/resample\(f\.pcm,\s*PAGE_RATE,\s*STREAM_RATE\)/.test(host),
      "分片按 PAGE_RATE→STREAM_RATE 降采样（否则 16k 数据被贴上 8k 头，慢放低沉）");

/* ---------- 9. 车机触屏观感 + 九格长按改绑（2026-11-29 用户实车反馈） ---------- */
check(/-webkit-tap-highlight-color:transparent/.test(html)
      && /\.bigbtn\{[^}]*outline:none/.test(html),
      "关掉车机 WebView 点按蓝色高亮框与 focus outline");
check(/holdTimer = setTimeout\(\(\) => \{ holdFired = true; openPick\(idx\); \}, 500\)/.test(html)
      && /if \(holdFired\) \{ holdFired = false; return; \}/.test(html),
      "九格长按 500ms 打开选择器改绑，且吞掉随后的 click");
check(/长按已设定的格子可更换或清空/.test(html),
      "界面上有可见的长按改绑提示（触屏没有 tooltip）");
check(/S\.sel = null;/.test(tileRender)
      && /play\(id\);/.test(tileRender)
      && /\.mini-play\{[^}]*pointer-events:none/.test(html),
      "点九格任意位置即外放并立刻取消选中，▶ 退化为提示图标不再单独拦截点击");

/* ---------- 10. 环路增益控制 + 会话 PCM 诊断（2026-11-29 第十二轮） ----------
   真人「重复的回音」的根因：AGC 的高增益区间几乎只作用于 -24dB 的回声，
   把它拉回接近满幅 = 第二遍清晰可闻。AEC 相减在实车整场 rho=0.00，靠不住。 */
check(/private static final double AGC_MAX = 3\.0;/.test(dsp),
      "AGC 增益上限锁在 3 倍（0.063×3=0.19，回声每圈衰减 14dB）");
check(/public static volatile boolean ECHO_TAIL_ON = true;/.test(dsp)
      && /boolean echoTail = ECHO_TAIL_ON && !muteEcho && prevFrameRms > 0/.test(dsp)
      && /double cap = \(muteEcho \|\| echoTail\) \? 1\.0 : AGC_MAX;/.test(dsp),
      "无起音弱帧(回声尾巴)锁 AGC 增益，且留实车 A/B 开关");
check(/private static final double GATE_ECHO = 0\.02;/.test(dsp),
      "静音段残留回声门底压到 -34dB");
check(/dumpRec\(\)/.test(host) && /rec_in\.pcm/.test(host) && /rec_out\.pcm/.test(host),
      "每次会话落盘输入/输出 PCM，供 adb pull 离线量真实回声延迟与耦合");

/* ---------- 11. 音质：频响拉平 + 两级重采样抗混叠（2026-11-29 第十四轮） ----------
   实车落盘 PCM：0-200Hz 被砍 -25.7dB、850Hz 被抬 +7.5dB，整条频响是 55dB 斜坡；
   车机 Chromium 66 忽略 AudioContext 的 sampleRate，页面 48k→16k、原生 16k→8k
   两级纯线性插值又把高频整段折叠进通带 —— 两者叠加就是「不清晰、像吞了频段」。 */
check(/private static final double HP_FC = 280\.0;/.test(dsp)
      && /private static final double BODY_GAIN_DB = 2\.0;/.test(dsp)
      && /private static final double NOTCH_GAIN_DB = -6\.0;/.test(dsp)
      && /private static final double PRES_GAIN_DB = 1\.0;/.test(dsp),
      "频响拉平参数锁定（挡住为「加厚」把 850Hz 调回 +8dB / 高通调回 380）");
check(/if \(from > to\) \{/.test(host)
      && /double fc = to \* 0\.45;/.test(host)
      && /double w = 2 \* Math\.PI \* fc \/ from;/.test(host)
      && /double z1 = 0, z2 = 0, z1b = 0, z2b = 0;/.test(host),
      "原生 16k→8k 降采样前两级抗混叠低通（-36dB，1kHz 通带无损）");
check(/function lpF32\(/.test(html)
      && /if \(from > to\) f32 = lpF32\(f32, from, to \* 0\.45\);/.test(html)
      && /let z1 = 0, z2 = 0, z1b = 0, z2b = 0;/.test(html),
      "页面 48k→16k 降采样前也两级抗混叠低通");

/* ---------- 车外音量：三条播放链共用单一数据源 ---------- */
check(/public static volatile int volumeLevel = VOLUME_DEFAULT/.test(wav)
      && /VOLUME_DEFAULT = 7/.test(wav) && /VOLUME_MAX_GAIN = 8\.0/.test(wav),
      "音量档位只有 WavUtil.volumeLevel 一个数据源，默认 7 档 / 最大线性增益 8.0");
check(!/private volatile int volumeLevel/.test(host),
      "TalkHost 不再自存一份档位（避免「存了 sp、播放链却没读」的断链）");
check(/WavUtil\.volumeLevel = Math\.max\(0, Math\.min\(10, lv\)\)/.test(host)
      && /putInt\("level", WavUtil\.volumeLevel\)/.test(host)
      && /车外音量 档位=/.test(host),
      "/api/volume 写单一数据源 + 落 sp，并打日志供实车确认链路已通");
check(/o\.put\("volume", WavUtil\.volumeLevel\)/.test(host),
      "state 回传的 volume 与播放链读的是同一个值");
check(/out = WavUtil\.applyOutputVolume\(out\);/.test(host),
      "实时喊话：DSP 之后套用户音量（音量栏对「按住说话」生效）");
check(/out = WavUtil\.applyOutputVolume\(out\);/.test(ball),
      "悬浮球喊话：同一套音量增益（后台走原生 AudioRecord）");
check(/normalize\(snd\.pcm, WavUtil\.volumeLevel \/ 10\.0, 1\.0\)/.test(host),
      "预设音效：peakTarget 随 0~10 档线性，不削波、无死区");
check(/WavUtil\.volumeLevel = sp\.getInt\("level", WavUtil\.VOLUME_DEFAULT\)/.test(host)
      || /WavUtil\.volumeLevel = saved/.test(host),
      "冷启动从 sp 恢复档位，默认 7");
check(/saved == 5 && !sp\.getBoolean\("vol_v2_migrated", false\)/.test(host)
      && /putBoolean\("vol_v2_migrated", true\)/.test(host),
      "旧 sp 里停在默认 5 的档位一次性迁移到 7，用户自调的值原样保留");
const volLine = (html.match(/id="volVal"[^>]*>.*?<\/b>/) || [""])[0];
check(/id="vol"[^>]*value="7"/.test(html) && />7<\/b>/.test(volLine),
      "页面首屏默认显示 7 档，与原生默认值一致");

/* ---- 2026-12-05 喊话响度对齐预设音效：档位不再被整片回收抵消 ---- */
check(/VOLUME_MAX_GAIN = 8\.0/.test(wav) && /LIMIT_KNEE = 0\.72/.test(wav)
      && /LIMIT_CEIL = 0\.98/.test(wav)
      && /Math\.tanh\(\(a - knee\) \/ span\)/.test(wav)
      && !/double k = need > 0\.94/.test(wav),
      "喊话输出改为「档位线性增益 + tanh 软限幅」，去掉整片等比回收（落盘 PCM 实测 10 档 RMS +5.2dB）");
check(/if \(peak < 64\) return pcm/.test(wav)
      && /double byPeak = ceil \* 32767\.0 \/ peak/.test(wav)
      && /0\.55 \+ 0\.95 \* frac/.test(wav),
      "纯静音片不抬底噪、大声片按峰值自适应回落，不把正常说话压成方波");

/* ---- 2026-12-05 第三列「系统与权限」不再被压成 0 高度 ---- */
check(/\.control-stack\{display:flex;flex-direction:column/.test(html)
      && /\.control-stack > \.card\{flex:0 0 auto;overflow:visible\}/.test(html)
      && /\.control-stack > \.card-sys\{flex:1 0 auto\}/.test(html)
      && !/\.control-stack\{display:grid/.test(html),
      "控制列改 flex 自然高度 + 整列可滚动，系统与权限四行不再重叠");
check(/\.vrwarn code\{flex:1 1 60%/.test(html)
      && /white-space:nowrap;overflow:hidden;text-overflow:ellipsis/.test(html),
      "ICCOA 命令与复制按钮并排省一行，减少第三列高度占用");

/* ---------- 悬浮球松手收尾：上一条会话的迟到回调不能污染新会话 ---------- */
check(/private long talkSeq = 0/.test(ballSvc)
      && /final long seq = \+\+talkSeq/.test(ballSvc)
      && /if \(seq != talkSeq\) return;/.test(ballSvc),
      "会话代次校验：旧会话的 onTalkState(false) 不会把新会话的 talking 置回 false");
check(/if \(longFired \|\| talking \|\| BallTalk\.CURRENT != null\)/.test(ballSvc)
      && /松手收尾/.test(ballSvc),
      "松手无条件收尾（不再只看 talking 单一标志），并打日志供实车确认");
check(/MAX_TALK_MS = 60000/.test(ball) && /ball-timeout/.test(ball)
      && /自动收尾/.test(ball),
      "悬浮球 60s 硬超时：松手事件彻底丢失也不会一直采音");
check(/if \(old != null && !old\.stopFlag\) \{[\s\S]{0,160}old\.listener = l;/.test(ball),
      "复用在跑的会话时把 listener 换成新的，否则新回调会被代次校验挡掉");

/* ---------- 2026-12-24：外接按键「快捷键学习」整条链路已删除 ----------
   用户实测：开车时单独拿一个外接按键按住说话不如方向盘语音键安全，功能无用。
   页面卡片/弹层/徽标、原生 PadKeys/PadActions/PadKeyCatchView、API 路由、
   Activity 收键、悬浮球收键窗与焦点让渡线程一并移除；方向盘语音键（Binder 闭环）保留。 */
check(padFileGone, "三个快捷键专用类已移出 src，不再参与编译");
check(!/card-pad|padEntry|padSheet|padList|padBadgeHtml|pkbadges|padkey|PAD_TITLES|renderPad|pickPad/.test(html)
      && !/PadKeys|padkey|playPadContent|playSlotForPad/.test(host)
      && !/PadKeys|padpick/.test(board)
      && !/keyCatch|FOCUS_YIELD_PKGS|startFocusYield|addKeyCatch|yieldThread/.test(ballSvc),
      "页面/原生/Activity/悬浮球服务全部无快捷键学习残留（含 API、徽标、收键窗与焦点让渡）");
check(/\.card-play\{grid-area:1\/1\/3\/2\}/.test(html)
      && !/\.card-pad\{grid-area/.test(html),
      "标准横屏档左列改由喊话卡跨两行占满，不留快捷键卡空位");

/* ---- 分辨率自适应：布局分档 + 单位体系（其他车型 16:9 / 16:10 / 4:3） ---- */
check(/@media \(min-aspect-ratio: 8\/5\)\{/.test(html)
      && /@media \(min-aspect-ratio: 2\/1\)\{/.test(html)
      && /max-aspect-ratio: 1999\/1000/.test(html)
      && /max-aspect-ratio: 1599\/1000/.test(html),
      "四档自适应：宽屏共用尺寸 / 超宽四列 / 标准横屏三列两行 / 窄屏堆叠");
check(/@media \(min-aspect-ratio: 2\/1\)\{[\s\S]{0,300}?\.main\{[^}]*grid-template-columns:1\.32fr 1\.95fr 2\.25fr/.test(html)
      && /\.rowA\{display:contents\}/.test(html),
      "超宽档改为三列：右侧控制区四块合并为一列（用户 2026-12-07 定稿）");
check(!/\.app\{[^}]*min\(/.test(html)
      && /\.app\{width:100%;height:100%;max-width:1400px;max-height:812px/.test(html),
      "移除了 Chromium 66 不支持的 min() 尺寸声明（否则 16:9 上整条失效）");
check(/@media \(min-aspect-ratio: 8\/5\)\{[\s\S]{0,120}?\.app\{[^}]*max-height:none/.test(html),
      "宽屏档解除 812px 高度上限，否则 1080 高屏会被压成 812");
check(!/aspect-ratio\s*:/.test(html.replace(/min-aspect-ratio|max-aspect-ratio/g, "")),
      "不使用 CSS aspect-ratio 属性（Chromium 66 不支持，只能靠媒体查询分档）");
check(/\.card-lib \.grid-tiles\{flex:1;grid-auto-rows:minmax\(0,1fr\)/.test(html)
      && /\.card-play \.bigbtn\{width:11\.5vh/.test(html)
      && /\.card-play \.sliders \.avas\{grid-column:auto/.test(html),
      "标准横屏档按实测收小喊话按钮/并排音量与 AVAS，内容不溢出卡片");

/* ---- 悬浮窗授权：SYSTEM_ALERT_WINDOW 是特殊权限，声明≠授予 ---- */
check(/if \("\/api\/overlay\/grant"\.equals\(path\)\) return sync\(grantOverlay\(\)\)/.test(host)
      && /Settings\.ACTION_MANAGE_OVERLAY_PERMISSION/.test(host)
      && /Settings\.ACTION_APPLICATION_DETAILS_SETTINGS/.test(host)
      && /FLAG_ACTIVITY_NEW_TASK/.test(host),
      "原生提供授权入口：悬浮窗设置页 → 应用详情两级回退");
check(/public void onHostResume\(\)/.test(host)
      && /FloatBallService\.canDraw\(app\)/.test(host)
      && /FloatBallService\.running/.test(host)
      && /@Override protected void onResume\(\)/.test(board)
      && /host\.onHostResume\(\)/.test(board),
      "从授权页返回自动补起悬浮球，不用手动重拨开关");
check(/const on = s\.ball !== false && S\.overlay !== "denied"/.test(html)
      && /if \(on && S\.overlay === "denied"\)/.test(html)
      && /document\.querySelectorAll\("\.ovgrant"\)/.test(html)
      && /api\/overlay\/grant/.test(html),
      "缺权限时开关显示关、不落库，并露出「去授权」入口");
check(/id="ovHint"/.test(html) && /id="adbCopy"/.test(html)
      && /adb shell appops set com\.car\.talk SYSTEM_ALERT_WINDOW allow/.test(html)
      && /document\.execCommand\("copy"\)/.test(html),
      "车机没有授权页时一键复制 adb 兜底命令（不占卡片高度）");

/* ---- 方向盘语音键 → 长按 PTT 喊话 ---- */
const vrKey = fs.readFileSync(path.join(ROOT, "src/com/car/talk/VrKeyReceiver.java"), "utf8");
check(/com\.gwm\.intent\.action\.PUI_EVENT/.test(vrKey)
      && /"vr:\/\/long_press"\.equals\(data\)/.test(vrKey)
      && /android:name="com\.gwm\.intent\.action\.PUI_EVENT"/.test(manifest)
      && /android:scheme="vr"/.test(manifest),
      "只认 vr://long_press 长按广播：短按不拦截，完整留给原车语音助手");
check(/BallTalk\.begin/.test(vrKey)
      && /BallTalk\.endCurrent\(\)/.test(vrKey)
      && /static void onKeyUp\(\)/.test(vrKey),
      "长按开始 + 松手立即收尾（onKeyUp）+ 再长按提前结束");
check(!/transact\(/.test(vrKey) && !/bindService/.test(vrKey)
      && /车辆数据总线/.test(vrKey),
      "禁止 AIDL 订阅车辆服务：实测绑定 com.gwm.android.adapter.server 会在松开时触发车机重启");
check(/ICCOA Carlink/.test(vrKey) && /pm enable com\.beantechs\.linkfusion/.test(html)
      && /id="iccoaWarn"/.test(html),
      "告知必须禁用 ICCOA（它抢长按且断热点），关闭开关时给出恢复命令");
check(/s\.put\("vrkey"/.test(host)
      && /id="vrKeyToggle"/.test(html) && !/id="vrMs"/.test(html)
      && !/vrkey_ms/.test(html) && !/vrkey_ms/.test(host),
      "界面可开关语音键；「喊话时长」定时选择器已删（真 PTT 松手结束）");

/* ---- 2026-12-05 真 PTT：VrKeyUpMonitor 松开监视（按住说话 · 松手结束） ---- */
const upMon = fs.readFileSync(path.join(ROOT, "src/com/car/talk/VrKeyUpMonitor.java"), "utf8");
check(/logcat -s InputService/.test(upMon)
      && /action = 3/.test(upMon)
      && /VrKeyReceiver\.onKeyUp\(\)/.test(upMon)
      && /private static boolean fresh\(/.test(upMon)
      && /LocalAdb\.stream\(/.test(upMon)
      && /sleepMs = 300/.test(upMon),
      "松开监视器：常驻本车 adb logcat 流盯 action=3，设备关流 300ms 快速重连（松手监视不留长空窗），行内时间戳过滤历史回放");
check(/gen\+\+/.test(upMon) && /gen != myGen/.test(upMon) && !/static volatile boolean running/.test(upMon),
      "监视器线程用代次号管理生命周期（旧版共享 running 布尔会复活旧线程，实测攒出 3 条并发 logcat 流）");
check(/60_000 : 3000/.test(upMon) && /msg\.contains\("授权"\)/.test(upMon),
      "监视器授权类失败退避 60 秒（授权不持久化的 ROM 上密集重连＝弹窗风暴）");
check(/public static StreamConn stream\(/.test(fs.readFileSync(
          path.join(ROOT, "src/com/car/talk/LocalAdb.java"), "utf8"))
      && /void pump\(LineSink sink\)/.test(fs.readFileSync(
          path.join(ROOT, "src/com/car/talk/LocalAdb.java"), "utf8")),
      "LocalAdb 支持长连接流（OPEN 后 WRTE 逐行回调 + OKAY 确认）");
check(/static void onKeyUp\(\)/.test(vrKey)
      && /SAFETY_MS = 60000/.test(vrKey)
      && /按住说话 · 松手结束/.test(html)
      && !/HardKeyBinderMonitor\.start\(this\)/.test(board)
      && /HardKeyBinderMonitor\.start\(c\.getApplicationContext\(\)\)/.test(
          fs.readFileSync(path.join(ROOT, "src/com/car/talk/BallTalk.java"), "utf8")),
      "松手 → onKeyUp 立即收尾；60 秒硬超时兜底；监视器改为按 PTT 懒启动");
check(/static boolean isLive\(\)/.test(fs.readFileSync(
          path.join(ROOT, "src/com/car/talk/BallTalk.java"), "utf8"))
      && /BallTalk\.isLive\(\)/.test(vrKey)
      && !/if \(BallTalk\.CURRENT != null\) \{/.test(vrKey),
      "再长按判定用 isLive()（真在推流）而非 CURRENT != null——松手收尾异步期间 CURRENT 未清空，紧跟着再按必须开新会话而不是误报「喊话结束」");

/* ---- 2026-12-08 无 ADB 模式：别人车机重启后 USB 调试是关的 ---- */
check(/silenceStopMs/.test(ball)
      && /VrKeyUpMonitor\.isOnline\(\)/.test(ball)
      && /autoStopped/.test(ball)
      && /static synchronized BallTalk begin\(Context c, Listener l, int silenceAutoMs\)/.test(ball),
      "无 ADB 兜底：连续静音够久自动收尾，但只在松手监视离线时生效（在线时不猜，避免切断说话中途停顿）");
check(/HardKeyBinderMonitor\.isReady\(\) \|\| VrKeyUpMonitor\.isOnline\(\)/.test(ball)
      && /!keyUpOnline/.test(ball),
      "静音判决必须显式判断两条监视都不在线：任一在线走 action=3 即时收尾");
check(/BallTalk\.begin\(APP, new BallTalk\.Listener/.test(vrKey)
      && /\}, 1600\);/.test(vrKey),
      "方向盘喊话传入 1600ms 静音阈值：拿不到松手事件时说到停 1.6 秒自动结束（不再干等 60 秒）");
check(/private static boolean adbEnabled\(/.test(upMon)
      && /Settings\.Global\.ADB_ENABLED/.test(upMon)
      && /if \(!adbEnabled\(ctx\)\)/.test(upMon),
      "USB 调试关闭时监视器不连 adbd——避免每次喊话都弹「允许USB调试」，松开交给静音兜底");
check(/不依赖 ADB，重启免授权/.test(html)
      && /直连在线 · 松手即停（无需 ADB，重启免授权）/.test(html),
      "界面如实告诉用户：Binder 直连免 ADB、重启免授权，离线时停顿兜底仍可用");

/* ---- 2026-12-08 重启后 adb 被 ROM 关掉：一次性授权后 App 自己开回来 ---- */
const adbGuard = fs.readFileSync(path.join(ROOT, "src/com/car/talk/AdbGuard.java"), "utf8");
check(/WRITE_SECURE_SETTINGS/.test(adbGuard)
      && /Settings\.Global\.getInt\(/.test(adbGuard)
      && /Settings\.Global\.putInt\(/.test(adbGuard)
      && /if \(!granted\(c\)\)/.test(adbGuard),
      "AdbGuard：只有拿到 WRITE_SECURE_SETTINGS 才动 adb_enabled，没授权只记日志（绝不假装成功）");
check(/AdbGuard\.ensureAdbOn\(ctx\)/.test(fs.readFileSync(
          path.join(ROOT, "src/com/car/talk/BootReceiver.java"), "utf8"))
      && /AdbGuard\.ensureAdbOn\(this\)/.test(board),
      "开机广播与冷启动都会把被 ROM 关掉的 USB 调试开回来");

/* ---- 2026-12-05 顶栏删除 + 超宽档系统卡 2×2 ---- */
check(!/<header[^>]*class="topbar"/.test(html)
      && /grid-template-rows:minmax\(0,1fr\);gap:0\}/.test(html),
      "删掉顶部软件标题区：长条屏把整行高度还给内容");
check(!/\.card-sys\{display:grid/.test(html)
      && /\.card-sys \.sysrow\{padding:\.85vh/.test(html)
      && /\.control-stack > \.card-sys\{flex:1 0 auto\}/.test(html),
      "系统与权限保持单列四行（不把状态文字挤成省略号），行距略收让四行一屏全见");

/* ---- 2026-12-05 ICCOA 抢长按：不再自动翻转、不再有报错黄字 ----
   实车结论：VrAdapter.toggleVR 用 sendBroadcast 发**无序** PUI_EVENT，
   ICCOA 的 PUIReceiver 与 VrKeyReceiver 会同时收到；普通 App 也没有
   CHANGE_COMPONENT_ENABLED_STATE(signature|privileged)，自动改包状态做不到。
   因此改为跳车机「应用信息」页由用户点一次，且开关切换绝不自动翻转。 */
const iccoa = fs.readFileSync(path.join(ROOT, "src/com/car/talk/Iccoa.java"), "utf8");
check(/setApplicationEnabledSetting/.test(iccoa)
      && /ACTION_APPLICATION_DETAILS_SETTINGS/.test(host)
      && /Iccoa\.PKG/.test(host)
      && /"\/api\/iccoa\/open"/.test(host),
      "ICCOA 停用/启用走车机「应用信息」页（系统权限执行），App 只做只读检测");
check(!/Iccoa\.setEnabled\(app, !on\)/.test(host)
      && !/iccoa_auto/.test(host)
      && /o\.put\("iccoa", Iccoa\.isEnabled\(app\)\)/.test(host),
      "开关切换不再自动翻转 ICCOA（翻转会让下次开启又和 Carlink 抢长按）");
check(/\.vrwarn\{[\s\S]*?color:var\(--text\)/.test(html)
      && /\.vrwarn code\{[\s\S]*?color:var\(--accent-dim\)/.test(html)
      && /\.vrwarn button\{[\s\S]*?color:var\(--accent\)/.test(html)
      && !/⚠️/.test(html)
      && !/toast\(S\.iccoa/.test(html)
      && !/原车长按尚未恢复/.test(html),
      "状态块改中性/绿色信息色，无琥珀色报错、无 ⚠️、开关切换不弹 toast");
check(/iccoaFix/.test(html) && /iccoaCopy/.test(html) && /\/api\/iccoa\/fix/.test(html),
      "卡片内给「一键恢复 / 一键停用」按钮 + 复制命令（走本车 adb 自动切换）");
check(/已就绪：长按语音键只喊话/.test(html)
      && /renderIccoa\(S\.iccoa, vrOn\)/.test(html)
      && /id="iccoaWarn" style="display:none"/.test(html)
      && /enabled && !vrOn/.test(html),
      "开+已停用=绿色就绪；关+已启用=隐藏，状态块独立于语音键面板");

/* ---- 2026-12-05 音效库波形区让位给九格 ---- */
check(/\.card-lib \.grid-tiles\{flex:1;grid-auto-rows:minmax\(0,1fr\)/.test(html)
      && /\.card-lib \.preview\{flex:none;height:17vh/.test(html)
      && /\.card-lib \.preview\{flex:none;height:16vh/.test(html),
      "超宽档九格自动吃满剩余高度、底部说明区 17vh（不遮挡也不留空）；16:9 档仍 16vh");

/* ---- 2026-12-05 九格放大后预设名字改两行 ---- */
check(/\.tile \.nm\{[\s\S]*?-webkit-line-clamp:2/.test(html)
      && /\.tile \.nm\{[\s\S]*?white-space:normal/.test(html)
      && /\.tile \.nm\{[\s\S]*?max-height:2\.56em/.test(html)
      && /\.tile \.tl-main\{flex:1;min-width:0;min-height:0\}/.test(html)
      && /\.tile \.nm\{[\s\S]*?overflow-wrap:break-word/.test(html)
      && !/\.tile \.nm\{[^}]*word-break:break-all/.test(html)
      && !/\.tile \.nm\{[^}]*text-overflow:ellipsis/.test(html),
      "九格名字最多两行显示：长音效名不再单行省略，也不把 female 这类单词从中间劈开");

/* ---- 2026-12-05 收键窗焦点让渡：修复行车记录仪被抢焦点后界面空白 ---- */
const floatBallSrc = fs.readFileSync(path.join(ROOT, "src/com/car/talk/FloatBallService.java"), "utf8");
const manifestSrc = fs.readFileSync(path.join(ROOT, "AndroidManifest.xml"), "utf8");
check(!/FOCUS_YIELD_PKGS|setKeyCatchFocusable|pollForeground/.test(floatBallSrc),
      "焦点让渡机制随手柄收键窗一起移除（不再有常驻可聚焦 overlay 抢输入法焦点）");

/* ---- 2026-12-05 一键修复：本车 adb 自动切换 ICCOA（ROM 应用信息页无「启用」按钮） ---- */
const localAdb = fs.readFileSync(path.join(ROOT, "src/com/car/talk/LocalAdb.java"), "utf8");
check(/AUTH_PUBKEY/.test(localAdb)
      && /SHA1withRSA/.test(localAdb)
      && /"shell:"\+(shellCmd|cmd)/.test(localAdb.replace(/\s+/g, "")),
      "LocalAdb：本机 ADB 客户端（CNXN/AUTH 签名与公钥/shell: 命令）");
check(/Iccoa\.startFix/.test(host)
      && /LocalAdb\.run\(ctx/.test(fs.readFileSync(path.join(ROOT, "src/com/car/talk/Iccoa.java"), "utf8"))
      && /iccoa_fix/.test(host) && /iccoa_fix_msg/.test(host)
      && /"\/api\/iccoa\/fix"/.test(host),
      "一键修复：开关切换自动触发 + /api/iccoa/fix 手动触发 + state 回报进度");
check(/iccoaFix/.test(html)
      && /一键恢复/.test(html)
      && /一键停用/.test(html)
      && /允许USB调试/.test(html)
      && !/iccoaOpen/.test(html)
      && !/去启用/.test(html) && !/去停用/.test(html),
      "ICCOA 状态块：去启用/去停用（死按钮）替换为一键修复，失败时给可复制的 adb 命令");
check(/ADB_HINT = '执行时车机屏幕会弹「允许USB调试」/.test(html)
      && /「一律允许」实际不会被保存/.test(html)
      && /全程只复用一条连接/.test(html)
      && /最多 5 分钟/.test(html)
      && /等待USB授权/.test(html),
      "一键修复全程预告/提示屏幕授权弹框，说明同一连接等 5 分钟、点允许后自动恢复为「等待授权」而非离线");

/* ---- 2026-12-05 授权弹窗风暴：共享一条多路复用长连接 + 全局认证退避 ----
   用户实测勾了「一律允许」仍连续弹框：本 ROM 授权只对当前 TCP 连接生效，
   而监视器重连/auth 超时换 IP/一键修复各开新连接，每条都弹一次。 */
check(/authFailUntil/.test(localAdb)
      && /Map<Integer, StreamConn> streams/.test(localAdb)
      && /全 App 共享一条多路复用长连接/.test(localAdb)
      && /java\.net\.ConnectException last/.test(localAdb),
      "LocalAdb 单连接多路复用：logcat 流与 pm 命令共用一条已认证连接，不再各开新连接");
check(/authFailUntil = System\.currentTimeMillis\(\) \+ 60_000L/.test(localAdb)
      && /换地址等于再弹一次授权框/.test(localAdb),
      "认证失败全局退避 60 秒；只有 socket 连不上才换 IP，认证层失败绝不换地址重连");

/* ---- 2026-12-24 收键窗删除后不再需要输入法焦点让渡 ---- */
check(!/OutsideListener|ACTION_OUTSIDE|dumpsys input_method/.test(ballSvc)
      && !/PACKAGE_USAGE_STATS/.test(manifestSrc),
      "悬浮球服务不再有收键窗/输入法探测，权限声明也不再带用量统计");

/* ---- 2026-12-07 授权等待：点了允许后不能继续显示离线 ---- */
check(/authPending/.test(localAdb)
      && /300_000L/.test(localAdb)
      && /runQuiet/.test(localAdb)
      && /authPending = false;\s*authFailUntil = 0/.test(localAdb),
      "LocalAdb：同一条 socket 等授权最长 5 分钟，用户点允许后立即认证成功并清掉退避");
check(/public static String status\(\)/.test(upMon)
      && /LocalAdb\.isAuthPending\(\)/.test(upMon)
      && /o\.put\("vrmon_status"/.test(host)
      && /等待USB授权/.test(html),
      "松手监视三态 online/auth/offline：等授权时界面显示「等待USB授权」，不再误报离线");

/* ---- 2026-12-07 方向盘按键与页面圆键同步 ---- */
check(/notifyPtt\(/.test(board)
      && /isForeground\(\)/.test(board)
      && /setNativePtt\(true, "vrkey"\)/.test(vrKey)
      && /setNativePtt\(false, "vrkey"\)/.test(vrKey)
      && /toastIfBackground/.test(vrKey),
      "方向盘长按由原生同步页面圆键；前台不弹文字 toast，后台松手弹「喊话结束」");
check(/window\.onNativePtt/.test(html)
      && /方向盘喊话中/.test(html)
      && /S\.nativePtt/.test(html)
      && !/toast\(APP, "按住说话 · 松手结束"\)/.test(vrKey),
      "页面圆键响应原生起喊/松手事件，不再弹起喊 toast");

/* ---- 2026-12-07 版本号 + GitHub 手动检查更新 ---- */
const appVer = fs.readFileSync(path.join(ROOT, "src/com/car/talk/AppVersion.java"), "utf8");
const updater = fs.readFileSync(path.join(ROOT, "src/com/car/talk/UpdateChecker.java"), "utf8");
/* 不再写死版本号：从 manifest 读出，三处（manifest / AppVersion / 界面文本）必须一致，
   避免每次升版都要改测试 */
const manVer = (manifestSrc.match(/android:versionName="([^"]+)"/) || [])[1] || "";
const javaVer = (appVer.match(/NAME = "([^"]+)"/) || [])[1] || "";
const uiVer = (html.match(/id="verText">([^<]*)</) || [])[1] || "";
check(manVer && manVer === javaVer && manVer === uiVer
      && /cartalk-v\$\{VERSION\}\.apk/.test(fs.readFileSync(path.join(ROOT, "build.sh"), "utf8"))
      && /o\.put\("version", AppVersion\.NAME\)/.test(host),
      "版本号单一数据源：manifest/APK 文件名/界面「软件版本」三处一致");
check(/"\/api\/update\/check"/.test(host)
      && /releases\/latest/.test(appVer)
      && /version\.json/.test(appVer)
      && /static boolean newer\(/.test(updater)
      && /id="updateBtn"/.test(html)
      && /检查 GitHub 更新/.test(html),
      "手动检查更新：GitHub Releases 优先、version.json 兜底，版本按数字段比较，只在用户点按钮时查询");

/* ---- 2026-12-08 更新装不上：两处系统限制 + 一处权限，全部实车定位 ---- */
const apkProv = fs.readFileSync(path.join(ROOT, "src/com/car/talk/ApkProvider.java"), "utf8");
const installRecv = fs.readFileSync(path.join(ROOT, "src/com/car/talk/UpdateInstallReceiver.java"), "utf8");
const permBridge = fs.readFileSync(path.join(ROOT, "src/com/car/talk/InstallPermissionBridge.java"), "utf8");
check(/extends ContentProvider/.test(apkProv)
      && /openFile/.test(apkProv)
      && /contains\("\.\."\)/.test(apkProv)
      && /android:authorities="com\.car\.talk\.apk"/.test(manifestSrc)
      && /android:grantUriPermissions="true"/.test(manifestSrc),
      "ApkProvider：只读、只放行 update/ 下纯文件名 APK，内容 URI 交给系统安装器（安装器读不了 App 私有目录）");
const updDownloader = fs.readFileSync(path.join(ROOT, "src/com/car/talk/UpdateDownloader.java"), "utf8");
check(!/r\.setDestinationInExternalPublicDir/.test(updDownloader)
      && /getFilesDir\(\)/.test(apkProv),
      "下载目标不再走外部公共 Download 目录：本 ROM 的 StorageManager 卷是 /storage/emulated 没有 /0 层，公共目录会被 DownloadProvider 判 Path appears to be invalid");
check(/android:name="\.UpdateInstallReceiver"[\s\S]{0,80}?android:exported="true"/.test(manifestSrc),
      "UpdateInstallReceiver 必须 exported=true：DOWNLOAD_COMPLETE 由独立 uid 的系统下载器发出，false 会在投递阶段被丢掉");
check(/发现已完成未安装/.test(board)
      && /private void catchupInstall\(\)/.test(board)
      && /catchupInstall\(\);/.test(board),
      "冷启动 + onResume 都兜底补拉安装器：即使 ROM 拦广播、用户从授权页返回桌面，回到 App 也能续装");
check(/STALL_MS/.test(updDownloader) && /下载中断/.test(updDownloader),
      "下载看门狗：线程已死或长时间无进展就报失败，不再让界面永远停在「下载中」");
check(/extends Activity/.test(permBridge)
      && /startActivityForResult\(s, REQ_INSTALL_PERM\)/.test(permBridge)
      && /onActivityResult/.test(permBridge)
      && /UpdateInstallReceiver\.launch/.test(permBridge)
      && /Theme\.Translucent\.NoTitleBar/.test(manifestSrc),
      "授权桥：透明 Activity 用 startActivityForResult 拉授权页，勾选返回 onActivityResult 续拉安装器（修「勾了授权没下文」）");
check(/new Intent\(ctx, InstallPermissionBridge\.class\)/.test(installRecv)
      && !/ACTION_MANAGE_UNKNOWN_APP_SOURCES/.test(installRecv),
      "无安装权限时不再直接弹设置页就 return，改走授权桥（设置页由桥用 forResult 拉起）");

/* ---- 2026-12-24 快捷键主界面入口已删除 ---- */
check(!/设置快捷键|快捷键设置|蓝牙键盘 \/ 手柄/.test(html),
      "主界面不再出现「设置快捷键」卡片与二级菜单入口");

/* ---- 2026-12-07 方向盘圆键同步可靠性 ---- */
check(/"\/api\/ptt\/native"/.test(host)
      && /syncPttToPage\(\)/.test(board)
      && /post\("\/api\/ptt\/native"/.test(html)
      && /pttPending/.test(board),
      "原生 PTT 状态既主动推送也由页面握手补拉，避免 JS 未加载完时方向键同步丢失");

/* ---- 2026-12-07 超宽屏右侧四块合并为一列 ---- */
check(/grid-template-columns:1\.32fr 1\.95fr 2\.25fr/.test(html)
      && /\.rowB\{display:flex;flex-direction:column;grid-area:1\/3\/2\/4;[\s\S]{0,120}overflow-y:auto/.test(html)
      && /\.card-lib \.grid-tiles\{flex:1;grid-auto-rows:minmax\(0,1fr\)/.test(html)
      && /\.card-lib \.preview\{flex:none;height:17vh/.test(html),
      "超宽屏右侧四块合并为一列且整栏一起滚动（快捷键不再单独锁定）；九格吃满剩余高度");

/* ---- 2026-12-07 点音效后取消选中 ---- */
check(/S\.sel = null;/.test(html)
      && /post\("\/api\/select", \{ id: null \}\)/.test(html)
      && /play\(id\);/.test(html),
      "点九格立即播放后清除选中态，下次点别的格子一步到位，无需先选中");

/* ---- 2026-12-07 五项修复：最近外放 / 演练路由 / 前台隐藏球 / 更新自检 ---- */
check(/markLastPtt/.test(host)
      && /TalkHost\.markLastPtt/.test(fs.readFileSync(path.join(ROOT, "src/com/car/talk/BallTalk.java"), "utf8"))
      && /setInterval\(\(\) => \{ if \(!S\.busy\) refresh\(\); \}, 2000\)/.test(html),
      "原生 PTT 结束也写入「最近一次外放」，页面 2 秒刷新，信息不再滞后");
check(/class LocalSpeaker/.test(fs.readFileSync(path.join(ROOT, "src/com/car/talk/LocalSpeaker.java"), "utf8"))
      && /LocalSpeaker\.playOnce\(pcm, RATE\)/.test(host)
      && /else if \(spk != null\) spk\.write\(out\)/.test(host)
      && /TalkHost\.isSandbox\(\)/.test(fs.readFileSync(path.join(ROOT, "src/com/car/talk/BallTalk.java"), "utf8")),
      "演练=车内 AudioTrack 出声且不下发 QNX；车外=只走 QNX 不外放本地，三条播放链互斥");
check(/public static void setBallVisible\(boolean show\)/.test(floatBallSrc)
      && /FloatBallService\.setBallVisible\(false\)/.test(board)
      && /FloatBallService\.setBallVisible\(true\)/.test(board)
      && /BoardActivity\.isForeground\(\)/.test(floatBallSrc),
      "App 前台隐藏系统悬浮球本体（收键窗保留），onPause 再显示");
check(/update:check/.test(board) && /UpdateChecker\.check\(getApplicationContext\(\)\)/.test(board)
      && /for \(int attempt = 0; attempt < 2; attempt\+\+\)/.test(updater)
      && /GitHub 网络不可达或 API 限流/.test(updater),
      "新增 --es test update:check 自检口；GitHub 请求失败重试一次并给明确错误，不再笼统「网络不可用」");

/* ---- 2026-12-07 严重 bug：进界面弹 USB 授权框 ---- */
check(!/HardKeyBinderMonitor\.start/.test(board)
      && /if \(on\) HardKeyBinderMonitor\.start\(app\); else HardKeyBinderMonitor\.stop\(\)/.test(host)
      && /vrkey_default_off_v2/.test(host)
      && /if \(online \|\| LocalAdb\.isAuthPending\(\)\)/.test(upMon),
      "方向盘键首次默认关闭；开启时才 bind Binder 松手监视（不弹授权），已在线/等授权时不重复建连接");
check(/o\.put\("ok", true\)/.test(updater)
      && /o\.put\("ok", false\)/.test(updater),
      "UpdateChecker 返回体带 ok 字段，桥接层不再把成功检查误判成「网络不可用」");

/* ---- 2026-12-07 长按方向盘闪退 + 关开关弹授权框 ---- */
check(/new java\.util\.ArrayList<LocalAdb\.StreamConn>\(LIVE\)/.test(
          fs.readFileSync(path.join(ROOT, "src/com/car/talk/VrKeyUpMonitor.java"), "utf8"))
      && !/for \(LocalAdb\.StreamConn c : LIVE\) c\.close\(\)/.test(
          fs.readFileSync(path.join(ROOT, "src/com/car/talk/VrKeyUpMonitor.java"), "utf8")),
      "VrKeyUpMonitor.closeAll 用快照遍历，修复 close 回调删 LIVE 导致的 ConcurrentModificationException 闪退");
check(!/Iccoa\.startFix\(app, desiredIccoa\)/.test(host)
      && !/boolean desiredIccoa = !on/.test(host),
      "方向盘开关不再自动触发 ICCOA 修复（那条路走 adb 会弹授权框），需要时手动点一键修复");
check(/#updateSheet \.sheet-box\{width:92vw;width:min\(560px,92vw\)\}/.test(html)
      && !/style="width:92vw;width:min\(760px/.test(html)
      && /#updateInfo\{font-size:var\(--fs-s\)/.test(html)
      && /#updateNotes\{font-size:var\(--fs-s\)/.test(html),
      "更新结果弹窗收窄，正文/说明/按钮都用统一三档字号（去掉旧内联 760px）");

/* ---- 2026-12-07 全界面三档字号：最小档=九格音效名 ---- */
const rawFont = html.match(/font-size:\s*(?!var\(--fs-)[^;}]+[;}]/g) || [];
check(/--fs-s:11px; --fs-m:13px; --fs-l:18px/.test(html)
      && /:root\{--fs-s:2\.2vh; --fs-m:2\.8vh; --fs-l:3\.6vh\}/.test(html)
      && /\.tile \.nm\{font-size:var\(--fs-s\)/.test(html)
      && rawFont.length === 0,
      "全界面字体只用小/中/大三档（车机 2.2/2.8/3.6vh，普通屏 11/13/18px），最小档等于九格音效名，无遗留 9~11px 小字");

/* ---- 2026-12-07 波形回归：点完取消选中后仍显示播放波形；原生 PTT 也有波形 ---- */
check(/previewId: null/.test(html)
      && /const sel = S\.previewId != null \? S\.previewId :/.test(html)
      && /S\.previewId = id;\s*\/\/ 点完清除选中也要保留波形/.test(html)
      && /S\.previewId = null;\s*renderPreview\(\);/.test(html),
      "点九格播放后仍用 previewId 渲染真实包络，播完再清；选中态依然一点即播");
check(/function startNativeWave\(\)/.test(html)
      && /function stopNativeWave\(\)/.test(html)
      && /startNativeWave\(\);/.test(html)
      && /stopNativeWave\(\);/.test(html),
      "方向盘/悬浮球原生 PTT 期间也喂滚动包络，波形图不再空白");

check(/web\.clearCache\(true\);/.test(board)
      && /web\.loadUrl\(PAGE/.test(board),
      "冷启动只清 WebView HTTP 缓存，换 APK 不吃旧页面；不清应用数据/音效库");

/* ---- 2026-12-07 坦克500 适配：通道可探测、界面按实测视口自适应 ---- */
const chCfg = fs.readFileSync(path.join(ROOT, "src/com/car/talk/ChannelConfig.java"), "utf8");
const chStore = fs.readFileSync(path.join(ROOT, "src/com/car/talk/ChannelStore.java"), "utf8");
const chProbe = fs.readFileSync(path.join(ROOT, "src/com/car/talk/ChannelProbe.java"), "utf8");
const qnx = fs.readFileSync(path.join(ROOT, "src/com/car/talk/QnxClient.java"), "utf8");
check(/public QnxClient\(\) \{ this\(ChannelConfig\.host\(\), ChannelConfig\.port\(\)\); \}/.test(qnx)
      && !/QNX_HOST/.test(qnx),
      "QnxClient 不再写死 193.18.1.200，默认地址由 ChannelConfig 提供（换车型可改）");
check(/DEFAULT_HOST = "193\.18\.1\.200"/.test(chCfg)
      && /sp\.getString\(K_HOST, ChannelConfig\.DEFAULT_HOST\)/.test(chStore)
      && /DEFAULT_PORT = 23/.test(chCfg),
      "默认通道仍是坦克400 实测值，但可持久化覆盖，老车行为不变");
check(/\/proc\/net\/route/.test(chProbe)
      && /probeLogin\(/.test(chProbe)
      && /newFixedThreadPool/.test(chProbe),
      "通道探测读路由表拿内网网段，并发扫 23 端口，并逐个验证 root 登录");
check(/Password:/.test(qnx)
      && /root 需要密码/.test(qnx)
      && /ChannelConfig\.setHint\("QNX 需要密码："/.test(qnx),
      "QNX 登录支持「Password:」分支，并把远端真实提示带进错误信息，不再只说未获得 root shell");
check(/"\/api\/channel\/probe"/.test(host)
      && /"\/api\/channel\/set"/.test(host)
      && /o\.put\("channel", ChannelStore\.toJson\(\)\)/.test(host),
      "暴露通道探测/保存接口，state 里带当前通道与远端提示");
check(/function measureViewport\(\)/.test(html)
      && !/applyAdaptiveLayout/.test(html)
      && !/data-layout=/.test(html)
      && !/setProperty\("--fs-s"/.test(html),
      "布局交给 CSS aspect-ratio 断点，JS 不再改字号/换布局（曾导致比例乱跳、间隙不齐）");
check(/@media \(min-aspect-ratio: 2\/1\)/.test(html)
      && /@media \(max-aspect-ratio: 1599\/1000\)/.test(html)
      && /@media \(max-aspect-ratio: 1\/1\)/.test(html),
      "三档断点仍在：超宽三列 / 窄横屏两列 / 近方形单列，换分辨率仍能排开");
check(/id="chSheet"/.test(html)
      && /id="chScan"/.test(html)
      && /runChannelProbe/.test(html)
      && /chDiagText/.test(html),
      "车外通道面板：显示屏幕/视口/DPR/UA，可一键探测并把可用地址保存为当前通道");

/* ---- 2026-12-24 Binder 双通道吞键：摆脱 ADB，也不再需要停用 Carlink ---- */
check(/com\.gwm\.app\.systemservices/.test(binderMon)
      && /com\.gwm\.app\.hardkey\.server\.HardKeyService/.test(binderMon)
      && /REG_CODE_DEFAULT = 1/.test(binderMon)
      && /REG_CODE_SCENE = 6/.test(binderMon)
      && /DEFAULT_DESCRIPTOR = "com\.gwm\.app\.hardkey\.IHardKeyListener"/.test(binderMon),
      "Binder 直连绑车厂 HardKeyService：code=1 可吞键 + code=6 并行回调");
check(/parseEvent/.test(binderMon)
      && /VrKeyReceiver\.onKeyUp\(\)/.test(binderMon)
      && /reply\.writeInt\(0\)/.test(binderMon)
      && /ISceneKeyListener/.test(binderMon),
      "解析 Parcel 的 [1,action,keyCode,0,repeat]：scene 通道 action=3 收尾且一律放行");
check(/reclaimDefault/.test(binderMon)
      && /VrKeyReceiver\.startFromBinder/.test(binderMon)
      && /reply\.writeInt\(eat \? 1 : 0\)/.test(binderMon)
      && /action == 0 \|\| action == 1/.test(binderMon),
      "code=1 吞长按不吞短按：按下时重新注册夺回 default listener，长按起喊并吞键挡住 Carlink");
check(/lastBinderStartMs/.test(vrKey)
      && /static void startFromBinder\(Context ctx\)/.test(vrKey)
      && /private static void startTalk\(Context ctx\)/.test(vrKey),
      "Binder 长按起喊 + 广播兼容去重，老车机仍走 vr://long_press");
check(/MAIN\.post/.test(binderMon)
      && /myGen != gen/.test(binderMon)
      && /READY_TIMEOUT_MS = 1500/.test(binderMon)
      && /fallbackToAdb/.test(binderMon),
      "回调转主线程 + 代次号丢弃旧连接 + 1.5s 未就绪回退 ADB（老车机兼容）");
check(/HardKeyBinderMonitor\.isReady\(\) \|\| VrKeyUpMonitor\.isOnline\(\)/.test(ball)
      && /keyUpOnline/.test(ball),
      "静音兜底必须判两条监视：只看 ADB 会在 Binder 在线时误启用静音自动收尾，切断说话停顿");
check(/vrmon_status.*binder|"binder"/.test(host)
      && /o\.put\("vrmon_binder", binderReady\)/.test(host)
      && /HardKeyBinderMonitor\.isReady\(\)/.test(host),
      "state 回报 binder 四态（binder/online/auth/offline），页面显示「直连在线·无需 ADB」");
check(!/HardKeyBinderMonitor\.start/.test(board)
      && /if \(on\) HardKeyBinderMonitor\.start\(app\); else HardKeyBinderMonitor\.stop\(\)/.test(host),
      "切入点不碰 App 启动：只在开启方向盘键/按住 PTT 时 bind，避免冷启动弹窗或占连接");

/* ---- 2026-12-08 安装完清理残余 APK（用户要求别留垃圾）---- */
const cleanupSrc = fs.readFileSync(path.join(ROOT, "src/com/car/talk/UpdateCleanup.java"), "utf8");
check(/ACTION_MY_PACKAGE_REPLACED/.test(cleanupSrc)
      && /cleanup\(ctx\.getApplicationContext\(\), true\)/.test(cleanupSrc)
      && /\.apk.*\.part|\.part.*\.apk/.test(cleanupSrc),
      "安装完成广播即时清理残余 APK/.part");
check(/cmp < 0/.test(cleanupSrc)
      && /尚未安装，保留安装包/.test(cleanupSrc)
      && /compareVersion\(AppVersion\.NAME, downloaded\)/.test(cleanupSrc)
      && /绝不动 installed_ver|不动 installed_ver/.test(cleanupSrc),
      "冷启动清理用版本比较守门：未安装不删包；保留 installed_ver 防重复弹安装器");
check(/android:name="\.UpdateCleanup"/.test(manifest)
      && /android.intent.action.MY_PACKAGE_REPLACED/.test(manifest)
      && /exported="false"/.test(manifest.slice(manifest.indexOf("UpdateCleanup") - 120,
                                                  manifest.indexOf("UpdateCleanup") + 120)),
      "manifest 注册 UpdateCleanup 接收 MY_PACKAGE_REPLACED，不对外 exported");
check(/UpdateCleanup\.cleanup\(getApplicationContext\(\), false\)/.test(board),
      "冷启动/onResume 兜底补清（ROM 拦广播时也能清）");

/* ---- 2026-12-24 版本行 + 后台开启自动静默检查更新 ---- */
check(/id="byline">张云浩 · GitHub</.test(html)
      && /<span id="verText">/.test(html)
      && !/作者|id="authorText"/.test(html),
      "版本行下方低调留「名字 · 平台」，不单独标注作者、不占独立一行");
const autoFn = (html.match(/async function autoCheckUpdate\(force\) \{[\s\S]*?\n\}/) || [""])[0];
check(/async function autoCheckUpdate\(force\)/.test(html)
      && !/toast|showSheet|showUpdateSheet/.test(autoFn)
      && /updateInfo = r;[\s\S]{0,80}renderUpdateBtn\(\)/.test(autoFn),
      "自动检查完全静默：无更新/网络失败都不 toast 不弹窗，只更新按钮状态");
check(/window\.onAppResume = \(\) => autoCheckUpdate\(false\)/.test(html)
      && /visibilitychange/.test(html)
      && /autoCheckUpdate\(true\)/.test(html)
      && /window\.onAppResume && window\.onAppResume\(\)/.test(board),
      "冷启动 + 原生 onResume + visibilitychange 三路覆盖「每次后台开启」");
check(/AUTO_CHECK_GAP_MS = 10 \* 60 \* 1000/.test(html)
      && /if \(!force && now - lastAutoCheck < AUTO_CHECK_GAP_MS\) return;/.test(html)
      && /autoChecking/.test(html),
      "10 分钟节流 + 并发保护，避免未认证 GitHub API 被 60 次/小时限流");
check(/b\.textContent = avail \? "可更新" : "检查更新"/.test(html)
      && /b\.classList\.toggle\("has-update", avail\)/.test(html)
      && /\.sysrow \.act\.has-update/.test(html)
      && /if \(updateInfo && updateInfo\.update\) \{ showUpdateSheet\(updateInfo\); return; \}/.test(html)
      && /showUpdateSheet\(r\)/.test(html),
      "有更新仅在检查更新按钮位置显示「可更新」并高亮、点击才展开弹层；手动检查仍弹结果");

console.log("\n结果：" + pass + " 项通过，" + fail + " 项失败");
process.exit(fail ? 1 : 0);
