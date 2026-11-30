package io.github.user4ooksk.stopcard.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.user4ooksk.stopcard.AppGraph
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.model.InstalledApp
import io.github.user4ooksk.stopcard.model.StopEvent
import io.github.user4ooksk.stopcard.ui.stopFeedback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HomeViewModel(private val graph: AppGraph) : ViewModel() {

    data class Running(
        val app: InstalledApp?,
        val packageName: String,
        val cards: Int,
        val inUse: Boolean,
        /** elapsedRealtime at which the module stops it, or null. */
        val stopsAt: Long?,
        val state: String = "managed",
    ) {
        val canStop: Boolean get() = !inUse && state in setOf("card", "managed", "pending")
    }

    data class Recent(val event: StopEvent, val label: String)

    data class State(
        val blockedCount: Int = 0,
        val running: List<Running> = emptyList(),
        val recent: List<Recent> = emptyList(),
        val cards: Int = 0,
        val operations: Int = 0,
        val stopped: Int = 0,
        val partialData: Boolean = false,
        val limitedCapabilities: Boolean = false,
    )

    val stopping = MutableStateFlow(false)
    val stopResult = MutableStateFlow<String?>(null)

    val state: StateFlow<State> = combine(
        graph.apps.apps,
        graph.rules.rules,
        graph.events.recent(RECENT_COUNT),
        graph.module.state,
    ) { installed, rules, recent, module ->
        val apps = installed.orEmpty()
        val selfPackage = graph.context.packageName
        val snapshot = (module as? ModuleClient.State.Connected)?.module
        val managedApps = snapshot?.apps.orEmpty().filter { app ->
            app.packageName != selfPackage &&
                app.state !in setOf("essential", "exception") &&
                apps[app.packageName]?.isSystem != true
        }
        val running = if (snapshot == null) emptyList() else managedApps
            .filter { it.running }
            .map { app ->
                Running(
                    app = apps[app.packageName],
                    packageName = app.packageName,
                    cards = app.cards,
                    inUse = app.visible,
                    stopsAt = stopDeadline(snapshot.heartbeatElapsed, app.stopInMs),
                    state = app.state,
                )
            }
            .sortedWith(compareBy({ it.stopsAt == null }, { it.stopsAt }, { !it.inUse }, { -it.cards }, { (it.app?.label ?: it.packageName).lowercase() }))
        State(
            blockedCount = apps.values.count {
                !it.isSystem && it.packageName != selfPackage && !(rules[it.packageName]?.exempt == true && rules[it.packageName]?.identity == it.identity)
            },
            running = running,
            recent = recent.map { Recent(it, apps[it.packageName]?.label ?: it.packageName) },
            cards = managedApps.sumOf { it.cards },
            operations = managedApps.count { it.state == "operation" },
            stopped = managedApps.count { it.stopped },
            partialData = snapshot != null && (snapshot.stateTruncated || !snapshot.appsComplete || !snapshot.runningSampleOk),
            limitedCapabilities = snapshot != null && (snapshot.notificationControl != "installed" || snapshot.wakeControl != "installed"),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), State())

    fun stopNow(packageName: String) = stop(listOf(packageName))

    fun stopAll() {
        stop(state.value.running.filter { it.canStop }.map { it.packageName })
    }

    private fun stop(targets: List<String>) {
        if (targets.isEmpty() || stopping.value) return
        stopping.value = true
        stopResult.value = null
        viewModelScope.launch {
            try {
                stopResult.value = graph.stopNow(targets).stopFeedback(targets)
            } finally {
                stopping.value = false
            }
        }
    }

    private companion object {
        const val RECENT_COUNT = 5
    }
}
