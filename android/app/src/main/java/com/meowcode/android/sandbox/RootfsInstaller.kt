package com.meowcode.android.sandbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import android.system.Os
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Debian 13 Trixie arm64 RootFS 安装器。
 *
 * 流程：存储预检 → 查找镜像 → 断点续传下载（自动重试 + 镜像切换）→ SHA256 校验
 *      → 解压到 rootfs.partial → 原子重命名为 rootfs → 写入配置 → 标记完成。
 * 每个阶段的进度写入 install-state.json，失败或被中断后再次调用 install() 会从断点继续。
 *
 * deb.debian.org/debian-cd/.../iso-cd/ 只有 ISO 安装镜像，没有可直接解压的 rootfs.tar；
 * 因此使用 Linux Containers 镜像站的 debian/trixie/arm64/default/<build>/rootfs.tar.xz，
 * 并附带清华、中科大镜像作为备用。
 */
class RootfsInstaller(private val context: Context, private val paths: SandboxPaths) {

    fun interface StageEmitter {
        fun update(message: String, fraction: Float?)
    }

    private data class SavedState(
        val mirror: String,
        val build: String,
        val url: String,
        val sha256: String?,
        val totalBytes: Long,
        val verified: Boolean = false,
        val extracted: Boolean = false,
    )

    private val mirrors = listOf(
        "https://images.linuxcontainers.org/images/debian/trixie/arm64/default/",
        "https://mirrors.tuna.tsinghua.edu.cn/lxc-images/images/debian/trixie/arm64/default/",
        "https://mirrors.ustc.edu.cn/lxc-images/images/debian/trixie/arm64/default/",
    )

    // ================================================================ 公共 API

    /** 上次未完成的安装进度；没有则返回 null */
    fun resumeInfo(): ResumeInfo? {
        val st = loadState() ?: return null
        val downloaded = if (paths.downloadFile.exists()) paths.downloadFile.length() else 0L
        if (downloaded == 0L && !st.extracted) return null
        return ResumeInfo(downloaded, st.totalBytes, st.verified, st.extracted)
    }

    /** 清除所有中间产物，下次从头开始 */
    fun clean() {
        paths.downloadFile.delete()
        paths.installState.delete()
        paths.rootfsPartial.deleteRecursively()
        paths.rootfs.deleteRecursively()
        paths.marker.delete()
    }

    /** 不联网的存储预检，用于启动前展示 */
    fun checkStorage(): StorageReport {
        val st = loadState()
        val total = st?.totalBytes?.takeIf { it > 0 } ?: ESTIMATED_ARCHIVE
        val downloaded = if (paths.downloadFile.exists()) paths.downloadFile.length() else 0L
        return storageReport(remainingDownload = (total - downloaded).coerceAtLeast(0), archiveBytes = total)
    }

