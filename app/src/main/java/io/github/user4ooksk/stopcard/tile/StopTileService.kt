package io.github.user4ooksk.stopcard.tile

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.data.SettingsRepository
import io.github.user4ooksk.stopcard.graph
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
        data class Issue(val message: String) : Operation
    }

    private val operation = MutableStateFlow<Operation>(Operation.Idle)
    private var listening: Job? = null

    override fun onStartListening() {
        listening?.cancel()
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
                is ControlResult.Failed -> Operation.Issue(result.message)
                is ControlResult.PendingConfirmation -> Operation.Issue(result.message)
            }
        }
    }

    private fun display(
        settings: SettingsRepository.LoadState,
        state: ModuleClient.State,
        sync: ModuleClient.Synchronization,
        action: Operation,
    ): Pair<Int, String> {
        val inactive = Tile.STATE_INACTIVE
        val unavailable = Tile.STATE_UNAVAILABLE
        if (action == Operation.Working) return unavailable to "正在切换"
        if (action is Operation.Issue) return inactive to action.message
        return when {
            settings is SettingsRepository.LoadState.Failed -> unavailable to "设置读取失败"
            settings !is SettingsRepository.LoadState.Loaded -> unavailable to "正在读取设置"
            !settings.settings.onboarded -> unavailable to "等待配置"
            state == ModuleClient.State.NoRoot -> unavailable to "需要 Root"
            state is ModuleClient.State.Failed -> unavailable to "模块未就绪"
            state !is ModuleClient.State.Connected -> inactive to "正在连接"
            state.module.emergencyDisabled -> unavailable to "已锁定暂停"
            state.module.paused || !settings.settings.protectionEnabled -> inactive to "已暂停"
            sync.error != null || !state.module.ready -> inactive to "状态异常"
            sync.pending -> inactive to "等待确认"
            state.module.observeOnly -> inactive to "观察模式"
            else -> Tile.STATE_ACTIVE to "卡片规则生效"
        }
    }
}
