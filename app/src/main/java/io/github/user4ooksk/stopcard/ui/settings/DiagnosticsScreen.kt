package io.github.user4ooksk.stopcard.ui.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.user4ooksk.stopcard.AppGraph.BackgroundOperation
import io.github.user4ooksk.stopcard.BuildConfig
import io.github.user4ooksk.stopcard.R
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.ui.capabilityLabel
import io.github.user4ooksk.stopcard.ui.capabilityStatus
import io.github.user4ooksk.stopcard.ui.components.GroupCard
import io.github.user4ooksk.stopcard.ui.components.GroupDivider
import io.github.user4ooksk.stopcard.ui.components.SectionHeader
import io.github.user4ooksk.stopcard.ui.moduleProblem
import io.github.user4ooksk.stopcard.ui.recoveryLabel
import io.github.user4ooksk.stopcard.ui.synchronizationMessage
import io.github.user4ooksk.stopcard.ui.taskSourceLabel

@Composable
internal fun DiagnosticsScreen(viewModel: SettingsViewModel, contentPadding: PaddingValues, onBack: () -> Unit) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val module by viewModel.module.collectAsStateWithLifecycle()
    val sync by viewModel.synchronization.collectAsStateWithLifecycle()
    val errors by viewModel.backgroundErrors.collectAsStateWithLifecycle()
    val reading by viewModel.readingDiagnostics.collectAsStateWithLifecycle()
    val diagnostics by viewModel.diagnostics.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val summaryLabel = stringResource(R.string.diagnostics_share_summary)
    val fullLabel = stringResource(R.string.diagnostics_share_full)
    var technical by rememberSaveable { mutableStateOf(false) }
    var confirmShare by rememberSaveable { mutableStateOf(false) }

    fun share(title: String, text: String) {
        if (!shareDiagnostics(context, title, text)) viewModel.maintenance.value = "无法打开系统分享。"
    }

    SettingsLayout(SettingsPage.DIAGNOSTICS, contentPadding, onBack) {
        item {
            GroupCard {
                ModuleSummary(module, sync, settings)
                RowMessage("配置确认", synchronizationMessage(sync) ?: when {
                    sync.generation > 0 -> "模块已确认代次 ${sync.generation}"
                    else -> "尚无配置代次回执"
                })
                GroupDivider()
                ActionRow("脱敏摘要", "包含模块状态、配置同步和能力概况。", "分享") {
                    share(summaryLabel, diagnosticsSummary(module, sync, errors.keys))
                }
                ActionRow("完整诊断", null, if (reading) "正在读取…" else "查看", !reading, viewModel::diagnostics)
                ActionRow("技术信息", null, if (technical) "收起" else "展开") { technical = !technical }
            }
        }
        if (errors.isNotEmpty()) {
            item { SectionHeader("后台更新异常") }
            item {
                GroupCard {
                    errors.forEach { (operation, message) -> RowMessage(backgroundOperationLabel(operation), message) }
                }
            }
        }
        val snapshot = (module as? ModuleClient.State.Connected)?.module
        if (snapshot != null) {
            val keepAlive = snapshot.diagnosticDetails["keep_alive"].orEmpty().trim()
            val wakes = snapshot.diagnosticDetails["wake_relations"].orEmpty().trim()
            if (keepAlive.isNotEmpty() || wakes.isNotEmpty()) {
                item { SectionHeader("运行保护与唤醒来源") }
                item {
                    GroupCard {
                        if (keepAlive.isNotEmpty()) RowMessage("有卡保活保护", keepAlive)
                        if (keepAlive.isNotEmpty() && wakes.isNotEmpty()) GroupDivider()
                        if (wakes.isNotEmpty()) RowMessage("最近后台唤醒", wakes)
                    }
                }
            }
        }
        if (technical) item { GroupCard { ModuleRows(module) } }
    }

    diagnostics?.let { text ->
        if (confirmShare) {
            AlertDialog(
                onDismissRequest = { confirmShare = false },
                title = { Text(fullLabel) },
                text = { Text(stringResource(R.string.diagnostics_share_warning)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmShare = false
                        viewModel.diagnostics.value = null
                        share(fullLabel, text)
                    }) { Text("继续分享") }
                },
                dismissButton = { TextButton(onClick = { confirmShare = false }) { Text("取消") } },
            )
        } else {
            val close = { viewModel.diagnostics.value = null }
            AlertDialog(
                onDismissRequest = close,
                title = { Text("完整诊断") },
                text = {
                    Text(
                        text.ifBlank { "没有诊断信息，请检查 Root 权限。" },
                        Modifier.verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                },
                confirmButton = { TextButton(onClick = close) { Text("关闭") } },
                dismissButton = { TextButton(enabled = text.isNotBlank(), onClick = { confirmShare = true }) { Text(fullLabel) } },
            )
        }
    }
}

