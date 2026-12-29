package io.github.user4ooksk.stopcard.core

import android.util.Log
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.data.InstalledApps
import io.github.user4ooksk.stopcard.data.RulesRepository
import io.github.user4ooksk.stopcard.data.SettingsRepository
import io.github.user4ooksk.stopcard.model.AppSettings
import io.github.user4ooksk.stopcard.model.ControlResult
import io.github.user4ooksk.stopcard.module.ModuleProtocol
import io.github.user4ooksk.stopcard.policy.AppKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** Serializes the local configuration snapshot, disk writes, and activation. */
class ConfigSync(
    private val scope: CoroutineScope,
    private val settings: SettingsRepository,
    private val rules: RulesRepository,
    private val apps: InstalledApps,
    private val module: ModuleClient,
    private val selfPackage: String,
) {
    private val writeMutex = Mutex()
    private var written: ModuleProtocol.Config? = null
    private val dirty = AtomicBoolean(true)

    fun start() {
        scope.launch {
            combine(settings.settings, rules.rules, apps.apps, module.rootAvailable) { _, _, _, root -> root }
                .retryWhen { cause, _ ->
                    if (cause is CancellationException) throw cause
                    reportFailure(cause)
                    delay(2_000)
                    true
                }
                .collect { root -> dirty.set(true); if (root) runBackgroundSync() }
        }
        scope.launch {
            while (true) {
                delay(10_000)
                runBackgroundSync()
            }
        }
    }

    private suspend fun runBackgroundSync() {
        if (!module.isActive() || !module.rootAvailable.value) return
        try {
            writeMutex.withLock {
                val sync = module.synchronization.value
                if (module.isActive() && module.rootAvailable.value && !sync.reloadRequired) {
                    val connected = (module.state.value as? ModuleClient.State.Connected)?.module
                    syncIfNeeded(dirty, sync, written, connected) { applyLatest(force = false) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportFailure(e)
        }
    }

    private fun reportFailure(cause: Throwable) {
        Log.w("StopCard/ConfigSync", "Configuration synchronization failed", cause)
        module.reportSynchronizationError(cause.message ?: "配置同步失败")
    }

    private suspend fun applyLatest(force: Boolean): ModuleProtocol.Config? {
        val local = settings.current()
        if (!local.onboarded) return null
        val installed = apps.apps.value ?: apps.refresh()
        val exemptions = rules.all().values.filter { it.exempt && installed[it.packageName]?.identity == it.identity }
        val config = ModuleProtocol.Config(
            enabled = local.protectionEnabled,
            observeOnly = local.observeOnly,
            reviewMs = local.reviewMs,
            recentVisibleMs = local.recentVisibleSeconds * 1_000L,
            extraKeepAlive = local.extraKeepAlive,
            stopIdleBackground = local.stopIdleBackground,
            userId = apps.userId,
            selfPackage = selfPackage,
            exceptionIdentities = exemptions.mapNotNullTo(HashSet()) { it.identity },
        )
        val previous = written
        if (!force && previous != null && previous.copy(configGeneration = 0) == config && module.synchronization.value.error == null) {
            val connected = (module.state.value as? ModuleClient.State.Connected)?.module
            if (connected == null || (connected.configLoaded && connected.configGeneration == previous.configGeneration)) return previous
        }
        return module.apply(config)?.also { written = it }
    }

    internal suspend fun setProtection(enabled: Boolean, edit: (AppSettings) -> AppSettings): ControlResult = writeMutex.withLock {
        if (!module.setPaused(true)) return@withLock ControlResult.Failed("无法写入暂停标记，请检查 Root 授权")
        if (enabled) {
            module.refresh()
            if ((module.state.value as? ModuleClient.State.Connected)?.module?.emergencyDisabled == true) {
                return@withLock ControlResult.Failed("当前处于锁定暂停状态，请先解除紧急锁定")
            }
            if (module.synchronization.value.reloadRequired) {
                return@withLock ControlResult.Failed(module.synchronization.value.error ?: "请重新载入系统配置")
            }
        }
        settings.update(edit)
        if (!enabled) {
            module.refresh()
            return@withLock ControlResult.Applied(enabled = false)
        }
        val target = applyLatest(force = true)
            ?: return@withLock ControlResult.Failed(module.synchronization.value.error ?: "无法同步系统配置，保持暂停")
        confirmAndResume(
            target,
            sample = {
                module.refresh()
                (module.state.value as? ModuleClient.State.Connected)?.module
            },
            resume = { agent -> module.setPaused(false, ModuleClient.ResumeConfirmation(target, agent)) },
        )
    }

    suspend fun reload() {
        writeMutex.withLock {
            module.refresh()
            check((module.state.value as? ModuleClient.State.Failed)?.reason != ModuleClient.FailureReason.VERSION_MISMATCH) {
                "模块版本不匹配，请重启后打开应用"
            }
            written = reloadConfiguration(
                load = module::loadConfiguration,
                requireReload = module::requireConfigurationReload,
                restoreRules = rules::restoreExceptions,
                storeSettings = { config ->
                    settings.update {
                        it.copy(
                            onboarded = true,
                            protectionEnabled = config.enabled,
                            observeOnly = config.observeOnly,
                            reviewMs = config.reviewMs,
                            recentVisibleSeconds = (config.recentVisibleMs / 1000).toInt(),
                            extraKeepAlive = config.extraKeepAlive,
                            stopIdleBackground = config.stopIdleBackground,
                        )
                    }
                },
                commitGeneration = module::commitLoadedGeneration,
            )
            module.refresh()
        }
    }
}

internal suspend fun syncIfNeeded(
    dirty: AtomicBoolean,
    sync: ModuleClient.Synchronization,
    written: ModuleProtocol.Config?,
    connected: ModuleProtocol.ModuleState?,
    apply: suspend () -> Unit,
) {
    // Consume only the changes known before the write; new ones must survive it.
    val wasDirty = dirty.getAndSet(false)
    if (!wasDirty && !sync.pending && sync.error == null && written != null &&
        connected?.configLoaded == true && connected.configGeneration == written.configGeneration) return
    try {
        apply()
    } catch (e: CancellationException) {
        if (wasDirty) dirty.set(true)
        throw e
    }
}

internal suspend fun reloadConfiguration(
    load: suspend () -> ModuleProtocol.Config?,
    requireReload: suspend (String) -> Unit,
    restoreRules: suspend (Set<AppKey>) -> Unit,
    storeSettings: suspend (ModuleProtocol.Config) -> Unit,
    commitGeneration: suspend (Long) -> Unit,
): ModuleProtocol.Config {
    try {
        val config = load() ?: error("系统配置不存在")
        requireReload("系统配置等待完整载入")
        restoreRules(config.exceptionIdentities)
        storeSettings(config)
        commitGeneration(config.configGeneration)
        return config
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        try {
            requireReload(e.message ?: "系统配置读取失败，请重新载入")
        } catch (flagError: CancellationException) {
            throw flagError
        } catch (flagError: Exception) {
            e.addSuppressed(flagError)
        }
        throw e
    }
}

internal suspend fun confirmAndResume(
    target: ModuleProtocol.Config,
    timeoutMs: Long = 5_000,
    sample: suspend () -> ModuleProtocol.ModuleState?,
    resume: suspend (ModuleProtocol.ModuleState) -> Boolean,
): ControlResult {
    val confirmed = withTimeoutOrNull(timeoutMs) {
        var agent = sample()
        while (agent == null || !agent.paused || !agent.configLoaded || agent.configGeneration != target.configGeneration ||
            agent.observeOnly != target.observeOnly) {
            if (agent?.emergencyDisabled == true) break
            delay(250)
            agent = sample()
        }
        agent
    } ?: return ControlResult.PendingConfirmation(target.configGeneration, "模块尚未确认配置，保持暂停")
    if (confirmed.emergencyDisabled) return ControlResult.Failed("模块已进入紧急锁定")
    if (!resume(confirmed)) return ControlResult.Failed("配置、模块进程或紧急锁定状态已变化，未完成恢复")
    // Only the unpaused agent can finish installing hooks and become ready.
    val ready = withTimeoutOrNull(minOf(timeoutMs, 2_500L)) {
        var agent = sample()
        while (agent == null || !agent.ready || agent.paused || !agent.configLoaded || agent.emergencyDisabled ||
            agent.configGeneration != target.configGeneration || agent.observeOnly != target.observeOnly ||
            agent.pid != confirmed.pid || agent.bootId != confirmed.bootId) {
            delay(250)
            agent = sample()
        }
        agent
    }
    return if (ready != null) ControlResult.Applied(enabled = true)
        else ControlResult.PendingConfirmation(target.configGeneration, "配置已确认，等待模块就绪")
}
