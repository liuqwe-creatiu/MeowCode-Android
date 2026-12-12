"use strict";
/**
 * MeowCode Android 宿主：在内置 Debian 的 Node.js 里运行桌面版主进程（desktop/main.cjs），
 * 并在 127.0.0.1 上提供 WebView 用的 HTTP 桥：
 *   /                 → desktop/renderer（原版界面）+ 注入 Android 预加载脚本
 *   /__ipc/*          → ipcMain.handle / ipcMain.on（等价于 Electron IPC）
 *   /__ipc/events     → SSE：webContents.send 推给界面
 *   /__proto/<scheme> → protocol.handle（meow-media:// 壁纸等）
 * 只接受带 token 的请求（同机其他 App 也能访问 127.0.0.1，必须鉴权）。
 */
const Module = require("node:module");
const path = require("node:path");
const fs = require("node:fs");
const http = require("node:http");
const crypto = require("node:crypto");

const ROOT = path.resolve(__dirname, "..");
const SHIM = path.join(__dirname, "electron-shim.cjs");
const origResolve = Module._resolveFilename;
Module._resolveFilename = function (request, parent, ...rest) {
  if (request === "electron") return SHIM;
  return origResolve.call(this, request, parent, ...rest);
};
process.resourcesPath = path.join(ROOT, "resources");
process.env.UV_USE_IO_URING = "0";
process.on("uncaughtException", (e) => console.error("[host] uncaught:", e && e.stack || e));
process.on("unhandledRejection", (e) => console.error("[host] unhandled:", e && e.stack || e));

const electron = require(SHIM);
const A = electron.__android;
const PORT = Number(process.env.MEOW_HOST_PORT || 17860);
const TOKEN = process.env.MEOW_HOST_TOKEN || crypto.randomBytes(24).toString("base64url");
const RENDERER = path.join(ROOT, "desktop", "renderer");
const ANDROID_WEB = path.join(__dirname, "web");

const MIME = {
  ".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".mjs": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8", ".json": "application/json", ".svg": "image/svg+xml", ".png": "image/png",
  ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".gif": "image/gif", ".webp": "image/webp", ".ico": "image/x-icon",
  ".woff": "font/woff", ".woff2": "font/woff2", ".ttf": "font/ttf", ".otf": "font/otf", ".wasm": "application/wasm",
  ".mp4": "video/mp4", ".webm": "video/webm", ".mp3": "audio/mpeg", ".wav": "audio/wav", ".txt": "text/plain; charset=utf-8",
  ".map": "application/json",
};

// ---------------------------------------------------------------- 序列化（结构化克隆的子集）
function encode(value, seen = new WeakSet()) {
  if (value === undefined) return { __u: 1 };
  if (value === null || typeof value !== "object") {
    if (typeof value === "number" && !Number.isFinite(value)) return { __n: String(value) };
    if (typeof value === "bigint") return Number(value);
    if (typeof value === "function") return undefined;
    return value;
  }
  if (Buffer.isBuffer(value) || value instanceof Uint8Array) return { __b: Buffer.from(value).toString("base64") };
  if (value instanceof ArrayBuffer) return { __b: Buffer.from(value).toString("base64") };
  if (value instanceof Date) return { __d: value.toISOString() };
  if (value instanceof Error) return { __e: value.message, name: value.name, stack: value.stack };
  if (value instanceof Map) return { __m: [...value.entries()].map(([k, v]) => [encode(k, seen), encode(v, seen)]) };
  if (value instanceof Set) return { __s: [...value].map((v) => encode(v, seen)) };
  if (seen.has(value)) return null;
  seen.add(value);
  if (Array.isArray(value)) return value.map((v) => { const e = encode(v, seen); return e === undefined ? null : e; });
  const out = {};
  for (const [k, v] of Object.entries(value)) {
    if (v === undefined) continue;
    const e = encode(v, seen);
    if (e !== undefined) out[k] = e;
  }
  if (Object.keys(out).some((k) => k.startsWith("__"))) return { __o: out };
  return out;
}
function decode(value) {
  if (value === null || typeof value !== "object") return value;
  if (Array.isArray(value)) return value.map(decode);
  if ("__u" in value) return undefined;
  if ("__b" in value) return Buffer.from(value.__b, "base64");
  if ("__d" in value) return new Date(value.__d);
  if ("__n" in value) return Number(value.__n);
  if ("__o" in value) { const o = {}; for (const [k, v] of Object.entries(value.__o)) o[k] = decode(v); return o; }
  if ("__m" in value) return new Map(value.__m.map(([k, v]) => [decode(k), decode(v)]));
  if ("__s" in value) return new Set(value.__s.map(decode));
  const o = {};
  for (const [k, v] of Object.entries(value)) o[k] = decode(v);
  return o;
}

