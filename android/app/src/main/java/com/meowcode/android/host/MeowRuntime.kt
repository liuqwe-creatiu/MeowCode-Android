package com.meowcode.android.host

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.meowcode.android.BuildConfig
import com.meowcode.android.sandbox.GuestScripts
import com.meowcode.android.sandbox.ProotLauncher
import com.meowcode.android.sandbox.SandboxPaths
import com.meowcode.android.service.MeowService
import com.meowcode.android.terminal.TerminalSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

sealed interface HostState {
    data object Idle : HostState
    data class Preparing(val message: String, val fraction: Float? = null) : HostState
    data class Provisioning(val status: String, val log: String) : HostState
    data class Starting(val status: String) : HostState
    data class Ready(val url: String) : HostState
    data class Failed(val message: String, val log: String) : HostState
}

/** 界面（MainActivity）提供的能力：隐藏浏览器、截图、前后台切换 */
interface UiHost {
    fun browserOp(op: String, body: JSONObject): JSONObject?
    fun captureMain(): String?
    fun moveToBackground()
    fun bringToFront()
    fun quitApp()
}

/**
 * 后台运行时（与界面无关，整个 App 进程只有一个）：
 * 后台终端（PTY + PRoot + Debian）里执行 meowcode-start，跑原版 MeowCode 主进程和 AI 内核；
 * 界面上没有终端按钮，终端只在后台工作。
 */
object MeowRuntime {
    private const val TAG = "MeowRuntime"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow<HostState>(HostState.Idle)
    val state: StateFlow<HostState> = _state

    @Volatile var ui: UiHost? = null
    private lateinit var app: Context
    private lateinit var paths: SandboxPaths

    private var session: TerminalSession? = null
    private var bridge: BridgeServer? = null
    private var watchJob: Job? = null
    @Volatile private var stopping = false
    @Volatile private var restarts = 0

    private val hostToken = randomToken()
    private val bridgeToken = randomToken()
    @Volatile private var hostPort = 0

    private fun randomToken(): String {
        val b = ByteArray(24); SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        paths = SandboxPaths(app)
    }

    fun paths(): SandboxPaths = paths

    /** rootfs 已就绪后调用：解压 MeowCode 程序、启动后台终端和主程序 */
    @Synchronized
    fun start() {
        val s = _state.value
        if (s is HostState.Preparing || s is HostState.Provisioning || s is HostState.Starting || s is HostState.Ready) return
        stopping = false
        _state.value = HostState.Preparing("正在准备 MeowCode…")
        scope.launch {
            try {
                paths.prepareRuntimeDirs()
                if (!AppBundle.isCurrent(app, paths)) {
                    AppBundle.install(app, paths) { f ->
                        _state.value = HostState.Preparing("正在安装 MeowCode 程序文件…", f)
                    }
                }
                GuestScripts.install(app, paths.rootfs)
                ensureBridge()
                launchSession()
                MeowService.start(app)
            } catch (e: Exception) {
                Log.e(TAG, "start failed", e)
                _state.value = HostState.Failed(e.message ?: e.toString(), "")
            }
        }
    }

    /** 失败后重试 */
    fun retry() {
        stopSession()
        _state.value = HostState.Idle
        restarts = 0
        start()
    }

    fun stopAll() {
        stopping = true
        stopSession()
        bridge?.close(); bridge = null
        _state.value = HostState.Idle
        MeowService.stop(app)
    }

    private fun stopSession() {
        watchJob?.cancel()
        session?.onExit = null
        session?.destroy()
        session = null
    }

