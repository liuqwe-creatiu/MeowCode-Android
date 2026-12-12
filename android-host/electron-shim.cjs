"use strict";
/**
 * Electron 兼容层（Android 版）：main.cjs 原样运行在普通 Node.js 上，
 * require("electron") 拿到的是这里的实现。
 * - ipcMain：handler 登记在内存里，由 host.cjs 的 HTTP 桥调用（WebView 里的 window.meow → fetch）
 * - BrowserWindow：主窗口就是 Android 的全屏 WebView；webContents.send → SSE 推给 WebView
 * - 隐藏浏览器（browser-host 的 agent 窗口）：转给 Android 的离屏 WebView
 * - dialog / shell / Notification / safeStorage 等：转给 Android 外壳或在 Node 里实现
 */
const { EventEmitter } = require("node:events");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const crypto = require("node:crypto");
const bridge = require("./android-bridge.cjs");

const HOME = process.env.HOME || "/root";
const EXTERNAL = process.env.MEOW_EXTERNAL_DIR || "/storage/emulated/0";
const DATA_ROOT = process.env.MEOW_DATA_DIR || path.join(HOME, ".config");

/** 未实现的方法一律当成 no-op，避免桌面专属 API 让主进程崩掉 */
function lenient(target) {
  return new Proxy(target, {
    get(obj, prop, receiver) {
      if (prop in obj) return Reflect.get(obj, prop, receiver);
      if (typeof prop === "symbol" || prop === "then" || prop === "toJSON") return undefined;
      return () => undefined;
    },
  });
}

// ---------------------------------------------------------------- 渲染层通道
const rendererChannel = new EventEmitter();
rendererChannel.setMaxListeners(0);
const display = { width: 1280, height: 800, scaleFactor: 2, dark: false };

// ---------------------------------------------------------------- nativeImage
function pngSize(buf) {
  if (buf && buf.length > 24 && buf.readUInt32BE(12) === 0x49484452) {
    return { width: buf.readUInt32BE(16), height: buf.readUInt32BE(20) };
  }
  return { width: 0, height: 0 };
}
class NativeImage {
  constructor(buf, size) {
    this._buf = buf || Buffer.alloc(0);
    this._size = size || pngSize(this._buf);
  }
  isEmpty() { return this._buf.length === 0; }
  getSize() { return { ...this._size }; }
  toPNG() { return this._buf; }
  toJPEG() { return this._buf; }
  toDataURL() { return this._buf.length ? `data:image/png;base64,${this._buf.toString("base64")}` : ""; }
  getAspectRatio() { return this._size.height ? this._size.width / this._size.height : 1; }
  resize(opts = {}) {
    // 同步 API：缩放交给 Android 端异步做不了，这里用最近邻缩放（截图只缩不放）
    const { width: w0, height: h0 } = this._size;
    if (!w0 || !h0) return this;
    let w = opts.width, h = opts.height;
    if (w && !h) h = Math.round((h0 * w) / w0);
    if (h && !w) w = Math.round((w0 * h) / h0);
    if (!w || !h || (w >= w0 && h >= h0)) return this;
    try {
      const { decodePng, encodePng } = require("./png.cjs");
      const img = decodePng(this._buf);
      const out = Buffer.alloc(w * h * 4);
      for (let y = 0; y < h; y++) {
        const sy = Math.min(h0 - 1, Math.floor((y * h0) / h));
        for (let x = 0; x < w; x++) {
          const sx = Math.min(w0 - 1, Math.floor((x * w0) / w));
          img.data.copy(out, (y * w + x) * 4, (sy * w0 + sx) * 4, (sy * w0 + sx) * 4 + 4);
        }
      }
      return new NativeImage(encodePng(w, h, out), { width: w, height: h });
    } catch {
      return this;
    }
  }
  crop() { return this; }
  setTemplateImage() {}
}
const nativeImage = {
  createEmpty: () => new NativeImage(),
  createFromPath: (p) => {
    try { return new NativeImage(fs.readFileSync(p)); } catch { return new NativeImage(); }
  },
  createFromBuffer: (b) => new NativeImage(Buffer.from(b)),
  createFromDataURL: (u) => {
    const m = /^data:[^;]+;base64,(.*)$/.exec(String(u || ""));
    return new NativeImage(m ? Buffer.from(m[1], "base64") : Buffer.alloc(0));
  },
};

