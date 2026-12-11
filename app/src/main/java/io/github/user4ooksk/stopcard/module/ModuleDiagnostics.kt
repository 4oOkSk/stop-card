package io.github.user4ooksk.stopcard.module

import android.os.Build
import android.os.Process
import io.github.user4ooksk.stopcard.BuildConfig
import io.github.user4ooksk.stopcard.model.RunningApp
import io.github.user4ooksk.stopcard.policy.PermissionView
import io.github.user4ooksk.stopcard.policy.PriorityGrant
import io.github.user4ooksk.stopcard.policy.WakeRelations
import io.github.user4ooksk.stopcard.policy.WorldSnapshot
import org.json.JSONObject

/** Worker-owned state and health publication. */
internal class ModuleDiagnostics(private val store: ModuleStore) {
    var taskSource = "initializing"
    var recovery = "not_installed"
    var observations = 0
    var stops = 0
    private var lastStateAt = -10_000L
    private var lastStateSnapshot: ModuleProtocol.ModuleState? = null
    private var lastReadyAt = -10_000L
    private var lastReadyStatus: String? = null

    fun starting(boot: String) {
        store.ready(JSONObject().put("boot", boot).put("pid", Process.myPid()).put("status", "starting").toString())
    }

    fun heartbeat(boot: String, elapsed: Long, readFailures: Int, paused: Boolean, configured: Boolean, ready: Boolean) {
        val status = when {
            readFailures >= 3 -> "failed"
            paused -> "paused"
            !configured -> "waiting_configuration"
            ready -> "ready"
            else -> "observing"
        }
        if (status != lastReadyStatus || elapsed - lastReadyAt >= 3_000) {
            lastReadyStatus = status
            lastReadyAt = elapsed
            store.ready(JSONObject().put("boot", boot).put("pid", Process.myPid()).put("elapsed", elapsed)
                .put("status", status).toString())
        }
    }