// ---------------------------------------------------------------- SSE
const clients = new Set();
const backlog = [];
let seq = 0;
A.rendererChannel.on("send", ({ channel, args }) => {
  const msg = { id: ++seq, channel, args: encode(args) };
  backlog.push(msg);
  if (backlog.length > 200) backlog.shift();
  const line = `id: ${msg.id}\ndata: ${JSON.stringify(msg)}\n\n`;
  for (const res of clients) res.write(line);
});
setInterval(() => { for (const res of clients) res.write(`: ping\n\n`); }, 15_000).unref();

// ---------------------------------------------------------------- 工具
function readBody(req, limit = 512 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = []; let size = 0;
    req.on("data", (c) => { size += c.length; if (size > limit) { reject(new Error("body too large")); req.destroy(); } else chunks.push(c); });
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}
function sendJson(res, status, body) {
  const data = Buffer.from(JSON.stringify(body));
  res.writeHead(status, { "content-type": "application/json; charset=utf-8", "content-length": data.length, "cache-control": "no-store" });
  res.end(data);
}
function parseCookies(header) {
  const out = {};
  for (const part of String(header || "").split(";")) {
    const i = part.indexOf("=");
    if (i > 0) out[part.slice(0, i).trim()] = decodeURIComponent(part.slice(i + 1).trim());
  }
  return out;
}
function authorized(req, url) {
  const t = url.searchParams.get("t") || parseCookies(req.headers.cookie).meow_t || (req.headers.authorization || "").replace(/^Bearer\s+/i, "");
  if (!t) return false;
  const a = Buffer.from(t), b = Buffer.from(TOKEN);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}

let injectedIndex = null;
function indexHtml() {
  if (injectedIndex) return injectedIndex;
  const src = fs.readFileSync(path.join(RENDERER, "index.html"), "utf8");
  const inject =
    `<link rel="stylesheet" href="/__android/android.css">` +
    `<script src="/__android/meow-preload.js"></script>`;
  // 原版 viewport 由 Android 预加载脚本按屏幕重新计算（横屏手机放大逻辑分辨率）
  injectedIndex = src.replace(/<meta name="viewport"[^>]*>/i, "").replace(/<head>/i, `<head>${inject}`);
  return injectedIndex;
}

let preloadJs = null;
function buildPreload() {
  if (preloadJs) return preloadJs;
  const runtime = fs.readFileSync(path.join(ANDROID_WEB, "ipc-runtime.js"), "utf8");
  const original = fs.readFileSync(path.join(ROOT, "desktop", "preload.cjs"), "utf8");
  const extras = fs.readFileSync(path.join(ANDROID_WEB, "android-ui.js"), "utf8");
  // 原版 preload.cjs 原样执行：require("electron") 换成基于 HTTP 的 ipcRenderer
  preloadJs = `${runtime}\n;(function(require, process){\n${original}\n})(window.__meowRequire, window.__meowProcess);\n${extras}\n`;
  return preloadJs;
}

function serveFile(res, file, extraHeaders = {}) {
  fs.stat(file, (err, st) => {
    if (err || !st.isFile()) { res.writeHead(404); res.end("not found"); return; }
    res.writeHead(200, {
      "content-type": MIME[path.extname(file).toLowerCase()] || "application/octet-stream",
      "content-length": st.size,
      "cache-control": "no-cache",
      ...extraHeaders,
    });
    fs.createReadStream(file).pipe(res);
  });
}