// ---------------------------------------------------------------- webContents
let nextContentsId = 1;
const allContents = new Map();

class MainWebContents extends EventEmitter {
  constructor(win) {
    super();
    this.id = nextContentsId++;
    this._win = win;
    this._url = "";
    this.session = sessionApi.defaultSession;
    allContents.set(this.id, this);
  }
  send(channel, ...args) {
    rendererChannel.emit("send", { channel, args });
  }
  isDestroyed() { return this._win._destroyed; }
  getURL() { return this._url; }
  getTitle() { return "MeowCode"; }
  isLoading() { return false; }
  executeJavaScript() { return Promise.resolve(undefined); }
  setWindowOpenHandler() {}
  openDevTools() {}
  closeDevTools() {}
  isDevToolsOpened() { return false; }
  getOSProcessId() { return process.pid; }
  getProcessId() { return process.pid; }
  setZoomFactor() {}
  setBackgroundThrottling() {}
  reload() { rendererChannel.emit("send", { channel: "__android:reload", args: [] }); }
  focus() {}
  invalidate() {}
  setAudioMuted() {}
  capturePage() { return bridge.call("main/capture").then((r) => nativeImage.createFromDataURL(r?.dataUrl)); }
}

/** agent 静默浏览器：Android 离屏 WebView（1280x900） */
class GuestWebContents extends EventEmitter {
  constructor(win, size) {
    super();
    this.id = nextContentsId++;
    this._win = win;
    this._state = { url: "", title: "", loading: false, canGoBack: false, canGoForward: false };
    this._size = size;
    this._ready = bridge.call("browser/create", { id: this.id, ...size }).catch(() => undefined);
    this._poll = null;
    this.navigationHistory = {
      canGoBack: () => this._state.canGoBack,
      canGoForward: () => this._state.canGoForward,
    };
    this.session = sessionApi.defaultSession;
    allContents.set(this.id, this);
  }
  _apply(state) {
    if (!state || typeof state !== "object") return;
    const prev = this._state;
    this._state = { ...prev, ...state };
    if (prev.loading && !this._state.loading) {
      if (this._state.error) {
        this.emit("did-fail-load", {}, this._state.error.code ?? -2, this._state.error.description ?? "", this._state.url, true);
      } else {
        this.emit("did-finish-load", {});
      }
      this.emit("did-stop-loading", {});
    }
    if (prev.url !== this._state.url) this.emit("did-navigate", {}, this._state.url);
    if (prev.title !== this._state.title) this.emit("page-title-updated", {}, this._state.title);
  }
  _startPoll() {
    if (this._poll) return;
    this._poll = setInterval(async () => {
      if (this._win._destroyed) { clearInterval(this._poll); this._poll = null; return; }
      try { this._apply(await bridge.call("browser/state", { id: this.id }, 5000)); } catch {}
      if (!this._state.loading) { clearInterval(this._poll); this._poll = null; }
    }, 150);
  }
  async _op(op, payload = {}, timeout) {
    await this._ready;
    const r = await bridge.call(`browser/${op}`, { id: this.id, ...payload }, timeout);
    if (r && r.state) this._apply(r.state);
    return r;
  }
  loadURL(url) {
    this._state = { ...this._state, loading: true, error: null };
    this.emit("did-start-loading", {});
    const p = this._op("load", { url }).then(() => { this._startPoll(); });
    return p;
  }
  getURL() { return this._state.url; }
  getTitle() { return this._state.title; }
  isLoading() { return this._state.loading; }
  isDestroyed() { return this._win._destroyed; }
  canGoBack() { return this._state.canGoBack; }
  canGoForward() { return this._state.canGoForward; }
  goBack() { this._state = { ...this._state, loading: true }; this._op("back").then(() => this._startPoll()).catch(() => {}); }
  goForward() { this._state = { ...this._state, loading: true }; this._op("forward").then(() => this._startPoll()).catch(() => {}); }
  reload() { this._state = { ...this._state, loading: true }; this._op("reload").then(() => this._startPoll()).catch(() => {}); }
  stop() { this._op("stop").catch(() => {}); }
  async executeJavaScript(code) {
    const r = await this._op("exec", { code: String(code) }, 30_000);
    if (r && r.error) throw new Error(r.error);
    return r ? r.value : undefined;
  }
  sendInputEvent(event) {
    this._op("input", { event }).catch(() => {});
  }
  async capturePage() {
    const r = await this._op("capture", {}, 20_000);
    if (!r || !r.dataUrl) throw new Error("截图失败");
    return nativeImage.createFromDataURL(r.dataUrl);
  }
  setUserAgent() {}
  getUserAgent() { return ""; }
  setWindowOpenHandler() {}
  setBackgroundThrottling() {}
  setAudioMuted() {}
  focus() {}
  _destroy() { bridge.fire("browser/destroy", { id: this.id }); }
}

