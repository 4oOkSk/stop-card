package io.github.user4ooksk.stopcard.module

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import io.github.user4ooksk.stopcard.BuildConfig
import io.github.user4ooksk.stopcard.policy.*
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The system agent owns policy. Hooks exchange memory facts; one worker performs Android/I/O. */
object ModuleRuntime : FrameworkCallbacks {
    private val policy = PermissionPolicy(::now)
    private val control = ModuleControlState()
    private val store = ModuleStore {
        lastError = it
        if (it != "storage:queue_full") {
            control.withdraw()
            policy.unknown()
        }
    }
    private val diagnostics = ModuleDiagnostics(store)
    private val queuedWake = AtomicBoolean()
    private val pendingFacts = ArrayBlockingQueue<() -> Unit>(256)
    private data class InFlight(val ticket: StopTicket, val command: ModuleProtocol.Command?)
    private val inFlight = ThreadLocal<InFlight>()
    private val eventTimes = ConcurrentHashMap<String, Long>()
    private val commandResults = LinkedHashMap<String, String>()

    @Volatile private var handler: Handler? = null
    @Volatile private var facts: SystemFactSnapshot? = null
    private val factsFresh get() = control.facts.fresh
    private val configFresh get() = control.config.fresh
    @Volatile private var current: ModuleProtocol.Config? = null
    private val ready get() = control.ready
    @Volatile private var paused = true
    @Volatile private var emergencyReason: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var channelReady = false
    @Volatile private var lastProgress = 0L
    private var attached = false
    private var hooksInstalled = false
    private lateinit var adapter: FrameworkAdapter
    private var context: Context? = null
    private var systemFacts: SystemFacts? = null
    private var boot = ""
    private var lastInventoryAt = 0L
    private var lastConfigReadAt = -10_000L
    private var lastConfigText: String? = null
    private var acceptedConfig: ModuleProtocol.Config? = null
    private var configuredFor: ModuleProtocol.Config? = null
    private var configuredFacts: SystemFactSnapshot? = null
    private var invalidAtGeneration = -1L
    private var lastRecoveryAt = -1_000L
    private var runningBaseline = false
    private var runningSampleOk = false
    private var stoppedSeeded = false
    private var lastRunningAt = -5_000L
    @Volatile private var protectedPriorities = emptyMap<Int, PriorityGrant>()
    @Volatile private var prioritySampleAt = 0L
    private var prioritySessions = emptyMap<AppKey, Long>()
    private val priorityRefreshPending = HashSet<Int>()
    @Volatile private var priorityFaulted = false
    private val processEpochs = ConcurrentHashMap<Int, Long>()
    private val epochSerial = java.util.concurrent.atomic.AtomicLong()
    private val processEpochFloor = java.util.concurrent.atomic.AtomicLong()
    private val wakeRelations = WakeRelations()
    private var readFailures = 0
    private var roleObserver: Any? = null
    private var roleObserverReady = false
    private var lastRoleAttempt = -30_000L
    private var lastWatchAttempt = -30_000L
    private var packageWatchReady = false
    private var unlockWatchReady = false
    private var networkWatchReady = false
    @Volatile private var controlObserver: FileObserver? = null
    @Volatile private var commandObserver: FileObserver? = null
    private val watchedSettings = HashSet<String>()
    private val factObserversReady: Boolean get() = controlObserver != null && packageWatchReady && unlockWatchReady && networkWatchReady && watchedSettings.containsAll(SystemFacts.WATCHED_SETTINGS)

    @Synchronized fun attach(loader: ClassLoader) {
        if (attached) return
        boot = runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrDefault("")
        // The independent recovery marker is read before any enforcement hook is installed.
        refreshPause()
        adapter = FrameworkAdapter(loader, boot, this)
        val worker = HandlerThread("stop-card-control")
        try {
            worker.start()
            handler = newHandler(worker)
            diagnostics.starting(boot)
            if (!paused && boot.isNotBlank()) adapter.captureServices()
            check(handler!!.post(loop))
            attached = true
        } catch (error: Throwable) {
            paused = true
            control.withdraw()
            handler = null
            queuedWake.set(false)
            runCatching { worker.quit() }
            throw error
        }
    }

    private fun newHandler(worker: HandlerThread): Handler {
        // All messages on this Looper belong to the module, including platform-delivered
        // package/settings/network callbacks and command receipts, not only the tick runnable.
        return object : Handler(worker.looper) {
            override fun dispatchMessage(msg: Message) {
                guardModule({ error ->
                    try { controlFailed(error) }
                    finally {
                        queuedWake.set(false)
                        removeCallbacks(loop)
                        postDelayed(loop, 1_000)
                    }
                }) { super.dispatchMessage(msg) }
            }
        }
    }

    private val wakeTask = Runnable {
        queuedWake.set(false)
        val h = handler ?: return@Runnable
        h.removeCallbacks(loop)
        h.post(loop)
    }

    override fun wake() {
        val h = handler ?: return
        guardModule({ error -> queuedWake.set(false); controlFailed(error) }) {
            if (queuedWake.compareAndSet(false, true)) {
                if (!h.post(wakeTask)) queuedWake.set(false)
            }
        }
    }

    override fun systemRolesChanged() {
        control.invalidateFacts()
        wake()
    }

