package com.meowcode.android.terminal

import android.os.ParcelFileDescriptor
import android.util.Log
import com.meowcode.android.pty.Pty
import com.meowcode.android.sandbox.ProotLauncher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/** 一个 PTY + PRoot 会话：启动 / 停止 / 重启 / 输入 / Resize */
class TerminalSession(
    private val launcher: ProotLauncher,
    /** 在沙箱里执行的命令；默认是普通的 bash 登录 shell */
    private val guestCommand: List<String> = listOf("/bin/bash", "--login"),
    private val guestEnv: () -> List<String> = { emptyList() },
) {
    /** 进程退出时回调（退出码） */
    @Volatile var onExit: ((Int) -> Unit)? = null

    val emulator = TerminalEmulator(80, 24)

    private val _version = MutableStateFlow(0L)
    /** 每次屏幕内容变化 +1，UI 据此重绘 */
    val version: StateFlow<Long> = _version

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    @Volatile private var pid = -1
    @Volatile private var pfd: ParcelFileDescriptor? = null
    @Volatile private var output: FileOutputStream? = null
    private var waiter: Thread? = null
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "pty-writer") }

    init {
        emulator.onResponse = { write(it) }
    }

    @Synchronized
    fun start() {
        if (_running.value) return
        val spec = try {
            launcher.buildCommand(guestCommand, guestEnv())
        } catch (e: Exception) {
            printMessage("\r\n\u001b[31m[启动失败] ${e.message?.replace("\n", "\r\n")}\u001b[0m\r\n")
            onExit?.invoke(-1)
            return
        }
        val res = try {
            Pty.nativeStart(spec.executable, spec.argv, spec.env, spec.cwd, emulator.rows, emulator.cols)
        } catch (e: IOException) {
            printMessage("\r\n\u001b[31m[启动失败] ${e.message}\u001b[0m\r\n")
            onExit?.invoke(-1)
            return
        }
        val fd = res[0]
        pid = res[1]
        val p = ParcelFileDescriptor.adoptFd(fd)
        pfd = p
        output = FileOutputStream(p.fileDescriptor)
        _running.value = true

        val input = FileInputStream(p.fileDescriptor)
        Thread({
            val buf = ByteArray(16 * 1024)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    emulator.append(buf, n)
                    _version.value = _version.value + 1
                }
            } catch (_: IOException) {
                // 子进程退出后读取 master 会返回 EIO
            }
        }, "pty-reader").start()

        val currentPid = pid
        waiter = Thread({
            val code = Pty.nativeWaitFor(currentPid)
            Log.i(TAG, "process $currentPid exited with $code")
            synchronized(this) {
                if (pid == currentPid) {
                    pid = -1
                    output = null
                    try { pfd?.close() } catch (_: Exception) { }
                    pfd = null
                    _running.value = false
                }
            }
            printMessage("\r\n\u001b[33m[进程已退出，代码 $code]\u001b[0m\r\n")
            onExit?.invoke(code)
        }, "pty-waiter").also { it.start() }
    }

    fun stop() {
        val p = pid
        if (p <= 0) return
        Pty.nativeKill(p, Pty.SIGHUP)
        Thread {
            Thread.sleep(1500)
            if (pid == p) Pty.nativeKill(p, Pty.SIGKILL)
        }.start()
    }

    fun restart() {
        Thread {
            val w = waiter
            if (pid > 0) {
                stop()
                w?.join(5000)
            }
            emulator.reset()
            _version.value = _version.value + 1
            start()
        }.start()
    }

    fun write(bytes: ByteArray) {
        val out = output ?: return
        writer.execute {
            try { out.write(bytes); out.flush() } catch (_: IOException) { }
        }
    }

    fun write(text: String) = write(text.toByteArray(Charsets.UTF_8))

    fun resize(cols: Int, rows: Int) {
        if (cols == emulator.cols && rows == emulator.rows) return
        emulator.resize(cols, rows)
        val p = pfd
        if (p != null) Pty.nativeResize(p.fd, rows, cols)
        _version.value = _version.value + 1
    }

    private fun printMessage(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        emulator.append(b, b.size)
        _version.value = _version.value + 1
    }

    /** 终端屏幕上最后几行文字（排错用） */
    fun tail(lines: Int = 20): String = try { emulator.screenText().lines().filter { it.isNotBlank() }.takeLast(lines).joinToString("\n") } catch (_: Exception) { "" }

    val isRunning: Boolean get() = _running.value

    fun destroy() {
        stop()
        writer.shutdown()
    }

    companion object {
        private const val TAG = "TerminalSession"
    }
}
