package com.meowcode.android.sandbox

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * 所有路径集中管理。
 * - 软件包 / Debian rootfs / MeowCode 程序：App 私有目录 filesDir/linux-sandbox
 * - 工作输出（MeowCode 默认工作区）：/storage/emulated/0/MeowCode
 */
class SandboxPaths(context: Context) {
    val base = File(context.filesDir, "linux-sandbox")
    val rootfs = File(base, "rootfs")
    val marker = File(base, "rootfs_initialized")
    val tmp = File(base, "tmp")
    val shm = File(base, "shm")
    val fakeProc = File(base, "fake-proc")
    val privateWorkspace = File(base, "workspace")
    /** 下载放在 filesDir 而不是 cacheDir：系统清缓存不会破坏断点续传 */
    val downloadDir = File(base, "download")
    val downloadFile = File(downloadDir, "rootfs.tar.xz")
    val installState = File(base, "install-state.json")
    val rootfsPartial = File(base, "rootfs.partial")

    /** 沙箱里的 MeowCode 程序：/opt/meowcode */
    val appDir = File(rootfs, "opt/meowcode")
    val appMarker = File(base, "meowcode-app.version")
    /** 沙箱内 /tmp/.meowcode：启动状态、配置日志、xdg-open 链接 */
    val stateDir = File(tmp, ".meowcode")

    val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
    val proot = File(nativeLibDir, "libproot.so")
    val loader = File(nativeLibDir, "libproot-loader.so")
    val loader32 = File(nativeLibDir, "libproot-loader32.so")

    /** 共享存储里的输出目录 */
    @Suppress("DEPRECATION")
    val externalRoot: File = Environment.getExternalStorageDirectory()
    val externalOutput = File(externalRoot, OUTPUT_DIR_NAME)

    fun isInitialized(): Boolean =
        marker.exists() && File(rootfs, "usr/bin/bash").exists()

    fun prepareRuntimeDirs() {
        listOf(base, tmp, shm, fakeProc, privateWorkspace, stateDir).forEach { it.mkdirs() }
        tmp.setWritable(true, false)
        try { externalOutput.mkdirs() } catch (_: Exception) { }
    }

    /** 沙箱里的路径 → 手机上的真实路径（共享存储原样绑定，其余在 rootfs 里） */
    fun hostPath(guest: String): File {
        val p = guest.removePrefix("file://")
        val ext = externalRoot.absolutePath
        return when {
            p == ext || p.startsWith("$ext/") -> File(p)
            p == "/sdcard" || p.startsWith("/sdcard/") -> File(ext + p.removePrefix("/sdcard"))
            p.startsWith("/storage/") -> File(p)
            p == "/tmp" || p.startsWith("/tmp/") -> File(tmp, p.removePrefix("/tmp"))
            p == "/workspace" || p.startsWith("/workspace/") -> File(privateWorkspace, p.removePrefix("/workspace"))
            else -> File(rootfs, p.trimStart('/'))
        }
    }

    /** 手机上的真实路径 → 沙箱里的路径 */
    fun guestPath(host: File): String {
        val p = host.absolutePath
        val r = rootfs.absolutePath
        return when {
            p.startsWith("$r/") -> p.removePrefix(r)
            p.startsWith(tmp.absolutePath + "/") -> "/tmp" + p.removePrefix(tmp.absolutePath)
            else -> p
        }
    }

    companion object {
        const val OUTPUT_DIR_NAME = "MeowCode"
    }
}