// ---------------------------------------------------------------- BrowserWindow
let nextWinId = 1;
const windows = new Set();
let mainWin = null;

class BrowserWindow extends EventEmitter {
  constructor(options = {}) {
    super();
    this.id = nextWinId++;
    this._options = options;
    this._destroyed = false;
    this._visible = options.show !== false;
    this._kind = "other";
    const preload = options.webPreferences?.preload || "";
    if (/preload\.cjs$/.test(preload) && !mainWin) {
      this._kind = "main";
      mainWin = this;
      this.webContents = new MainWebContents(this);
    } else if (options.show === false && options.webPreferences?.partition === "persist:meow-browser-agent") {
      this._kind = "guest";
      this.webContents = new GuestWebContents(this, { width: options.width || 1280, height: options.height || 900 });
    } else {
      // 悬浮岛 / 其他桌面小窗：手机上没有独立窗口，保留对象但不显示
      this.webContents = lenient(new MainWebContents(this));
      this.webContents.send = () => {};
    }
    windows.add(this);
    return lenient(this);
  }
  static getAllWindows() { return [...windows].filter((w) => !w._destroyed); }
  static fromWebContents(wc) { return [...windows].find((w) => w.webContents === wc || w.webContents?.id === wc?.id) ?? null; }
  static getFocusedWindow() { return mainWin && !mainWin._destroyed ? mainWin : null; }
  loadFile(file) {
    if (this._kind === "main") {
      this.webContents._url = `file://${file}`;
      rendererChannel.emit("main-loaded", file);
    }
    return Promise.resolve();
  }
  loadURL(url) {
    if (this._kind === "guest") return this.webContents.loadURL(url);
    if (this._kind === "main") this.webContents._url = url;
    return Promise.resolve();
  }
  /** WebView 加载完成（host.cjs 收到页面握手时调用） */
  _rendererReady() {
    this.webContents.emit("did-start-loading", {});
    this.webContents.emit("dom-ready", {});
    this.webContents.emit("did-finish-load", {});
    this.emit("ready-to-show");
    this.emit("show");
    this.emit("focus");
  }
  isDestroyed() { return this._destroyed; }
  isVisible() { return this._kind === "main" ? true : this._visible; }
  isFocused() { return this._kind === "main"; }
  isMinimized() { return false; }
  isMaximized() { return this._kind === "main"; }
  isFullScreen() { return false; }
  isAlwaysOnTop() { return false; }
  show() { this._visible = true; if (this._kind === "main") bridge.fire("app/foreground"); }
  showInactive() { this._visible = true; }
  hide() { this._visible = false; if (this._kind === "main") bridge.fire("app/background"); }
  focus() { if (this._kind === "main") bridge.fire("app/foreground"); }
  blur() {}
  restore() {}
  minimize() { if (this._kind === "main") bridge.fire("app/background"); }
  maximize() {}
  unmaximize() {}
  setFullScreen() {}
  moveTop() {}
  getBounds() { return { x: 0, y: 0, width: display.width, height: display.height }; }
  getContentBounds() { return this.getBounds(); }
  getSize() { return [display.width, display.height]; }
  getContentSize() { return this._kind === "guest" ? [this.webContents._size.width, this.webContents._size.height] : [display.width, display.height]; }
  getPosition() { return [0, 0]; }
  getNormalBounds() { return this.getBounds(); }
  setContentSize(width, height) {
    if (this._kind === "guest") {
      this.webContents._size = { width, height };
      bridge.fire("browser/resize", { id: this.webContents.id, width, height });
    }
  }
  close() {
    if (this._destroyed) return;
    let prevented = false;
    const event = { preventDefault: () => { prevented = true; }, defaultPrevented: false };
    this.emit("close", event);
    if (prevented) return;
    if (this._kind === "main") {
      // 手机上「关闭主窗口」= 退到后台；后台服务继续运行
      bridge.fire("app/background");
      return;
    }
    this.destroy();
  }
  destroy() {
    if (this._destroyed) return;
    if (this._kind === "main") { bridge.fire("app/background"); return; }
    this._destroyed = true;
    windows.delete(this);
    if (this._kind === "guest") this.webContents._destroy();
    this.emit("closed");
  }
}

