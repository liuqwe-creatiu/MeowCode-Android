"use strict";
/**
 * 与 Android 外壳（Kotlin）通信：Kotlin 在 127.0.0.1 上开一个小 HTTP 服务，
 * 地址和 token 通过环境变量 MEOW_ANDROID_BRIDGE / MEOW_ANDROID_TOKEN 传进来。
 * 桌面版里由 Electron 原生完成的事（打开链接、通知、隐藏浏览器、回到桌面……）都转给它。
 */
const BASE = process.env.MEOW_ANDROID_BRIDGE || "";
const TOKEN = process.env.MEOW_ANDROID_TOKEN || "";

async function call(op, payload = {}, timeoutMs = 60_000) {
  if (!BASE) throw new Error("Android bridge unavailable");
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(`${BASE}/${op}`, {
      method: "POST",
      headers: { "content-type": "application/json", authorization: `Bearer ${TOKEN}` },
      body: JSON.stringify(payload ?? {}),
      signal: controller.signal,
    });
    const text = await res.text();
    let body = null;
    try { body = text ? JSON.parse(text) : null; } catch { body = text; }
    if (!res.ok) throw new Error((body && body.error) || `bridge ${op} failed (${res.status})`);
    return body;
  } finally {
    clearTimeout(timer);
  }
}

function fire(op, payload) {
  call(op, payload).catch(() => undefined);
}

module.exports = { call, fire, available: () => Boolean(BASE) };
