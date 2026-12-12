package com.meowcode.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.TextButton
import com.meowcode.android.sandbox.FailureKind
import com.meowcode.android.sandbox.InstallProgress
import com.meowcode.android.sandbox.InstallStage
import com.meowcode.android.sandbox.StorageReport
import com.meowcode.android.sandbox.formatBytes
import com.meowcode.android.sandbox.formatDuration

private val Bg = Color(0xFF101010)
private val Fg = Color(0xFFE6E6E6)
private val Accent = Color(0xFF4FC3F7)

@Composable
fun PermissionScreen(onGrant: () -> Unit, onSkip: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(Bg).padding(28.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("访问手机文件", color = Fg, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text(
            "MeowCode 需要“所有文件访问权限”，才能读写手机里的照片、下载、文档等文件夹，\n" +
                "并把工作区和输出保存在 /storage/emulated/0/MeowCode，方便在文件管理器里查看。\n" +
                "Debian 环境和软件包保存在 App 私有目录。\n\n" +
                "不授权也能用，但只能访问 App 自己的目录。",
            color = Fg.copy(alpha = 0.8f), fontSize = 14.sp, lineHeight = 21.sp,
        )
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onGrant) { Text("去授权") }
            OutlinedButton(onClick = onSkip) { Text("跳过") }
        }
    }
}

private val Ok = Color(0xFF66BB6A)
private val Warn = Color(0xFFFFB74D)
private val Bad = Color(0xFFEF5350)
private val Card = Color(0xFF1C1C1C)

/** 安装中 / 失败 两种状态共用的页面 */
@Composable
fun InstallScreen(
    state: UiState,
    onResume: () -> Unit,
    onPause: () -> Unit,
    onCleanRestart: () -> Unit,
    onRecheckStorage: () -> Unit,
    onOpenStorageSettings: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().background(Bg).verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("MeowCode：正在准备 Debian 13 (Trixie) 环境", color = Fg, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text("首次启动需下载约 100 MB 的根文件系统，之后打开会直接进入 MeowCode。", color = Fg.copy(alpha = 0.7f), fontSize = 13.sp)
        Spacer(Modifier.height(20.dp))

        val current = (state as? UiState.Installing)?.progress
        StageList(current?.stage, failed = state is UiState.Failed)
        Spacer(Modifier.height(20.dp))

        when (state) {
            is UiState.Installing -> {
                ProgressCard(state.progress)
                Spacer(Modifier.height(16.dp))
                if (state.progress.stage == InstallStage.DOWNLOAD || state.progress.stage == InstallStage.RESOLVE) {
                    OutlinedButton(onClick = onPause) { Text("暂停（保留进度）") }
                }
            }
            is UiState.Failed -> FailureCard(state, onResume, onCleanRestart, onRecheckStorage, onOpenStorageSettings)
            else -> CircularProgressIndicator(color = Accent)
        }
    }
}