    suspend fun install(onProgress: (InstallProgress) -> Unit) = withContext(Dispatchers.IO) {
        paths.base.mkdirs()
        paths.downloadDir.mkdirs()
        paths.prepareRuntimeDirs()

        // ---------- 1. 存储预检
        onProgress(InstallProgress(InstallStage.CHECK_STORAGE, "正在检查存储空间…"))
        val pre = checkStorage()
        onProgress(InstallProgress(InstallStage.CHECK_STORAGE, "可用 ${formatBytes(pre.availableBytes)}，需要约 ${formatBytes(pre.requiredBytes)}", storage = pre))
        ensureStorage(pre)

        var state = loadState()

        // 已解压但配置失败：直接进入配置阶段
        if (state?.extracted == true && File(paths.rootfs, "usr/bin/bash").exists()) {
            configureAndFinish(onProgress)
            return@withContext
        }

        // ---------- 2/3. 查找镜像 + 下载（可续传、自动重试、失败切换镜像）
        if (state?.verified != true || !paths.downloadFile.exists()) {
            if (!isOnline()) throw InstallException(FailureKind.NO_NETWORK, "当前没有网络连接。请连接 Wi-Fi 或移动数据后重试。")
            state = downloadFromMirrors(state, onProgress)

            // ---------- 4. 校验
            state = verify(state, onProgress)
        }

        // ---------- 5. 解压前再次检查空间（此时知道真实大小）
        val beforeExtract = storageReport(remainingDownload = 0, archiveBytes = paths.downloadFile.length())
        onProgress(InstallProgress(InstallStage.EXTRACT, "准备解压…", storage = beforeExtract))
        ensureStorage(beforeExtract)

        paths.rootfsPartial.deleteRecursively()
        paths.rootfsPartial.mkdirs()
        try {
            extract(paths.downloadFile, paths.rootfsPartial) { msg, f ->
                onProgress(InstallProgress(InstallStage.EXTRACT, msg, f))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            paths.rootfsPartial.deleteRecursively()
            if (isNoSpace(e)) throw noSpace(e)
            throw InstallException(FailureKind.EXTRACT, "解压失败：${e.message}。已保留下载文件，重试会重新解压。", cause = e)
        }
        if (paths.rootfs.exists()) paths.rootfs.deleteRecursively()
        if (!paths.rootfsPartial.renameTo(paths.rootfs)) {
            throw InstallException(FailureKind.EXTRACT, "无法将 rootfs.partial 重命名为 rootfs")
        }
        state = state!!.copy(extracted = true)
        saveState(state)

        // ---------- 6. 配置
        configureAndFinish(onProgress)
    }

    // ================================================================ 存储

    private fun storageReport(remainingDownload: Long, archiveBytes: Long): StorageReport {
        val available = try { StatFs(paths.base.absolutePath).availableBytes } catch (_: Exception) { Long.MAX_VALUE }
        val extracted = (archiveBytes * EXTRACT_RATIO).toLong()
        val required = remainingDownload + extracted + RESERVE_BYTES
        return StorageReport(
            path = paths.base.absolutePath,
            availableBytes = available,
            requiredBytes = required,
            recommendedBytes = required + APT_HEADROOM_BYTES,
        )
    }

    private fun ensureStorage(r: StorageReport) {
        if (!r.enough) {
            throw InstallException(
                FailureKind.INSUFFICIENT_STORAGE,
                "存储空间不足：可用 ${formatBytes(r.availableBytes)}，至少需要 ${formatBytes(r.requiredBytes)}。" +
                    "请清理手机存储后点击“重新检测”。",
                storage = r,
            )
        }
    }

    private fun isNoSpace(e: Throwable?): Boolean {
        var t = e
        while (t != null) {
            val m = t.message ?: ""
            if (m.contains("ENOSPC") || m.contains("No space left", ignoreCase = true)) return true
            t = t.cause
        }
        return false
    }

    private fun noSpace(e: Throwable) = InstallException(
        FailureKind.INSUFFICIENT_STORAGE,
        "写入时存储空间耗尽。请清理空间后重试，已下载的部分会保留。",
        storage = checkStorage(),
        cause = e,
    )

    // ================================================================ 网络

    private fun isOnline(): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) {
        true
    }

