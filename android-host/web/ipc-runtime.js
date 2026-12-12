/* MeowCode Android：用 HTTP + SSE 实现 Electron 的 ipcRenderer，供原版 preload.cjs 原样运行 */
(function () {
  "use strict";
  // ---- 视口：横屏手机的高度只有 ~390dp，原版界面按 ≥480 设计；按比例缩小让内容放得下
  (function () {
    var short = Math.min(screen.width, screen.height) || 400;
    var scale = Math.max(0.68, Math.min(1, short / 470));
    try { var o = parseFloat(localStorage.getItem("meow:android-scale")); if (o >= 0.5 && o <= 1.5) scale = o; } catch (e) {}
    var s = scale.toFixed(3);
    document.write('<meta name="viewport" content="width=device-width, initial-scale=' + s + ', minimum-scale=' + s + ', maximum-scale=' + s + ', user-scalable=no, viewport-fit=cover">');
    window.__meowAndroidScale = scale;
  })();
  function encode(value) {
    if (value === undefined) return { __u: 1 };
    if (value === null || typeof value !== "object") return value;
    if (value instanceof ArrayBuffer) value = new Uint8Array(value);
    if (ArrayBuffer.isView(value)) {
      var bytes = new Uint8Array(value.buffer, value.byteOffset, value.byteLength), bin = "";
      for (var i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
      return { __b: btoa(bin) };
    }
    if (value instanceof Date) return { __d: value.toISOString() };
    if (value instanceof Map) return { __m: Array.from(value.entries()).map(function (e) { return [encode(e[0]), encode(e[1])]; }) };
    if (value instanceof Set) return { __s: Array.from(value).map(encode) };
    if (Array.isArray(value)) return value.map(encode);
    var out = {}, special = false;
    Object.keys(value).forEach(function (k) {
      var v = value[k];
      if (v === undefined || typeof v === "function") return;
      if (k.indexOf("__") === 0) special = true;
      out[k] = encode(v);
    });
    return special ? { __o: out } : out;
  }
  function decode(value) {
    if (value === null || typeof value !== "object") return value;
    if (Array.isArray(value)) return value.map(decode);
    if ("__u" in value) return undefined;
    if ("__b" in value) { var s = atob(value.__b), u = new Uint8Array(s.length); for (var i = 0; i < s.length; i++) u[i] = s.charCodeAt(i); return u; }
    if ("__d" in value) return new Date(value.__d);
    if ("__n" in value) return Number(value.__n);
    if ("__e" in value) { var e = new Error(value.__e); e.name = value.name || "Error"; return e; }
    if ("__o" in value) { var o = {}; Object.keys(value.__o).forEach(function (k) { o[k] = decode(value.__o[k]); }); return o; }
    if ("__m" in value) return new Map(value.__m.map(function (e) { return [decode(e[0]), decode(e[1])]; }));
    if ("__s" in value) return new Set(value.__s.map(decode));
    var r = {}; Object.keys(value).forEach(function (k) { r[k] = decode(value[k]); }); return r;
  }

  var listeners = Object.create(null);
  var fakeEvent = { sender: null, senderId: 0 };
  function dispatch(channel, args) {
    var list = listeners[channel];
    if (!list) return;
    list.slice().forEach(function (fn) {
      try { fn.apply(null, [fakeEvent].concat(args)); } catch (e) { console.error(e); }
    });
  }

  var ipcRenderer = {
    invoke: function (channel) {
      var args = Array.prototype.slice.call(arguments, 1);
      return fetch("/__ipc/invoke", {
        method: "POST", credentials: "same-origin",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ channel: channel, args: encode(args) }),
      }).then(function (r) { return r.json(); }).then(function (r) {
        if (r.ok) return decode(r.value);
        throw new Error(r.error || "IPC failed");
      });
    },
    sendSync: function (channel) {
      var args = Array.prototype.slice.call(arguments, 1);
      try {
        var xhr = new XMLHttpRequest();
        xhr.open("POST", "/__ipc/sync", false);
        xhr.setRequestHeader("content-type", "application/json");
        xhr.send(JSON.stringify({ channel: channel, args: encode(args) }));
        return decode(JSON.parse(xhr.responseText).value);
      } catch (e) { return undefined; }
    },
    send: function (channel) {
      var args = Array.prototype.slice.call(arguments, 1);
      fetch("/__ipc/send", { method: "POST", credentials: "same-origin", headers: { "content-type": "application/json" }, body: JSON.stringify({ channel: channel, args: encode(args) }) });
    },
    on: function (channel, fn) { (listeners[channel] = listeners[channel] || []).push(fn); return ipcRenderer; },
    once: function (channel, fn) {
      var w = function () { ipcRenderer.removeListener(channel, w); fn.apply(null, arguments); };
      return ipcRenderer.on(channel, w);
    },
    removeListener: function (channel, fn) {
      var list = listeners[channel]; if (!list) return ipcRenderer;
      var i = list.indexOf(fn); if (i >= 0) list.splice(i, 1); return ipcRenderer;
    },
    off: function (c, f) { return ipcRenderer.removeListener(c, f); },
    removeAllListeners: function (channel) { if (channel) delete listeners[channel]; else listeners = Object.create(null); return ipcRenderer; },
  };

  // SSE：主进程 webContents.send → 这里
  var lastId = 0, es = null;
  function connect() {
    es = new EventSource("/__ipc/events" + (lastId ? "?last=" + lastId : ""));
    es.onmessage = function (ev) {
      try {
        var msg = JSON.parse(ev.data);
        if (msg.id) lastId = msg.id;
        var args = decode(msg.args) || [];
        if (msg.channel.indexOf("__android:") === 0) {
          window.dispatchEvent(new CustomEvent("meow-android", { detail: { channel: msg.channel, args: args } }));
          return;
        }
        dispatch(msg.channel, args);
      } catch (e) { console.error(e); }
    };
    es.onerror = function () { /* EventSource 自动重连 */ };
  }
  connect();

  function reportDisplay() {
    fetch("/__ipc/display", {
      method: "POST", credentials: "same-origin", headers: { "content-type": "application/json" },
      body: JSON.stringify({
        width: window.innerWidth, height: window.innerHeight, scale: window.devicePixelRatio || 1,
        dark: !!(window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches),
      }),
    }).catch(function () {});
  }
  reportDisplay();
  window.addEventListener("resize", reportDisplay);
  try { window.matchMedia("(prefers-color-scheme: dark)").addEventListener("change", reportDisplay); } catch (e) {}
  window.addEventListener("DOMContentLoaded", function () {
    fetch("/__ipc/ready", { method: "POST", credentials: "same-origin" }).catch(function () {});
  });

  var webUtils = {
    getPathForFile: function (file) {
      try {
        if (file && file.__meowPath) return file.__meowPath;
        if (window.MeowAndroid && file) {
          var p = window.MeowAndroid.pathForFile(String(file.name || ""), Number(file.size || 0), Number(file.lastModified || 0));
          if (p) return p;
        }
      } catch (e) {}
      return "";
    },
  };

  window.__meowIpc = { ipcRenderer: ipcRenderer, encode: encode, decode: decode };
  window.__meowRequire = function (name) {
    if (name === "electron") {
      return {
        ipcRenderer: ipcRenderer,
        webUtils: webUtils,
        contextBridge: { exposeInMainWorld: function (key, api) { window[key] = api; } },
      };
    }
    throw new Error("Cannot find module '" + name + "'");
  };
  window.__meowProcess = { argv: [], platform: "linux", env: {}, versions: {} };
})();