async function serveProtocol(req, res, scheme, rest, search) {
  const handler = A.protocolHandlers.get(scheme);
  if (!handler) { res.writeHead(404); res.end(); return; }
  const headers = new Headers();
  for (const [k, v] of Object.entries(req.headers)) if (typeof v === "string") headers.set(k, v);
  const request = new Request(`${scheme}://${rest}${search}`, { method: req.method, headers });
  const response = await handler(request);
  const out = {};
  response.headers.forEach((v, k) => { out[k] = v; });
  out["access-control-allow-origin"] = "*";
  res.writeHead(response.status, out);
  if (!response.body) { res.end(); return; }
  const reader = response.body.getReader();
  res.on("close", () => reader.cancel().catch(() => {}));
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    if (!res.write(Buffer.from(value))) await new Promise((r) => res.once("drain", r));
  }
  res.end();
}

function listDir(target, showHidden) {
  const dir = path.resolve(target || "/");
  const entries = [];
  for (const d of fs.readdirSync(dir, { withFileTypes: true })) {
    if (!showHidden && d.name.startsWith(".")) continue;
    const full = path.join(dir, d.name);
    let isDir = d.isDirectory(), size = 0, mtime = 0;
    try { const st = fs.statSync(full); isDir = st.isDirectory(); size = st.size; mtime = st.mtimeMs; } catch {}
    entries.push({ name: d.name, path: full, dir: isDir, size, mtime });
  }
  entries.sort((a, b) => (a.dir === b.dir ? a.name.localeCompare(b.name) : a.dir ? -1 : 1));
  return { path: dir, parent: path.dirname(dir) === dir ? null : path.dirname(dir), entries };
}

