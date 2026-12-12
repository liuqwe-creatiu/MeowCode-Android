package com.meowcode.android.host

import android.content.Context
import android.system.Os
import android.util.Log
import com.meowcode.android.sandbox.SandboxPaths
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream

/**
 * 把 APK 里自带的 MeowCode 程序（assets/meowcode-app.tar.xz：原版 dist、desktop 主进程、
 * 界面、依赖和 Android 宿主）解压到沙箱的 /opt/meowcode。App 升级后自动替换成新版本。
 * 用户数据在沙箱 /root/.config/MeowCode，不受影响。
 */
object AppBundle {
    private const val TAG = "AppBundle"
    private const val ASSET = "meowcode-app.tar.xz"

    private fun versionKey(context: Context): String {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        return "${pi.versionName}-${pi.versionCode}-${pi.lastUpdateTime}"
    }

    fun isCurrent(context: Context, paths: SandboxPaths): Boolean =
        paths.appMarker.exists() && paths.appMarker.readText() == versionKey(context) &&
            File(paths.appDir, "android-host/host.cjs").exists()

    fun install(context: Context, paths: SandboxPaths, onProgress: (Float) -> Unit) {
        if (isCurrent(context, paths)) return
        val total = try { context.assets.openFd(ASSET).use { it.length } } catch (_: Exception) { 45L shl 20 }
        val staging = File(paths.rootfs, "opt/.meowcode-new")
        deleteTree(staging)
        staging.mkdirs()
        var read = 0L
        val raw = object : java.io.FilterInputStream(context.assets.open(ASSET)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) read += it }
        }
        val dirModes = ArrayList<Pair<File, Int>>()
        TarArchiveInputStream(XZCompressorInputStream(BufferedInputStream(raw, 256 * 1024))).use { tar ->
            val buf = ByteArray(64 * 1024)
            var entry: TarArchiveEntry? = tar.nextEntry
            var n = 0
            while (entry != null) {
                // 包内顶层目录是 meowcode/
                val name = entry.name.removePrefix("./").removePrefix("meowcode").trimStart('/').trimEnd('/')
                if (name.isNotEmpty() && name.split('/').none { it == ".." }) {
                    val out = File(staging, name)
                    out.parentFile?.mkdirs()
                    when {
                        entry.isDirectory -> { out.mkdirs(); dirModes += out to entry.mode }
                        entry.isSymbolicLink -> {
                            try { Os.remove(out.absolutePath) } catch (_: Exception) { }
                            try { Os.symlink(entry.linkName, out.absolutePath) } catch (e: Exception) { Log.w(TAG, "symlink $name: $e") }
                        }
                        entry.isFile -> {
                            FileOutputStream(out).use { fos ->
                                while (true) { val r = tar.read(buf); if (r < 0) break; fos.write(buf, 0, r) }
                            }
                            try { Os.chmod(out.absolutePath, (entry.mode and 0b111_111_111) or 0b110_100_100) } catch (_: Exception) { }
                        }
                        else -> {}
                    }
                }
                if (++n % 100 == 0) onProgress((read.toFloat() / total).coerceIn(0f, 1f))
                entry = tar.nextEntry
            }
        }
        for ((dir, mode) in dirModes) try { Os.chmod(dir.absolutePath, (mode and 0b111_111_111) or 0b111_101_101) } catch (_: Exception) { }
        val old = File(paths.rootfs, "opt/.meowcode-old")
        deleteTree(old)
        if (paths.appDir.exists()) paths.appDir.renameTo(old)
        if (!staging.renameTo(paths.appDir)) throw java.io.IOException("无法安装 MeowCode 程序文件")
        deleteTree(old)
        paths.appMarker.writeText(versionKey(context))
        onProgress(1f)
    }

    /** 删除目录（不跟随符号链接） */
    fun deleteTree(f: File) {
        if (!f.exists() && !isSymlink(f)) return
        if (f.isDirectory && !isSymlink(f)) f.listFiles()?.forEach { deleteTree(it) }
        try { Os.remove(f.absolutePath) } catch (_: Exception) { f.delete() }
    }

    private fun isSymlink(f: File): Boolean = try {
        android.system.OsConstants.S_ISLNK(Os.lstat(f.absolutePath).st_mode)
    } catch (_: Exception) { false }
}
