package io.github.user4ooksk.stopcard.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.user4ooksk.stopcard.AppGraph
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.bridge.RecoveryInstaller
import io.github.user4ooksk.stopcard.model.AppSettings
import io.github.user4ooksk.stopcard.model.ControlResult
import io.github.user4ooksk.stopcard.ui.feedback
import io.github.user4ooksk.stopcard.ui.moduleProblem
import io.github.user4ooksk.stopcard.ui.synchronizationMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class SettingsViewModel(private val graph: AppGraph) : ViewModel() {
    val module = graph.module.state
    val synchronization = graph.module.synchronization
    val backgroundErrors = graph.backgroundErrors
    val maintenance = MutableStateFlow<String?>(null)
    val recoveryAction = MutableStateFlow<RecoveryAction?>(null)
    val diagnostics = MutableStateFlow<String?>(null)
    val readingDiagnostics = MutableStateFlow(false)

    fun update(transform: (AppSettings) -> AppSettings) {
        changeSettings("保存设置失败") { graph.settings.update(transform) }
    }

    fun setObserveOnly(observeOnly: Boolean) {
        update { it.copy(observeOnly = observeOnly) }
    }

    fun diagnostics() {
        if (readingDiagnostics.value) return
        readingDiagnostics.value = true
        viewModelScope.launch {
            try {
                diagnostics.value = graph.module.diagnostics()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                maintenance.value = failure("读取完整诊断失败", e)
            } finally {
                readingDiagnostics.value = false
            }
        }
    }

    fun recovery(action: RecoveryAction) {
        if (recoveryAction.value != null) return
        recoveryAction.value = action
        viewModelScope.launch {
            try {
                maintenance.value = performRecovery(action)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                maintenance.value = failure("${action.title}失败", e)
            } finally {
                recoveryAction.value = null
            }
        }
    }

    private suspend fun performRecovery(action: RecoveryAction): String {
        graph.module.refresh(forceRoot = true)
        if (graph.apps.userId != 0) return "${action.title}失败：请在主用户空间打开 Stop Card。"
        if (!graph.module.rootAvailable.value) {
            val reason = (module.value as? ModuleClient.State.Failed)?.let { moduleProblem(it.reason) }
            return "${action.title}失败：${reason ?: "请授予 Stop Card Root 权限。"}"
        }
        val installer = RecoveryInstaller(graph.context)
        return when (action) {
            RecoveryAction.INSTALL -> if (installer.install()) {
                "恢复辅助已安装，请重启手机。"
            } else {
                "无法安装或校验恢复辅助。请检查 Root 授权与模块管理器。"
            }
            RecoveryAction.LOCK -> if (installer.disable()) {
                graph.module.refresh()
                val locked = (module.value as? ModuleClient.State.Connected)?.module?.emergencyDisabled == true
                if (locked) "模块已确认锁定暂停。" else "锁定暂停标记已写入，等待模块确认。"
            } else {
                "锁定暂停失败：无法写入紧急停用标记。请检查 Root 授权和诊断。"
            }
            RecoveryAction.UNLOCK -> unlock(installer)
            RecoveryAction.RELOAD -> {
                graph.sync.reload()
                synchronizationMessage(synchronization.value)?.let { "系统配置已读入。\n$it" } ?: "已重新载入系统配置。"
            }
        }
    }

    private suspend fun unlock(installer: RecoveryInstaller): String {
        val current = module.value
        if (current !is ModuleClient.State.Connected) {
            val reason = (current as? ModuleClient.State.Failed)?.let { moduleProblem(it.reason) }
            return "解除锁定失败：${reason ?: "等待模块心跳。"}"
        }
        if (!current.module.emergencyDisabled) return "模块当前未报告锁定暂停。"
        val pause = graph.setProtectionEnabled(false)
        if (pause !is ControlResult.Applied) return "解除锁定前需要暂停卡片规则。\n${pause.feedback()}"
        graph.settings.update { it.copy(observeOnly = true) }
        val unlocked = installer.rearm()
        graph.module.refresh()
        return if (unlocked) {
            "模块已解除锁定。卡片规则保持暂停，已选择观察模式。"
        } else {
            "模块未确认解除锁定。请确认心跳正常后重试。"
        }
    }

    fun resetExceptions() {
        changeSettings("清除例外失败") {
            graph.rules.clearExceptions()
            maintenance.value = "已清除本地例外，等待模块确认配置。"
        }
    }

    private fun changeSettings(action: String, change: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                change()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                maintenance.value = failure(action, e)
            }
        }
    }

    private fun failure(action: String, error: Exception): String = error.message?.let { "$action：$it" } ?: action
}
