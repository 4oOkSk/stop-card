package io.github.user4ooksk.stopcard.module

import io.github.user4ooksk.stopcard.policy.*

data class HookCapability(val status: String, val methods: List<String> = emptyList(), val detail: String = "") {
    val methodsText = methods.joinToString("\n").take(4096)
}
data class ActivityFact(val token: String, val packageName: String, val uid: Int, val task: TaskKey?, val visible: Boolean,
    val snapshotSeq: Long = 0, val eligible: Boolean? = null)
data class TaskCloseFact(val task: TaskKey, val owner: String, val snapshotSeq: Long = 0)
enum class SystemEntry {
    VPN_BINDING, SYSTEM_BINDING, WIDGET_BROADCAST;

    internal fun refreshRoles(alreadyProtected: Boolean) =
        this == WIDGET_BROADCAST || this == VPN_BINDING && !alreadyProtected
}
data class LaunchFact(
    val source: ActivityFact?,
    val target: ActivityFact,
    val component: String,
    val evidence: OpenSource?,
)

/** Implementations must use memory or enqueue bounded work. Hooks must not wait for the worker. */
interface FrameworkCallbacks {
    fun wake()
    fun systemRolesChanged()
    fun launch(fact: LaunchFact)
    fun launched(fact: LaunchFact, success: Boolean, originalToken: String? = null): Boolean
    fun window(fact: ActivityFact)
    fun removed(task: TaskKey, owner: String?, userClosed: Boolean, snapshotSeq: Long)
    fun taskClosed(fact: TaskCloseFact)
    fun activityFinished(token: String)
    fun entry(userId: Int, target: CallTarget, sourceUid: Int = -1, sourcePackage: String? = null, observed: Boolean = false, systemEntry: SystemEntry? = null): EntryDecision
    fun binding(token: String, source: String?, target: CallTarget, added: Boolean): Boolean
    fun component(token: String, source: String?, target: CallTarget, added: Boolean): Boolean
    fun widgetRemoving(packageName: String)
    fun widgetQueued(token: String, target: CallTarget): Boolean
    fun notificationPosted(packageName: String)
    fun fault(capability: String, cause: Throwable)
    fun stopGuard(packageName: String): Boolean
    fun hasPriorities(): Boolean
    fun priority(pid: Int, uid: Int, nativeAdj: Int): Int
    fun processEpoch(pid: Int): Long
    fun processChanged(pid: Int)
    fun processStarted(packageName: String, uid: Int)
    fun processStart(packageName: String, uid: Int, processName: String, hostingType: String,
        component: String?, sourceUid: Int, sourcePackage: String?): EntryDecision
}

/** Coordinates the native services and exposes bounded snapshots to the control worker. */
class FrameworkAdapter(private val loader: ClassLoader, boot: String, sink: FrameworkCallbacks) {
    private val reflection = FrameworkReflection(loader, sink)
    private val lifetimes = OperationLifetimes()
    private val processes = ProcessPriorityHooks(reflection, sink)
    private val tasks = TaskWindowHooks(reflection, boot, sink, lifetimes, processes::trustedSystemUi)
    private val components = BackgroundComponentHooks(reflection, sink, lifetimes, processes::trustedSystemUi,
        tasks::recentsCaller, tasks::launcherCaller)

    fun report(): Map<String, HookCapability> = reflection.capabilities.toSortedMap()
    fun installed(name: String): Boolean = reflection.capabilities[name]?.status == "installed"

    fun bootComplete(): Boolean {
        // sys.boot_completed survives a system_server restart. Never initialize context services
        // until this process has finished its own boot phases; premature lookups cache nulls.
        val type = Class.forName("com.android.server.SystemServiceManager", false, loader)
        val registry = Class.forName("com.android.server.LocalServices", false, loader)
        val manager = registry.getMethod("getService", Class::class.java).invoke(null, type) ?: return false
        return type.getMethod("isBootCompleted").invoke(manager) == true
    }

    fun identities(launchers: Set<Int>, systemUi: Int, authorities: Map<String, Triple<String, Int, String>>) {
        tasks.launcherUids = launchers
        processes.systemUiUid = systemUi
        components.providers = authorities
    }

    /** Constructors only capture service references. Install policy hooks after boot. */
    fun captureServices() {
        reflection.captureClass("com.android.server.wm.ActivityTaskManagerService", "capture_ActivityTaskManagerService") { tasks.atm = it }
        reflection.captureClass("com.android.server.wm.RecentTasks", "capture_RecentTasks") { tasks.recent = it }
        reflection.captureClass("com.android.server.am.ActivityManagerService", "system_ready") { processes.ams = it }
        reflection.captureClass("com.android.server.notification.NotificationManagerService", "notification_service") { components.nms = it }
    }

    fun install() {
        if (reflection.capabilities["system_ready"] == null) captureServices()
        tasks.install()
        components.install()
        processes.install()
    }

    fun discover() {
        fun singleton(type: String, name: String): Any? = Class.forName(type, false, loader)
            .getDeclaredMethod(name).apply { isAccessible = true }.invoke(null)
        if (processes.ams == null) processes.ams = singleton("android.app.ActivityManager", "getService")
        if (tasks.atm == null) tasks.atm = singleton("android.app.ActivityTaskManager", "getService")
        if (tasks.recent == null) tasks.recent = tasks.atm?.let { reflection.field(it, "mRecentTasks") }
        if (components.nms == null) components.nms = singleton("android.app.NotificationManager", "getService")
            ?.let { reflection.field(it, "this\$0") }
        processes.discover()
        components.refreshNotificationIntents()
    }

    fun snapshot(): WorldSnapshot = tasks.snapshot()
    internal fun removalFact(task: Any): TaskCloseFact? = tasks.removalFact(task)
    internal fun taskFact(task: Any, recents: Any?): TaskFact? = tasks.taskFact(task, recents)

    fun forceStop(ticket: StopTicket): Boolean = processes.forceStop(ticket)
    fun priorityProcesses(apps: Map<String, AppKey>): List<PriorityProcess> = processes.priorityProcesses(apps)
    fun recomputePriority(changedPids: Set<Int>): Set<Int> = processes.recomputePriority(changedPids)
    fun runningProcessAdjs(): Map<String, Int> = processes.runningProcessAdjs()
    fun activeNotificationPackages(): Set<String>? = components.activeNotificationPackages()
    fun refreshActiveNotificationPackages(): Set<String>? {
        components.refreshNotificationIntents(force = true)
        return components.activeNotificationPackages()
    }

    fun reconcileOperations(tracked: Set<String>) {
        lifetimes.prune(tracked)
        if (tracked.isEmpty()) return
        tasks.reconcileActivities(tracked)
        components.reconcileOperations(checkNotNull(processes.ams), tracked)
    }
}