// ---------------------------------------------------------------- HTTP
let rendererConnected = false;
const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, `http://127.0.0.1:${PORT}`);
  try {
    if (url.pathname === "/__health") return sendJson(res, 200, { ok: true });
    if (!authorized(req, url)) { res.writeHead(403); res.end("forbidden"); return; }
    const p = url.pathname;

    if (p === "/" || p === "/index.html") {
      const body = Buffer.from(indexHtml());
      res.writeHead(200, {
        "content-type": "text/html; charset=utf-8",
        "content-length": body.length,
        "cache-control": "no-store",
        "set-cookie": `meow_t=${encodeURIComponent(TOKEN)}; Path=/; HttpOnly; SameSite=Strict`,
      });
      res.end(body);
      return;
    }
    if (p === "/__android/meow-preload.js") {
      const body = Buffer.from(buildPreload());
      res.writeHead(200, { "content-type": "text/javascript; charset=utf-8", "content-length": body.length, "cache-control": "no-store" });
      res.end(body);
      return;
    }
    if (p.startsWith("/__android/")) return serveFile(res, path.join(ANDROID_WEB, path.basename(p)));

    if (p === "/__ipc/events") {
      res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-store", connection: "keep-alive" });
      res.write(`retry: 1000\n\n`);
      const last = Number(req.headers["last-event-id"] || url.searchParams.get("last") || 0);
      if (last) for (const m of backlog) if (m.id > last) res.write(`id: ${m.id}\ndata: ${JSON.stringify(m)}\n\n`);
      clients.add(res);
      req.on("close", () => clients.delete(res));
      return;
    }
    if (p === "/__ipc/invoke" && req.method === "POST") {
      const { channel, args } = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      try {
        const value = await electron.ipcMain._invoke(channel, decode(args));
        return sendJson(res, 200, { ok: true, value: encode(value) });
      } catch (error) {
        const message = error?.message ?? String(error);
        return sendJson(res, 200, { ok: false, error: `Error invoking remote method '${channel}': Error: ${message}`, message });
      }
    }
    if (p === "/__ipc/sync" && req.method === "POST") {
      const { channel, args } = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      return sendJson(res, 200, { value: encode(electron.ipcMain._sendSync(channel, decode(args))) });
    }
    if (p === "/__ipc/send" && req.method === "POST") {
      const { channel, args } = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      electron.ipcMain._send(channel, decode(args));
      return sendJson(res, 200, { ok: true });
    }
    if (p === "/__ipc/ready" && req.method === "POST") {
      // 页面（重新）加载完成：等价于 did-finish-load
      const win = A.mainWindow();
      if (win) win._rendererReady();
      rendererConnected = true;
      return sendJson(res, 200, { ok: true });
    }
    if (p === "/__ipc/display" && req.method === "POST") {
      const d = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      const wasDark = A.display.dark;
      Object.assign(A.display, {
        width: Math.max(320, Math.round(d.width || A.display.width)),
        height: Math.max(240, Math.round(d.height || A.display.height)),
        scaleFactor: d.scale || A.display.scaleFactor,
        dark: Boolean(d.dark),
      });
      if (wasDark !== A.display.dark) electron.nativeTheme.emit("updated");
      electron.screen.emit("display-metrics-changed", {}, electron.screen.getPrimaryDisplay(), ["bounds", "workArea"]);
      return sendJson(res, 200, { ok: true });
    }
    if (p === "/__ipc/dialog-result" && req.method === "POST") {
      const { id, result } = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      return sendJson(res, 200, { ok: A.resolveDialog(id, result) });
    }
    if (p === "/__fs/list" && req.method === "POST") {
      const { path: target, hidden } = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      try { return sendJson(res, 200, listDir(target, hidden)); } catch (e) { return sendJson(res, 200, { error: e.message }); }
    }
    if (p === "/__fs/mkdir" && req.method === "POST") {
      const { path: target } = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      try { fs.mkdirSync(target, { recursive: true }); return sendJson(res, 200, { ok: true }); } catch (e) { return sendJson(res, 200, { error: e.message }); }
    }
    if (p === "/__fs/file") {
      // 预览本地文件（图片等）：只读
      return serveFile(res, path.resolve(url.searchParams.get("path") || "/"));
    }
    if (p.startsWith("/__proto/")) {
      const rest = p.slice("/__proto/".length);
      const i = rest.indexOf("/");
      const scheme = i < 0 ? rest : rest.slice(0, i);
      const remain = i < 0 ? "" : rest.slice(i + 1);
      const search = new URLSearchParams(url.search); search.delete("t");
      const s = search.toString();
      return await serveProtocol(req, res, scheme, remain, s ? `?${s}` : "");
    }
    if (p === "/__notification/click" && req.method === "POST") {
      const { id, action, reply } = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      const n = A.notifications.get(Number(id));
      if (n) { if (reply) n.emit("reply", {}, reply); else if (action != null) n.emit("action", {}, action); else n.emit("click", {}); }
      return sendJson(res, 200, { ok: true });
    }
    if (p === "/__app/event" && req.method === "POST") {
      const { name } = JSON.parse((await readBody(req)).toString("utf8") || "{}");
      const win = A.mainWindow();
      if (name === "foreground") { electron.app.emit("activate", {}, true); win?.emit("focus"); win?.emit("show"); }
      if (name === "background") { win?.emit("blur"); }
      if (name === "back") {
        // 安卓返回键：交给界面（关闭弹窗等），界面不处理时退到后台
        A.rendererChannel.emit("send", { channel: "__android:back", args: [] });
      }
      return sendJson(res, 200, { ok: true });
    }

    // 静态资源：desktop/renderer
    const rel = decodeURIComponent(p).replace(/^\/+/, "");
    const file = path.resolve(RENDERER, rel);
    if (!file.startsWith(RENDERER)) { res.writeHead(403); res.end(); return; }
    if (rel === "island.html") return serveFile(res, file);
    return serveFile(res, file);
  } catch (error) {
    console.error("[host] request failed:", req.url, error);
    if (!res.headersSent) sendJson(res, 500, { error: error?.message ?? String(error) });
    else res.end();
  }
});

server.listen(PORT, "127.0.0.1", () => {
  console.log(`[host] MeowCode bridge listening on 127.0.0.1:${PORT}`);
  // 原版桌面主进程
  require(path.join(ROOT, "desktop", "main.cjs"));
  setImmediate(() => electron.app._markReady());
  try { fs.writeFileSync(process.env.MEOW_READY_FILE || "/tmp/meowcode-host.ready", String(PORT)); } catch {}
});