/** Only enumerated status fields and translated codes are included in the shared summary. */
internal fun diagnosticsSummary(
    module: ModuleClient.State,
    sync: ModuleClient.Synchronization,
    errors: Set<BackgroundOperation>,
): String = buildString {
    appendLine("Stop Card ${BuildConfig.VERSION_NAME} · 脱敏诊断")
    when (module) {
        ModuleClient.State.NoRoot -> appendLine("Root 未授权或不可用")
        ModuleClient.State.Waiting -> appendLine("等待模块连接")
        is ModuleClient.State.Failed -> appendLine(moduleProblem(module.reason))
        is ModuleClient.State.Connected -> {
            val snapshot = module.module
            appendLine("模块已连接 · Android API ${snapshot.sdk}")
            appendLine("配置${if (snapshot.configLoaded) "已加载" else "未加载"}")
            appendLine("卡片：${capabilityStatus(snapshot.cardControl)} · 通知：${capabilityStatus(snapshot.notificationControl)} · 后台入口：${capabilityStatus(snapshot.wakeControl)}")
            appendLine("任务来源：${taskSourceLabel(snapshot.taskSource)} · 恢复辅助：${recoveryLabel(snapshot.recovery)}")
            if (snapshot.emergencyDisabled) appendLine("已锁定暂停")
            else if (snapshot.paused) appendLine("已暂停")
            else if (snapshot.observeOnly) appendLine("观察模式")
            if (snapshot.lastError != null) appendLine(moduleProblem(snapshot.lastError))
        }
    }
    appendLine(when {
        sync.reloadRequired -> "需要重新载入配置"
        sync.error != null -> "配置同步失败"
        sync.pending -> "等待模块确认配置"
        sync.generation > 0 -> "配置代次已确认"
        else -> "尚无配置代次回执"
    })
    if (errors.isNotEmpty()) append("后台更新异常：${errors.joinToString("、", transform = ::backgroundOperationLabel)}")
}.trimEnd()

private fun backgroundOperationLabel(operation: BackgroundOperation): String = when (operation) {
    BackgroundOperation.APPS -> "应用列表"
    BackgroundOperation.HISTORY -> "同步记录"
    BackgroundOperation.PACKAGE_WATCH -> "监听应用安装状态"
}

private fun shareDiagnostics(context: Context, title: String, text: String): Boolean = runCatching {
    val share = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(share, title))
}.isSuccess

@Composable
private fun ModuleRows(module: ModuleClient.State) {
    if (module is ModuleClient.State.Failed) RowMessage("错误", module.message)
    if (module !is ModuleClient.State.Connected) return
    val snapshot = module.module
    RowMessage("系统模块", "PID ${snapshot.pid} · UID ${snapshot.uid} · SDK ${snapshot.sdk} · 配置代次 ${snapshot.configGeneration}")
    RowMessage("能力", "卡片：${capabilityStatus(snapshot.cardControl)} · 通知：${capabilityStatus(snapshot.notificationControl)} · 后台入口：${capabilityStatus(snapshot.wakeControl)}")
    RowMessage("恢复辅助", recoveryLabel(snapshot.recovery))
    snapshot.diagnosticDetails["emergency_disabled"]?.takeIf { it.isNotBlank() }?.let { RowMessage("锁定标记", it) }
    snapshot.hooks.forEach { (key, status) ->
        val detail = status.substringAfter(':', "").takeIf { it.isNotBlank() }
        RowMessage(capabilityLabel(key), listOfNotNull(capabilityStatus(status), detail).joinToString(" · "))
    }
    if (snapshot.flows.isNotEmpty()) RowMessage("操作链", snapshot.flows.joinToString("\n"))
    if (snapshot.commandResults.isNotEmpty()) {
        RowMessage("命令回执", snapshot.commandResults.entries.toList().takeLast(5).joinToString("\n") { "${it.key}: ${it.value}" })
    }
    RowMessage("任务来源", taskSourceLabel(snapshot.taskSource))
    snapshot.lastError?.let { RowMessage("错误", it) }
}
