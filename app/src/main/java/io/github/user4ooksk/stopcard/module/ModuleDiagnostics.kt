package io.github.user4ooksk.stopcard.module

import android.os.Build
import android.os.Process
import io.github.user4ooksk.stopcard.BuildConfig
import io.github.user4ooksk.stopcard.model.RunningApp
import io.github.user4ooksk.stopcard.policy.PermissionView
import io.github.user4ooksk.stopcard.policy.PriorityGrant
import io.github.user4ooksk.stopcard.policy.WakeRelations
import org.json.JSONObject

/** Worker-owned state and health publication. */
internal class ModuleDiagnostics(private val store: ModuleStore) {
    var taskSource = "initializing"
    var recovery = "not_installed"
    var observations = 0
    var stops = 0
    private val publication = StatePublication()
    fun shouldSampleState(elapsed: Long) = publication.shouldSample(elapsed)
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
        val apps = views.filter {
            it.running || it.state !in HIDDEN || it.cards > 0 || it.flows > 0 || it.visible
        }.sortedBy {
            when {
                it.running -> 0
                it.state != "essential" -> 1
                else -> 2
            }
        }
        val roles = facts?.essential.orEmpty().filterValues { it.size != 1 || "system_package" !in it }.toSortedMap()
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
            appsComplete = factsFresh && runningSampleOk && apps.size <= MAX_ROWS,
            essentialComplete = factsFresh && roles.size <= MAX_ROWS,
            runningSampleOk = runningSampleOk,
            stateTruncated = apps.size > MAX_ROWS || roles.size > MAX_ROWS,
            apps = apps.take(MAX_ROWS)
                .map { RunningApp(it.app.packageName, it.cards, it.visible, it.state == "stopped",
                    it.stopAt?.let { due -> maxOf(0, due - elapsed) } ?: -1, it.state, running = it.running) },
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
                put("framework_version", FRAMEWORK_VERSION)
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
                hooks.forEach { (name, hook) -> put(name, hook.methodsText) }
            },
        )
        if (publication.accept(state, apps)) store.state(state.toTransportJson())
    }

    companion object {
        private val FRAMEWORK_VERSION = runCatching { de.robv.android.xposed.XposedBridge.getXposedVersion().toString() }.getOrDefault("unknown")
        private val HIDDEN = setOf("managed", "essential", "exception")
        private const val MAX_ROWS = 512
        private val WAKE = setOf("activity", "service_lookup", "service_context", "bind_context", "broadcast",
            "provider", "job", "alarm", "pending_intent", "ui_process_identity")
    }
}

internal class StatePublication {
    private var sampledAt = -10_000L
    private var emittedAt = -10_000L
    private var previous: ModuleProtocol.ModuleState? = null
    private var deadlines = emptyMap<String, Long>()

    fun shouldSample(elapsed: Long): Boolean {
        if (elapsed - sampledAt < 250) return false
        sampledAt = elapsed
        return true
    }

    fun accept(state: ModuleProtocol.ModuleState, views: List<PermissionView>): Boolean {
        val next = buildMap { for (view in views) view.stopAt?.let { put(view.app.packageName, it) } }
        val normalized = state.copy(heartbeat = 0, heartbeatElapsed = 0,
            apps = if (next.isEmpty()) state.apps else state.apps.map { if (it.stopInMs < 0) it else it.copy(stopInMs = 0) })
        val interval = if (next.isEmpty()) 3_000L else 1_000L
        if (previous == normalized && deadlines == next && state.heartbeatElapsed - emittedAt < interval) return false
        previous = normalized
        deadlines = next
        emittedAt = state.heartbeatElapsed
        return true
    }
}
