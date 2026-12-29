package io.github.user4ooksk.stopcard.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.user4ooksk.stopcard.BuildConfig
import io.github.user4ooksk.stopcard.R
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.data.SettingsRepository.LoadState
import io.github.user4ooksk.stopcard.model.ThemeMode
import io.github.user4ooksk.stopcard.ui.MainViewModel
import io.github.user4ooksk.stopcard.ui.components.GroupCard
import io.github.user4ooksk.stopcard.ui.components.GroupDivider
import io.github.user4ooksk.stopcard.ui.components.SectionHeader
import io.github.user4ooksk.stopcard.ui.graphViewModel
import io.github.user4ooksk.stopcard.ui.Protection
import io.github.user4ooksk.stopcard.ui.moduleProblem
import io.github.user4ooksk.stopcard.ui.synchronizationMessage

enum class SettingsPage(val title: String) { MAIN("设置"), DIAGNOSTICS("诊断"), RECOVERY("故障恢复") }

@Composable
fun SettingsScreen(main: MainViewModel, contentPadding: PaddingValues, page: SettingsPage, onPageChange: (SettingsPage) -> Unit) {
    val viewModel = graphViewModel { SettingsViewModel(it) }
    val maintenance by viewModel.maintenance.collectAsStateWithLifecycle()
    val onBack = { onPageChange(SettingsPage.MAIN) }
    BackHandler(page != SettingsPage.MAIN, onBack)
    key(page) {
        when (page) {
            SettingsPage.MAIN -> SettingsList(main, viewModel, contentPadding, onPageChange)
            SettingsPage.DIAGNOSTICS -> DiagnosticsScreen(viewModel, contentPadding, onBack)
            SettingsPage.RECOVERY -> RecoveryScreen(viewModel, main, contentPadding, onBack)
        }
    }
    maintenance?.let { message ->
        val close = { viewModel.maintenance.value = null }
        AlertDialog(
            onDismissRequest = close,
            title = { Text("操作结果") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = close) { Text("关闭") } },
        )
    }
}

@Composable
private fun SettingsList(
    main: MainViewModel,
    viewModel: SettingsViewModel,
    contentPadding: PaddingValues,
    navigate: (SettingsPage) -> Unit,
) {
    val loadState by main.settings.collectAsStateWithLifecycle()
    val retrying by main.settingsRetry.collectAsStateWithLifecycle()
    val retryError by main.settingsRetryError.collectAsStateWithLifecycle()
    val module by viewModel.module.collectAsStateWithLifecycle()
    val synchronization by viewModel.synchronization.collectAsStateWithLifecycle()
    val controlBusy by main.controlBusy.collectAsStateWithLifecycle()
    val recovering by viewModel.recoveryAction.collectAsStateWithLifecycle()
    val clearing by main.clearingHistory.collectAsStateWithLifecycle()
    val loaded = loadState
    val current = when (loaded) {
        is LoadState.Loaded -> loaded.settings
        is LoadState.Failed -> loaded.last
        LoadState.Loading -> null
    } ?: return
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val snapshot = (module as? ModuleClient.State.Connected)?.module
    val protectionEnabled = current.protectionEnabled && snapshot?.paused != true

    SettingsLayout(SettingsPage.MAIN, contentPadding) {
        if (loaded is LoadState.Failed) item {
            ActionRow("读取设置失败", retryError ?: loaded.message, if (retrying) "正在重试…" else "重试", !retrying, main::retrySettings)
        }
        item { SectionHeader("保护") }
        item {
            GroupCard {
                SettingSwitch(
                    "卡片规则",
                    if (controlBusy) "正在提交暂停或恢复操作…" else "划掉最后一张卡片后，无其他保护时停止应用。",
                    protectionEnabled,
                    enabled = !controlBusy && recovering == null,
                    onChange = main::setProtectionEnabled,
                )
                GroupDivider()
                SettingSwitch("观察模式", stringResource(R.string.observe_mode_explanation), current.observeOnly) { on ->
                    viewModel.update { it.copy(observeOnly = on) }
                }
                GroupDivider()
                SettingSwitch("自动停止无卡闲置后台", "无卡应用转为后台闲置且无未读通知时，延迟复核后自动停止；不打断前台服务、快捷开关与同步。", current.stopIdleBackground) { on ->
                    viewModel.update { it.copy(stopIdleBackground = on) }
                }
                GroupDivider()
                SettingSwitch("减少有卡应用回收", "优先保留最近使用的有卡应用，内存紧张时自动减弱。", current.extraKeepAlive) { on ->
                    viewModel.update { it.copy(extraKeepAlive = on) }
                }
            }
        }
        item {
            GroupCard {
                ModuleSummary(module, synchronization, loadState)
                synchronizationMessage(synchronization)?.let { message ->
                    GroupDivider()
                    if (synchronization.error != null || synchronization.reloadRequired) {
                        ActionRow("配置同步", message, "故障恢复") { navigate(SettingsPage.RECOVERY) }
                    } else RowMessage("配置同步", message)
                }
            }
        }
        item { SectionHeader("应用") }
        item {
            GroupCard {
                SettingSwitch("显示系统应用", null, current.showSystemApps) { show -> viewModel.update { it.copy(showSystemApps = show) } }
            }
        }
        item { SectionHeader("外观") }
        item {
            GroupCard {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text("主题") },
                    supportingContent = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ThemeMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = current.themeMode == mode,
                                    onClick = { viewModel.update { it.copy(themeMode = mode) } },
                                    label = {
                                        Text(when (mode) {
                                            ThemeMode.SYSTEM -> "跟随系统"
                                            ThemeMode.LIGHT -> "浅色"
                                            ThemeMode.DARK -> "深色"
                                        })
                                    },
                                )
                            }
                        }
                    },
                )
                GroupDivider()
                SettingSwitch("动态颜色", "使用壁纸颜色。", current.dynamicColor) { on -> viewModel.update { it.copy(dynamicColor = on) } }
            }
        }
        item { SectionHeader("维护") }
        item {
            GroupCard {
                ActionRow("清除记录", "保留应用例外。", if (clearing) "正在清除…" else "清除", !clearing) { confirmClear = true }
                GroupDivider()
                ActionRow("清除全部例外", null, "清除", recovering == null) { confirmReset = true }
                GroupDivider()
                ActionRow("诊断", null, "查看") { navigate(SettingsPage.DIAGNOSTICS) }
                GroupDivider()
                ActionRow("故障恢复", null, "查看") { navigate(SettingsPage.RECOVERY) }
            }
        }
        item { SectionHeader("关于") }
        item {
            GroupCard {
                RowMessage("Stop Card", "${BuildConfig.VERSION_NAME} · GPL-3.0 · 基于 Stop")
                GroupDivider()
                RowMessage("源码", "github.com/4oOkSk/stop-card")
            }
        }
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(stringResource(R.string.menu_clear_history)) },
        text = { Text("将清除本地记录和模块日志。") },
        confirmButton = {
            TextButton(enabled = !clearing, onClick = {
                confirmClear = false
                main.clearHistory()
            }) { Text("清除") }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
    )
    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text("清除全部例外？") },
        text = { Text("普通应用将恢复按卡片管理。") },
        confirmButton = {
            TextButton(onClick = {
                confirmReset = false
                viewModel.resetExceptions()
            }) { Text("清除") }
        },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
    )
}

