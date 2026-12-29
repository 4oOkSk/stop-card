package io.github.user4ooksk.stopcard.tile

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.data.SettingsRepository
import io.github.user4ooksk.stopcard.graph
import io.github.user4ooksk.stopcard.ui.Protection
import io.github.user4ooksk.stopcard.model.ControlResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class StopTileService : TileService() {
    private sealed interface Operation {
        data object Idle : Operation
        data object Working : Operation
        data class Issue(val message: String, val at: Long) : Operation
    }

    private val operation = MutableStateFlow<Operation>(Operation.Idle)
    private var listening: Job? = null

    override fun onStartListening() {
        listening?.cancel()
        if (operation.value is Operation.Issue) operation.value = Operation.Idle
        graph.module.setTileListening(true)
        listening = graph.scope.launch(Dispatchers.Main) {
            combine(graph.settings.loadState, graph.module.state, graph.module.synchronization, operation, ::display)
                .collect { (state, subtitle) ->
                    val tile = qsTile ?: return@collect
                    tile.state = state
                    tile.label = "Stop Card"
                    tile.subtitle = subtitle
                    tile.updateTile()
                }
        }
    }

    override fun onStopListening() {
        graph.module.setTileListening(false)
        listening?.cancel()
        listening = null
    }

    override fun onClick() {
        if (operation.value == Operation.Working) return
        operation.value = Operation.Working
        graph.scope.launch(Dispatchers.Main) {
            operation.value = when (val result = graph.toggleProtection()) {
                is ControlResult.Applied -> Operation.Idle
                is ControlResult.Failed -> Operation.Issue(result.message, currentHeartbeat())
                is ControlResult.PendingConfirmation -> Operation.Issue(result.message, currentHeartbeat())
            }
        }
    }

    private fun currentHeartbeat() = (graph.module.state.value as? ModuleClient.State.Connected)?.module?.heartbeatElapsed ?: -1

    private fun display(
        settings: SettingsRepository.LoadState,
        state: ModuleClient.State,
        sync: ModuleClient.Synchronization,
        action: Operation,
    ): Pair<Int, String> {
        val inactive = Tile.STATE_INACTIVE
        val unavailable = Tile.STATE_UNAVAILABLE
        if (action == Operation.Working) return unavailable to "正在切换"
        if (settings is SettingsRepository.LoadState.Failed) return unavailable to "设置读取失败"
        if (settings !is SettingsRepository.LoadState.Loaded) return unavailable to "正在读取设置"
        if (!settings.settings.onboarded) return unavailable to "等待配置"
        val protection = Protection.of(settings.settings, state, sync)
        if (action is Operation.Issue) {
            if (state is ModuleClient.State.Connected && state.module.heartbeatElapsed != action.at &&
                (protection.isActive || protection == Protection.Paused)) {
                operation.compareAndSet(action, Operation.Idle)
            } else if (protection !is Protection.EmergencyPaused) return inactive to action.message
        }
        return when (protection) {
            Protection.RootMissing -> unavailable to "需要 Root"
            is Protection.Failed -> unavailable to "模块未就绪"
            Protection.Starting -> inactive to "正在连接"
            is Protection.EmergencyPaused -> unavailable to "已锁定暂停"
            Protection.Paused -> inactive to "已暂停"
            is Protection.Degraded -> inactive to "状态异常"
            is Protection.NotConfigured -> inactive to "等待配置"
            Protection.Pending -> inactive to "等待确认"
            Protection.Observe -> inactive to "观察模式"
            Protection.Active -> Tile.STATE_ACTIVE to "卡片规则生效"
        }
    }
}
