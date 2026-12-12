package com.meowcode.android.sandbox

import android.content.Context
import java.io.File
import java.io.IOException

data class CommandSpec(
    val executable: String,
    val argv: Array<String>,
    val env: Array<String>,
    val cwd: String,
)

/**
 * 组装 PRoot 启动命令。等价于：
 *
 * proot -0 --link2symlink -r <rootfs> -b /dev -b /proc -b /sys -b <tmp>:/tmp -b <shm>:/run/shm
 *       -b <workspace>:/workspace -b /sdcard:/sdcard -w /root /bin/bash --login
 *
 * 终端打开后停在 root 的家目录（普通 shell），不会自动进入任何工作文件夹。
 */
class ProotLauncher(private val context: Context, private val paths: SandboxPaths) {

    /**
     * @param guestCommand 在沙箱里执行的命令（默认交互式 bash 登录 shell）
     * @param guestEnv 额外传给沙箱的环境变量（KEY=VALUE）
     */
    fun buildCommand(
        guestCommand: List<String> = listOf("/bin/bash", "--login"),
        guestEnv: List<String> = emptyList(),
    ): CommandSpec {
        if (!paths.proot.exists()) {
            throw IOException(
                "缺少 ${paths.proot.absolutePath}。\n构建前请先执行 scripts/fetch-proot.sh 把 PRoot 放到 app/src/main/jniLibs/arm64-v8a/"
            )
        }
        paths.prepareRuntimeDirs()
        try { GuestScripts.install(context, paths.rootfs) } catch (_: Exception) { }
        File(paths.rootfs, "root").mkdirs()
        val workspace = paths.privateWorkspace
        val rootfs = paths.rootfs.absolutePath

        val args = ArrayList<String>()
        args += paths.proot.absolutePath
        args += listOf("--kill-on-exit", "-0", "--link2symlink", "--sysvipc")
        args += listOf("-r", rootfs)
        args += listOf("-b", "/dev:/dev")
        args += listOf("-b", "/proc:/proc")
        args += listOf("-b", "/sys:/sys")
        args += listOf("-b", "/dev/urandom:/dev/random")
        args += listOf("-b", "/proc/self/fd:/dev/fd")
        args += listOf("-b", "/proc/self/fd/0:/dev/stdin")
        args += listOf("-b", "/proc/self/fd/1:/dev/stdout")
        args += listOf("-b", "/proc/self/fd/2:/dev/stderr")
        args += listOf("-b", "${paths.tmp.absolutePath}:/tmp")
        args += listOf("-b", "${paths.tmp.absolutePath}:/dev/shm")
        args += listOf("-b", "${paths.shm.absolutePath}:/run/shm")
        fakeProcBindings().forEach { (host, guest) -> args += listOf("-b", "$host:$guest") }
        args += listOf("-b", "${workspace.absolutePath}:/workspace")
        // 手机存储：原路径和 /sdcard 两个入口都能访问（照片、下载、文档……）
        val sdcard = paths.externalRoot
        if (sdcard.canRead()) {
            args += listOf("-b", "${sdcard.absolutePath}:/sdcard")
            args += listOf("-b", "${sdcard.absolutePath}:${sdcard.absolutePath}")
        }
        if (File("/system").exists()) args += listOf("-b", "/system:/system")
        if (File("/apex").exists()) args += listOf("-b", "/apex:/apex")
        args += listOf("-w", "/root")

        // 沙箱内的干净环境变量（不把 Android 的 LD_LIBRARY_PATH 等带进去）
        args += listOf(
            "/usr/bin/env", "-i",
            "HOME=/root",
            "USER=root",
            "LOGNAME=root",
            "SHELL=/bin/bash",
            "TERM=xterm-256color",
            "COLORTERM=truecolor",
            "LANG=C.UTF-8",
            "TMPDIR=/tmp",
            "UV_USE_IO_URING=0",
            "BROWSER=xdg-open",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        )
        args += guestEnv
        args += guestCommand

        // 宿主侧（PRoot 自身）环境变量
        val env = ArrayList<String>()
        env += "PATH=/system/bin:/system/xbin"
        env += "HOME=${paths.base.absolutePath}"
        env += "TERM=xterm-256color"
        env += "ANDROID_ROOT=/system"
        env += "ANDROID_DATA=/data"
        env += "LD_LIBRARY_PATH=${paths.nativeLibDir.absolutePath}"
        env += "PROOT_TMP_DIR=${paths.tmp.absolutePath}"
        env += "PROOT_LOADER=${paths.loader.absolutePath}"
        if (paths.loader32.exists()) env += "PROOT_LOADER_32=${paths.loader32.absolutePath}"

        return CommandSpec(
            executable = paths.proot.absolutePath,
            argv = args.toTypedArray(),
            env = env.toTypedArray(),
            cwd = paths.base.absolutePath,
        )
    }

    /** Android 8+ 普通应用读不了 /proc/stat、/proc/loadavg 等，提供假文件让 top/free/ps 正常 */
    private fun fakeProcBindings(): List<Pair<String, String>> {
        val fakes = mapOf(
            "loadavg" to "0.12 0.07 0.02 2/165 765\n",
            "stat" to """
                cpu  1957 0 2877 93280 262 342 254 87 0 0
                cpu0 31 0 226 12027 82 10 4 9 0 0
                intr 63361 0 9 0 0 0 0 0 0 0
                ctxt 38014093
                btime 1694292441
                processes 26442
                procs_running 1
                procs_blocked 0
                softirq 75663 0 5903 6 25375 10774 0 243 11685 0 21677
            """.trimIndent() + "\n",
            "uptime" to "7158.51 13989.84\n",
            "vmstat" to "nr_free_pages 136776\nnr_inactive_anon 1\nnr_active_anon 1\nnr_inactive_file 1\nnr_active_file 1\n",
            "version" to "Linux version 6.1.0-proot (meowcode) #1 SMP PREEMPT\n",
        )
        val result = ArrayList<Pair<String, String>>()
        paths.fakeProc.mkdirs()
        for ((name, content) in fakes) {
            val real = File("/proc/$name")
            val readable = try { real.readText().isNotEmpty() } catch (_: Exception) { false }
            if (!readable) {
                val f = File(paths.fakeProc, name)
                f.writeText(content)
                result += f.absolutePath to "/proc/$name"
            }
        }
        return result
    }
}
