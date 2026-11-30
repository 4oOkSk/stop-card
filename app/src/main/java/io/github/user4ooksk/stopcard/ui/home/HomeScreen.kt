package io.github.user4ooksk.stopcard.ui.home

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Card
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.user4ooksk.stopcard.AppGraph.BackgroundOperation
import io.github.user4ooksk.stopcard.R
import io.github.user4ooksk.stopcard.ui.MainViewModel
import io.github.user4ooksk.stopcard.ui.components.AppIcon
import io.github.user4ooksk.stopcard.ui.components.GroupCard
import io.github.user4ooksk.stopcard.ui.components.GroupDivider
import io.github.user4ooksk.stopcard.ui.components.SectionHeader
import io.github.user4ooksk.stopcard.ui.components.StatusCard
import io.github.user4ooksk.stopcard.ui.countdownLabel
import io.github.user4ooksk.stopcard.ui.eventSummary
import io.github.user4ooksk.stopcard.ui.graphViewModel
import io.github.user4ooksk.stopcard.ui.relativeTime
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    main: MainViewModel,
    contentPadding: PaddingValues,
    onOpenActivity: () -> Unit,
    onOpenRecovery: () -> Unit = {},
) {
    val viewModel = graphViewModel { HomeViewModel(it) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val protection by main.protection.collectAsStateWithLifecycle()
    val controlBusy by main.controlBusy.collectAsStateWithLifecycle()
    val stopping by viewModel.stopping.collectAsStateWithLifecycle()
    val stopResult by viewModel.stopResult.collectAsStateWithLifecycle()
    val backgroundErrors by main.backgroundErrors.collectAsStateWithLifecycle()

    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = statusBar + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "title") {
            Text(
                stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 4.dp),
            )
        }
        item(key = "status") {
            StatusCard(
                protection = protection,
                blockedCount = state.blockedCount,
                onPause = { main.setProtectionEnabled(false) },
                onResume = { main.setProtectionEnabled(true) },
                onRetry = main::refresh,
                onOpenRecovery = onOpenRecovery,
                controlBusy = controlBusy,
            )
            if (controlBusy) Text("正在提交暂停或恢复操作…", Modifier.padding(8.dp))
        }
        if (state.limitedCapabilities) item(key = "capability") {
            Text(
                "部分功能不可用。请在设置中查看诊断。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        item(key = "stats") {
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatTile(state.cards, "卡片", Modifier.weight(1f).fillMaxHeight())
                StatTile(state.operations, "临时运行", Modifier.weight(1f).fillMaxHeight())
                StatTile(state.stopped, "已停止", Modifier.weight(1f).fillMaxHeight())
            }
        }
        if (state.partialData) item(key = "partial-data") {
            Text(
                stringResource(R.string.home_partial_state),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        if (protection.isActive || state.running.isNotEmpty()) {
            item(key = "running-header") {
                SectionHeader(
                    stringResource(R.string.home_running),
                    action = if (protection.isEnforcing && state.running.any { it.canStop }) stringResource(R.string.action_stop_all) else null,
                    actionEnabled = !stopping && !controlBusy,
                    onAction = viewModel::stopAll,
                )
                if (stopping) Text("正在等待停止回执…", Modifier.padding(horizontal = 8.dp))
            }
            item(key = "running") {
                GroupCard(Modifier.animateContentSize()) {
                    if (state.running.isEmpty()) {
                        EmptyRow(stringResource(if (state.partialData) R.string.home_running_unknown else R.string.home_running_empty))
                    } else {
                        state.running.forEachIndexed { index, running ->
                            if (index > 0) GroupDivider()
                            key(running.packageName) {
                                RunningRow(
                                    running = running,
                                    canStop = protection.isEnforcing && !stopping && !controlBusy,
                                    onStop = { viewModel.stopNow(running.packageName) },
                                )
                            }
                        }
                    }
                }
            }
        }
        item(key = "recent-header") {
            SectionHeader(
                stringResource(R.string.home_recent),
                action = if (state.recent.isNotEmpty()) stringResource(R.string.action_see_all) else null,
                onAction = onOpenActivity,
            )
            if (BackgroundOperation.HISTORY in backgroundErrors) {
                Text("最近记录可能不完整，正在等待同步。", Modifier.padding(horizontal = 8.dp))
            }
        }
        item(key = "recent") {
            GroupCard(Modifier.animateContentSize()) {
                if (state.recent.isEmpty()) {
                    EmptyRow(stringResource(R.string.home_recent_empty), Icons.Rounded.Bedtime)
                } else {
                    val now by produceState(System.currentTimeMillis()) {
                        while (true) {
                            delay(30_000)
                            value = System.currentTimeMillis()
                        }
                    }
                    state.recent.forEachIndexed { index, recent ->
                        if (index > 0) GroupDivider()
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                            leadingContent = { AppIcon(recent.event.packageName, size = 40.dp) },
                            headlineContent = { Text(recent.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(eventSummary(recent.event), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            trailingContent = {
                                Text(
                                    relativeTime(recent.event.time, now),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
    stopResult?.let { message ->
        val close = { viewModel.stopResult.value = null }
        AlertDialog(
            onDismissRequest = close,
            title = { Text("停止结果") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = close) { Text("关闭") } },
        )
    }
}

@Composable
private fun StatTile(value: Int, label: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            AnimatedContent(
                targetState = value,
                transitionSpec = {
                    (slideInVertically { it / 2 } + fadeIn()) togetherWith (slideOutVertically { -it / 2 } + fadeOut())
                },
                label = "stat",
            ) { number ->
                Text(number.toString(), style = MaterialTheme.typography.headlineMedium)
            }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
    }
}

@Composable
private fun RunningRow(running: HomeViewModel.Running, canStop: Boolean, onStop: () -> Unit) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
        leadingContent = { AppIcon(running.packageName, size = 40.dp) },
        headlineContent = {
            Text(running.app?.label ?: running.packageName, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = {
            val status = when {
                running.inUse -> stringResource(R.string.running_in_use)
                running.stopsAt != null -> key(running.stopsAt) { countdownStatus(running.stopsAt) }
                running.cards > 0 -> "有 ${running.cards} 张卡"
                running.state == "operation" -> "临时运行"
                running.state == "opening" -> "正在打开"
                running.state == "uncertain" -> "状态待确认"
                else -> stringResource(R.string.running_background)
            }
            Text(status, color = if (running.inUse) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
        },
        trailingContent = {
            IconButton(onClick = onStop, enabled = canStop && running.canStop) {
                Icon(Icons.Rounded.Block, contentDescription = stringResource(R.string.action_stop_now))
            }
        },
    )
}

@Composable
private fun countdownStatus(deadline: Long): String {
    val remaining by produceState(deadline - SystemClock.elapsedRealtime(), deadline) {
        while (true) {
            val millis = deadline - SystemClock.elapsedRealtime()
            value = millis
            if (millis <= 0) break
            delay((millis - 1) % 1_000 + 1)
        }
    }
    return if (remaining > 0) stringResource(R.string.running_stops_in, countdownLabel(remaining))
    else stringResource(R.string.running_stopping)
}

@Composable
private fun EmptyRow(text: String, icon: ImageVector = Icons.Rounded.CheckCircle) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(16.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