@Composable
internal fun SettingsLayout(
    page: SettingsPage,
    contentPadding: PaddingValues,
    onBack: (() -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp, top + 8.dp, 16.dp, contentPadding.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item(key = "title") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) TextButton(onClick = onBack) { Text("返回") }
                Text(page.title, style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(8.dp))
            }
        }
        content()
    }
}

@Composable
private fun SettingSwitch(title: String, body: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(title) },
        supportingContent = body?.let { { Text(it) } },
        trailingContent = { Switch(checked, onChange, enabled = enabled) },
    )
}

@Composable
internal fun ActionRow(title: String, body: String?, action: String, enabled: Boolean = true, onClick: () -> Unit) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(title) },
        supportingContent = body?.let { { Text(it) } },
        trailingContent = { TextButton(enabled = enabled, onClick = onClick) { Text(action) } },
    )
}

@Composable
internal fun RowMessage(title: String, body: String? = null) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(title) },
        supportingContent = body?.let { { Text(it) } },
    )
}

@Composable
internal fun ModuleSummary(module: ModuleClient.State, sync: ModuleClient.Synchronization, loaded: LoadState) {
    if (loaded !is LoadState.Loaded) {
        RowMessage(if (loaded is LoadState.Failed) "设置读取失败" else "正在读取设置")
        return
    }
    when (val protection = Protection.of(loaded.settings, module, sync)) {
        Protection.RootMissing -> RowMessage("需要 Root", "请授予 Stop Card Root 权限。")
        Protection.Starting -> RowMessage("等待模块", "正在读取模块状态。")
        is Protection.Failed -> RowMessage("模块未就绪", moduleProblem(protection.reason))
        is Protection.EmergencyPaused -> RowMessage("已锁定暂停", "请在“故障恢复”中检查状态并解除锁定。")
        is Protection.NotConfigured -> RowMessage("等待配置", protection.message)
        Protection.Paused -> RowMessage("已暂停")
        is Protection.Degraded -> RowMessage("模块未就绪", protection.message)
        Protection.Pending -> RowMessage("已连接，配置待确认")
        Protection.Observe -> RowMessage("观察中")
        Protection.Active -> RowMessage("已启用")
    }
    val snapshot = (module as? ModuleClient.State.Connected)?.module ?: return
    if (snapshot.lastError != null && snapshot.configLoaded && (snapshot.paused || snapshot.ready)) {
        RowMessage("模块提示", moduleProblem(snapshot.lastError))
    }
}