    private val loop = object : Runnable {
        override fun run() {
            guardModule(::controlFailed) {
                try { tick() }
                catch (e: Throwable) { controlFailed(e) }
                finally {
                    val elapsed = now()
                    lastProgress = elapsed
                    runCatching { updatePriorities() }.onFailure { lastError = "priority:${it.javaClass.simpleName}" }
                    store.maintenance(elapsed)
                    runCatching { state(elapsed) }
                    diagnostics.heartbeat(boot, elapsed, readFailures, paused, current != null, ready)
                }
            }
            guardModule(::controlFailed) {
                val delayMs = if (!paused && (!ready || pendingFacts.isNotEmpty() || policy.hasPendingWork())) 500L else 1_500L
                handler?.postDelayed(this, delayMs)
            }
        }
    }

    private fun controlFailed(error: Throwable) {
        val report = readFailures == 0
        control.invalidateFacts()
        lastError = "control:${error.javaClass.simpleName}"
        readFailures++
        if (readFailures >= 3) diagnostics.recovery = "control_failures"
        policy.unknown()
        if (report) android.util.Log.e("StopCard", "Control loop failed", error)
    }

    private fun tick() {
        val tickGeneration = control.beginTick()
        if (!adapter.bootComplete()) {
            refreshPause()
            control.withdraw()
            diagnostics.taskSource = "booting"
            return
        }
        if (context == null) {
            val thread = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null) ?: return
            val ctx = thread.javaClass.getMethod("getSystemContext").invoke(thread) as Context
            context = ctx
            systemFacts = SystemFacts(ctx)
        }
        if (!factObserversReady && now() - lastWatchAttempt >= 30_000) watchChanges(context!!)
        if (!roleObserverReady && now() - lastRoleAttempt >= 30_000) watchRoles(context!!)
        watchCommandDir()
        refreshPause()
        if (!configFresh || controlObserver == null || current == null || now() - lastConfigReadAt >= 5_000) {
            if (current != null || control.config.begin() != invalidAtGeneration || now() - lastConfigReadAt >= 1_000) readConfig()
        }
        runCatching { refreshRecovery() }.onFailure { diagnostics.recovery = "unavailable" }
        // Persisted primary-user recent tasks and CE package state are loaded on user unlock.
        // Wait until user 0 is unlocked before taking the initial baseline snapshot.
        if (!userUnlocked(context!!)) {
            control.withdraw()
            policy.unknown()
            diagnostics.taskSource = "booting"
            return
        }
        if (!factsFresh || now() - lastInventoryAt >= 30_000) refreshFacts()
        configure()
        // Populate inventory before installing hooks so post-boot activity bursts do not overflow pendingFacts.
        if (!hooksInstalled && !paused && boot.isNotBlank()) {
            adapter.install()
            hooksInstalled = true
        }
        if (factsFresh) {
            repeat(pendingFacts.size) { pendingFacts.poll()?.invoke() }
        }
        if (current == null || boot.isBlank()) {
            control.withdraw()
            policy.unknown()
            return
        }
        adapter.discover()
        if (now() - lastRunningAt >= 5_000) {
            runCatching {
                policy.updateProcessStates(
                    adapter.runningProcessAdjs(),
                    adapter.activeNotificationPackages(),
                    baseline = !runningBaseline,
                )
            }
                .onSuccess {
                    runningBaseline = true
                    runningSampleOk = true
                    if (lastError?.startsWith("running:") == true) lastError = null
                }
                .onFailure {
                    runningSampleOk = false
                    policy.clearIdleCandidates()
                    lastError = "running:${it.javaClass.simpleName}"
                }
            lastRunningAt = now()
        }
        val latest = try { adapter.snapshot() }
        catch (e: Throwable) {
            diagnostics.taskSource = "unknown"
            control.withdraw()
            policy.unknown()
            lastError = "task:${e.javaClass.simpleName}"
            return
        }
        if (lastError?.startsWith("task:") == true) lastError = null
        policy.reconcile(latest)
        if (!stoppedSeeded && runningBaseline && runningSampleOk) {
            policy.seedStopped(checkNotNull(systemFacts).stoppedPackages())
            stoppedSeeded = true
        }
        adapter.reconcileOperations(policy.operationTokens())
        if (coreHooksReady()) control.reconcile(tickGeneration) else control.withdraw()
        diagnostics.taskSource = if (ready) "ok" else "initializing"
        if (!ready) policy.unknown()
        readFailures = 0
        if (ready && lastError?.startsWith("control:") == true) lastError = null
        if (ready) {
            for (ticket in policy.stops()) execute(ticket)
        }
        commands()
    }

    private fun updatePriorities() {
        val old = protectedPriorities
        val enabled = enforcing() && current?.extraKeepAlive == true && priorityHooksReady()
        if (!enabled && old.isEmpty() && priorityRefreshPending.isEmpty() && !priorityFaulted) {
            prioritySessions = emptyMap()
            return
        }
        val views = if (enabled) policy.views().filter { it.cards > 0 && (it.state == "card" || it.state == "visible") } else emptyList()
        val sessions = views.associate { it.app to it.lastActiveAt }
        var next = if (enabled) old.filterValues(::validPriority) else emptyMap()
        try {
            if (enabled && (sessions != prioritySessions || now() - prioritySampleAt >= 5_000)) {
                val inventory = checkNotNull(facts)
                val apps = views.map { it.app }.filter { inventory.groups[it.uid]?.size == 1 }.associateBy { it.packageName }
                val processes = KeepAlivePolicy.candidates(views, adapter.priorityProcesses(apps)).mapNotNull { process ->
                    val rss = runCatching {
                        File("/proc/${process.pid}/status").useLines { lines ->
                            lines.firstOrNull { it.startsWith("VmRSS:") }?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
                        }
                    }.getOrNull() ?: return@mapNotNull null
                    if (process.epoch != processEpoch(process.pid)) null else process.copy(rssKb = rss)
                }
                val memory = android.app.ActivityManager.MemoryInfo()
                context!!.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
                next = KeepAlivePolicy.select(views, processes,
                    MemoryPressure(memory.totalMem / 1024, memory.availMem / 1024, memory.threshold / 1024, memory.lowMemory))
                prioritySessions = sessions
                prioritySampleAt = now()
            }
            if (!enabled) prioritySessions = emptyMap()
            protectedPriorities = next
            priorityRefreshPending.addAll((old.keys + next.keys).filter { pid ->
                old[pid]?.let { it.adj to it.process.epoch } != next[pid]?.let { it.adj to it.process.epoch }
            })
            if (priorityRefreshPending.isNotEmpty()) {
                val retry = adapter.recomputePriority(priorityRefreshPending)
                priorityRefreshPending.clear()
                priorityRefreshPending.addAll(retry)
                check(retry.isEmpty()) { "LMKD priority refresh incomplete" }
            }
            priorityFaulted = false
            if (lastError?.startsWith("priority:") == true) lastError = null
        } catch (error: Throwable) {
            // Sampling or a partial native write can leave the previous score in LMKD.
            protectedPriorities = emptyMap()
            priorityRefreshPending.addAll(old.keys)
            priorityRefreshPending.addAll(next.keys)
            prioritySessions = emptyMap()
            prioritySampleAt = 0
            priorityFaulted = true
            throw error
        }
    }

    private fun priorityHooksReady() = !priorityFaulted && KeepAlivePolicy.hooksReady(adapter::installed)
    private fun validPriority(grant: PriorityGrant): Boolean = facts?.apps?.get(grant.process.app.packageName) == grant.process.app &&
        processEpoch(grant.process.pid) == grant.process.epoch && policy.hasCard(grant.process.app)

    private fun readConfig() {
        val reading = control.config.begin()
        lastConfigReadAt = now()
        val text = store.control(ModuleProtocol.CONFIG)
        if (text == lastConfigText && current != null) {
            control.config.complete(reading)
            return
        }
        val parsed = text?.let(ModuleProtocol.Config::fromJson)
        if (control.config.begin() != reading) return
        if (parsed == null || parsed.selfPackage != SELF || parsed.userId != 0) {
            current = null
            lastConfigText = null
            control.invalidateConfig()
            invalidAtGeneration = reading + 1
            policy.unknown()
            lastError = if (text == null) "configuration_missing" else "configuration_invalid"
            return
        }
        val previous = acceptedConfig
        if (previous != null && (parsed.configGeneration < previous.configGeneration ||
                (parsed.configGeneration == previous.configGeneration && parsed != previous))) {
            current = null
            control.invalidateConfig()
            invalidAtGeneration = reading + 1
            policy.unknown()
            lastError = "configuration_stale"
            return
        }
        if (current != null && current != parsed) control.withdraw()
        current = parsed
        acceptedConfig = parsed
        lastConfigText = text
        control.config.complete(reading)
        if (lastError?.startsWith("configuration_") == true) lastError = null
    }

    private fun configure() {
        val c = current ?: return
        val inventory = facts ?: return
        if (configuredFor === c && configuredFacts === inventory) return
        policy.configure(AccessRule(
            enabled = c.enabled,
            observe = c.observeOnly || !channelReady,
            generation = c.configGeneration,
            reviewMs = c.reviewMs,
            hiddenReviewMs = c.recentVisibleMs,
            stopIdleBackground = c.stopIdleBackground,
            exceptions = c.exceptionIdentities.filterTo(HashSet()) { inventory.apps[it.packageName] == it },
            essential = inventory.essential,
        ))
        configuredFor = c
        configuredFacts = inventory
    }

    private fun refreshFacts() {
        val reading = control.facts.begin()
        val inventory = systemFacts?.read() ?: return
        if (control.facts.begin() != reading) return
        if (facts == inventory) {
            lastInventoryAt = now()
            control.facts.complete(reading)
            return
        }
        if (facts != null) control.withdraw()
        channelReady = BuildConfig.MODULE_SIGNER_SHA256.isNotEmpty() &&
            inventory.apps[SELF]?.let { it.userId == 0 && it.uid >= 10000 && it.signer == BuildConfig.MODULE_SIGNER_SHA256 } == true
        facts = inventory
        wakeRelations.retain(inventory.apps)
        policy.setApps(inventory.apps.values)
        adapter.identities(inventory.launcherUids, inventory.systemUiUid, inventory.providers)
        lastInventoryAt = now()
        control.facts.complete(reading)
    }

    private fun refreshRecovery() {
        val elapsed = now()
        if (elapsed - lastRecoveryAt < 1_000) return
        lastRecoveryAt = elapsed
        val text = store.control(ModuleProtocol.RECOVERY_STATE, 16 * 1024)
        val state = text?.let { runCatching { JSONObject(it) }.getOrNull() }
        val watching = state != null && state.opt("protocol") == ModuleProtocol.VERSION && state.optString("boot") == boot && state.optString("status") == "watching" &&
            elapsed - state.optLong("elapsed", -60_000) in 0..20_000
        diagnostics.recovery = if (watching) "watching" else if (text == null) "not_installed" else "stale_or_paused"
    }

    private fun coreHooksReady() = CORE.all(adapter::installed)
    private fun enforcing(): Boolean = now() - lastProgress in 0..5_000 && configFresh && factsFresh && ready && !paused &&
        channelReady && current?.let { it.enabled && !it.observeOnly } == true

    private fun execute(ticket: StopTicket, command: ModuleProtocol.Command? = null): String {
        val c = current ?: return "configuration_missing"
        if (c.observeOnly || !channelReady) {
            diagnostics.observations++
            policy.completed(ticket, false, true)
            store.event(ticket.app.packageName, "observe", ticket.reason)
            return "observed"
        }
        try {
            // The control loop already reconciled tasks. Recheck the target identity, current
            // config, pause and in-memory permission; Android owns the force-stop transaction.
            if (command == null) refreshStopControl()
            command?.let { commandIssue(it) }?.let { return it }
            if (!enforcing()) return "canceled"
            val group = facts?.groups?.get(ticket.app.uid) ?: return "identity_unknown"
            val system = systemFacts ?: return "identity_unknown"
            if (ticket.app.packageName !in group || facts?.apps?.get(ticket.app.packageName) != ticket.app ||
                system.currentGroup(ticket.app.uid) != group ||
                group.any { pkg -> facts?.apps?.get(pkg)?.let { system.currentIdentity(pkg) == it } != true })
                return "identity_unknown"
            if (command == null && ticket.reason == "unlicensed_running") {
                val liveAdjs = adapter.runningProcessAdjs()
                val liveNotifications = adapter.refreshActiveNotificationPackages()
                if (!policy.recheckIdleGroup(ticket, group, liveAdjs, liveNotifications)) return "canceled"
            }
            when (policy.checkStop(ticket, group)) {
                PermissionPolicy.StopCheck.CANCELED -> return "canceled"
                PermissionPolicy.StopCheck.PROTECTED -> {
                    policy.completed(ticket, false, false)
                    store.event(ticket.app.packageName, "blocked", "shared_uid_or_role")
                    return "protected"
                }
                PermissionPolicy.StopCheck.VALID -> Unit
            }
            inFlight.set(InFlight(ticket, command))
            val committed = try { adapter.forceStop(ticket) } finally { inFlight.remove() }
            if (!committed) return command?.let { commandIssue(it) } ?: "canceled"
            // Android owns teardown and notification cleanup. A later open has its own revision;
            // no additional notification clear is queued against it here.
            policy.completed(ticket, true, false)
            diagnostics.stops++
            store.event(ticket.app.packageName, if (ticket.reason == "user_closed") "card_removed" else ticket.reason, "force_stopped")
            return "stopped"
        } catch (e: Throwable) {
            policy.completed(ticket, false, false)
            store.event(ticket.app.packageName, "error", "stop:${rootCause(e).javaClass.simpleName}")
            return "failed"
        }
    }

    override fun stopGuard(packageName: String): Boolean = inFlight.get()?.let { attempt ->
        val ticket = attempt.ticket
        ticket.app.packageName == packageName && current?.configGeneration == ticket.configGeneration && enforcing() &&
            (attempt.command == null || commandIssue(attempt.command) == null) &&
            facts?.groups?.get(ticket.app.uid)?.let { group -> policy.valid(ticket, group) } == true && enforcing()
    } == true

    override fun launch(fact: LaunchFact) {
        if (fact.target.uid >= 0 && fact.target.uid / 100000 != 0) return
        if (defer(fact.target.packageName, fact.target.uid) {
                policy.starting(fact.target.packageName, snapshotSeq = fact.target.snapshotSeq)
            }) return
        policy.starting(fact.target.packageName, snapshotSeq = fact.target.snapshotSeq)
        val target = CallTarget(fact.target.packageName, fact.component, EntryKind.ACTIVITY)
        val source = fact.source
        if (fact.evidence == null && source != null && operationCaller(source.uid) && source.packageName != target.packageName && fact.component.isNotBlank()) {
            if (!policy.beginLaunch(source.packageName, source.token, fact.target.token, target)) {
                policy.unknown()
                control.withdraw()
            }
        }
    }

    override fun launched(fact: LaunchFact, success: Boolean, originalToken: String?): Boolean {
        val target = fact.target
        fun opened() {
            if (success) policy.opened(target.packageName, target.task, fact.evidence ?: OpenSource.ACTIVITY,
                snapshotSeq = target.snapshotSeq, eligible = target.eligible)
        }
        val deferred = defer(target.packageName, target.uid, ::opened)
        val tracked = synchronized(policy) {
            if (!deferred) opened()
            policy.completeLaunch(originalToken ?: target.token, target.token, success && !deferred)
        }
        wake()
        return tracked
    }

    override fun window(fact: ActivityFact) {
        if (fact.uid / 100000 != 0) return
        // Teardown produced by our own native stop is not a new user decision. A concurrent open
        // on another thread still changes the revision checked before the native call.
        if (!fact.visible && inFlight.get()?.ticket?.app?.packageName == fact.packageName) { wake(); return }
        if (defer(fact.packageName, fact.uid) { window(fact) }) return
        policy.visible(fact.packageName, fact.task, fact.visible, token = fact.token, snapshotSeq = fact.snapshotSeq, eligible = fact.eligible)
        wake()
    }

    override fun removed(task: TaskKey, owner: String?, userClosed: Boolean, snapshotSeq: Long) {
        if (task.userId != 0) return
        if (!userClosed && inFlight.get()?.ticket?.app?.packageName == owner) { wake(); return }
        if (defer(owner) { removed(task, owner, userClosed, snapshotSeq) }) return
        policy.removed(task, owner, userClosed, snapshotSeq = snapshotSeq)
        wake()
    }

    override fun taskClosed(fact: TaskCloseFact) {
        if (fact.task.userId != 0) return
        if (defer(fact.owner) { taskClosed(fact) }) return
        policy.removed(fact.task, fact.owner, true, snapshotSeq = fact.snapshotSeq)
        wake()
    }

    override fun activityFinished(token: String) {
        if (policy.activityFinished(token)) wake()
    }

    override fun entry(userId: Int, target: CallTarget, sourceUid: Int, sourcePackage: String?, observed: Boolean, systemEntry: SystemEntry?): EntryDecision {
        val callerPackage = sourcePackage ?: facts?.groups?.get(sourceUid)?.singleOrNull()
        val caller = callerPackage?.let { facts?.apps?.get(it) }?.takeIf { it.uid == sourceUid && it.userId == 0 }
        // Track native bindings even while paused, so resume retains live system callbacks.
        val platformCaller = caller?.packageName == "android" && caller.uid == 1000
        val binding = (systemEntry == SystemEntry.VPN_BINDING || systemEntry == SystemEntry.SYSTEM_BINDING) && ready && factsFresh &&
            (caller?.packageName == "com.android.systemui" || platformCaller)
        val widget = systemEntry == SystemEntry.WIDGET_BROADCAST && platformCaller && target.kind == EntryKind.BROADCAST
        if (userId == 0 && caller != null && (binding || widget) && facts?.essential?.get(target.packageName)?.contains("system_package") != true) {
            if ((binding || policy.flowForCall(caller, target) == null) &&
                policy.beginFlow(caller.packageName, null, target, systemBinding = binding) == null) {
                control.withdraw()
                policy.unknown()
                wake()
                return EntryDecision(true, "binding_tracking_unknown")
            }
            // A widget or VPN can become active immediately before its first callback/bind.
            // Refresh its role before restricting startup dependencies.
            if (systemEntry.refreshRoles(facts?.essential?.containsKey(target.packageName) == true))
                systemRolesChanged()
        }
        if (!ready || !factsFresh || paused) return EntryDecision(true, "initializing_or_paused")
        var result = policy.entry(userId, target, caller = caller)
        if (userId == 0 && result.reason != "essential" && caller != null && operationCaller(caller.uid) && target.kind in FLOW_KINDS) {
            val systemDependency = caller.packageName == target.packageName && policy.systemBound(caller) &&
                target.kind != EntryKind.BROADCAST
            val flow = policy.flowFor(caller.packageName)
            if ((policy.hasSession(caller) || systemDependency || observed) &&
                    (caller.packageName != target.packageName || flow != null || systemDependency)) {
                if (flow == null || !policy.extendFlow(flow, caller.packageName, target)) {
                    if (policy.beginFlow(caller.packageName, null, target, observed = true,
                            systemDependency = systemDependency) == null) {
                        policy.unknown(); control.withdraw(); wake()
                        return EntryDecision(true, "operation_tracking_unknown")
                    }
                }
                result = policy.entry(userId, target, caller = caller)
            }
        }
        if (result.allow && result.reason == "caller_unknown_or_system" && policy.isRestricted(target.packageName)) {
            policy.reviewLater(target.packageName)
            wake()
        } else if (result.allow && userId == 0 && target.kind != EntryKind.ACTIVITY &&
            !policy.isRestricted(target.packageName) &&
            (caller == null || caller.packageName != target.packageName) &&
            policy.hasIdleCandidate(target.packageName)) {
            policy.backgroundActivity(target.packageName)
        }
        recordDecision(target, result, caller)
        // A notification from the target itself proves running state. A proxy notification does
        // not prove that the target process is alive, and cannot start an initialization sweep.
        if (result.wouldBlock && target.kind == EntryKind.NOTIFICATION && facts?.apps?.get(target.packageName)?.uid == sourceUid) {
            policy.runningWithoutPermission(target.packageName)
            wake()
        }
        return if (enforcing()) result else EntryDecision(true, "observing", result.wouldBlock)
    }

    override fun binding(token: String, source: String?, target: CallTarget, added: Boolean): Boolean {
        val changed = if (added) source?.let { facts?.apps?.get(it) }?.let { policy.bindingStarted(token, it, target) } == true
            else policy.unbind(token)
        if (changed) wake()
        return added && changed
    }

    override fun component(token: String, source: String?, target: CallTarget, added: Boolean): Boolean {
        if (!added) {
            if (policy.componentRemoved(token)) wake()
            return false
        }
        val caller = source?.let { facts?.apps?.get(it) } ?: return false
        val tracked = policy.componentStarted(token, caller, target)
        if (tracked) wake()
        return tracked
    }

    override fun widgetRemoving(packageName: String) {
        policy.widgetRemoving(packageName)
        systemRolesChanged()
    }

    override fun widgetQueued(token: String, target: CallTarget): Boolean {
        val caller = facts?.apps?.get("android")?.takeIf { it.uid == 1000 } ?: return false
        val tracked = policy.widgetQueued(token, caller, target)
        wake()
        return tracked
    }

    override fun notificationPosted(packageName: String) {
        policy.notificationPosted(packageName)
    }

    override fun fault(capability: String, cause: Throwable) {
        val error = "$capability:${cause.javaClass.simpleName}"
        lastError = error
        if (capability in CORE) {
            control.withdraw()
            policy.unknown()
        }
        logLimited(SELF, "error", error)
        wake()
    }

    override fun hasPriorities() = protectedPriorities.isNotEmpty()

    override fun priority(pid: Int, uid: Int, nativeAdj: Int): Int {
        if (nativeAdj !in 900..999 || !enforcing() || current?.extraKeepAlive != true ||
            now() - prioritySampleAt !in 0..10_000 || !priorityHooksReady()) return nativeAdj
        val grant = protectedPriorities[pid]?.takeIf { it.process.app.uid == uid && validPriority(it) }
        return KeepAlivePolicy.adjust(nativeAdj, grant)
    }

    override fun processChanged(pid: Int) {
        if (pid <= 0) return
        processEpochs.merge(pid, epochSerial.incrementAndGet()) { previous, next -> maxOf(previous, next) }
        if (processEpochs.size > 4096) {
            val floor = epochSerial.incrementAndGet()
            processEpochFloor.accumulateAndGet(floor) { previous, next -> maxOf(previous, next) }
            processEpochs.entries.removeAll { it.value < floor }
            wake()
        }
    }

    override fun processEpoch(pid: Int): Long = maxOf(processEpochFloor.get(), processEpochs[pid] ?: 0)

    override fun processStart(packageName: String, uid: Int, processName: String, hostingType: String,
        component: String?, sourceUid: Int, sourcePackage: String?): EntryDecision {
        val hosting = ProcessHosting.of(hostingType)
        if (hosting == ProcessHosting.ACTIVITY)
            return EntryDecision(true, "android_activity")
        val inventory = facts ?: return EntryDecision(true, "unknown_identity")
        val identity = inventory.apps[packageName]?.takeIf { it.uid == uid } ?: return EntryDecision(true, "unknown_identity")
        if (processName.isBlank() || hosting != ProcessHosting.BACKGROUND)
            return EntryDecision(true, "unknown_hosting")
        // A native process can host several packages. One permitted member prevents a partial veto.
        if (policy.sharedUidBlocksEntry(identity, inventory.groups[uid].orEmpty()))
            return EntryDecision(true, "shared_uid_protected")
        return entry(identity.userId, CallTarget(packageName, component, EntryKind.PROCESS), sourceUid, sourcePackage)
    }

    override fun processStarted(packageName: String, uid: Int) {
        if (uid / 100000 != 0) return
        val review = ready
        fun observedStart() {
            if (policy.isRestricted(packageName)) policy.reviewLater(packageName)
            policy.runningWithoutPermission(packageName)
        }
        if (defer(packageName, uid) { if (review) observedStart(); wake() }) return
        if (review) observedStart()
        wake()
    }

    private fun commands() {
        if (current == null) return
        for ((file, text) in store.commands()) {
            val command = ModuleProtocol.Command.fromJson(text)
            val id = command?.id?.toString() ?: file.nameWithoutExtension
            val reason = if (command == null) "invalid" else commandIssue(command)
                ?: "already_processed".takeIf { commandResults.containsKey(id) }
            if (reason != null) commandResults[id] = reason
            else if (command!!.clearLog) {
                commandResults[id] = "clearing"
                store.clearEvents { success -> handler?.post { commandResults[id] = if (success) "cleared" else "failed" } }
            }
            else {
                refreshStopControl()
                val identities = command.identities.associateBy { it.packageName }
                val outcomes = LinkedHashMap<String, String>()
                for (pkg in command.stop.distinct()) {
                    val issue = batchIssue(command)
                    if (issue != null) {
                        outcomes["<batch>"] = issue
                        break
                    }
                    val identity = identities[pkg]
                    val ticket = policy.manual(pkg)
                    outcomes[pkg] = when {
                        identity == null || facts?.apps?.get(pkg) != identity -> "installation_changed"
                        ticket == null -> "protected"
                        ticket.app != identity -> "installation_changed"
                        else -> execute(ticket, command)
                    }
                    val remainingIssue = batchIssue(command)
                    if (remainingIssue != null) {
                        outcomes["<batch>"] = remainingIssue
                        break
                    }
                }
                commandResults[id] = ModuleProtocol.batchReceipt(outcomes)
            }
            file.delete()
            while (commandResults.size > 64) commandResults.remove(commandResults.keys.first())
        }
    }

    private fun refreshStopControl() {
        readConfig()
        configure()
        refreshPause()
    }

    private fun batchIssue(command: ModuleProtocol.Command): String? = try {
        if (!configFresh || !store.configUnchanged()) {
            readConfig()
            configure()
        }
        refreshPause()
        commandIssue(command)
    } catch (failure: Throwable) {
        // Preserve partial receipts and never resubmit completed targets after an I/O failure.
        control.invalidateConfig()
        controlFailed(failure)
        "configuration_missing"
    }

    private fun refreshPause() {
        val pauseGeneration = control.beginTick()
        val (diskPaused, emergency) = store.pauseState()
        emergencyReason = emergency
        if (diskPaused || control.beginTick() == pauseGeneration) {
            paused = diskPaused
            policy.pause(diskPaused)
        }
    }

    private fun commandIssue(command: ModuleProtocol.Command): String? = when {
        current?.configGeneration != command.configGeneration -> "stale_generation"
        !command.isCurrent(boot, now(), System.currentTimeMillis()) -> "expired"
        !command.clearLog && !enforcing() -> "observe_or_paused"
        else -> null
    }

    private fun state(elapsed: Long) {
        if (!diagnostics.shouldSampleState(elapsed)) return
        diagnostics.state(
            elapsed = elapsed,
            boot = boot,
            config = current,
            configFresh = configFresh,
            ready = ready,
            paused = paused,
            channelReady = channelReady,
            lastError = lastError,
            emergency = emergencyReason,
            factsFresh = factsFresh,
            facts = facts,
            runningSampleOk = runningSampleOk,
            views = policy.views(),
            flows = policy.flowDetails(),
            hooks = adapter.report(),
            roleObserverReady = roleObserverReady,
            factObserversReady = factObserversReady,
            commandResults = commandResults,
            keepAliveActive = enforcing() && current?.extraKeepAlive == true && priorityHooksReady(),
            priorityFaulted = priorityFaulted,
            pendingPriorities = priorityRefreshPending.size,
            priorities = protectedPriorities.values,
            wakeRelations = wakeRelations.views(),
        )
    }

    private fun watchCommandDir() {
        if (commandObserver != null || !File(ModuleProtocol.COMMAND_DIR).isDirectory) return
        runCatching {
            lateinit var observer: ModuleFileObserver
            observer = ModuleFileObserver(ModuleProtocol.COMMAND_DIR,
                FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or OBSERVER_LOST,
                ::controlFailed) { event, path ->
                    if (event and OBSERVER_LOST != 0 && commandObserver === observer) {
                        observer.stopWatching()
                        commandObserver = null
                        wake()
                    } else if (path?.endsWith(".json") == true) wake()
            }
            commandObserver = observer
            observer.startWatching()
        }.onFailure { commandObserver = null }
    }

    private fun watchChanges(ctx: Context) {
        val h = handler ?: return
        lastWatchAttempt = now()
        fun dirty() = systemRolesChanged()
        // Cancel native stop tickets as soon as root replaces config or creates a pause marker.
        // The callback changes memory only. Resume still needs the worker's full marker check.
        if (controlObserver == null && File(ModuleProtocol.DIR).isDirectory) runCatching {
            lateinit var observer: ModuleFileObserver
            observer = ModuleFileObserver(ModuleProtocol.DIR,
                FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.DELETE or FileObserver.MOVED_FROM or
                    FileObserver.CLOSE_WRITE or OBSERVER_LOST,
                ::controlFailed) { event, path ->
                    if (event and OBSERVER_LOST != 0 && controlObserver === observer) {
                        observer.stopWatching()
                        controlObserver = null
                        control.invalidateConfig()
                        dirty()
                    }
                    if (path == "config.json") { control.invalidateConfig(); wake() }
                    if (path == "commands") wake()
                    if (path == "paused" || path == "emergency_disabled") {
                        if (event and (FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE) != 0) {
                            paused = true
                            policy.pause(true)
                        }
                        control.withdraw()
                        wake()
                    }
            }
            controlObserver = observer
            observer.startWatching()
        }.onFailure {
            controlObserver = null
            lastError = "control_observer:${it.javaClass.simpleName}"
        }
        runCatching {
            if (!packageWatchReady) {
                val packages = IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED); addAction(Intent.ACTION_PACKAGE_CHANGED)
                    addDataScheme("package")
                }
                ctx.registerReceiver(object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { dirty() } }, packages, null, h)
                packageWatchReady = true
            }
        }.onFailure { lastError = "package_observer:${it.javaClass.simpleName}" }
        runCatching {
            if (!unlockWatchReady) {
                ctx.registerReceiver(object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) { dirty() } },
                    IntentFilter(Intent.ACTION_USER_UNLOCKED), null, h)
                unlockWatchReady = true
            }
        }.onFailure { lastError = "unlock_observer:${it.javaClass.simpleName}" }
        var settings: ContentObserver? = null
        for (setting in SystemFacts.WATCHED_SETTINGS) runCatching {
            if (setting !in watchedSettings) {
                if (settings == null) settings = object : ContentObserver(h) { override fun onChange(selfChange: Boolean) { dirty() } }
                ctx.contentResolver.registerContentObserver(Settings.Secure.getUriFor(setting), false, checkNotNull(settings))
                watchedSettings += setting
            }
        }.onFailure { lastError = "settings_observer:${it.javaClass.simpleName}" }
        runCatching {
            if (networkWatchReady) return@runCatching
            registerVpnObserver(ctx, h, ::dirty)
            networkWatchReady = true
        }.onFailure { lastError = "network_observer:${it.javaClass.simpleName}" }
        if (factObserversReady && lastError?.let {
            it.startsWith("control_observer:") || it.startsWith("package_observer:") ||
                it.startsWith("unlock_observer:") || it.startsWith("settings_observer:") || it.startsWith("network_observer:")
        } == true) lastError = null
    }

    // This callback runs with system_server's UID and system context, outside the controller APK.
    @android.annotation.SuppressLint("MissingPermission")
    private fun registerVpnObserver(ctx: Context, handler: Handler, dirty: () -> Unit) {
        check(android.os.Process.myUid() == 1000)
        val networks = ctx.getSystemService(ConnectivityManager::class.java) ?: error("No network service")
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        networks.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { dirty() }
            override fun onLost(network: Network) { dirty() }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { dirty() }
        }, handler)
    }

    private fun userUnlocked(ctx: Context): Boolean =
        ctx.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    private fun watchRoles(ctx: Context) {
        lastRoleAttempt = now()
        // Use the listener's direct executor to withdraw permission before scheduling the slow
        // role refresh. Callback delivery never queries Android or waits on the control worker.
        runCatching {
            val manager = ctx.getSystemService(android.app.role.RoleManager::class.java) ?: error("No role manager")
            val type = Class.forName("android.app.role.OnRoleHoldersChangedListener")
            val observer = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
                when (method.name) {
                    "onRoleHoldersChanged" -> { systemRolesChanged(); null }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "toString" -> "StopCardRoleListener"
                    else -> null
                }
            }
            val userClass = android.os.UserHandle::class.java
            val all = userClass.getField("ALL").get(null)
            manager.javaClass.getMethod("addOnRoleHoldersChangedListenerAsUser", java.util.concurrent.Executor::class.java, type, userClass)
                .invoke(manager, java.util.concurrent.Executor { guardModule(::controlFailed) { it.run() } }, observer, all)
            roleObserver = observer
            roleObserverReady = true
            if (lastError?.startsWith("role_observer:") == true) lastError = null
        }.onFailure { roleObserverReady = false; lastError = "role_observer:${rootCause(it).javaClass.simpleName}" }
    }

    private fun defer(pkg: String? = null, uid: Int? = null, action: () -> Unit): Boolean {
        fun matches() = pkg == null || facts?.apps?.get(pkg)?.let { uid == null || uid < 0 || it.uid == uid } == true
        if (facts != null && matches()) return false
        // An app can open before its install broadcast is processed. Retain the event until its
        // real identity is loaded, then discard it if it belongs to an old installation/UID.
        control.invalidateFacts()
        if (!pendingFacts.offer { if (matches()) action() }) logLimited(SELF, "error", "pending_events_full")
        wake()
        return true
    }
    private fun recordDecision(target: CallTarget, result: EntryDecision, caller: AppKey?) {
        val closed = policy.isRestricted(target.packageName)
        if (closed && caller != null && caller.uid >= 10000) facts?.apps?.get(target.packageName)?.let {
            wakeRelations.record(caller, it, target, !result.allow && enforcing(), now())
        }
        if (result.wouldBlock) logLimited(target.packageName, if (result.allow || !enforcing()) "observe" else "blocked",
            "${target.kind.name.lowercase()}:${result.reason}; from=${caller?.packageName ?: "unknown_or_system"}; component=${target.component.orEmpty()}")
    }
    private fun logLimited(pkg: String, reason: String, detail: String) {
        val key = "$pkg:$reason:${detail.substringBefore(':')}"
        val at = now()
        if (eventTimes.allowEvent(key, at)) store.event(pkg, reason, detail)
        if (eventTimes.size > 4_096) eventTimes.clear()
    }
    private fun rootCause(error: Throwable): Throwable = error.cause?.let { rootCause(it) } ?: error
    private fun operationCaller(uid: Int): Boolean = uid >= 10000 && uid != facts?.systemUiUid && uid !in facts?.homeUids.orEmpty()
    private fun now() = SystemClock.elapsedRealtime()
    private const val SELF = "io.github.user4ooksk.stopcard"
    private val OBSERVER_LOST = FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
    private val FLOW_KINDS = setOf(EntryKind.SERVICE, EntryKind.BIND, EntryKind.PROVIDER, EntryKind.BROADCAST)
    private val CORE = setOf("task_add", "task_remove", "user_task_close", "activity", "window_true", "force_stop", "force_stop_commit")
}

internal fun ConcurrentHashMap<String, Long>.allowEvent(key: String, at: Long): Boolean {
    var emit = false
    compute(key) { _, previous ->
        if (previous == null || at - previous >= 1_000) {
            emit = true
            at
        } else previous
    }
    return emit
}