    private fun open(url: String, rangeFrom: Long = 0, method: String = "GET"): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "MeowCode/1.6 (Android)")
        conn.setRequestProperty("Accept-Encoding", "identity")
        if (rangeFrom > 0) conn.setRequestProperty("Range", "bytes=$rangeFrom-")
        return conn
    }

    private fun fetchText(url: String): String {
        val c = open(url)
        try {
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}: $url")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun findLatestBuild(indexUrl: String): String {
        val html = fetchText(indexUrl)
        val builds = Regex("""(\d{8}_\d{2}(?::|%3A)\d{2})/""").findAll(html)
            .map { it.groupValues[1].replace("%3A", ":") }
            .toSortedSet()
        return builds.lastOrNull() ?: throw IOException("索引中没有找到构建：$indexUrl")
    }

    private fun fetchSha256(buildUrl: String): String? = try {
        fetchText(buildUrl + "SHA256SUMS").lineSequence()
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { it.size >= 2 && it[1].trimStart('*') == "rootfs.tar.xz" }
            ?.get(0)
    } catch (_: Exception) {
        null
    }

    private fun headLength(url: String): Long = try {
        val c = open(url, method = "HEAD")
        try { if (c.responseCode in 200..299) c.contentLengthLong else -1L } finally { c.disconnect() }
    } catch (_: Exception) {
        -1L
    }

    private suspend fun resolve(mirror: String, onProgress: (InstallProgress) -> Unit): SavedState {
        onProgress(InstallProgress(InstallStage.RESOLVE, "正在查找最新的 Debian 13 rootfs…", mirror = host(mirror)))
        val build = findLatestBuild(mirror)
        val buildUrl = mirror + build.replace(":", "%3A") + "/"
        val url = buildUrl + "rootfs.tar.xz"
        return SavedState(mirror, build, url, fetchSha256(buildUrl), headLength(url))
    }

    private suspend fun downloadFromMirrors(saved: SavedState?, onProgress: (InstallProgress) -> Unit): SavedState {
        // 优先使用上次的镜像，保证续传的是同一个构建
        val ordered = buildList {
            saved?.mirror?.let { add(it) }
            mirrors.filter { it != saved?.mirror }.forEach { add(it) }
        }
        var lastError: Exception? = null
        for (mirror in ordered) {
            coroutineContext.ensureActive()
            try {
                var st = if (saved != null && saved.mirror == mirror && paths.downloadFile.exists()) saved
                else resolve(mirror, onProgress)

                // 构建变化：旧的部分文件不能续传
                if (saved != null && saved.build != st.build) paths.downloadFile.delete()
                if (st.totalBytes > 0 && paths.downloadFile.length() > st.totalBytes) paths.downloadFile.delete()
                saveState(st)

                // 拿到真实大小后再检查一次空间
                if (st.totalBytes > 0) {
                    val r = storageReport(
                        remainingDownload = st.totalBytes - paths.downloadFile.length().coerceAtMost(st.totalBytes),
                        archiveBytes = st.totalBytes,
                    )
                    ensureStorage(r)
                }

                st = downloadWithRetry(st, onProgress)
                return st
            } catch (e: CancellationException) {
                throw e
            } catch (e: InstallException) {
                if (e.kind == FailureKind.INSUFFICIENT_STORAGE) throw e
                lastError = e
            } catch (e: Exception) {
                lastError = e
            }
            Log.w(TAG, "mirror failed: $mirror", lastError)
        }
        throw InstallException(
            FailureKind.NETWORK,
            "所有镜像都下载失败：${lastError?.message}。已下载的部分已保存，点击“继续”会从断点恢复。",
            cause = lastError,
        )
    }

    private suspend fun downloadWithRetry(st: SavedState, onProgress: (InstallProgress) -> Unit): SavedState {
        var attempt = 1
        while (true) {
            try {
                val total = downloadOnce(st, attempt, onProgress)
                val updated = if (total > 0 && total != st.totalBytes) st.copy(totalBytes = total) else st
                saveState(updated)
                return updated
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (isNoSpace(e)) throw noSpace(e)
                if (attempt >= MAX_ATTEMPTS) throw e
                val waitSec = (2L shl (attempt - 1)).coerceAtMost(30)
                for (s in waitSec downTo 1) {
                    val have = paths.downloadFile.length()
                    onProgress(
                        InstallProgress(
                            InstallStage.DOWNLOAD,
                            "网络中断（${e.message}），$s 秒后第 ${attempt + 1} 次重试…",
                            fraction = if (st.totalBytes > 0) have.toFloat() / st.totalBytes else null,
                            downloadedBytes = have, totalBytes = st.totalBytes,
                            mirror = host(st.mirror), attempt = attempt + 1, maxAttempts = MAX_ATTEMPTS,
                        )
                    )
                    delay(1000)
                }
                attempt++
            }
        }
    }

    /** 下载一次（带 Range 断点续传），返回文件总大小 */
    private suspend fun downloadOnce(st: SavedState, attempt: Int, onProgress: (InstallProgress) -> Unit): Long {
        val target = paths.downloadFile
        var existing = if (target.exists()) target.length() else 0L
        if (st.totalBytes > 0 && existing == st.totalBytes) return existing

        var conn = open(st.url, existing)
        var code = conn.responseCode
        if (code == 416) {
            conn.disconnect()
            target.delete(); existing = 0
            conn = open(st.url)
            code = conn.responseCode
        }
        if (code !in 200..299) { conn.disconnect(); throw IOException("HTTP $code") }
        val append = code == 206 && existing > 0
        if (!append) existing = 0 // 服务器不支持 Range：从头下载
        val total = conn.contentLengthLong.let { if (it > 0) it + existing else st.totalBytes }

        try {
            conn.inputStream.use { input ->
                FileOutputStream(target, append).use { out ->
                    val buf = ByteArray(128 * 1024)
                    var done = existing
                    var lastTime = System.nanoTime()
                    var lastBytes = done
                    var speed = 0.0
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.nanoTime()
                        val dt = (now - lastTime) / 1e9
                        if (dt >= 0.5) {
                            val inst = (done - lastBytes) / dt
                            speed = if (speed == 0.0) inst else speed * 0.7 + inst * 0.3
                            lastTime = now; lastBytes = done
                            val eta = if (total > 0 && speed > 1) ((total - done) / speed).toLong() else -1L
                            onProgress(
                                InstallProgress(
                                    InstallStage.DOWNLOAD,
                                    if (append) "正在继续下载（断点续传）…" else "正在下载 rootfs…",
                                    fraction = if (total > 0) done.toFloat() / total else null,
                                    downloadedBytes = done, totalBytes = total,
                                    bytesPerSecond = speed.toLong(), etaSeconds = eta,
                                    mirror = host(st.mirror), attempt = attempt, maxAttempts = MAX_ATTEMPTS,
                                )
                            )
                        }
                    }
                    if (total > 0 && done < total) throw IOException("连接提前断开（${formatBytes(done)} / ${formatBytes(total)}）")
                }
            }
        } finally {
            conn.disconnect()
        }
        return total
    }

    private suspend fun verify(st0: SavedState, onProgress: (InstallProgress) -> Unit): SavedState {
        var st = st0
        repeat(2) { round ->
            val expected = st.sha256
            if (expected == null) {
                st = st.copy(verified = true); saveState(st); return st
            }
            onProgress(InstallProgress(InstallStage.VERIFY, "正在校验 SHA256…"))
            val actual = sha256(paths.downloadFile) { f ->
                onProgress(InstallProgress(InstallStage.VERIFY, "正在校验 SHA256…", f))
            }
            if (actual.equals(expected, ignoreCase = true)) {
                st = st.copy(verified = true); saveState(st); return st
            }
            // 校验失败：删除文件，重新下载一次
            paths.downloadFile.delete()
            if (round == 0) {
                onProgress(InstallProgress(InstallStage.DOWNLOAD, "校验失败，正在重新下载…"))
                st = downloadWithRetry(st, onProgress)
            }
        }
        saveState(st.copy(verified = false))
        throw InstallException(FailureKind.CHECKSUM, "文件校验失败（SHA256 不匹配），可能是网络或镜像问题。请点击“清除并重新下载”。")
    }

    private suspend fun sha256(file: File, onFraction: (Float) -> Unit): String {
        val md = MessageDigest.getInstance("SHA-256")
        val total = file.length().coerceAtLeast(1)
        var read = 0L
        var lastReport = 0L
        FileInputStream(file).use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                read += n
                if (read - lastReport > 4 * 1024 * 1024) { lastReport = read; onFraction(read.toFloat() / total) }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun configureAndFinish(onProgress: (InstallProgress) -> Unit) {
        onProgress(InstallProgress(InstallStage.CONFIGURE, "正在配置 Debian 环境（DNS、apt、首次启动脚本）…"))
        try {
            postConfigure()
        } catch (e: Exception) {
            if (isNoSpace(e)) throw noSpace(e)
            throw InstallException(FailureKind.UNKNOWN, "配置失败：${e.message}", cause = e)
        }
        paths.marker.writeText("debian-trixie-arm64\n${System.currentTimeMillis()}\n")
        paths.downloadFile.delete()
        paths.installState.delete()
        onProgress(InstallProgress(InstallStage.DONE, "初始化完成", 1f))
    }

    // ================================================================ 状态持久化

    private fun loadState(): SavedState? = try {
        if (!paths.installState.exists()) null else {
            val j = JSONObject(paths.installState.readText())
            SavedState(
                mirror = j.getString("mirror"),
                build = j.getString("build"),
                url = j.getString("url"),
                sha256 = j.optString("sha256").ifEmpty { null },
                totalBytes = j.optLong("totalBytes", -1),
                verified = j.optBoolean("verified"),
                extracted = j.optBoolean("extracted"),
            )
        }
    } catch (_: Exception) {
        null
    }

    private fun saveState(s: SavedState) {
        val j = JSONObject()
            .put("mirror", s.mirror).put("build", s.build).put("url", s.url)
            .put("sha256", s.sha256 ?: "").put("totalBytes", s.totalBytes)
            .put("verified", s.verified).put("extracted", s.extracted)
        val tmp = File(paths.installState.parentFile, "install-state.json.tmp")
        tmp.writeText(j.toString())
        tmp.renameTo(paths.installState)
    }

    private fun host(url: String) = try { URL(url).host } catch (_: Exception) { url }

    // ---------------------------------------------------------------- 解压

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        @Volatile var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) count += it }
    }

    private suspend fun extract(archive: File, dest: File, progress: StageEmitter) {
        val total = archive.length().toFloat()
        val counting = CountingInputStream(BufferedInputStream(FileInputStream(archive), 256 * 1024))
        val dirModes = ArrayList<Pair<File, Int>>()
        val destPath = dest.absolutePath

        TarArchiveInputStream(XZCompressorInputStream(counting)).use { tar ->
            val buf = ByteArray(64 * 1024)
            var entry: TarArchiveEntry? = tar.nextEntry
            var n = 0
            while (entry != null) {
                coroutineContext.ensureActive()
                val name = entry.name.removePrefix("./").trimEnd('/')
                if (name.isNotEmpty() && name.split('/').none { it == ".." }) {
                    val out = File(dest, name)
                    out.parentFile?.mkdirs()
                    when {
                        entry.isDirectory -> {
                            out.mkdirs()
                            dirModes += out to entry.mode
                        }
                        entry.isSymbolicLink -> {
                            deleteNoFollow(out)
                            try {
                                Os.symlink(entry.linkName, out.absolutePath)
                            } catch (e: Exception) {
                                Log.w(TAG, "symlink failed $name -> ${entry.linkName}: $e")
                            }
                        }
                        entry.isLink -> {
                            // 硬链接：先尝试 link，失败（SELinux 常见）则复制
                            val target = File(dest, entry.linkName.removePrefix("./"))
                            deleteNoFollow(out)
                            try {
                                Os.link(target.absolutePath, out.absolutePath)
                            } catch (_: Exception) {
                                if (target.exists()) {
                                    target.copyTo(out, overwrite = true)
                                    chmod(out, entry.mode or 0b110_000_000)
                                }
                            }
                        }
                        entry.isFile -> {
                            deleteNoFollow(out)
                            FileOutputStream(out).use { fos ->
                                while (true) {
                                    val r = tar.read(buf)
                                    if (r < 0) break
                                    fos.write(buf, 0, r)
                                }
                            }
                            // 保留可执行位；保证属主可读写
                            chmod(out, (entry.mode and 0b111_111_111) or 0b110_000_000)
                        }
                        else -> { /* 设备节点 / FIFO：PRoot 下用宿主 /dev，跳过 */ }
                    }
                }
                if (++n % 200 == 0) {
                    progress.update("正在解压 rootfs… $n 个文件", counting.count / total)
                }
                entry = tar.nextEntry
            }
        }
        // 最后设置目录权限，保证属主可写可进入
        for ((dir, mode) in dirModes) chmod(dir, (mode and 0b111_111_111) or 0b111_000_000)
        Log.i(TAG, "extracted into $destPath")
    }

    private fun deleteNoFollow(f: File) {
        try { Os.remove(f.absolutePath) } catch (_: Exception) { }
    }

    private fun chmod(f: File, mode: Int) {
        try { Os.chmod(f.absolutePath, mode) } catch (_: Exception) { }
    }

    // ---------------------------------------------------------------- 初始化配置

    private fun writeRootfsFile(path: String, content: String, mode: Int = 0b110_100_100) {
        val f = File(paths.rootfs, path)
        f.parentFile?.mkdirs()
        deleteNoFollow(f) // resolv.conf 可能是指向 /run/systemd 的符号链接
        f.writeText(content)
        chmod(f, mode)
    }

    private fun postConfigure() {
        writeRootfsFile("etc/resolv.conf", "nameserver 8.8.8.8\nnameserver 8.8.4.4\n")
        writeRootfsFile(
            "etc/hosts",
            "127.0.0.1   localhost\n::1         localhost ip6-localhost ip6-loopback\n"
        )
        writeRootfsFile("etc/hostname", "meowcode\n")

        // PRoot 里 apt 无法切换到 _apt 用户
        writeRootfsFile(
            "etc/apt/apt.conf.d/99-linux-sandbox",
            "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\nDpkg::Use-Pty \"0\";\n"
        )

        // 确保 trixie 软件源存在
        val sources = File(paths.rootfs, "etc/apt/sources.list.d/debian.sources")
        val legacy = File(paths.rootfs, "etc/apt/sources.list")
        if (!sources.exists() && (!legacy.exists() || legacy.readText().isBlank())) {
            writeRootfsFile(
                "etc/apt/sources.list.d/debian.sources",
                """
                Types: deb
                URIs: http://deb.debian.org/debian
                Suites: trixie trixie-updates
                Components: main contrib non-free non-free-firmware
                Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg

                Types: deb
                URIs: http://deb.debian.org/debian-security
                Suites: trixie-security
                Components: main contrib non-free non-free-firmware
                Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg
                """.trimIndent() + "\n"
            )
        }

        // profile、首次配置脚本（Node.js/npm + @aliyun-meoo/cli + meoo login）、xdg-open
        GuestScripts.install(context, paths.rootfs)

        // 一键安装常用工具
        writeRootfsFile(
            "usr/local/bin/install-common",
            """
            #!/bin/bash
            set -e
            export DEBIAN_FRONTEND=noninteractive
            apt-get update
            apt-get install -y sudo nano vim less wget curl git openssh-client \
              python3 python3-pip python3-venv nodejs npm \
              build-essential gcc g++ make cmake pkg-config \
              procps psmisc iputils-ping iproute2 net-tools dnsutils \
              zip unzip xz-utils file tree htop \
              default-jdk-headless php-cli perl ruby
            echo "常用工具安装完成。"
            """.trimIndent() + "\n",
            0b111_101_101
        )

        // 把 Android 的附加组 ID 写入 /etc/group，避免 "cannot find name for group ID"
        try {
            val groupsLine = File("/proc/self/status").readLines().firstOrNull { it.startsWith("Groups:") }
            val gids = groupsLine?.substringAfter(":")?.trim()?.split(Regex("\\s+"))
                ?.mapNotNull { it.toIntOrNull() } ?: emptyList()
            val groupFile = File(paths.rootfs, "etc/group")
            if (groupFile.exists()) {
                val existing = groupFile.readLines().mapNotNull { it.split(":").getOrNull(2)?.toIntOrNull() }.toSet()
                val add = gids.filter { it !in existing }.joinToString("") { "aid_$it:x:$it:root\n" }
                if (add.isNotEmpty()) groupFile.appendText(add)
            }
        } catch (_: Exception) { }

        File(paths.rootfs, "workspace").mkdirs()
        File(paths.rootfs, "sdcard").mkdirs()
        File(paths.rootfs, "run/shm").mkdirs()
        File(paths.rootfs, "tmp").mkdirs()
        chmod(File(paths.rootfs, "tmp"), 0b111_111_111 or 0b1_000_000_000) // 1777
    }

    companion object {
        private const val TAG = "RootfsInstaller"
        private const val MAX_ATTEMPTS = 4
        /** 未知大小时按 150 MB 估算压缩包 */
        private const val ESTIMATED_ARCHIVE = 150L * 1024 * 1024
        /** tar.xz 解压后大约是压缩包的 4.5 倍 */
        private const val EXTRACT_RATIO = 4.5
        /** 保底余量 */
        private const val RESERVE_BYTES = 200L * 1024 * 1024
        /** 之后 apt install 常用包的建议余量 */
        private const val APT_HEADROOM_BYTES = 1536L * 1024 * 1024
    }
}
