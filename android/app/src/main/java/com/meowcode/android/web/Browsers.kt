package com.meowcode.android.web

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.meowcode.android.host.MeowRuntime
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 原版里的两种浏览器在手机上的实现：
 * 1. AI 静默浏览器（browser-host 的隐藏窗口）：1280x900 的离屏 WebView，垫在主界面下面，用户看不见
 * 2. 浏览器页签里的 <webview>：原生 WebView 叠在主界面对应的位置上
 */
class Browsers(
    private val context: Context,
    private val agentLayer: FrameLayout,
    private val overlayLayer: FrameLayout,
    private val mainView: () -> WebView?,
) {
    // ---------------------------------------------------------------- AI 静默浏览器
    private class Agent(val view: WebView) {
        @Volatile var url = ""
        @Volatile var title = ""
        @Volatile var loading = false
        @Volatile var error: JSONObject? = null
        fun state(): JSONObject = JSONObject()
            .put("url", url).put("title", title).put("loading", loading)
            .put("canGoBack", view.canGoBack()).put("canGoForward", view.canGoForward())
            .apply { error?.let { put("error", it) } }
    }

    private val agents = ConcurrentHashMap<Int, Agent>()
    private val pending = ConcurrentHashMap<Int, CountDownLatch>()
    private val results = ConcurrentHashMap<Int, String>()
    private val seq = AtomicInteger(1)
    private val density get() = context.resources.displayMetrics.density

    inner class AgentJs {
        @JavascriptInterface
        fun done(id: Int, json: String) {
            results[id] = json
            pending.remove(id)?.countDown()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(v: WebView) {
        v.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = false
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(v, true)
    }

    /** 浏览器层的所有调用都在后台线程进来 */
    fun op(op: String, body: JSONObject): JSONObject? {
        val id = body.optInt("id")
        when (op) {
            "create" -> {
                MeowRuntime.onMain {
                    if (agents.containsKey(id)) return@onMain
                    val w = body.optInt("width", 1280); val h = body.optInt("height", 900)
                    val v = WebView(context)
                    configure(v)
                    v.addJavascriptInterface(AgentJs(), "__meowAgent")
                    val agent = Agent(v)
                    v.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                            agent.loading = true; agent.error = null; agent.url = url
                        }
                        override fun onPageFinished(view: WebView, url: String) {
                            agent.loading = false; agent.url = url; agent.title = view.title ?: ""
                        }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                            if (request.isForMainFrame) {
                                agent.error = JSONObject().put("code", error.errorCode).put("description", error.description?.toString() ?: "")
                            }
                        }
                    }
                    v.webChromeClient = object : WebChromeClient() {
                        override fun onReceivedTitle(view: WebView, title: String?) { agent.title = title ?: "" }
                    }
                    // CSS 视口 = 1280x900（与桌面版一致）
                    v.layoutParams = FrameLayout.LayoutParams((w * density).toInt(), (h * density).toInt())
                    agentLayer.addView(v)
                    agents[id] = agent
                }
                return null
            }
            "destroy" -> {
                MeowRuntime.onMain { agents.remove(id)?.view?.let { agentLayer.removeView(it); it.destroy() } }
                return null
            }
        }
        val agent = agents[id] ?: throw IllegalStateException("浏览器不存在")
        return when (op) {
            "state" -> MeowRuntime.onMain { agent.state() }
            "load" -> {
                MeowRuntime.onMain { agent.loading = true; agent.error = null; agent.url = body.optString("url"); agent.view.loadUrl(body.optString("url")) }
                JSONObject().put("state", MeowRuntime.onMain { agent.state() })
            }
            "back" -> MeowRuntime.onMain { if (agent.view.canGoBack()) { agent.loading = true; agent.view.goBack() }; JSONObject().put("state", agent.state()) }
            "forward" -> MeowRuntime.onMain { if (agent.view.canGoForward()) { agent.loading = true; agent.view.goForward() }; JSONObject().put("state", agent.state()) }
            "reload" -> MeowRuntime.onMain { agent.loading = true; agent.view.reload(); JSONObject().put("state", agent.state()) }
            "stop" -> MeowRuntime.onMain { agent.view.stopLoading(); agent.loading = false; JSONObject().put("state", agent.state()) }
            "resize" -> {
                MeowRuntime.onMain {
                    agent.view.layoutParams = FrameLayout.LayoutParams(
                        (body.optInt("width", 1280) * density).toInt(), (body.optInt("height", 900) * density).toInt(),
                    )
                }
                null
            }
            "exec" -> exec(agent, body.optString("code"))
            "input" -> { MeowRuntime.onMain { input(agent.view, body.optJSONObject("event") ?: JSONObject()) }; null }
            "capture" -> JSONObject().put("dataUrl", MeowRuntime.onMain(15_000) { capture(agent.view, 1f / density) })
            else -> throw IllegalArgumentException("unknown browser op $op")
        }
    }

    /** 等价于 Electron 的 executeJavaScript：返回表达式的值，Promise 会等待结果 */
    private fun exec(agent: Agent, code0: String): JSONObject {
        val code = code0.trim().trimEnd(';').trim()
        val id = seq.getAndIncrement()
        val latch = CountDownLatch(1)
        pending[id] = latch
        val wrapped = """
            (function(){
              function __s(v){ try { return JSON.stringify({value: v === undefined ? null : v}); } catch(e) { return JSON.stringify({value: String(v)}); } }
              function __e(e){ return JSON.stringify({error: String(e && e.message || e)}); }
              try {
                Promise.resolve((
$code
                )).then(function(v){ __meowAgent.done($id, __s(v)); }, function(e){ __meowAgent.done($id, __e(e)); });
              } catch (e) { __meowAgent.done($id, __e(e)); }
              return "__meow_ok";
            })()
        """.trimIndent()
        val parsed = AtomicReference<String?>(null)
        val parsedLatch = CountDownLatch(1)
        MeowRuntime.onMain {
            agent.view.evaluateJavascript(wrapped) { r -> parsed.set(r); parsedLatch.countDown() }
        }
        parsedLatch.await(10, TimeUnit.SECONDS)
        if (parsed.get()?.contains("__meow_ok") != true) {
            // 不是单个表达式（多条语句）：直接执行，取最后一个语句的值
            pending.remove(id)
            val plain = AtomicReference<String?>(null)
            val l2 = CountDownLatch(1)
            MeowRuntime.onMain { agent.view.evaluateJavascript(code0) { r -> plain.set(r); l2.countDown() } }
            l2.await(30, TimeUnit.SECONDS)
            val raw = plain.get() ?: "null"
            return JSONObject().put("value", parseJsonValue(raw))
        }
        if (!latch.await(30, TimeUnit.SECONDS)) {
            pending.remove(id)
            return JSONObject().put("error", "脚本执行超时")
        }
        val json = JSONObject(results.remove(id) ?: "{}")
        return if (json.has("error")) JSONObject().put("error", json.getString("error"))
        else JSONObject().put("value", json.opt("value") ?: JSONObject.NULL)
    }

    private fun parseJsonValue(raw: String): Any = try {
        org.json.JSONTokener(raw).nextValue() ?: JSONObject.NULL
    } catch (_: Exception) { raw }

    /** Electron sendInputEvent → Android 触摸 / 按键事件（坐标是 CSS 像素） */
    private fun input(v: WebView, e: JSONObject) {
        val x = (e.optDouble("x", 0.0) * density).toFloat()
        val y = (e.optDouble("y", 0.0) * density).toFloat()
        val now = SystemClock.uptimeMillis()
        fun touch(action: Int) {
            val ev = MotionEvent.obtain(now, now, action, x, y, 0)
            v.dispatchTouchEvent(ev); ev.recycle()
        }
        when (e.optString("type")) {
            "mouseDown" -> touch(MotionEvent.ACTION_DOWN)
            "mouseUp" -> touch(MotionEvent.ACTION_UP)
            "mouseMove" -> {}
            "mouseWheel" -> v.scrollBy((-e.optDouble("deltaX", 0.0) * density).toInt(), (-e.optDouble("deltaY", 0.0) * density).toInt())
            "keyDown", "keyUp" -> {
                val code = when (e.optString("keyCode")) {
                    "Enter", "Return" -> KeyEvent.KEYCODE_ENTER
                    "Tab" -> KeyEvent.KEYCODE_TAB
                    "Backspace" -> KeyEvent.KEYCODE_DEL
                    "Escape" -> KeyEvent.KEYCODE_ESCAPE
                    "Up" -> KeyEvent.KEYCODE_DPAD_UP
                    "Down" -> KeyEvent.KEYCODE_DPAD_DOWN
                    "Left" -> KeyEvent.KEYCODE_DPAD_LEFT
                    "Right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                    else -> -1
                }
                if (code >= 0) v.dispatchKeyEvent(KeyEvent(now, now, if (e.optString("type") == "keyDown") KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, 0))
            }
            "char" -> {}
        }
    }

    /** 把 View 画成 PNG data URL；scale 用于把物理像素缩回 CSS 像素 */
    fun capture(v: View, scale: Float): String? {
        val w = (v.width * scale).toInt(); val h = (v.height * scale).toInt()
        if (w <= 0 || h <= 0) return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        c.scale(scale, scale)
        v.draw(c)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    // ---------------------------------------------------------------- 浏览器页签（<webview> 叠加层）
    private val tabs = HashMap<String, WebView>()

    private fun emit(id: String, type: String, data: JSONObject) {
        val js = "window.__meowWebviewEvent && window.__meowWebviewEvent(${JSONObject.quote(id)}, ${JSONObject.quote(type)}, ${JSONObject.quote(data.toString())})"
        mainView()?.post { mainView()?.evaluateJavascript(js, null) }
    }

    /** JS 接口在 JavaBridge 线程调用，这里统一切回主线程 */
    fun tabCreate(id: String, url: String) = overlayLayer.post {
        if (tabs.containsKey(id)) return@post
        val v = WebView(context)
        configure(v)
        v.settings.setSupportMultipleWindows(false)
        v.visibility = View.GONE
        fun meta(view: WebView) = JSONObject().put("url", view.url ?: "").put("title", view.title ?: "")
            .put("canGoBack", view.canGoBack()).put("canGoForward", view.canGoForward())
        v.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.scheme ?: return false
                if (u == "http" || u == "https" || u == "about" || u == "data" || u == "blob") return false
                try { MeowRuntime.openUrl(request.url.toString()) } catch (_: Exception) { }
                return true
            }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) { emit(id, "did-start-loading", meta(view).put("url", url)) }
            override fun onPageFinished(view: WebView, url: String) {
                emit(id, "did-navigate", meta(view).put("url", url))
                emit(id, "did-stop-loading", meta(view))
                emit(id, "did-finish-load", meta(view))
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                emit(id, "did-navigate-in-page", meta(view).put("url", url))
            }
        }
        v.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) { emit(id, "page-title-updated", meta(view).put("title", title ?: "")) }
        }
        overlayLayer.addView(v, FrameLayout.LayoutParams(1, 1))
        tabs[id] = v
        v.loadUrl(url.ifBlank { "about:blank" })
    }

    fun tabBounds(id: String, x: Float, y: Float, w: Float, h: Float, visible: Boolean, cssWidth: Float) = overlayLayer.post {
        val v = tabs[id] ?: return@post
        val mv = mainView()
        if (!visible || mv == null || cssWidth <= 0f) { v.visibility = View.GONE; return@post }
        val f = mv.width / cssWidth
        val lp = v.layoutParams as FrameLayout.LayoutParams
        lp.width = (w * f).toInt().coerceAtLeast(1); lp.height = (h * f).toInt().coerceAtLeast(1)
        lp.leftMargin = (x * f).toInt(); lp.topMargin = (y * f).toInt()
        v.layoutParams = lp
        v.visibility = View.VISIBLE
    }

    fun tabCall(id: String, op: String, arg: String) = overlayLayer.post {
        val v = tabs[id] ?: return@post
        when (op) {
            "load" -> v.loadUrl(arg)
            "back" -> if (v.canGoBack()) v.goBack()
            "forward" -> if (v.canGoForward()) v.goForward()
            "reload" -> v.reload()
            "stop" -> v.stopLoading()
        }
    }

    fun tabDestroy(id: String) = overlayLayer.post {
        tabs.remove(id)?.let { overlayLayer.removeView(it); it.destroy() }
    }

    /** 返回键：可见的浏览器页签先后退 */
    fun tabGoBack(): Boolean {
        val v = tabs.values.firstOrNull { it.visibility == View.VISIBLE && it.canGoBack() } ?: return false
        v.goBack(); return true
    }

    fun destroyAll() {
        agents.values.forEach { it.view.destroy() }; agents.clear()
        tabs.values.forEach { it.destroy() }; tabs.clear()
        (agentLayer as ViewGroup).removeAllViews(); overlayLayer.removeAllViews()
    }
}
