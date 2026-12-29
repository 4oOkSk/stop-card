package io.github.user4ooksk.stopcard.bridge

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.user4ooksk.stopcard.BuildConfig
import io.github.user4ooksk.stopcard.module.ModuleProtocol
import io.github.user4ooksk.stopcard.PackageIdentities
import io.github.user4ooksk.stopcard.policy.AppKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException

/** App-side client for system_server's control files, state, and event log. */
class ModuleClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val root: RootShell,
    private val identities: PackageIdentities,
) {
    enum class FailureReason {
        PRIMARY_USER_ONLY, STATE_MISSING, READ_TIMEOUT, READ_FAILED, PARSE_FAILED,
        VERSION_MISMATCH, DIFFERENT_BOOT, STALE_HEARTBEAT, DIFFERENT_AGENT,
    }

    sealed interface State {
        data object NoRoot : State
        data object Waiting : State
        data class Connected(val module: ModuleProtocol.ModuleState) : State
        data class Failed(val reason: FailureReason, val message: String, val last: ModuleProtocol.ModuleState? = null) : State
    }

    sealed interface CommandOutcome {
        data class Completed(
            val id: Long,
            val receipt: String,
            val outcomes: Map<String, String> = emptyMap(),
            val omitted: Int = 0,
        ) : CommandOutcome
        data class Rejected(val message: String, val id: Long? = null) : CommandOutcome
        data class TimedOut(val id: Long) : CommandOutcome
        data class Failed(val message: String, val id: Long? = null) : CommandOutcome
    }

    data class Synchronization(
        val pending: Boolean = false,
        val generation: Long = 0,
        val error: String? = null,
        val reloadRequired: Boolean = false,
    )

    internal data class ResumeConfirmation(val config: ModuleProtocol.Config, val agent: ModuleProtocol.ModuleState)

    private val preferences = context.getSharedPreferences("module_sync", Context.MODE_PRIVATE)
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val refreshMutex = Mutex()
    private val commandMutex = Mutex()
    private val configMutex = Mutex()
    private var commandId = 0L
    private val primaryUser: Boolean get() = context.applicationInfo.uid / 100_000 == 0

    @Volatile private var uiActive = false
    @Volatile private var tileActive = false

    private val _rootAvailable = MutableStateFlow(false)
    val rootAvailable: StateFlow<Boolean> = _rootAvailable.asStateFlow()

    private val _state = MutableStateFlow<State>(State.Waiting)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _synchronization = MutableStateFlow(
        if (preferences.getBoolean(RELOAD_REQUIRED, false)) {
            Synchronization(pending = true, error = RELOAD_MESSAGE, reloadRequired = true)
        } else Synchronization(),
    )
    val synchronization: StateFlow<Synchronization> = _synchronization.asStateFlow()

    fun start() {
        scope.launch {
            while (true) {
                if (!isActive()) {
                    wakeSignal.receive()
                    continue
                }
                refresh()
                withTimeoutOrNull(REFRESH_MS) { wakeSignal.receive() }
            }
        }
    }

    fun isActive(): Boolean = uiActive || tileActive

    fun setActive(value: Boolean) {
        val was = isActive()
        uiActive = value
        if (!was && isActive()) wakeSignal.trySend(Unit)
    }

    fun setTileListening(value: Boolean) {
        val was = isActive()
        tileActive = value
        if (!was && isActive()) wakeSignal.trySend(Unit)
    }

    suspend fun diagnostics(): String {
        val state = when (val result = root.readFile(ModuleProtocol.STATE)) {
            RootShell.FileRead.Missing -> "模块状态文件不存在"
            is RootShell.FileRead.Content -> withContext(Dispatchers.Default) {
                runCatching { JSONObject(result.text).toString(2) }.getOrDefault(result.text)
            }
            is RootShell.FileRead.Failed -> result.result.diagnostic()
            is RootShell.FileRead.TimedOut -> result.result.diagnostic()
        }
        return root.diagnostics() + "\n" + state
    }

    suspend fun refresh(forceRoot: Boolean = false) = refreshState(forceRoot, null)

    private suspend fun refreshState(forceRoot: Boolean, agent: ModuleProtocol.ModuleState?) {
        refreshMutex.withLock {
            val last = when (val current = state.value) {
                is State.Connected -> current.module
                is State.Failed -> current.last
                else -> null
            }
            val next = try {
                withContext(Dispatchers.IO) { sampleState(forceRoot, last, agent) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Module state refresh failed", e)
                State.Failed(FailureReason.READ_FAILED, e.message ?: "读取模块状态失败", last)
            }
            if (next is State.Connected) {
                val confirmed = next.module.confirmedGeneration()
                _synchronization.update { sync ->
                    if (sync.error == null && confirmed > 0 &&
                        (sync.generation == confirmed || (!sync.pending && confirmed > sync.generation))) {
                        Synchronization(generation = confirmed)
                    } else sync
                }
            }
            _state.value = next
        }
    }

    private suspend fun sampleState(forceRoot: Boolean, last: ModuleProtocol.ModuleState?, agent: ModuleProtocol.ModuleState?): State {
        if (!primaryUser) return State.Failed(FailureReason.PRIMARY_USER_ONLY, "模块仅支持主用户空间")
        val access = root.probe(forceRoot)
        _rootAvailable.value = access.ok && access.output.trim() == "0"
        if (access.timedOut) return State.Failed(FailureReason.READ_TIMEOUT, access.diagnostic(), last)
        if (!rootAvailable.value) return State.NoRoot

        val sample = when (val read = if (agent == null) root.readState() else root.readFile(ModuleProtocol.STATE)) {
            RootShell.FileRead.Missing -> return State.Failed(FailureReason.STATE_MISSING, "模块状态文件不存在；确认 LSPosed 已启用并重启", last)
            is RootShell.FileRead.TimedOut -> return State.Failed(FailureReason.READ_TIMEOUT, read.result.diagnostic(), last)
            is RootShell.FileRead.Failed -> return State.Failed(FailureReason.READ_FAILED, read.result.diagnostic(), last)
            is RootShell.FileRead.Content -> read
        }
        val json = runCatching { JSONObject(sample.text) }.getOrNull()
        val protocol = json?.opt("protocol")
        if (protocol is Int && protocol != ModuleProtocol.VERSION) {
            return State.Failed(FailureReason.VERSION_MISMATCH, "模块协议版本不匹配，请重启以加载当前版本", last)
        }
        val module = json?.let { ModuleProtocol.ModuleState.fromJson(it) }
            ?: return State.Failed(FailureReason.PARSE_FAILED, "模块状态文件无法解析", last)
        if (module.versionCode != BuildConfig.VERSION_CODE) {
            return State.Failed(FailureReason.VERSION_MISMATCH, "模块版本不匹配，请重启以加载当前版本", module)
        }
        val boot = agent?.bootId ?: sample.boot
        val sysPid = agent?.pid ?: sample.pid
        if (boot.isNullOrBlank()) return State.Failed(FailureReason.READ_FAILED, "无法读取当前开机标识", module)
        if (sysPid == null || sysPid <= 0) {
            return State.Failed(FailureReason.DIFFERENT_AGENT, "无法确认当前系统进程身份", module)
        }
        return when (ModuleProtocol.stateIssue(module, boot, SystemClock.elapsedRealtime(), BuildConfig.VERSION_CODE, expectedPid = sysPid)) {
            "different_boot" -> State.Failed(FailureReason.DIFFERENT_BOOT, "等待当前开机的模块心跳", module)
            "stale_heartbeat" -> State.Failed(FailureReason.STALE_HEARTBEAT, "模块心跳已过期", module)
            null -> State.Connected(module)
            else -> State.Failed(FailureReason.DIFFERENT_AGENT, "模块进程与当前系统进程不一致", module)
        }
    }

    suspend fun apply(config: ModuleProtocol.Config): ModuleProtocol.Config? = configMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                check(!synchronization.value.reloadRequired) { RELOAD_MESSAGE }
                check(primaryUser && root.available()) { "需要主用户 Root 授权" }
                // Root may become available before the first version/boot/PID sample completes.
                checkVersion(state.value)
                if (state.value !is State.Connected) refresh()
                checkVersion(state.value)
                val text = root.readFile(ModuleProtocol.CONFIG, ModuleProtocol.MAX_CONFIG_BYTES).contentOrNull()
                val previous = text?.let { ModuleProtocol.Config.fromJson(it) }
                check(previous == null || previous.selfPackage == context.packageName) { "系统配置无效" }
                val legacy = if (previous == null) text else null
                val known = preferences.getLong(GENERATION, 0)
                val connected = (state.value as? State.Connected)?.module
                val loaded = connected?.configGeneration?.takeIf { connected.configLoaded } ?: 0
                val disk = previous?.configGeneration ?: 0
                val expected = maxOf(known, config.configGeneration)
                val desired = config.copy(configGeneration = expected)
                if (legacy == null && maxOf(disk, loaded) > expected && previous?.copy(configGeneration = 0) != config.copy(configGeneration = 0)) {
                    flagReload(RELOAD_MESSAGE)
                    return@withContext null
                }
                val next = if (legacy == null) ModuleProtocol.nextConfig(previous, disk, loaded, desired)
                    else upgradeLegacy(desired, legacy, context.packageName, loaded, state.value)
                _synchronization.value = Synchronization(pending = true, generation = next.configGeneration)
                if (next != previous) {
                    checkVersion(state.value)
                    val write = root.writeConfiguration(next.toJson(), text)
                    if (write.code == 74) {
                        flagReload(RELOAD_MESSAGE)
                        return@withContext null
                    }
                    check(write.ok) { "配置写入失败：${write.diagnostic()}" }
                }
                check(preferences.edit().putLong(GENERATION, next.configGeneration).commit()) { "记录配置代次失败" }
                if ((state.value as? State.Connected)?.module?.confirmedGeneration() == next.configGeneration) {
                    _synchronization.update { if (it.generation == next.configGeneration) it.copy(pending = false) else it }
                }
                next
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportSynchronizationError(e.message ?: "配置同步失败")
                null
            }
        }
    }

    /** Reads the document without advancing the locally committed generation. */
    suspend fun loadConfiguration(): ModuleProtocol.Config? = configMutex.withLock {
        withContext(Dispatchers.IO) {
            check(primaryUser && root.available()) { "需要主用户 Root 授权" }
            val text = root.readFile(ModuleProtocol.CONFIG, ModuleProtocol.MAX_CONFIG_BYTES).contentOrNull() ?: return@withContext null
            val config = ModuleProtocol.Config.fromJson(text) ?: error("系统配置无效")
            check(config.selfPackage == context.packageName) { "系统配置不属于当前应用" }
            config
        }
    }

    internal suspend fun requireConfigurationReload(message: String) = configMutex.withLock {
        withContext(Dispatchers.IO) { flagReload(message) }
    }

    private fun flagReload(message: String) {
        _synchronization.update { it.copy(pending = true, error = message, reloadRequired = true) }
        check(preferences.edit().putBoolean(RELOAD_REQUIRED, true).commit()) { "记录待重载状态失败" }
    }

    suspend fun commitLoadedGeneration(generation: Long) = configMutex.withLock {
        withContext(Dispatchers.IO) {
            check(generation > 0)
            check(preferences.edit().putLong(GENERATION, generation).remove(RELOAD_REQUIRED).commit()) { "记录配置代次失败" }
            _synchronization.value = Synchronization(pending = true, generation = generation)
        }
    }

    internal fun reportSynchronizationError(message: String) {
        _synchronization.update { it.copy(pending = true, error = message) }
    }

    internal suspend fun hasPauseMarker(): Boolean = root.readFile(ModuleProtocol.PAUSE, 1024).contentOrNull() != null

    internal suspend fun setPaused(paused: Boolean, confirmation: ResumeConfirmation? = null): Boolean {
        if (!primaryUser) return false
        if (paused) return root.pause()
        if (confirmation == null) return false
        return configMutex.withLock {
            val (config, agent) = confirmation
            val text = root.readFile(ModuleProtocol.CONFIG, ModuleProtocol.MAX_CONFIG_BYTES).contentOrNull()
                ?: return@withLock false
            if (ModuleProtocol.Config.fromJson(text) != config) return@withLock false
            root.resume(agent.bootId, agent.pid, text).ok
        }
    }

    suspend fun readEvents(afterId: Long): List<ModuleProtocol.Event> = withContext(Dispatchers.IO) {
        if (!primaryUser) return@withContext emptyList()
        val text = root.readFull(ModuleProtocol.EVENTS).contentOrNull() ?: return@withContext emptyList()
        ModuleProtocol.Event.listFromJsonLines(text, afterId)
    }

    suspend fun stopNow(packages: Collection<AppKey>): CommandOutcome = submitCommand(packages)

    suspend fun clearModuleLog(): CommandOutcome = submitCommand(clearLog = true)

    private suspend fun submitCommand(packages: Collection<AppKey> = emptyList(), clearLog: Boolean = false): CommandOutcome = commandMutex.withLock {
        try {
            withContext(Dispatchers.IO) { sendAndAwait(packages, clearLog) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CommandOutcome.Failed(e.message ?: "命令执行失败")
        }
    }

    private suspend fun sendAndAwait(packages: Collection<AppKey>, clearLog: Boolean): CommandOutcome {
        refresh()
        val agent = (state.value as? State.Connected)?.module ?: return CommandOutcome.Rejected("模块未连接")
        val generation = if (clearLog) agent.configGeneration else agent.appliedGeneration
        if (!agent.configLoaded || generation <= 0 || (!clearLog && (agent.paused || agent.observeOnly))) {
            return CommandOutcome.Rejected("模块当前状态无法执行此命令")
        }
        val keys = packages.toSet()
        val targets = keys.map { it.packageName }
        if (!clearLog && targets.size !in 1..512) return CommandOutcome.Rejected("停止命令需要 1 至 512 个应用")
        if (!matchesInstallations(keys, identities::currentIdentity)) {
            return CommandOutcome.Rejected("目标应用的安装身份已变化，请刷新后重试")
        }
        val id = maxOf(commandId + 1, SystemClock.elapsedRealtimeNanos())
        commandId = id
        val command = ModuleProtocol.Command(
            id = id, configGeneration = generation, expiresAt = System.currentTimeMillis() + COMMAND_TTL_MS,
            stop = targets, clearLog = clearLog, identities = keys, bootId = agent.bootId,
            expiresElapsed = SystemClock.elapsedRealtime() + COMMAND_TTL_MS,
        ).toJson()
        if (command.toByteArray(Charsets.UTF_8).size > ModuleProtocol.MAX_COMMAND_BYTES) {
            return CommandOutcome.Rejected("命令内容超过大小限制")
        }
        val write = root.writeCommand(id, command)
        if (write.timedOut) return CommandOutcome.TimedOut(id)
        if (!write.ok) return CommandOutcome.Failed(write.diagnostic(), id)
        return withTimeoutOrNull(COMMAND_CONFIRM_MS) {
            var outcome: CommandOutcome? = null
            while (outcome == null) {
                refreshState(false, agent)
                val sampled = state.value
                val current = (sampled as? State.Connected)?.module
                if (sampled is State.Failed && (sampled.reason == FailureReason.DIFFERENT_BOOT || sampled.reason == FailureReason.DIFFERENT_AGENT)) {
                    outcome = CommandOutcome.Failed("模块进程已更换，无法确认命令结果", id)
                }
                if (current != null) {
                    if (current.bootId != agent.bootId || current.pid != agent.pid) {
                        outcome = CommandOutcome.Failed("模块进程已更换，无法确认命令结果", id)
                    } else {
                        outcome = current.commandResults[id.toString()]?.let { receipt(id, it) }
                    }
                }
                if (outcome == null) delay(250)
            }
            outcome
        } ?: CommandOutcome.TimedOut(id)
    }

    private fun ModuleProtocol.ModuleState.confirmedGeneration(): Long = when {
        !configLoaded -> -1
        paused || observeOnly -> configGeneration
        appliedGeneration == configGeneration -> appliedGeneration
        else -> -1
    }

    private fun RootShell.FileRead.contentOrNull(): String? = when (this) {
        RootShell.FileRead.Missing -> null
        is RootShell.FileRead.Content -> text
        is RootShell.FileRead.Failed -> throw IOException(result.diagnostic())
        is RootShell.FileRead.TimedOut -> throw IOException(result.diagnostic())
    }

    internal companion object {
        private fun checkVersion(state: State) {
            check(state !is State.Failed || state.reason != FailureReason.VERSION_MISMATCH) { "模块版本不匹配，请重启后打开应用" }
        }

        private fun legacyGeneration(text: String, self: String): Long = runCatching {
            val parser = org.json.JSONTokener(text)
            val document = parser.nextValue() as JSONObject
            require(parser.nextClean() == '\u0000' && document.get("protocol") == 2)
            require(document.get("selfPackage") == self && document.get("userId") == 0)
            // Verify the complete old envelope, including every installation identity.
            val validated = ModuleProtocol.Config.fromJson(document.put("protocol", ModuleProtocol.VERSION).toString())
            requireNotNull(validated).configGeneration
        }.getOrElse { error("系统配置无效") }

        internal fun upgradeLegacy(desired: ModuleProtocol.Config, text: String, self: String, loaded: Long, state: State): ModuleProtocol.Config {
            checkVersion(state)
            val oldGen = legacyGeneration(text, self)
            check(state is State.Connected) { "等待当前版本模块连接后升级配置" }
            val latest = maxOf(desired.configGeneration, oldGen, loaded)
            check(latest in 1 until Long.MAX_VALUE) { "系统配置无效" }
            return desired.copy(configGeneration = latest + 1)
        }

        internal fun matchesInstallations(keys: Set<AppKey>, current: (String) -> AppKey?): Boolean =
            keys.all { it == current(it.packageName) }

        internal fun receipt(id: Long, raw: String): CommandOutcome? = when {
            raw == "clearing" -> null
            raw == "cleared" -> CommandOutcome.Completed(id, raw)
            raw == "failed" -> CommandOutcome.Failed("模块日志清除失败", id)
            raw.startsWith("{") -> runCatching {
                val parser = org.json.JSONTokener(raw)
                val json = parser.nextValue() as JSONObject
                require(parser.nextClean() == '\u0000')
                val outcomes = json.keys().asSequence().filter { it != "<omitted>" }.associateWith { json.getString(it) }
                CommandOutcome.Completed(id, raw, outcomes, json.optInt("<omitted>"))
            }.getOrNull()
            else -> CommandOutcome.Rejected(raw, id)
        }


        const val TAG = "StopCard/ModuleClient"
        const val GENERATION = "generation"
        const val RELOAD_REQUIRED = "reload_required"
        const val RELOAD_MESSAGE = "系统配置已更新，请先重新载入系统配置"
        const val REFRESH_MS = 3_000L
        const val COMMAND_TTL_MS = 15_000L
        const val COMMAND_CONFIRM_MS = 5_000L
    }
}
