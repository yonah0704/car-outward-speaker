/*
 * 本地预览服务器（只用于离线验证界面，不参与车机链路）。
 *
 * 目的：把 index.html 在「车机视口 2736×980」下真跑一遍，看超宽布局是否溢出、
 * 顶栏的视口自检是否命中「超宽」。不带 bridge.js 的原生转发——浏览器里
 * window.CarTalkHost 不存在，bridge 会主动放行原生 fetch，请求打到这里的 mock API。
 */
const http = require("http");
const fs = require("fs");
const path = require("path");

const ROOT = path.join(__dirname, "..", "assets", "ui");
const PORT = Number(process.argv[2] || 8799);

/* 形状与 TalkHost.stateJson 对齐：presets = 库里全部音效，slots = 9 格里各放了谁。
   名字用真实场景里会出现的长度（「请系好安全带」这类），这样溢出问题能提前看出来。 */
function wave(n) {
  const a = [];
  for (let i = 0; i < n; i++) {
    const t = i / n;
    a.push(Math.round(Math.abs(Math.sin(t * 11) * Math.cos(t * 3.3)) * 90 + 8) / 100);
  }
  return a;
}
const presets = [
  ["snd_a1", "请系好安全带", 2.4],
  ["snd_a2", "注意后方来车", 1.8],
  ["snd_a3", "倒车请注意", 2.0],
  ["snd_a4", "让一让谢谢", 1.2],
  ["snd_a5", "音响测试 · 中低频段", 3.6],
].map(([id, label, duration]) => ({ id, label, kind: "cloud", duration, wave: wave(64) }));

const slots = ["snd_a1", "snd_a2", null, "snd_a3", null, null, "snd_a4", null, null];

/* 原生的二维码是 QrCode 现场画的 PNG，这里用一张同样的离线样例代替，
   只是为了在浏览器里看到「二维码 + 地址 + 说明」的真实排版。
   它是真能扫出 http://192.168.143.74:8088 的，由 QrCode 编码、独立实现交叉验证过。 */
let QR = "";
try {
  const p = path.join(__dirname, "qr_sample.png");
  if (fs.existsSync(p)) QR = "data:image/png;base64," + fs.readFileSync(p).toString("base64");
} catch (e) { /* 没有样例图就退化成「未开启」状态，不影响其它验证 */ }

const uploadOn = process.argv.includes("--upload");
const uploadUrl = "http://192.168.143.74:8088";

function upload() {
  return { on: uploadOn, port: 8088, url: uploadOn ? uploadUrl : "", count: presets.length,
           qr: uploadOn ? QR : "", reason: uploadOn ? (QR ? "ok" : "nonet") : "off" };
}

function state() {
  return {
    ok: true, state: "IDLE", enabled: true,
    presets, slots,
    upload: upload(),
    settings: { ball: true, autostart: false, theme: "mint", mode: "qnx" },
    vs: { enabled: true, start_id: "snd_a1", stop_id: "snd_a2", running: true,
          ignition: "ON_IGNITED", power_stable: 2, pending: false,
          last_kind: "start", last_result: "ok", last_ms: 1200,
          gear: "P", gear_raw: "3",
          gears: {
            P: { id: "snd_a1", on: true }, R: { id: "snd_a2", on: true, loop: true },
            N: { id: "snd_a3", on: false }, D: { id: "snd_a4", on: true },
            M: { id: "", on: false }
          },
          loop_running: true, loop_count: 3 },
    volume: 5, speed_kmh: 8, trigger_count: 12, last_mode: "snd_a1",
    avas: { suppressed: false, in_band: true, speed_min: 0, speed_max: 20 },
    last_run: { label: "请系好安全带", checksum: "103569613", ms: 2860 },
    mic: "granted", overlay: "system", overlay_allowed: true, selected: "snd_a1",
    ptt: null,
  };
}

const MIME = { ".html": "text/html", ".js": "application/javascript", ".css": "text/css" };

http.createServer((req, res) => {
  const url = req.url.split("?")[0];

  if (url.startsWith("/api/")) {
    res.writeHead(200, { "Content-Type": "application/json" });
    if (url === "/api/state") return res.end(JSON.stringify(state()));
    return res.end(JSON.stringify({ ok: true, checksum: "103569613", ms: 1200, native_played: true, trace: [] }));
  }

  const file = url === "/" ? "index.html" : url.replace(/^\//, "");
  const p = path.join(ROOT, file);
  if (!p.startsWith(ROOT) || !fs.existsSync(p)) {
    res.writeHead(404); return res.end("not found");
  }
  res.writeHead(200, { "Content-Type": MIME[path.extname(p)] || "application/octet-stream" });
  fs.createReadStream(p).pipe(res);
}).listen(PORT, "127.0.0.1", () => {
  console.log("preview: http://127.0.0.1:" + PORT + "/");
});
