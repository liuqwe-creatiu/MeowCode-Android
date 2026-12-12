package com.meowcode.android.sandbox

import java.util.Locale

enum class InstallStage(val label: String) {
    CHECK_STORAGE("检查存储空间"),
    RESOLVE("查找镜像"),
    DOWNLOAD("下载 rootfs"),
    VERIFY("校验文件"),
    EXTRACT("解压 rootfs"),
    CONFIGURE("配置环境"),
    DONE("完成"),
}

data class StorageReport(
    val path: String,
    val availableBytes: Long,
    val requiredBytes: Long,
    val recommendedBytes: Long,
) {
    val enough get() = availableBytes >= requiredBytes
    val comfortable get() = availableBytes >= recommendedBytes
}

data class InstallProgress(
    val stage: InstallStage,
    val message: String,
    val fraction: Float? = null,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = -1,
    val bytesPerSecond: Long = 0,
    val etaSeconds: Long = -1,
    val mirror: String? = null,
    val attempt: Int = 1,
    val maxAttempts: Int = 1,
    val storage: StorageReport? = null,
)

enum class FailureKind { INSUFFICIENT_STORAGE, NO_NETWORK, NETWORK, CHECKSUM, EXTRACT, CANCELLED, UNKNOWN }

class InstallException(
    val kind: FailureKind,
    message: String,
    val storage: StorageReport? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 上次未完成安装留下的进度，用于“继续”按钮 */
data class ResumeInfo(val downloadedBytes: Long, val totalBytes: Long, val verified: Boolean, val extracted: Boolean)

fun formatBytes(b: Long): String = when {
    b < 0 -> "未知"
    b < 1024 -> "$b B"
    b < 1024L * 1024 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
    b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1024.0 / 1024.0)
    else -> String.format(Locale.US, "%.2f GB", b / 1024.0 / 1024.0 / 1024.0)
}

fun formatDuration(sec: Long): String = when {
    sec < 0 -> "--"
    sec < 60 -> "${sec} 秒"
    sec < 3600 -> "${sec / 60} 分 ${sec % 60} 秒"
    else -> "${sec / 3600} 小时 ${(sec % 3600) / 60} 分"
}
