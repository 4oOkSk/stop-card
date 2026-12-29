package io.github.user4ooksk.stopcard.ui

import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.model.AppSettings
import io.github.user4ooksk.stopcard.model.InstalledApp
import io.github.user4ooksk.stopcard.model.RunningApp

internal fun InstalledApp.automaticallyProtected(row: RunningApp?, reasons: Set<String>): Boolean =
    isSystem || row?.state == "essential" || reasons.isNotEmpty()

/** Everything the UI needs to know about whether card control is working. */
sealed interface Protection {
    /** Root is available and the module state is fresh. */
    data object Active : Protection

    /** The module is running but only records decisions. */
    data object Observe : Protection

    data object Starting : Protection
    data object Pending : Protection
    data class NotConfigured(val message: String) : Protection
    data object Paused : Protection
    data class EmergencyPaused(val reason: String? = null) : Protection
    data class Degraded(val message: String) : Protection
    data object RootMissing : Protection
    data class Failed(val reason: ModuleClient.FailureReason) : Protection

    val isActive: Boolean get() = this is Active || this is Observe
    val isEnforcing: Boolean get() = this is Active

    companion object {
        fun of(settings: AppSettings, module: ModuleClient.State, sync: ModuleClient.Synchronization = ModuleClient.Synchronization()): Protection = when (module) {
            ModuleClient.State.NoRoot -> RootMissing
            ModuleClient.State.Waiting -> Starting
            is ModuleClient.State.Failed -> Failed(module.reason)
            is ModuleClient.State.Connected -> when {
                module.module.emergencyDisabled -> EmergencyPaused(module.module.diagnosticDetails["emergency_disabled"])
                sync.reloadRequired || sync.error != null -> Degraded(checkNotNull(synchronizationMessage(sync)))
                !module.module.configLoaded -> NotConfigured(moduleProblem(module.module.lastError ?: "configuration_missing"))
                module.module.paused -> Paused
                !module.module.ready -> Degraded(moduleProblem(module.module.lastError))
                sync.pending || !settings.protectionEnabled -> Pending
                // The module can require observation even when local settings request enforcement.
                settings.observeOnly && !module.module.observeOnly -> Pending
                module.module.observeOnly -> Observe
                else -> Active
            }
        }
    }
}
