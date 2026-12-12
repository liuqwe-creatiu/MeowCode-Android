package com.meowcode.android.sandbox

import android.content.Context
import android.system.Os
import java.io.File

/**
 * 把 assets/guest 里的脚本写进 RootFS。每次启动都会调用，
 * 所以升级 App 后旧环境也能拿到新的脚本。
 */
object GuestScripts {
    private val files = listOf(
        Triple("guest/00-meowcode.sh", "etc/profile.d/00-meowcode.sh", 0b110_100_100),
        Triple("guest/meowcode-setup", "usr/local/bin/meowcode-setup", 0b111_101_101),
        Triple("guest/meowcode-start", "usr/local/bin/meowcode-start", 0b111_101_101),
        Triple("guest/pkg", "usr/local/bin/pkg", 0b111_101_101),
        Triple("guest/xdg-open", "usr/local/bin/xdg-open", 0b111_101_101),
    )

    fun install(context: Context, rootfs: File) {
        // 旧版 LinuxSandbox 留下的首次启动脚本（会装 meoo）不适用于 MeowCode
        listOf("etc/profile.d/zz-first-boot.sh", "etc/profile.d/00-linux-sandbox.sh").forEach {
            try { Os.remove(File(rootfs, it).absolutePath) } catch (_: Exception) { }
        }
        for ((asset, target, mode) in files) {
            val content = context.assets.open(asset).use { it.readBytes() }
            val f = File(rootfs, target)
            f.parentFile?.mkdirs()
            if (f.exists() && !isSymlink(f) && f.readBytes().contentEquals(content)) continue
            try { Os.remove(f.absolutePath) } catch (_: Exception) { }
            f.writeBytes(content)
            try { Os.chmod(f.absolutePath, mode) } catch (_: Exception) { }
        }
    }

    private fun isSymlink(f: File): Boolean = try {
        android.system.OsConstants.S_ISLNK(Os.lstat(f.absolutePath).st_mode)
    } catch (_: Exception) { false }
}