// ---------------------------------------------------------------- ipcMain
const invokeHandlers = new Map();
const ipcMain = new EventEmitter();
ipcMain.setMaxListeners(0);
ipcMain.handle = (channel, fn) => { invokeHandlers.set(channel, fn); };
ipcMain.handleOnce = (channel, fn) => {
  invokeHandlers.set(channel, (...a) => { invokeHandlers.delete(channel); return fn(...a); });
};
ipcMain.removeHandler = (channel) => { invokeHandlers.delete(channel); };
ipcMain._invoke = async (channel, args) => {
  const fn = invokeHandlers.get(channel);
  if (!fn) throw new Error(`No handler registered for '${channel}'`);
  const sender = mainWin ? mainWin.webContents : null;
  return fn({ sender, senderFrame: { url: sender?._url }, frameId: 0, processId: process.pid }, ...(args || []));
};
ipcMain._sendSync = (channel, args) => {
  const sender = mainWin ? mainWin.webContents : null;
  const event = { sender, returnValue: undefined, reply: () => {} };
  ipcMain.emit(channel, event, ...(args || []));
  return event.returnValue;
};
ipcMain._send = (channel, args) => {
  const sender = mainWin ? mainWin.webContents : null;
  ipcMain.emit(channel, { sender, reply: (ch, ...a) => sender?.send(ch, ...a) }, ...(args || []));
};

// ---------------------------------------------------------------- app
const paths = {
  home: HOME,
  appData: DATA_ROOT,
  userData: path.join(DATA_ROOT, "MeowCode"),
  sessionData: path.join(DATA_ROOT, "MeowCode"),
  temp: os.tmpdir(),
  documents: EXTERNAL,
  downloads: path.join(EXTERNAL, "Download"),
  desktop: EXTERNAL,
  pictures: path.join(EXTERNAL, "Pictures"),
  music: path.join(EXTERNAL, "Music"),
  videos: path.join(EXTERNAL, "Movies"),
  exe: process.execPath,
  module: process.execPath,
  logs: path.join(DATA_ROOT, "MeowCode", "logs"),
  crashDumps: path.join(DATA_ROOT, "MeowCode", "crashes"),
  recent: path.join(DATA_ROOT, "MeowCode", "recent"),
};

