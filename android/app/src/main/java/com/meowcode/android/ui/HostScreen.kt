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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.meowcode.android.host.HostState

private val Bg = Color(0xFFF4EFEA)
private val Fg = Color(0xFF221A14)
private val Sub = Color(0x99221A14)
private val Card = Color(0xFFFFFFFF)
private val Accent = Color(0xFFFF7A45)

/** Debian 准备好之后、MeowCode 界面出现之前：首次配置进度 / 启动中 / 失败重试 */
@Composable
fun HostScreen(state: HostState, onRetry: () -> Unit, onReinstall: () -> Unit) {
    Row(
        Modifier.fillMaxSize().background(Bg).padding(horizontal = 32.dp, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text("MeowCode", color = Fg, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            val (title, detail) = when (state) {
                is HostState.Idle -> "正在启动…" to ""
                is HostState.Preparing -> state.message to "首次打开或更新后会解压程序文件，需要几十秒。"
                is HostState.Provisioning -> state.status to "首次配置会安装 Node.js、npm、nano、wget、git 等工具，视网速需要几分钟，只需一次。"
                is HostState.Starting -> state.status to ""
                is HostState.Ready -> "即将进入…" to ""
                is HostState.Failed -> "启动失败" to state.message
            }
            Text(title, color = Fg, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            if (detail.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(detail, color = Sub, fontSize = 13.sp, lineHeight = 19.sp)
            }
            Spacer(Modifier.height(18.dp))
            when (state) {
                is HostState.Failed -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onRetry) { Text("重试") }
                    OutlinedButton(onClick = onReinstall) { Text("重新安装环境") }
                }
                is HostState.Preparing -> {
                    val f = state.fraction
                    if (f != null) LinearProgressIndicator(progress = { f }, color = Accent, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(color = Accent, modifier = Modifier.fillMaxWidth())
                }
                else -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("请稍候", color = Sub, fontSize = 13.sp)
                }
            }
        }
        val log = when (state) {
            is HostState.Provisioning -> state.log
            is HostState.Failed -> state.log
            else -> ""
        }
        if (log.isNotBlank()) {
            Column(
                Modifier.weight(1.2f).background(Card, RoundedCornerShape(14.dp)).padding(14.dp)
                    .verticalScroll(rememberScrollState(Int.MAX_VALUE)),
            ) {
                Text(log, color = Fg.copy(alpha = 0.8f), fontSize = 11.sp, lineHeight = 15.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}
