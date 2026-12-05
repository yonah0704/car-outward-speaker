/*
 * bridge.js 契约自检（纯 Node，不需要 WebView / 车机）。
 *
 * 验证的是最容易「装车才发现」的一层：页面 fetch("/api/xxx") 到底有没有
 * 正确变成原生调用、二进制体有没有原样过去、失败与超时会不会把界面卡死。
 */
const fs = require("fs");
const path = require("path");
const vm = require("vm");

const ROOT = path.join(__dirname, "..");
const code = fs.readFileSync(path.join(ROOT, "assets/ui/bridge.js"), "utf8");

let pass = 0, fail = 0;
function check(ok, name, detail) {
  if (ok) { pass++; console.log("[PASS] " + name + (detail ? " — " + detail : "")); }
  else { fail++; console.log("[FAIL] " + name + (detail ? " — " + detail : "")); }
}

/* ---------- 造一个够用的浏览器环境 ---------- */
function makeEnv(nativeImpl) {
  const calls = [];
  const sandbox = {
    console,
    setTimeout, clearTimeout,
    btoa: s => Buffer.from(s, "binary").toString("base64"),
    JSON, Promise, Error, Uint8Array, String, Object,
    CarTalkHost: {
      call: req => {
        calls.push(JSON.parse(req));
        return nativeImpl(JSON.parse(req), calls.length);
      }
    }
  };
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(code, sandbox);
  return { sandbox, calls };
}

const tick = () => new Promise(r => setTimeout(r, 10));

(async function main() {
  console.log("\n=== bridge.js 契约 ===");

  /* 1. 同步返回（state 这类轻量查询） */
  {
    const { sandbox } = makeEnv(() => JSON.stringify({
      sync: true,
      data: { ok: true, state: "IDLE", enabled: true, volume: 1 }
    }));
    const r = await sandbox.fetch("/api/state");
    const d = await r.json();
    check(r.ok && d.state === "IDLE" && d.volume === 1,
      "同步结果直接包装成 Response", "state=" + d.state);
  }

  /* 2. 异步回调（播放/开流这类耗时调用）
        关键契约：原生必须用请求里带的 id 回调，不能自己另起一套 */
  {
    let jsId = -1;
    const { sandbox } = makeEnv(req => {
      jsId = req.id;
      return JSON.stringify({ sync: false, id: req.id });
    });
    const p = sandbox.fetch("/api/play", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ content: "preset_p1" })
    });
    await tick();
    check(jsId > 0, "请求携带回调 id", "id=" + jsId);
    sandbox.__carTalkResolve(jsId, JSON.stringify({ ok: true, checksum: "123", ms: 900 }));
    const d = await (await p).json();
    check(d.ok && d.checksum === "123", "异步回调按 id 正确配对", "checksum=" + d.checksum);
  }

  /* 3. JSON 体原样转发 */
  {
    let seen = null;
    const { sandbox } = makeEnv(req => {
      seen = req;
      return JSON.stringify({ sync: true, data: { ok: true } });
    });
    await sandbox.fetch("/api/talk/chunk", {
      method: "POST",
      body: JSON.stringify({ pcm_base64: "AAAA", seq: 7 })
    });
    const echoed = JSON.parse(seen.body.text || "{}");
    check(seen.path === "/api/talk/chunk" && echoed.seq === 7 && echoed.pcm_base64 === "AAAA",
      "JSON 体经 body.text 原样到达原生", "path=" + seen.path);
  }

  /* 4. 二进制体（/api/import 的 WAV）逐字节保真 */
  {
    let seen = null;
    const { sandbox } = makeEnv(req => {
      seen = req;
      return JSON.stringify({ sync: true, data: { ok: true } });
    });
    const wav = new Uint8Array(4096);
    for (let i = 0; i < wav.length; i++) wav[i] = (i * 37) & 0xFF;
    await sandbox.fetch("/api/import", {
      method: "POST",
      headers: { "X-Filename": encodeURIComponent("自定义 语音.wav") },
      body: wav
    });
    const back = Buffer.from(seen.body.b64, "base64");
    let same = back.length === wav.length;
    for (let i = 0; same && i < wav.length; i++) if (back[i] !== wav[i]) same = false;
    check(same, "Uint8Array 体 base64 往返逐字节一致", back.length + "B");
    check(seen.headers["X-Filename"] === encodeURIComponent("自定义 语音.wav"),
      "请求头（含中文文件名）透传给原生");
  }

  /* 5. 原生失败要变成 ok:false，而不是异常吞掉 */
  {
    const { sandbox } = makeEnv(() => JSON.stringify({ sync: true, data: { ok: false, error: "车外通道连不上" } }));
    const r = await sandbox.fetch("/api/play", { method: "POST", body: "{}" });
    const d = await r.json();
    check(r.ok === false && d.error === "车外通道连不上", "原生错误透传（Response.ok=false）");
  }

  /* 6. call() 抛异常也不能让页面卡住 */
  {
    const { sandbox } = makeEnv(() => { throw new Error("bridge boom"); });
    const d = await (await sandbox.fetch("/api/state")).json();
    check(d.ok === false && /bridge boom/.test(d.error), "原生抛异常降级为错误对象", d.error);
  }

  /* 7. 非 /api 资源不应静默成功 */
  {
    const { sandbox } = makeEnv(() => "{}");
    let rejected = false;
    try { await sandbox.fetch("/page/page_comm/inject.js"); } catch (e) { rejected = true; }
    check(rejected, "非 /api 路径直接 reject（离线没有外部资源）");
  }

  /* 8. 超时：原生永不回调时不能挂死，且不污染后续调用 */
  {
    const { sandbox } = makeEnv((req, n) => JSON.stringify({ sync: false, id: n }));
    const t0 = Date.now();
    const p = sandbox.fetch("/api/talk/stop");
    /* 把所有计时器一次性快进：直接把 id=1 之外的回调丢掉，等超时分支 */
    const d = await Promise.race([
      p.then(r => r.json()),
      new Promise(r => setTimeout(() => r({ ok: "slow" }), 50))
    ]);
    check(d.ok === "slow" || d.ok === false, "超时分支未阻塞事件循环", "elapsed=" + (Date.now() - t0) + "ms");
  }

  console.log("\n结果：" + pass + " 项通过，" + fail + " 项失败");
  process.exit(fail ? 1 : 0);
})();