const app = new EventEmitter();
app.setMaxListeners(0);
let readyResolve;
const readyPromise = new Promise((r) => { readyResolve = r; });
let isReady = false;
let quitting = false;
Object.assign(app, {
  isPackaged: true,
  name: "MeowCode",
  commandLine: lenient({ appendSwitch() {}, appendArgument() {}, hasSwitch: () => false, getSwitchValue: () => "" }),
  dock: lenient({}),
  getName: () => app.name,
  setName: (n) => { app.name = n; },
  getVersion: () => process.env.MEOW_APP_VERSION || require("../desktop/package.json").version,
  getLocale: () => process.env.MEOW_LOCALE || "zh-CN",
  getSystemLocale: () => process.env.MEOW_LOCALE || "zh-CN",
  getPreferredSystemLanguages: () => [process.env.MEOW_LOCALE || "zh-CN"],
  getPath: (name) => {
    const p = paths[name];
    if (!p) throw new Error(`Failed to get '${name}' path`);
    return p;
  },
  setPath: (name, value) => { paths[name] = value; },
  getAppPath: () => path.resolve(__dirname, "..", "desktop"),
  whenReady: () => readyPromise,
  isReady: () => isReady,
  requestSingleInstanceLock: () => true,
  hasSingleInstanceLock: () => true,
  releaseSingleInstanceLock: () => {},
  setAppUserModelId: () => {},
  setAsDefaultProtocolClient: () => true,
  setLoginItemSettings: () => {},
  getLoginItemSettings: () => ({ openAtLogin: false }),
  getAppMetrics: () => [{ pid: process.pid, type: "Browser", cpu: { percentCPUUsage: 0, idleWakeupsPerSecond: 0 }, memory: { workingSetSize: Math.round(process.memoryUsage().rss / 1024), peakWorkingSetSize: 0 } }],
  getGPUFeatureStatus: () => ({}),
  getFileIcon: async () => nativeImage.createEmpty(),
  setBadgeCount: () => true,
  focus: () => bridge.fire("app/foreground"),
  hide: () => bridge.fire("app/background"),
  show: () => bridge.fire("app/foreground"),
  disableHardwareAcceleration: () => {},
  setAccessibilitySupportEnabled: () => {},
  relaunch: () => { app._relaunch = true; },
  quit: () => {
    if (quitting) return;
    const ev = { preventDefault() { ev.defaultPrevented = true; }, defaultPrevented: false };
    app.emit("before-quit", ev);
    if (ev.defaultPrevented) return;
    quitting = true;
    const ev2 = { preventDefault() { ev2.defaultPrevented = true; }, defaultPrevented: false };
    app.emit("will-quit", ev2);
    app.exit(0);
  },
  exit: (code = 0) => {
    quitting = true;
    app.emit("quit", {}, code);
    if (app._relaunch) {
      // 退出码 75 让 Android 外壳重新拉起后台服务（= Electron 的 relaunch）
      setTimeout(() => process.exit(75), 50);
      return;
    }
    bridge.call("app/quit").catch(() => undefined).finally(() => setTimeout(() => process.exit(code), 100));
  },
  _markReady: () => {
    if (isReady) return;
    isReady = true;
    app.emit("will-finish-launching");
    app.emit("ready", {}, {});
    readyResolve();
  },
});

// ---------------------------------------------------------------- dialog（WebView 内的文件选择器）
let dialogSeq = 0;
const pendingDialogs = new Map();
function askRenderer(kind, options) {
  return new Promise((resolve) => {
    const id = `d${++dialogSeq}`;
    pendingDialogs.set(id, resolve);
    rendererChannel.emit("send", { channel: "__android:dialog", args: [{ id, kind, options: sanitizeDialog(options) }] });
  });
}
function sanitizeDialog(o = {}) {
  return {
    title: o.title, defaultPath: o.defaultPath, buttonLabel: o.buttonLabel,
    filters: o.filters, properties: o.properties, message: o.message,
    buttons: o.buttons, type: o.type, detail: o.detail, cancelId: o.cancelId, defaultId: o.defaultId,
    checkboxLabel: o.checkboxLabel,
  };
}
function resolveDialog(id, result) {
  const fn = pendingDialogs.get(id);
  if (!fn) return false;
  pendingDialogs.delete(id);
  fn(result);
  return true;
}
const argsOf = (a, b) => (a && typeof a === "object" && !(a instanceof EventEmitter) && !a.webContents ? a : b) || {};
const dialog = lenient({
  showOpenDialog: async (a, b) => {
    const r = await askRenderer("open", argsOf(a, b));
    return r && Array.isArray(r.filePaths) ? { canceled: !r.filePaths.length, filePaths: r.filePaths } : { canceled: true, filePaths: [] };
  },
  showSaveDialog: async (a, b) => {
    const r = await askRenderer("save", argsOf(a, b));
    return r && r.filePath ? { canceled: false, filePath: r.filePath } : { canceled: true, filePath: undefined };
  },
  showMessageBox: async (a, b) => {
    const r = await askRenderer("message", argsOf(a, b));
    return { response: r?.response ?? 0, checkboxChecked: Boolean(r?.checkboxChecked) };
  },
  showErrorBox: (title, content) => { askRenderer("message", { type: "error", title, message: title, detail: content, buttons: ["OK"] }); },
  showOpenDialogSync: () => undefined,
  showSaveDialogSync: () => undefined,
  showMessageBoxSync: () => 0,
});