    fun state(
        elapsed: Long,
        boot: String,
        config: ModuleProtocol.Config?,
        configFresh: Boolean,
        ready: Boolean,
        paused: Boolean,
        channelReady: Boolean,
        lastError: String?,
        emergency: String?,
        world: WorldSnapshot?,
        factsFresh: Boolean,
        facts: SystemFactSnapshot?,
        runningSampleOk: Boolean,
        views: List<PermissionView>,
        flows: List<String>,
        hooks: Map<String, HookCapability>,
        roleObserverReady: Boolean,
        factObserversReady: Boolean,
        commandResults: Map<String, String>,
        keepAliveActive: Boolean,
        priorityFaulted: Boolean,
        pendingPriorities: Int,
        priorities: Collection<PriorityGrant>,
        wakeRelations: List<WakeRelations.View>,
    ) {
        if (elapsed - lastStateAt < 250) return
        val cards = world?.tasks.orEmpty().filter { it.key.userId == 0 }
        val apps = views.filter {
            it.running || it.state !in setOf("managed", "essential", "exception") || it.cards > 0 || it.flows > 0 || it.visible
        }.sortedBy {
            when {
                it.running -> 0
                it.state != "essential" -> 1
                else -> 2
            }
        }
        val roles = facts?.essential.orEmpty().filterValues { it != setOf("system_package") }.toSortedMap()
        val state = ModuleProtocol.ModuleState(
            versionCode = BuildConfig.VERSION_CODE,
            heartbeat = System.currentTimeMillis(),
            heartbeatElapsed = elapsed,
            bootId = boot,
            taskSource = taskSource,
            configGeneration = config?.configGeneration ?: -1,
            configLoaded = config != null && configFresh,
            appliedGeneration = if (ready && channelReady) config?.configGeneration ?: -1 else -1,
            ready = ready,
            observeOnly = config?.observeOnly != false || !channelReady,
            paused = paused || config?.enabled != true,
            lastError = lastError,
            cards = cards.take(MAX_ROWS).map { ModuleProtocol.Card(it.key.taskId, it.owner, it.visiblePackages.isNotEmpty(), !it.eligible) },
            appsComplete = factsFresh && runningSampleOk && apps.size <= MAX_ROWS,
            essentialComplete = factsFresh && roles.size <= MAX_ROWS,
            runningSampleOk = runningSampleOk,
            stateTruncated = apps.size > MAX_ROWS || roles.size > MAX_ROWS || cards.size > MAX_ROWS,
            apps = apps.take(MAX_ROWS)
                .map { RunningApp(it.app.packageName, it.cards, it.visible, it.state == "stopped",
                    it.stopAt?.let { due -> maxOf(0, due - elapsed) } ?: -1, it.reasons.joinToString(), it.state, running = it.running) },
            stops = stops,
            pid = Process.myPid(), uid = Process.myUid(), sdk = Build.VERSION.SDK_INT,
            cardControl = if (ready) "active" else "degraded",
            notificationControl = hooks["notifications"]?.status ?: "unavailable",
            wakeControl = if (WAKE.all { hooks[it]?.status == "installed" }) "installed" else "partial",
            hooks = hooks.mapValues { (_, h) -> h.status + if (h.detail.isBlank()) "" else ":${h.detail}" } +
                ("role_changes" to if (roleObserverReady) "installed" else "degraded:periodic role refresh") +
                ("fact_changes" to if (factObserversReady) "installed" else "degraded:periodic fact refresh"),
            essentialReasons = roles.entries.take(MAX_ROWS).associate { it.key to it.value },
            flows = flows,
            recovery = recovery,
            commandResults = commandResults.entries.toList().takeLast(8).associate { it.key to it.value },
            extraKeepAlive = keepAliveActive,
            emergencyDisabled = emergency != null,
            diagnosticDetails = buildMap {
                put("framework", "LSPosed legacy API; scoped system_server")
                put("framework_version", runCatching { de.robv.android.xposed.XposedBridge.getXposedVersion().toString() }.getOrDefault("unknown"))
                put("management_channel", if (channelReady) "root-owned control files; primary user; release signer matched; protocol ${ModuleProtocol.VERSION}" else "controller signer not verified; observation only")
                put("platform", "Android ${Build.VERSION.RELEASE}; API ${Build.VERSION.SDK_INT}")
                put("validation", "runtime signatures; device behavior requires acceptance tests")
                put("observations", observations.toString())
                if (emergency != null) put("emergency_disabled", emergency)
                put("keep_alive", priorities.joinToString("\n") {
                    "${it.process.app.packageName}; pid=${it.process.pid}; lmkd_adj=${it.adj}; rss_kb=${it.process.rssKb}"
                })
                put("keep_alive_refresh", if (priorityFaulted) "awaiting native priority recovery; pending=$pendingPriorities" else "ready")
                put("wake_relations", wakeRelations.take(32).joinToString("\n") {
                    "${it.key.source.packageName} -> ${it.key.target.packageName}; ${it.key.kind}; attempts=${it.attempts}; denied=${it.denied}; ${it.key.component.orEmpty()}"
                })
                hooks.forEach { (name, hook) -> put(name, hook.methods.joinToString("\n").take(4096)) }
            },
        )
        val normalized = state.copy(heartbeat = 0, heartbeatElapsed = 0)
        val heartbeatInterval = if (state.apps.any { it.stopInMs >= 0 }) 1_000L else 3_000L
        if (normalized == lastStateSnapshot && elapsed - lastStateAt < heartbeatInterval) return
        store.state(state.toTransportJson())
        lastStateSnapshot = normalized
        lastStateAt = elapsed
    }


    companion object {
        private const val MAX_ROWS = 512
        private val WAKE = setOf("activity", "service_lookup", "service_context", "bind_context", "broadcast",
            "provider", "job", "alarm", "pending_intent", "ui_process_identity")

        fun batchReceipt(outcomes: Map<String, String>): String {
            val receipt = JSONObject()
            outcomes["<batch>"]?.let { receipt.put("<batch>", it) }
            for ((pkg, outcome) in outcomes) {
                if (pkg == "<batch>") continue
                receipt.put(pkg, outcome)
                if (receipt.toString().length > 1_950) {
                    receipt.remove(pkg)
                    receipt.put("<omitted>", outcomes.size - receipt.length())
                    break
                }
            }
            return receipt.toString()
        }
    }
}
