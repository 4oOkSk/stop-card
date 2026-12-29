package io.github.user4ooksk.stopcard.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.ui.MainViewModel
import io.github.user4ooksk.stopcard.ui.components.GroupCard
import io.github.user4ooksk.stopcard.ui.components.GroupDivider
import io.github.user4ooksk.stopcard.ui.recoveryLabel
import io.github.user4ooksk.stopcard.ui.synchronizationMessage

enum class RecoveryAction(val title: String, val explanation: String) {
    INSTALL("安装或更新恢复辅助", "恢复辅助在模块连续异常时锁定暂停。安装或更新后请重启手机。"),
    LOCK("锁定暂停", "暂停管控，并阻止下次启动时执行规则。已停止的应用需重新打开。"),
    UNLOCK("解除锁定", "仅在模块心跳正常时解除锁定。解除后保持暂停和观察模式。"),
    RELOAD("重新载入配置", "从模块的系统配置恢复本地规则和设置。"),
}

@Composable
internal fun RecoveryScreen(viewModel: SettingsViewModel, main: MainViewModel, contentPadding: PaddingValues, onBack: () -> Unit) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val module by viewModel.module.collectAsStateWithLifecycle()
    val sync by viewModel.synchronization.collectAsStateWithLifecycle()
    val currentAction by viewModel.recoveryAction.collectAsStateWithLifecycle()
    val controlBusy by main.controlBusy.collectAsStateWithLifecycle()
    var confirm by rememberSaveable { mutableStateOf<RecoveryAction?>(null) }
    val busy = currentAction != null || controlBusy

    SettingsLayout(SettingsPage.RECOVERY, contentPadding, onBack) {
        item {
            GroupCard {
                ModuleSummary(module, sync, settings)
                val snapshot = (module as? ModuleClient.State.Connected)?.module
                if (snapshot != null) RowMessage("恢复辅助", recoveryLabel(snapshot.recovery))
                RowMessage("配置同步", synchronizationMessage(sync) ?: when {
                    sync.generation > 0 -> "已确认代次 ${sync.generation}"
                    else -> "尚无配置代次回执"
                })
                currentAction?.let { RowMessage("正在${it.title}…") }
            }
        }
        item {
            GroupCard {
                ActionRow("恢复辅助", null, "安装或更新", !busy) { confirm = RecoveryAction.INSTALL }
                GroupDivider()
                ActionRow("锁定暂停", null, "锁定", !busy) { confirm = RecoveryAction.LOCK }
                GroupDivider()
                ActionRow("解除锁定", null, "解除", !busy) { confirm = RecoveryAction.UNLOCK }
                GroupDivider()
                ActionRow("系统配置", null, "重新载入", !busy) { confirm = RecoveryAction.RELOAD }
            }
        }
        item { RowMessage("无法正常启动", "在模块管理器中停用 Stop Card，然后重启。") }
    }

    confirm?.let { action ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(action.title) },
            text = { Text(action.explanation) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirm = null
                    viewModel.recovery(action)
                }) { Text(action.title) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
}