// ---------------------------------------------------------------- shell
const shell = lenient({
  openExternal: async (url) => { await bridge.call("open/url", { url: String(url) }); },
  openPath: async (target) => {
    try { await bridge.call("open/path", { path: String(target) }); return ""; } catch (e) { return e.message || String(e); }
  },
  showItemInFolder: (target) => { bridge.fire("open/folder", { path: String(target) }); },
  trashItem: async (target) => {
    // 手机没有回收站：移到应用自己的回收目录，可从文件管理找回
    const trash = path.join(paths.userData, "Trash", `${Date.now()}-${path.basename(target)}`);
    fs.mkdirSync(path.dirname(trash), { recursive: true });
    try { fs.renameSync(target, trash); } catch { fs.cpSync(target, trash, { recursive: true }); fs.rmSync(target, { recursive: true, force: true }); }
  },
  beep: () => {},
  writeShortcutLink: () => false,
  readShortcutLink: () => ({}),
});

// ---------------------------------------------------------------- 其余模块
class Notification extends EventEmitter {
  constructor(opts = {}) { super(); this._opts = opts; this._id = Math.floor(Math.random() * 1e9); }
  static isSupported() { return true; }
  static handleActivation() {}
  show() {
    bridge.call("notify", { id: this._id, title: this._opts.title || "MeowCode", body: this._opts.body || "" })
      .then(() => this.emit("show")).catch(() => {});
    activeNotifications.set(this._id, this);
  }
  close() { bridge.fire("notify/cancel", { id: this._id }); activeNotifications.delete(this._id); }
}
const activeNotifications = new Map();

class Tray extends EventEmitter {
  constructor() { super(); return lenient(this); }
  setContextMenu() {} setToolTip() {} setImage() {} destroy() {} isDestroyed() { return false; }
}
class Menu { static buildFromTemplate(t) { const m = new Menu(); m.items = t || []; return lenient(m); } static setApplicationMenu() {} static getApplicationMenu() { return null; } popup() {} closePopup() {} append() {} }
class MenuItem { constructor(o) { Object.assign(this, o); } }

const nativeTheme = new EventEmitter();
let themeSource = "system";
Object.defineProperty(nativeTheme, "themeSource", { get: () => themeSource, set: (v) => { themeSource = v; nativeTheme.emit("updated"); } });
Object.defineProperty(nativeTheme, "shouldUseDarkColors", { get: () => (themeSource === "dark" ? true : themeSource === "light" ? false : display.dark) });
nativeTheme.shouldUseHighContrastColors = false;
nativeTheme.shouldUseInvertedColorScheme = false;

const screen = new EventEmitter();
const primaryDisplay = () => ({
  id: 1, scaleFactor: display.scaleFactor, rotation: 0, internal: true,
  bounds: { x: 0, y: 0, width: display.width, height: display.height },
  workArea: { x: 0, y: 0, width: display.width, height: display.height },
  size: { width: display.width, height: display.height },
  workAreaSize: { width: display.width, height: display.height },
});
Object.assign(screen, {
  getPrimaryDisplay: primaryDisplay,
  getAllDisplays: () => [primaryDisplay()],
  getDisplayNearestPoint: primaryDisplay,
  getDisplayMatching: primaryDisplay,
  getCursorScreenPoint: () => ({ x: -10000, y: -10000 }),
  dipToScreenPoint: (p) => p, screenToDipPoint: (p) => p,
});

const protocolHandlers = new Map();
const protocol = lenient({
  registerSchemesAsPrivileged: () => {},
  handle: (scheme, fn) => { protocolHandlers.set(scheme, fn); },
  unhandle: (scheme) => { protocolHandlers.delete(scheme); },
  isProtocolHandled: (scheme) => protocolHandlers.has(scheme),
  registerFileProtocol: () => true,
  registerBufferProtocol: () => true,
});

function makeSession() {
  return lenient({
    resolveProxy: async () => "DIRECT",
    setProxy: async () => {},
    clearCache: async () => {},
    clearStorageData: async () => {},
    getCacheSize: async () => 0,
    setPermissionRequestHandler() {},
    setPermissionCheckHandler() {},
    setDisplayMediaRequestHandler() {},
    setUserAgent() {},
    getUserAgent: () => "",
    webRequest: lenient({}),
    cookies: lenient({ get: async () => [], set: async () => {}, remove: async () => {} }),
    protocol,
  });
}
const sessionApi = { defaultSession: makeSession(), fromPartition: () => makeSession() };

