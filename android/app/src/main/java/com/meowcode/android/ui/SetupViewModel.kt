package com.meowcode.android.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.meowcode.android.host.MeowRuntime
import com.meowcode.android.sandbox.FailureKind
import com.meowcode.android.sandbox.InstallException
import com.meowcode.android.sandbox.InstallProgress
import com.meowcode.android.sandbox.InstallStage
import com.meowcode.android.sandbox.ResumeInfo
import com.meowcode.android.sandbox.RootfsInstaller
import com.meowcode.android.sandbox.StorageReport
import com.meowcode.android.sandbox.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface UiState {
    data object Idle : UiState
    data class Installing(val progress: InstallProgress) : UiState
    data class Failed(
        val kind: FailureKind,
        val message: String,
        val storage: StorageReport?,
        val resume: ResumeInfo?,
    ) : UiState
    data object Ready : UiState
}

/** Debian rootfs 首次安装（下载 / 校验 / 解压 / 配置），完成后启动后台运行时 */
class SetupViewModel(app: Application) : AndroidViewModel(app) {
    init { MeowRuntime.init(app) }
    private val paths = MeowRuntime.paths()
    private val installer = RootfsInstaller(app, paths)

    private val _state = MutableStateFlow<UiState>(UiState.Idle)
    val state: StateFlow<UiState> = _state
    private var installJob: Job? = null

    fun begin() {
        val s = _state.value
        if (s is UiState.Installing || s is UiState.Ready || s is UiState.Failed) return
        if (paths.isInitialized()) ready() else install()
    }

    fun install() {
        if (installJob?.isActive == true) return
        installJob = viewModelScope.launch {
            _state.value = UiState.Installing(InstallProgress(InstallStage.CHECK_STORAGE, "准备中…"))
            try {
                installer.install { p -> _state.value = UiState.Installing(p) }
                ready()
            } catch (e: CancellationException) {
                _state.value = UiState.Failed(FailureKind.CANCELLED, "已暂停。下载进度已保存，点击“继续”从断点恢复。", null, installer.resumeInfo())
            } catch (e: InstallException) {
                _state.value = UiState.Failed(e.kind, e.message ?: "", e.storage, installer.resumeInfo())
            } catch (e: Exception) {
                _state.value = UiState.Failed(FailureKind.UNKNOWN, e.message ?: e.toString(), null, installer.resumeInfo())
            }
        }
    }

    fun pause() { installJob?.cancel() }

    fun recheckStorage() {
        val r = installer.checkStorage()
        if (r.enough) install()
        else _state.value = UiState.Failed(
            FailureKind.INSUFFICIENT_STORAGE,
            "仍然空间不足：可用 ${formatBytes(r.availableBytes)}，至少需要 ${formatBytes(r.requiredBytes)}。",
            r, installer.resumeInfo(),
        )
    }

    fun cleanAndRestart() {
        viewModelScope.launch {
            installJob?.cancel(); installJob?.join()
            installer.clean()
            install()
        }
    }

    /** 重新安装 Debian 环境（保留 /storage/emulated/0/MeowCode 里的文件） */
    fun reinstall() {
        MeowRuntime.stopAll()
        installer.clean()
        try { paths.appMarker.delete() } catch (_: Exception) { }
        _state.value = UiState.Idle
        install()
    }

    private fun ready() {
        _state.value = UiState.Ready
        MeowRuntime.start()
    }
}