    private fun ensureBridge() {
        if (bridge != null) return
        bridge = BridgeServer(bridgeToken, ::handleOp).also { it.start() }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun launchSession() {
        File(paths.stateDir, "phase").delete()
        File(paths.stateDir, "host.ready").delete()
        hostPort = freePort()
        val env = {
            listOf(
                "MEOW_HOST_PORT=$hostPort",
                "MEOW_HOST_TOKEN=$hostToken",
                "MEOW_ANDROID_BRIDGE=http://127.0.0.1:${bridge!!.port}",
                "MEOW_ANDROID_TOKEN=$bridgeToken",
                "MEOW_EXTERNAL_DIR=${paths.externalRoot.absolutePath}",
                "MEOW_APP_VERSION=${BuildConfig.MEOWCODE_VERSION}",
                "MEOW_LOCALE=${Locale.getDefault().toLanguageTag()}",
                "MEOWCODE_ANDROID=1",
            )
        }
        val s = TerminalSession(
            ProotLauncher(app, paths),
            listOf("/bin/bash", "--login", "-c", "exec /usr/local/bin/meowcode-start"),
            env,
        )
        s.onExit = { code -> onSessionExit(code) }
        session = s
        s.resize(160, 48)
        s.start()
        watch()
    }

    private fun onSessionExit(code: Int) {
        if (stopping) return
        val phase = readState("phase")
        val log = tailLog()
        if (phase == "failed" || phase == "setup" || restarts >= 3) {
            _state.value = HostState.Failed(
                if (phase == "failed" || phase == "setup") (readState("status") ?: "环境配置失败") else "MeowCode 主程序意外退出（代码 $code）",
                log,
            )
            return
        }
        restarts++
        Log.w(TAG, "host exited ($code), restarting #$restarts")
        _state.value = HostState.Starting("MeowCode 主程序已退出，正在重新启动…")
        scope.launch {
            delay(1500)
            if (!stopping) { stopSession(); launchSession() }
        }
    }

    private fun readState(name: String): String? = try {
        File(paths.stateDir, name).takeIf { it.exists() }?.readText()?.trim()
    } catch (_: Exception) { null }

    private fun tailLog(): String {
        val f = File(paths.stateDir, "setup.log")
        val fromFile = try {
            if (f.exists()) f.readLines().filter { it.isNotBlank() }.takeLast(12).joinToString("\n") else ""
        } catch (_: Exception) { "" }
        val fromTerm = session?.tail(12) ?: ""
        return if (readState("phase") == "setup" || readState("phase") == "failed") fromFile.ifEmpty { fromTerm } else fromTerm.ifEmpty { fromFile }
    }

    private fun watch() {
        watchJob?.cancel()
        watchJob = scope.launch {
            var lastUrlCheck = 0L
            while (isActive) {
                val phase = readState("phase")
                val cur = _state.value
                if (cur !is HostState.Failed) {
                    when (phase) {
                        "setup" -> _state.value = HostState.Provisioning(readState("status") ?: "正在配置环境…", tailLog())
                        "starting" -> if (cur !is HostState.Ready) {
                            if (File(paths.stateDir, "host.ready").exists() && healthy()) {
                                restarts = 0
                                _state.value = HostState.Ready("http://127.0.0.1:$hostPort/?t=$hostToken")
                            } else if (cur !is HostState.Starting) {
                                _state.value = HostState.Starting("正在启动 MeowCode…")
                            }
                        }
                        else -> if (cur is HostState.Preparing) _state.value = HostState.Starting("正在启动 Debian 环境…")
                    }
                }
                if (System.currentTimeMillis() - lastUrlCheck > 400) { lastUrlCheck = System.currentTimeMillis(); drainOpenRequests() }
                delay(if (_state.value is HostState.Ready) 400 else 250)
            }
        }
    }

    private fun healthy(): Boolean = try {
        val c = URL("http://127.0.0.1:$hostPort/__health").openConnection() as HttpURLConnection
        c.connectTimeout = 1000; c.readTimeout = 1500
        val ok = c.responseCode == 200
        c.disconnect(); ok
    } catch (_: Exception) { false }

    /** 沙箱里的 xdg-open 写下的链接 / 文件 */
    private fun drainOpenRequests() {
        val f = File(paths.stateDir, "open-url")
        try {
            if (!f.exists() || f.length() == 0L) return
            val lines = f.readLines(); f.writeText("")
            lines.map { it.trim() }.filter { it.isNotEmpty() }.forEach { t ->
                if (Regex("^[a-z]+:", RegexOption.IGNORE_CASE).containsMatchIn(t)) openUrl(t) else openPath(t, false)
            }
        } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ 原生能力（BridgeServer 调用，后台线程）

    private fun handleOp(op: String, body: JSONObject): Any? {
        return when (op) {
            "open/url" -> { openUrl(body.optString("url")); null }
            "open/path" -> { openPath(body.optString("path"), false); null }
            "open/folder" -> { openPath(body.optString("path"), true); null }
            "clipboard/write" -> {
                val text = body.optString("text")
                onMain { (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("MeowCode", text)) }
                null
            }
            "notify" -> { Notifications.show(app, body.optInt("id"), body.optString("title"), body.optString("body")); null }
            "notify/cancel" -> { Notifications.cancel(app, body.optInt("id")); null }
            "app/background" -> { ui?.let { u -> onMain { u.moveToBackground() } }; null }
            "app/foreground" -> { ui?.let { u -> onMain { u.bringToFront() } }; null }
            "app/quit" -> { main.postDelayed({ ui?.quitApp(); stopAll() }, 300); null }
            "main/capture" -> {
                val u = ui ?: throw IllegalStateException("界面未打开")
                JSONObject().put("dataUrl", onMain(15_000) { u.captureMain() } ?: throw IllegalStateException("截图失败"))
            }
            else -> if (op.startsWith("browser/")) {
                val u = ui ?: throw IllegalStateException("界面未打开，暂时无法使用浏览器")
                u.browserOp(op.removePrefix("browser/"), body)
            } else throw IllegalArgumentException("unknown op $op")
        }
    }

    /** 在主线程执行并等待结果 */
    fun <T> onMain(timeoutMs: Long = 10_000, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val ref = AtomicReference<Result<T>?>(null)
        val latch = CountDownLatch(1)
        main.post { ref.set(runCatching(block)); latch.countDown() }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return ref.get()?.getOrThrow()
    }

    fun openUrl(url: String) {
        if (url.isBlank()) return
        try {
            app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            throw IllegalStateException("没有可以打开此链接的应用：$url")
        }
    }

    /** 用手机上的应用打开文件；folder=true 时打开所在文件夹 */
    fun openPath(guestPath: String, folder: Boolean) {
        var file = paths.hostPath(guestPath)
        if (folder && !file.isDirectory) file = file.parentFile ?: file
        if (!file.exists()) throw IllegalStateException("文件不存在：$guestPath")
        val ext = paths.externalRoot.absolutePath
        if (file.isDirectory) {
            // 共享存储里的文件夹 → 系统文件管理器
            if (file.absolutePath.startsWith(ext)) {
                val rel = file.absolutePath.removePrefix(ext).trimStart('/')
                val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$rel")
                val intents = listOf(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR),
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, "resource/folder"),
                )
                for (i in intents) {
                    try { app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)); return } catch (_: Exception) { }
                }
            }
            throw IllegalStateException("手机上没有能打开此文件夹的应用：$guestPath")
        }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            app.startActivity(Intent.createChooser(view, file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            throw IllegalStateException("没有可以打开此文件的应用：${file.name}")
        }
    }

    /** 通知被点击：交给 MeowCode 主进程（等价于 Electron Notification 的 click） */
    fun notificationClicked(id: Int) {
        scope.launch {
            try {
                val c = URL("http://127.0.0.1:$hostPort/__notification/click").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("authorization", "Bearer $hostToken")
                c.setRequestProperty("content-type", "application/json")
                c.outputStream.use { it.write(JSONObject().put("id", id).toString().toByteArray()) }
                c.responseCode; c.disconnect()
            } catch (_: Exception) { }
        }
    }
}
