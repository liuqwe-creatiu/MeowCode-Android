/* MeowCode Android：文件选择器、返回键、内置浏览器（原生 WebView 叠加）等手机端适配 */
(function () {
  "use strict";
  var NATIVE = window.MeowAndroid || null;
  var ipc = window.__meowIpc;

  function post(url, body) {
    return fetch(url, { method: "POST", credentials: "same-origin", headers: { "content-type": "application/json" }, body: JSON.stringify(body || {}) })
      .then(function (r) { return r.json(); });
  }
  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; }
  var zh = /^zh/i.test(document.documentElement.lang || navigator.language || "zh");
  function T(a, b) { return zh ? a : b; }

  // ------------------------------------------------------------------ 弹窗栈（返回键关闭最上层）
  var stack = [];
  function pushLayer(close) { stack.push(close); return function () { var i = stack.indexOf(close); if (i >= 0) stack.splice(i, 1); }; }

  // ------------------------------------------------------------------ 文件选择器
  var EXT = "/storage/emulated/0";
  var ROOTS = [
    [T("手机存储", "Phone storage"), EXT],
    [T("下载", "Download"), EXT + "/Download"],
    [T("相册", "Photos"), EXT + "/DCIM"],
    [T("图片", "Pictures"), EXT + "/Pictures"],
    [T("文档", "Documents"), EXT + "/Documents"],
    ["MeowCode", EXT + "/MeowCode"],
    [T("Linux 主目录", "Linux home"), "/root"],
    ["/", "/"],
  ];
  var lastDir = null;
  try { lastDir = localStorage.getItem("meow:android-lastdir"); } catch (e) {}

  function fmtSize(n) {
    if (n < 1024) return n + " B";
    if (n < 1048576) return (n / 1024).toFixed(1) + " KB";
    if (n < 1073741824) return (n / 1048576).toFixed(1) + " MB";
    return (n / 1073741824).toFixed(2) + " GB";
  }
  function matchesFilter(name, filters) {
    if (!filters || !filters.length) return true;
    var lower = name.toLowerCase();
    for (var i = 0; i < filters.length; i++) {
      var exts = filters[i].extensions || [];
      for (var j = 0; j < exts.length; j++) {
        if (exts[j] === "*" || lower.endsWith("." + String(exts[j]).toLowerCase())) return true;
      }
    }
    return false;
  }
  function dirname(p) { var i = p.replace(/\/+$/, "").lastIndexOf("/"); return i <= 0 ? "/" : p.slice(0, i); }
  function basename(p) { var s = p.replace(/\/+$/, ""); return s.slice(s.lastIndexOf("/") + 1); }
  function join(a, b) { return (a === "/" ? "" : a.replace(/\/+$/, "")) + "/" + b; }

  function fileDialog(kind, o) {
    return new Promise(function (resolve) {
      var props = o.properties || [];
      var pickDir = kind === "open" && props.indexOf("openDirectory") >= 0;
      var multi = props.indexOf("multiSelections") >= 0;
      var showHidden = props.indexOf("showHiddenFiles") >= 0;
      var start = o.defaultPath || lastDir || EXT;
      var saveName = "";
      if (kind === "save" && o.defaultPath) { saveName = basename(o.defaultPath); start = dirname(o.defaultPath); if (start === ".") start = lastDir || EXT; }
      if (start.charAt(0) !== "/") start = (lastDir || EXT);
      var selected = [];
      var current = start;

      var back = el("div", "mca-backdrop");
      var box = el("div", "mca-dialog");
      var head = el("div", "mca-head", o.title || (kind === "save" ? T("保存", "Save") : pickDir ? T("选择文件夹", "Choose folder") : T("选择文件", "Choose file")));
      var pathRow = el("div", "mca-path");
      var up = el("button", "mca-btn", "↑");
      var pathInput = el("input"); pathInput.spellcheck = false;
      var go = el("button", "mca-btn", T("前往", "Go"));
      var mk = el("button", "mca-btn", T("新建文件夹", "New folder"));
      pathRow.append(up, pathInput, go, mk);
      var roots = el("div", "mca-roots");
      ROOTS.forEach(function (r) { var c = el("button", "mca-chip", r[0]); c.onclick = function () { load(r[1]); }; roots.appendChild(c); });
      var list = el("div", "mca-list");
      var foot = el("div", "mca-foot");
      var nameInput = null;
      if (kind === "save") { nameInput = el("input"); nameInput.value = saveName; nameInput.placeholder = T("文件名", "File name"); foot.appendChild(nameInput); }
      else foot.appendChild(el("div", "grow"));
      var cancel = el("button", "mca-btn", T("取消", "Cancel"));
      var ok = el("button", "mca-btn mca-btn--primary", o.buttonLabel || (kind === "save" ? T("保存", "Save") : pickDir ? T("选择此文件夹", "Select folder") : T("打开", "Open")));
      foot.append(cancel, ok);
      box.append(head, pathRow, roots, list, foot);
      back.appendChild(box);
      document.body.appendChild(back);

      function finish(result) {
        popLayer(); back.remove();
        try { localStorage.setItem("meow:android-lastdir", current); } catch (e) {}
        resolve(result);
      }
      var popLayer = pushLayer(function () { finish(null); });
      function refreshOk() {
        if (kind === "open" && !pickDir) ok.disabled = selected.length === 0;
        else ok.disabled = false;
      }
      function load(dir) {
        post("/__fs/list", { path: dir, hidden: showHidden }).then(function (r) {
          if (r.error) { list.innerHTML = ""; list.appendChild(el("div", "mca-empty", r.error)); pathInput.value = dir; current = dir; return; }
          current = r.path; pathInput.value = r.path; selected = []; refreshOk();
          list.innerHTML = "";
          var items = r.entries.filter(function (e) { return e.dir || (!pickDir && (kind === "save" || matchesFilter(e.name, o.filters))); });
          if (!items.length) list.appendChild(el("div", "mca-empty", T("空文件夹", "Empty folder")));
          items.forEach(function (e) {
            var row = el("div", "mca-item");
            row.append(el("span", "ico", e.dir ? "📁" : "📄"), el("span", "nm", e.name), el("span", "meta", e.dir ? "" : fmtSize(e.size)));
            row.onclick = function () {
              if (e.dir) { load(e.path); return; }
              if (kind === "save") { nameInput.value = e.name; return; }
              if (multi) {
                var i = selected.indexOf(e.path);
                if (i >= 0) { selected.splice(i, 1); row.dataset.sel = "0"; } else { selected.push(e.path); row.dataset.sel = "1"; }
              } else {
                Array.prototype.forEach.call(list.children, function (c) { c.dataset.sel = "0"; });
                selected = [e.path]; row.dataset.sel = "1";
              }
              refreshOk();
            };
            row.ondblclick = function () { if (!e.dir && kind === "open") finish({ filePaths: [e.path] }); };
            list.appendChild(row);
          });
        });
      }
      up.onclick = function () { load(dirname(current)); };
      go.onclick = function () { load(pathInput.value.trim() || "/"); };
      pathInput.onkeydown = function (ev) { if (ev.key === "Enter") go.onclick(); };
      mk.onclick = function () {
        var name = prompt(T("新文件夹名称", "New folder name"));
        if (!name) return;
        var target = join(current, name.replace(/\//g, "_"));
        post("/__fs/mkdir", { path: target }).then(function (r) { if (r.error) alert(r.error); else load(target); });
      };
      cancel.onclick = function () { finish(null); };
      back.onclick = function (ev) { if (ev.target === back) finish(null); };
      ok.onclick = function () {
        if (kind === "save") {
          var n = (nameInput.value || "").trim();
          if (!n) { nameInput.focus(); return; }
          finish({ filePath: join(current, n) });
        } else if (pickDir) {
          finish({ filePaths: selected.length ? selected : [current] });
        } else if (selected.length) {
          finish({ filePaths: selected.slice() });
        }
      };
      load(start);
    });
  }

  function messageBox(o) {
    return new Promise(function (resolve) {
      var back = el("div", "mca-backdrop");
      var box = el("div", "mca-dialog mca-dialog--msg");
      box.appendChild(el("div", "mca-head", o.title || o.message || "MeowCode"));
      var text = [o.title && o.message ? o.message : "", o.detail || ""].filter(Boolean).join("\n\n");
      if (text) box.appendChild(el("div", "mca-msg", text));
      var cb = null;
      if (o.checkboxLabel) {
        var lab = el("label", "mca-check"); cb = el("input"); cb.type = "checkbox"; lab.append(cb, document.createTextNode(o.checkboxLabel)); box.appendChild(lab);
      }
      var foot = el("div", "mca-foot"); foot.appendChild(el("div", "grow"));
      var buttons = o.buttons && o.buttons.length ? o.buttons : ["OK"];
      var cancelId = typeof o.cancelId === "number" ? o.cancelId : buttons.length > 1 ? buttons.length - 1 : 0;
      function done(i) { pop(); back.remove(); resolve({ response: i, checkboxChecked: cb ? cb.checked : false }); }
      var pop = pushLayer(function () { done(cancelId); });
      buttons.forEach(function (label, i) {
        var b = el("button", "mca-btn" + (i === (o.defaultId || 0) ? " mca-btn--primary" : ""), label);
        b.onclick = function () { done(i); };
        foot.appendChild(b);
      });
      box.appendChild(foot); back.appendChild(box); document.body.appendChild(back);
    });
  }

  window.addEventListener("meow-android", function (ev) {
    var d = ev.detail;
    if (d.channel === "__android:dialog") {
      var req = d.args[0];
      var p = req.kind === "message" ? messageBox(req.options || {}) : fileDialog(req.kind, req.options || {});
      p.then(function (result) { post("/__ipc/dialog-result", { id: req.id, result: result }); });
    } else if (d.channel === "__android:reload") {
      location.reload();
    } else if (d.channel === "__android:back") {
      handleBack();
    }
  });

  // ------------------------------------------------------------------ 返回键
  function handleBack() {
    if (stack.length) { stack[stack.length - 1](); return true; }
    // 交给原版界面：模拟 Esc（关闭弹窗 / 菜单 / 预览）
    var target = document.activeElement && document.activeElement !== document.body ? document.activeElement : document;
    var before = document.querySelectorAll("[role=dialog], [role=menu], .mc-modal, .mc-popover, .mc-dialog").length;
    var ev = new KeyboardEvent("keydown", { key: "Escape", code: "Escape", keyCode: 27, which: 27, bubbles: true, cancelable: true });
    target.dispatchEvent(ev);
    var after = document.querySelectorAll("[role=dialog], [role=menu], .mc-modal, .mc-popover, .mc-dialog").length;
    if (ev.defaultPrevented || after < before) return true;
    if (document.activeElement && /^(INPUT|TEXTAREA)$/.test(document.activeElement.tagName)) { document.activeElement.blur(); return true; }
    return false;
  }
  // 原生返回键直接调用（Kotlin evaluateJavascript）
  window.__meowAndroidBack = function () { return handleBack(); };

  // ------------------------------------------------------------------ 内置浏览器 <webview> → 原生 WebView
  var nextId = 1;
  var views = Object.create(null);
  function hasNative() { return !!(NATIVE && NATIVE.webviewCreate); }

  function upgrade(node) {
    if (node.__meowWv) return;
    var id = "wv" + nextId++;
    var state = { url: node.getAttribute("src") || "about:blank", title: "", canGoBack: false, canGoForward: false, loading: false };
    node.__meowWv = { id: id, state: state, last: "" };
    views[id] = node;
    node.loadURL = function (url) { state.url = url; if (hasNative()) NATIVE.webviewCall(id, "load", String(url)); return Promise.resolve(); };
    node.goBack = function () { if (hasNative()) NATIVE.webviewCall(id, "back", ""); };
    node.goForward = function () { if (hasNative()) NATIVE.webviewCall(id, "forward", ""); };
    node.reload = function () { if (hasNative()) NATIVE.webviewCall(id, "reload", ""); };
    node.stop = function () { if (hasNative()) NATIVE.webviewCall(id, "stop", ""); };
    node.getURL = function () { return state.url; };
    node.getTitle = function () { return state.title; };
    node.canGoBack = function () { return state.canGoBack; };
    node.canGoForward = function () { return state.canGoForward; };
    node.isLoading = function () { return state.loading; };
    node.executeJavaScript = function () { return Promise.resolve(undefined); };
    node.getWebContentsId = function () { return 0; };
    if (hasNative()) NATIVE.webviewCreate(id, state.url);
    else {
      // 浏览器预览（无原生层）时用 iframe 兜底
      var f = document.createElement("iframe"); f.src = state.url; f.style.cssText = "border:0;width:100%;height:100%"; node.appendChild(f);
    }
  }
  function destroy(node) {
    var w = node.__meowWv; if (!w) return;
    delete views[w.id]; node.__meowWv = null;
    if (hasNative()) NATIVE.webviewDestroy(w.id);
  }
  window.__meowWebviewEvent = function (id, type, data) {
    var node = views[id]; if (!node) return;
    var st = node.__meowWv.state;
    try { data = typeof data === "string" ? JSON.parse(data) : data || {}; } catch (e) { data = {}; }
    if (data.url != null) st.url = data.url;
    if (data.title != null) st.title = data.title;
    if (data.canGoBack != null) st.canGoBack = data.canGoBack;
    if (data.canGoForward != null) st.canGoForward = data.canGoForward;
    if (type === "did-start-loading") st.loading = true;
    if (type === "did-stop-loading") st.loading = false;
    var ev = new Event(type);
    ev.url = data.url; ev.title = data.title; ev.isMainFrame = true;
    node.dispatchEvent(ev);
  };
  function visibleRect(node) {
    if (!node.isConnected) return null;
    var r = node.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return null;
    var cs = getComputedStyle(node);
    if (cs.visibility === "hidden" || cs.display === "none" || node.offsetParent === null) return null;
    // 被祖先 overflow 裁掉的部分
    var top = r.top, left = r.left, right = r.right, bottom = r.bottom;
    for (var p = node.parentElement; p && p !== document.body; p = p.parentElement) {
      var ps = getComputedStyle(p);
      if (ps.opacity === "0") return null;
      if (ps.overflow !== "visible") {
        var pr = p.getBoundingClientRect();
        top = Math.max(top, pr.top); left = Math.max(left, pr.left); right = Math.min(right, pr.right); bottom = Math.min(bottom, pr.bottom);
      }
    }
    if (right - left < 2 || bottom - top < 2) return null;
    // 原版的弹窗 / 菜单盖在浏览器上时，暂时藏起原生层，避免挡住
    if (document.querySelector(".mca-backdrop, [role=dialog], [role=menu], [role=listbox]")) return null;
    return { x: left, y: top, w: right - left, h: bottom - top };
  }
  function tick() {
    if (hasNative()) {
      for (var id in views) {
        var node = views[id];
        var r = visibleRect(node);
        var key = r ? [r.x, r.y, r.w, r.h].map(Math.round).join(",") : "hidden";
        if (key !== node.__meowWv.last) {
          node.__meowWv.last = key;
          if (r) NATIVE.webviewBounds(id, r.x, r.y, r.w, r.h, true, window.innerWidth);
          else NATIVE.webviewBounds(id, 0, 0, 0, 0, false, window.innerWidth);
        }
      }
    }
    requestAnimationFrame(tick);
  }
  requestAnimationFrame(tick);
  function scan(root) {
    if (root.nodeType !== 1) return;
    if (root.tagName === "WEBVIEW") upgrade(root);
    var found = root.querySelectorAll ? root.querySelectorAll("webview") : [];
    for (var i = 0; i < found.length; i++) upgrade(found[i]);
  }
  function scanRemoved(root) {
    if (root.nodeType !== 1) return;
    if (root.tagName === "WEBVIEW") destroy(root);
    var found = root.querySelectorAll ? root.querySelectorAll("webview") : [];
    for (var i = 0; i < found.length; i++) destroy(found[i]);
  }
  new MutationObserver(function (muts) {
    muts.forEach(function (m) {
      m.addedNodes.forEach(scan);
      m.removedNodes.forEach(function (n) { if (!n.isConnected) scanRemoved(n); });
    });
  }).observe(document.documentElement, { childList: true, subtree: true });

  // ------------------------------------------------------------------ 拖拽 / 粘贴进来的文件：记住名字以便取路径
  // （Android 文件选择器回传的文件由原生层复制到沙箱，webUtils.getPathForFile 查询原生层）

  // ------------------------------------------------------------------ 前后台
  document.addEventListener("visibilitychange", function () {
    post("/__app/event", { name: document.hidden ? "background" : "foreground" }).catch(function () {});
  });
})();
