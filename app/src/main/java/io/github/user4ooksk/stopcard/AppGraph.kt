package io.github.user4ooksk.stopcard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.core.ConfigSync
import io.github.user4ooksk.stopcard.data.AppIcons
import io.github.user4ooksk.stopcard.data.EventsRepository
import io.github.user4ooksk.stopcard.data.InstalledApps
import io.github.user4ooksk.stopcard.data.RulesRepository
import io.github.user4ooksk.stopcard.data.SettingsRepository
import io.github.user4ooksk.stopcard.data.db.StopDatabase
import io.github.user4ooksk.stopcard.model.ControlResult
import io.github.user4ooksk.stopcard.bridge.RootShell
import io.github.user4ooksk.stopcard.bridge.RecoveryInstaller
import io.github.user4ooksk.stopcard.policy.AppKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ClearHistoryResult(val local: Local, val module: ModuleClient.CommandOutcome) {
    sealed interface Local {
        data object Cleared : Local
        data class Failed(val message: String) : Local
    }
}

/** Process-wide singletons. Created once in [StopApp]. */
class AppGraph(val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val database = StopDatabase.create(context)
    private val identities = PackageIdentities(context)
    private val root = RootShell()
    val recovery = RecoveryInstaller(context, root)

    val settings = SettingsRepository(context, scope)
    val events = EventsRepository(context, database.events())
    val apps = InstalledApps(context, identities)
    val rules = RulesRepository(database.rules(), identities::currentIdentity, apps::isInstalled)
    val icons = AppIcons(context, scope)
    val module = ModuleClient(context, scope, root, identities)
    val sync = ConfigSync(scope, settings, rules, apps, module, context.packageName)

    enum class BackgroundOperation { APPS, HISTORY, PACKAGE_WATCH }

    private val _backgroundErrors = MutableStateFlow<Map<BackgroundOperation, String>>(emptyMap())
    val backgroundErrors: StateFlow<Map<BackgroundOperation, String>> = _backgroundErrors.asStateFlow()
    private val controlMutex = Mutex()
    private val cleanMutex = Mutex()
    private var cleaned: Map<String, io.github.user4ooksk.stopcard.model.InstalledApp>? = null
    private val historyMutex = Mutex()

    @Volatile private var foreground = false
    private var lastPrune = -60_000L

    fun start() {
        module.start()
        sync.start()
        scope.launch { recover(BackgroundOperation.HISTORY) { events.prune() } }
        scope.launch { backgroundSync() }
        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        val packageReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val packageName = intent?.data?.schemeSpecificPart ?: return
                apps.markChanged(packageName)
                icons.invalidate(packageName)
                if (foreground) refreshAppsInBackground()
            }
        }
        try {
            context.registerReceiver(packageReceiver, packageFilter, Context.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            reportError(BackgroundOperation.PACKAGE_WATCH, e)
        }
        refreshAppsInBackground()
        ProcessLifecycleOwner.get().lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    foreground = true
                    module.setActive(true)
                    refreshAppsInBackground()
                }
                Lifecycle.Event.ON_STOP -> {
                    foreground = false
                    module.setActive(false)
                }
                else -> Unit
            }
        })
    }

    private fun refreshAppsInBackground() {
        scope.launch { recover(BackgroundOperation.APPS) { refreshAppsAndCleanRules() } }
    }

    private suspend fun refreshAppsAndCleanRules() {
        apps.refresh()
        cleanMutex.withLock {
            val installed = apps.apps.value ?: return
            if (installed === cleaned || installed.isEmpty()) return
            val missing = rules.all().filterKeys { it !in installed }.mapValues { it.value.identity }
            rules.deleteStale(missing)
            cleaned = installed
        }
    }

    private suspend fun backgroundSync() {
        while (true) {
            if (foreground && module.state.value is ModuleClient.State.Connected) {
                recover(BackgroundOperation.HISTORY) { syncEvents() }
            }
            if (foreground && BackgroundOperation.APPS in backgroundErrors.value) {
                recover(BackgroundOperation.APPS) { refreshAppsAndCleanRules() }
            }
            delay(EVENT_SYNC_MS)
        }
    }

    private suspend fun recover(operation: BackgroundOperation, action: suspend () -> Unit) {
        try {
            action()
            _backgroundErrors.update { it - operation }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportError(operation, e)
        }
    }

    private fun reportError(operation: BackgroundOperation, error: Exception) {
        Log.w("StopCard/AppGraph", "Background ${operation.name} failed", error)
        _backgroundErrors.update { it + (operation to (error.message ?: "后台更新失败")) }
    }

    suspend fun syncEvents() {
        historyMutex.withLock {
            events.importLatest(module::readEvents)
            val now = SystemClock.elapsedRealtime()
            if (now - lastPrune >= 60_000) {
                events.prune()
                lastPrune = now
            }
        }
    }

    suspend fun clearHistory(): ClearHistoryResult = historyMutex.withLock {
        val cutoff = try {
            module.readEvents(0).maxOfOrNull { it.id } ?: 0L
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportError(BackgroundOperation.HISTORY, e)
            0L
        }
        val local = try {
            events.clear(cutoff)
            ClearHistoryResult.Local.Cleared
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ClearHistoryResult.Local.Failed(e.message ?: "清除本地记录失败")
        }
        ClearHistoryResult(local, module.clearModuleLog())
    }

    suspend fun stopNow(packages: Collection<AppKey>): ModuleClient.CommandOutcome {
        val outcome = module.stopNow(packages)
        if (outcome is ModuleClient.CommandOutcome.Completed) {
            scope.launch { recover(BackgroundOperation.HISTORY) { syncEvents() } }
        }
        return outcome
    }

    suspend fun finishOnboarding(observeOnly: Boolean): ControlResult = control {
        sync.setProtection(enabled = true) {
            it.copy(onboarded = true, protectionEnabled = true, observeOnly = observeOnly)
        }
    }

    suspend fun setProtectionEnabled(enabled: Boolean): ControlResult = control {
        if (!settings.current().onboarded) return@control ControlResult.Failed("请先完成配置")
        sync.setProtection(enabled) { it.copy(protectionEnabled = enabled) }
    }

    suspend fun toggleProtection(): ControlResult = control {
        val current = settings.current()
        if (!current.onboarded) return@control ControlResult.Failed("请先完成配置")
        val paused = !current.protectionEnabled || module.hasPauseMarker()
        sync.setProtection(enabled = paused) { it.copy(protectionEnabled = paused) }
    }

    private suspend fun control(action: suspend () -> ControlResult): ControlResult = controlMutex.withLock {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ControlResult.Failed(e.message ?: "暂停或恢复操作失败")
        }
    }

    private companion object {
        const val EVENT_SYNC_MS = 10_000L
    }
}

val Context.graph: AppGraph get() = (applicationContext as StopApp).graph
