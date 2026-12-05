/*
 * bridge.js —— 让「网页版」那份 index.html 在 APK 里原样跑起来。
 *
 * 页面里的业务代码一行没改，它照旧 fetch("/api/xxx")。这里把 window.fetch 换掉，
 * 转给原生单入口 CarTalkHost.call(JSON)，再把结果包装成 Response 形状。
 *
 * 为什么用单入口：页面的方法名/参数只有那份 html 知道，单入口只需要一个转发点，
 * 原生侧不会因为猜错方法名而返工。
 *
 * 为什么必须异步：@JavascriptInterface 是同步调用，建 telnet 连接、上传几十 KB、
 * 等 wave 播完都可能耗时数秒；同步返回会把 WebView 的 JS 线程连同界面一起卡死。
 * 所以原生 call() 只登记任务并立刻返回 {id}，完成后回调 window.__carTalkResolve(id, json)。
 */
(function () {
  var Native = window.CarTalkHost;

  /* 页面靠这个标记走 APK 分支（改脚注文案、隐藏网页专属措辞） */
  if (Native) window.Native = true;

  /* 不在 APK 里（直接拿浏览器打开）时保持原生 fetch，页面自然降级为「无通道」 */
  if (!Native) return;

  var seq = 0;
  var pending = {};
  var TIMEOUT_MS = 90000;      // 长按 20s 上限 + 分片积压 + 上传，留足余量

  function makeResponse(data) {
    var ok = !data || data.ok !== false;
    return {
      ok: ok,
      status: ok ? 200 : 500,
      statusText: ok ? "OK" : "ERR",
      headers: { get: function () { return null; } },
      json: function () { return Promise.resolve(data || {}); },
      text: function () { return Promise.resolve(JSON.stringify(data || {})); }
    };
  }

  /* 分块 btoa：大文件（导入 WAV）一次 btoa 会撑爆参数长度 */
  function toB64(u8) {
    var s = "", CH = 0x8000;
    for (var i = 0; i < u8.length; i += CH) {
      s += String.fromCharCode.apply(null, u8.subarray(i, i + CH));
    }
    return btoa(s);
  }

  window.__carTalkResolve = function (id, json) {
    var p = pending[id];
    if (!p) return;                     // 已超时或已释放
    delete pending[id];
    clearTimeout(p.timer);
    var data;
    try { data = JSON.parse(json); }
    catch (e) { data = { ok: false, error: "原生回包无法解析" }; }
    p.resolve(makeResponse(data));
  };

  window.fetch = function (url, opt) {
    opt = opt || {};
    var path = String(url);

    if (path.indexOf("/api/") !== 0) {
      return Promise.reject(new Error("离线运行，无此资源：" + path));
    }

    var body = opt.body;
    var payload = {};
    if (body && typeof body === "object" && body.byteLength != null) {
      payload.b64 = toB64(body);
    } else if (typeof body === "string") {
      payload.text = body;
    }

    return new Promise(function (resolve) {
      var id = ++seq;
      var timer = setTimeout(function () {
        delete pending[id];
        resolve(makeResponse({ ok: false, error: "通道超时" }));
      }, TIMEOUT_MS);
      pending[id] = { resolve: resolve, timer: timer };

      var req = {
        id: id,                          // 原生必须用这个 id 回调，否则两侧对不上
        path: path,
        method: opt.method || "GET",
        headers: opt.headers || {},
        body: payload
      };

      var ret;
      try {
        ret = Native.call(JSON.stringify(req));
      } catch (e) {
        clearTimeout(timer);
        delete pending[id];
        resolve(makeResponse({ ok: false, error: String((e && e.message) || e) }));
        return;
      }

      /* 原生也可以直接同步给结果（轻量查询走这条，省一次往返） */
      try {
        var r = JSON.parse(ret);
        if (r && r.sync) {
          clearTimeout(timer);
          delete pending[id];
          resolve(makeResponse(r.data || {}));
        }
      } catch (e) { /* 不是 JSON 就等异步回调 */ }
    });
  };
})();