@Composable
private fun StageList(current: InstallStage?, failed: Boolean) {
    val steps = InstallStage.entries.filter { it != InstallStage.DONE }
    Column(Modifier.fillMaxWidth().background(Card, RoundedCornerShape(12.dp)).padding(14.dp)) {
        steps.forEach { st ->
            val idx = current?.ordinal ?: -1
            val (mark, color) = when {
                current == null && !failed -> "○" to Fg.copy(alpha = 0.4f)
                current == null -> "·" to Fg.copy(alpha = 0.5f)
                st.ordinal < idx -> "✓" to Ok
                st.ordinal == idx -> "▶" to Accent
                else -> "○" to Fg.copy(alpha = 0.4f)
            }
            Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(mark, color = color, fontSize = 14.sp, modifier = Modifier.width(24.dp))
                Text(st.label, color = if (st.ordinal == idx) Fg else Fg.copy(alpha = 0.75f), fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun ProgressCard(p: InstallProgress) {
    Column(Modifier.fillMaxWidth().background(Card, RoundedCornerShape(12.dp)).padding(16.dp)) {
        Text(p.message, color = Fg, fontSize = 14.sp)
        Spacer(Modifier.height(12.dp))
        if (p.fraction != null) {
            LinearProgressIndicator(
                progress = { p.fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(), color = Accent,
            )
            Spacer(Modifier.height(6.dp))
            Text("${(p.fraction * 100).toInt()}%", color = Fg.copy(alpha = 0.7f), fontSize = 12.sp)
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
        }
        if (p.stage == InstallStage.DOWNLOAD && p.downloadedBytes > 0) {
            Spacer(Modifier.height(10.dp))
            Text(
                "${formatBytes(p.downloadedBytes)} / ${formatBytes(p.totalBytes)}" +
                    (if (p.bytesPerSecond > 0) "  ·  ${formatBytes(p.bytesPerSecond)}/s" else "") +
                    (if (p.etaSeconds >= 0) "  ·  剩余 ${formatDuration(p.etaSeconds)}" else ""),
                color = Fg, fontSize = 13.sp,
            )
        }
        if (p.mirror != null || p.attempt > 1) {
            Spacer(Modifier.height(4.dp))
            Text(
                listOfNotNull(
                    p.mirror?.let { "镜像：$it" },
                    if (p.attempt > 1) "第 ${p.attempt}/${p.maxAttempts} 次尝试" else null,
                ).joinToString("  ·  "),
                color = Fg.copy(alpha = 0.6f), fontSize = 12.sp,
            )
        }
        p.storage?.let { Spacer(Modifier.height(10.dp)); StorageBar(it) }
    }
}

@Composable
private fun StorageBar(r: StorageReport) {
    val color = when { !r.enough -> Bad; !r.comfortable -> Warn; else -> Ok }
    Text(
        "存储：可用 ${formatBytes(r.availableBytes)}，需要 ${formatBytes(r.requiredBytes)}（建议 ${formatBytes(r.recommendedBytes)}）",
        color = color, fontSize = 12.sp,
    )
    if (r.enough && !r.comfortable) {
        Text("空间够初始化，但之后 apt install 大型软件包可能不够用。", color = Warn, fontSize = 12.sp)
    }
}

@Composable
private fun FailureCard(
    f: UiState.Failed,
    onResume: () -> Unit,
    onCleanRestart: () -> Unit,
    onRecheckStorage: () -> Unit,
    onOpenStorageSettings: () -> Unit,
) {
    val title = when (f.kind) {
        FailureKind.INSUFFICIENT_STORAGE -> "存储空间不足"
        FailureKind.NO_NETWORK -> "没有网络连接"
        FailureKind.NETWORK -> "下载失败"
        FailureKind.CHECKSUM -> "文件校验失败"
        FailureKind.EXTRACT -> "解压失败"
        FailureKind.CANCELLED -> "已暂停"
        FailureKind.UNKNOWN -> "初始化失败"
    }
    val titleColor = if (f.kind == FailureKind.CANCELLED) Warn else Bad
    Column(Modifier.fillMaxWidth().background(Card, RoundedCornerShape(12.dp)).padding(16.dp)) {
        Text(title, color = titleColor, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(f.message, color = Fg.copy(alpha = 0.85f), fontSize = 13.sp, lineHeight = 19.sp)
        f.storage?.let { Spacer(Modifier.height(10.dp)); StorageBar(it) }
        f.resume?.let { r ->
            Spacer(Modifier.height(10.dp))
            val text = when {
                r.extracted -> "已解压完成，继续后只需完成配置。"
                r.verified -> "下载与校验已完成（${formatBytes(r.downloadedBytes)}），继续后直接解压。"
                else -> "已下载 ${formatBytes(r.downloadedBytes)} / ${formatBytes(r.totalBytes)}，继续会从断点恢复。"
            }
            Text(text, color = Ok, fontSize = 13.sp)
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (f.kind == FailureKind.INSUFFICIENT_STORAGE) {
                Button(onClick = onRecheckStorage) { Text("重新检测") }
                OutlinedButton(onClick = onOpenStorageSettings) { Text("清理存储") }
            } else {
                Button(onClick = onResume) { Text(if (f.resume != null) "继续" else "重试") }
            }
        }
        if (f.resume != null || f.kind == FailureKind.CHECKSUM || f.kind == FailureKind.EXTRACT) {
            TextButton(onClick = onCleanRestart) { Text("清除并重新下载", color = Fg.copy(alpha = 0.7f)) }
        }
    }
}