// safeStorage：AES-256-GCM，密钥保存在 userData 目录（仅本应用可读）
function safeKey() {
  const file = path.join(DATA_ROOT, ".meowcode-safe-storage.key");
  try { const k = fs.readFileSync(file); if (k.length === 32) return k; } catch {}
  const k = crypto.randomBytes(32);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, k, { mode: 0o600 });
  return k;
}
let cachedKey = null;
const safeStorage = {
  isEncryptionAvailable: () => true,
  isAsyncEncryptionAvailable: async () => true,
  getSelectedStorageBackend: () => "basic_text",
  setUsePlainTextEncryption: () => {},
  encryptString: (text) => {
    cachedKey ??= safeKey();
    const iv = crypto.randomBytes(12);
    const c = crypto.createCipheriv("aes-256-gcm", cachedKey, iv);
    const enc = Buffer.concat([c.update(String(text), "utf8"), c.final()]);
    return Buffer.concat([Buffer.from("MCA1"), iv, c.getAuthTag(), enc]);
  },
  decryptString: (buf) => {
    cachedKey ??= safeKey();
    const b = Buffer.from(buf);
    if (b.subarray(0, 4).toString() !== "MCA1") throw new Error("Error while decrypting the ciphertext provided to safeStorage.decryptString.");
    const d = crypto.createDecipheriv("aes-256-gcm", cachedKey, b.subarray(4, 16));
    d.setAuthTag(b.subarray(16, 32));
    return Buffer.concat([d.update(b.subarray(32)), d.final()]).toString("utf8");
  },
};

const clipboard = lenient({
  _text: "",
  readText() { return this._text; },
  writeText(t) { this._text = String(t ?? ""); bridge.fire("clipboard/write", { text: this._text }); },
  readImage: () => nativeImage.createEmpty(),
  writeImage() {},
  clear() { this._text = ""; },
});

const desktopCapturer = {
  getSources: async () => {
    try {
      const r = await bridge.call("main/capture");
      const img = nativeImage.createFromDataURL(r?.dataUrl);
      return [{ id: "screen:0:0", name: "Screen", display_id: "1", thumbnail: img, appIcon: null }];
    } catch { return []; }
  },
};

const powerMonitor = lenient(Object.assign(new EventEmitter(), { getSystemIdleTime: () => 0, isOnBatteryPower: () => false, getSystemIdleState: () => "active" }));
const powerSaveBlocker = { start: () => 1, stop: () => {}, isStarted: () => false };
const globalShortcut = { register: () => false, unregister: () => {}, unregisterAll: () => {}, isRegistered: () => false };
const systemPreferences = lenient({ getAccentColor: () => "0078d4ff", getColor: () => "#000000", isDarkMode: () => display.dark, on() {}, getMediaAccessStatus: () => "granted", askForMediaAccess: async () => true });
const crashReporter = { start() {}, getLastCrashReport: () => null, getUploadedReports: () => [] };
const webContents = {
  getAllWebContents: () => [...allContents.values()],
  fromId: (id) => allContents.get(id) ?? null,
  getFocusedWebContents: () => (mainWin ? mainWin.webContents : null),
};
const net = { fetch: (...a) => fetch(...a), isOnline: () => true, online: true };
const utilityProcess = lenient({});

module.exports = lenient({
  app, BrowserWindow, ipcMain, dialog, shell, Notification, Tray, Menu, MenuItem,
  nativeImage, nativeTheme, screen, protocol, session: sessionApi, safeStorage, clipboard,
  desktopCapturer, powerMonitor, powerSaveBlocker, globalShortcut, systemPreferences,
  crashReporter, webContents, net, utilityProcess,
  // 预加载脚本用的（Android 上 preload 由 WebView 端的 meow-preload.js 实现）
  contextBridge: { exposeInMainWorld() {} },
  ipcRenderer: lenient(new EventEmitter()),
  webUtils: { getPathForFile: () => "" },
  __android: {
    rendererChannel, display, resolveDialog, protocolHandlers, notifications: activeNotifications,
    mainWindow: () => mainWin,
  },
});
