package com.meowcode.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.meowcode.android.host.HostState
import com.meowcode.android.host.MeowRuntime
import com.meowcode.android.host.Notifications
import com.meowcode.android.host.UiHost
import com.meowcode.android.ui.HostScreen
import com.meowcode.android.ui.InstallScreen
import com.meowcode.android.ui.PermissionScreen
import com.meowcode.android.ui.SetupViewModel
import com.meowcode.android.ui.UiState
import com.meowcode.android.web.Browsers
import org.json.JSONObject
import java.io.File

/**
 * MeowCode 手机版：横屏全屏显示原版界面（WebView），没有终端按钮——
 * Debian 终端在后台运行，供 MeowCode 的 AI 内核和原版终端面板使用。
 */
class MainActivity : ComponentActivity(), UiHost {

    private val vm: SetupViewModel by viewModels()
    private val storageReady = mutableStateOf(false)

    private var root: FrameLayout? = null
    private var mainWeb: WebView? = null
    private var browsers: Browsers? = null
    private var loadedUrl: String? = null

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    /** 文件选择器选中的文件 → 复制进共享存储后的路径（webUtils.getPathForFile 用） */
    private val pickedFiles = HashMap<String, String>()
    private var pendingPermission: PermissionRequest? = null

    private val legacyPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshStorage() }
    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val req = pendingPermission ?: return@registerForActivityResult
            pendingPermission = null
            if (granted) req.grant(req.resources) else req.deny()
        }
    private val filePicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val cb = fileCallback ?: return@registerForActivityResult
            fileCallback = null
            val data = res.data
            val uris = ArrayList<Uri>()
            if (res.resultCode == RESULT_OK && data != null) {
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris += c.getItemAt(i).uri }
                if (uris.isEmpty()) data.data?.let { uris += it }
            }
            Thread { uris.forEach { rememberPicked(it) }; runOnUiThread { cb.onReceiveValue(uris.toTypedArray()) } }.start()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MeowRuntime.init(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        hideSystemBars()
        refreshStorage()
        handleNotificationIntent(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = onBack()
        })

        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                val ready by storageReady
                val setup by vm.state.collectAsState()
                val host by MeowRuntime.state.collectAsState()
                when {
                    !ready -> PermissionScreen(onGrant = ::requestStorage, onSkip = {
                        prefs().edit().putBoolean(KEY_SKIPPED, true).apply(); refreshStorage()
                    })
                    setup !is UiState.Ready -> {
                        LaunchedEffect(Unit) { vm.begin() }
                        InstallScreen(
                            state = setup,
                            onResume = vm::install,
                            onPause = vm::pause,
                            onCleanRestart = vm::cleanAndRestart,
                            onRecheckStorage = vm::recheckStorage,
                            onOpenStorageSettings = ::openStorageSettings,
                        )
                    }
                    host is HostState.Ready -> AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ensureWebRoot() },
                        update = { load((host as HostState.Ready).url) },
                    )
                    else -> {
                        LaunchedEffect(Unit) { MeowRuntime.start() }
                        HostScreen(host, onRetry = MeowRuntime::retry, onReinstall = vm::reinstall)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ WebView

    private fun ensureWebRoot(): FrameLayout {
        root?.let { (it.parent as? ViewGroup)?.removeView(it); return it }
        val r = FrameLayout(this)
        val agentLayer = FrameLayout(this)
        val overlay = FrameLayout(this)
        val web = createMainWeb()
        r.addView(agentLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        r.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        r.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 软键盘弹出时把界面往上收，输入框不被挡住；刘海屏留出安全区
        ViewCompat.setOnApplyWindowInsetsListener(r) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            v.setPadding(cut.left, cut.top, cut.right, maxOf(ime.bottom, cut.bottom))
            WindowInsetsCompat.CONSUMED
        }
        browsers = Browsers(this, agentLayer, overlay) { mainWeb }
        mainWeb = web
        root = r
        MeowRuntime.ui = this
        return r
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun createMainWeb(): WebView {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        val web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#F4EFEA"))
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = false
            textZoom = 100
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        CookieManager.getInstance().setAcceptCookie(true)
        web.addJavascriptInterface(NativeJs(), "MeowAndroid")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == "127.0.0.1" || u.host == "localhost") return false
                // 原版界面里的外部链接 → 系统浏览器（等价于 shell.openExternal）
                try { MeowRuntime.openUrl(u.toString()) } catch (_: Exception) { }
                return true
            }
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                // 渲染进程被系统回收：重建界面，不让整个 App 崩溃
                (root?.parent as? ViewGroup)?.removeView(root)
                browsers?.destroyAll()
                root = null; mainWeb = null; loadedUrl = null
                recreate()
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // window.open / target=_blank：交给系统浏览器
                val tmp = WebView(this@MainActivity)
                tmp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        try { MeowRuntime.openUrl(r.url.toString()) } catch (_: Exception) { }
                        v.destroy(); return true
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = tmp
                resultMsg.sendToTarget()
                return true
            }
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                val types = params.acceptTypes.filter { it.isNotBlank() }.map { if (it.startsWith(".")) "*/*" else it }.distinct()
                i.type = if (types.size == 1) types[0] else "*/*"
                if (types.size > 1) i.putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                return try { filePicker.launch(i); true } catch (_: Exception) { fileCallback = null; false }
            }
            override fun onPermissionRequest(request: PermissionRequest) {
                if (request.origin.host != "127.0.0.1") { request.deny(); return }
                val wantsMic = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (wantsMic && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingPermission = request
                    micPermission.launch(Manifest.permission.RECORD_AUDIO)
                } else request.grant(request.resources)
            }
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                if (BuildConfig.DEBUG) android.util.Log.d("MeowWeb", "${msg.message()} @${msg.sourceId()}:${msg.lineNumber()}")
                return true
            }
        }
        return web
    }

    private fun load(url: String) {
        val web = mainWeb ?: return
        if (loadedUrl == url) return
        loadedUrl = url
        web.loadUrl(url)
    }

    /** 给原版界面（android-ui.js）用的原生接口 */
    inner class NativeJs {
        @JavascriptInterface fun webviewCreate(id: String, url: String) { browsers?.tabCreate(id, url) }
        @JavascriptInterface fun webviewBounds(id: String, x: Float, y: Float, w: Float, h: Float, visible: Boolean, cssWidth: Float) {
            browsers?.tabBounds(id, x, y, w, h, visible, cssWidth)
        }
        @JavascriptInterface fun webviewCall(id: String, op: String, arg: String) { browsers?.tabCall(id, op, arg) }
        @JavascriptInterface fun webviewDestroy(id: String) { browsers?.tabDestroy(id) }
        @JavascriptInterface fun pathForFile(name: String, size: Double, lastModified: Double): String =
            synchronized(pickedFiles) { pickedFiles["$name:${size.toLong()}"] ?: pickedFiles[name] ?: "" }
        @JavascriptInterface fun platformInfo(): String = JSONObject()
            .put("sdk", Build.VERSION.SDK_INT).put("model", Build.MODEL).put("version", BuildConfig.VERSION_NAME).toString()
    }

    /** 文件选择器选中的文件：复制到 /storage/emulated/0/MeowCode/.attachments，让沙箱里的 MeowCode 能读到 */
    private fun rememberPicked(uri: Uri) {
        try {
            var name = "file"
            var size = -1L
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0) ?: name
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
            val paths = MeowRuntime.paths()
            val dir = File(paths.externalOutput, ".attachments").takeIf { it.mkdirs() || it.isDirectory }
                ?: File(paths.tmp, "attachments").apply { mkdirs() }
            val safe = name.replace('/', '_')
            var out = File(dir, safe)
            var n = 1
            while (out.exists()) { out = File(dir, "${safe.substringBeforeLast('.')}-$n${if (safe.contains('.')) "." + safe.substringAfterLast('.') else ""}"); n++ }
            contentResolver.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } }
            val guest = paths.guestPath(out)
            synchronized(pickedFiles) {
                pickedFiles["$name:${if (size >= 0) size else out.length()}"] = guest
                pickedFiles[name] = guest
            }
        } catch (e: Exception) {
            android.util.Log.w("MeowCode", "copy picked file failed: $e")
        }
    }

    // ------------------------------------------------------------------ 返回键

    private fun onBack() {
        val web = mainWeb
        if (web == null || MeowRuntime.state.value !is HostState.Ready) { moveTaskToBack(true); return }
        if (browsers?.tabGoBack() == true) return
        web.evaluateJavascript("(window.__meowAndroidBack && window.__meowAndroidBack()) ? 1 : 0") { r ->
            if (r?.trim() != "1") moveTaskToBack(true)
        }
    }

    // ------------------------------------------------------------------ UiHost（后台线程调用）

    override fun browserOp(op: String, body: JSONObject): JSONObject? =
        (browsers ?: throw IllegalStateException("界面未打开")).op(op, body)

    override fun captureMain(): String? {
        val r = root ?: return null
        return browsers?.capture(r, 1f / resources.displayMetrics.density)
    }

    override fun moveToBackground() { moveTaskToBack(true) }

    override fun bringToFront() {
        try {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { }
    }

    override fun quitApp() { finishAndRemoveTask() }

    // ------------------------------------------------------------------ 生命周期

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val id = intent?.getIntExtra(Notifications.EXTRA_ID, Int.MIN_VALUE) ?: return
        if (id != Int.MIN_VALUE) MeowRuntime.notificationClicked(id)
    }

    override fun onResume() {
        super.onResume()
        refreshStorage()
        hideSystemBars()
        mainWeb?.onResume()
    }

    override fun onPause() {
        mainWeb?.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        if (MeowRuntime.ui === this) MeowRuntime.ui = null
        browsers?.destroyAll()
        mainWeb?.destroy()
        mainWeb = null
        super.onDestroy()
    }

    /** 全屏横屏：隐藏状态栏和导航栏，从边缘滑动可临时呼出 */
    private fun hideSystemBars() {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    // ------------------------------------------------------------------ 存储权限

    private fun openStorageSettings() {
        try { startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    private fun prefs() = getSharedPreferences("settings", MODE_PRIVATE)

    private fun hasStorage(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun refreshStorage() {
        storageReady.value = hasStorage() || prefs().getBoolean(KEY_SKIPPED, false)
    }

    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyPermission.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
    }

    companion object { private const val KEY_SKIPPED = "storage_skipped" }
}
