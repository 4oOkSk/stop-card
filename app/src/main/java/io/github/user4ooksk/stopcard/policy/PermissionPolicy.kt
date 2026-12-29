package io.github.user4ooksk.stopcard.policy

import io.github.user4ooksk.stopcard.policy.OperationState.Flow
import io.github.user4ooksk.stopcard.policy.OperationState.Grant

/** Facts have framework provenance. Intent extras never create an [OpenSource]. */
enum class OpenSource { LAUNCHER, RECENTS, NOTIFICATION, ACTIVITY }
enum class EntryKind { ACTIVITY, SERVICE, BIND, BROADCAST, PROVIDER, JOB, ALARM, PENDING_INTENT, PROCESS, NOTIFICATION }

enum class ProcessHosting {
    ACTIVITY, BACKGROUND, UNKNOWN;
    companion object {
        fun of(type: String): ProcessHosting = when (type) {
            "activity", "top-activity", "next-activity", "next-top-activity" -> ACTIVITY
            "service", "started-service", "bound-service", "broadcast", "content provider", "restart" -> BACKGROUND
            else -> UNKNOWN
        }
    }
}

data class AppKey(
    val userId: Int,
    val packageName: String,
    val uid: Int,
    val installedAt: Long,
    val signer: String,
)

data class TaskKey(val userId: Int, val taskId: Int, val boot: String)

data class TaskFact(
    val key: TaskKey,
    val owner: String,
    val participants: Set<String>,
    val visiblePackages: Set<String>,
    val eligible: Boolean,
)

data class WorldSnapshot(
    val tasks: List<TaskFact>,
    val visiblePackages: Set<String>,
    val complete: Boolean,
    val boot: String,
    val userId: Int = 0,
    val windows: Map<String, String>? = null,
    val snapshotSeq: Long = 0,
)

data class AccessRule(
    val enabled: Boolean = false,
    val observe: Boolean = true,
    val generation: Long = 0,
    val reviewMs: Long = 500,
    val hiddenReviewMs: Long = 30_000,
    val stopIdleBackground: Boolean = false,
    val exceptions: Set<AppKey> = emptySet(),
    val essential: Map<String, Set<String>> = emptyMap(),
)

data class CallTarget(val packageName: String, val component: String? = null, val kind: EntryKind)
data class EntryDecision(val allow: Boolean, val reason: String, val wouldBlock: Boolean = false)
data class StopTicket(val app: AppKey, val revision: Long, val configGeneration: Long, val reason: String)

data class PermissionView(
    val app: AppKey,
    val cards: Int,
    val visible: Boolean,
    val flows: Int,
    val state: String,
    val reasons: Set<String>,
    val stopAt: Long?,
    val running: Boolean = false,
    val lastActiveAt: Long = 0,
    val hasNotification: Boolean = false,
)

/**
 * One policy for cards, system entries, notifications and force-stop. All times are monotonic.
 *
 * Framework hooks only update in-memory facts. They never invoke Android while holding this
 * object's monitor. Entry decisions read the immutable published view. A stop ticket remains
 * tentative until the worker reports the result; one exception cannot strand the rest of a batch.
 */
class PermissionPolicy(private val clock: (() -> Long)? = null) {
    private data class Published(
        val rule: AccessRule = AccessRule(),
        val ready: Boolean = false,
        val paused: Boolean = true,
        val apps: Map<String, AppKey> = emptyMap(),
        val states: Map<String, PermissionView> = emptyMap(),
        val versions: Map<String, Long> = emptyMap(),
        val restricted: Set<String> = emptySet(),
        val idleCandidates: Set<String> = emptySet(),
    )

    private val tracks = LinkedHashMap<String, CardState>()
    private var apps = emptyMap<String, AppKey>()
    private val operations = OperationState()
    private val flows get() = operations.flows
    private val revisions = HashMap<String, Long>()
    private var serial = 0L
    private var rule = AccessRule()
    private var ready = false
    private var baselined = false
    private var paused = true
    private var notificationsKnown = false
    private var boot: String? = null
    private var lastSnapshotSeq = 0L
    private var lastNow = 0L
    private var taskOwners = emptyMap<TaskKey, String>()
    private val visibleWindows = HashMap<String, String>()

    @Volatile private var published = Published()

    /** Installation changes invalidate every old card, exception match, flow and stop ticket. */
    @Synchronized fun setApps(apps: Collection<AppKey>, at: Long = 0) {
        val now = time(at)
        val primary = apps.filter { it.userId == 0 }.associateBy { it.packageName }
        if (primary == this.apps) return
        for ((pkg, old) in tracks.toMap()) {
            if (primary[pkg] != old.app) {
                tracks.remove(pkg)
                invalidate(pkg)
                for (flow in flows.values.filter { it.contains(pkg) }) {
                    val affected = flow.packages
                    if (flow.source == pkg) operations.remove(flow) else operations.remove(flow, pkg)
                    val remaining = if (flow.targets.isEmpty()) emptySet() else flow.packages
                    (affected - remaining - pkg).forEach(::invalidateEndedWork)
                }
                visibleWindows.values.removeAll { it == pkg }
                primary[pkg]?.let { tracks[pkg] = CardState(it) }
            }
        }
        this.apps = primary
        revisions.keys.retainAll(primary.keys)
        publish(now)
    }

    @Synchronized fun configure(next: AccessRule, at: Long = 0) {
        if (next == rule) return
        rule = next
        for ((pkg, t) in tracks) {
            invalidate(pkg)
            t.due = null
            t.observation = null
            if (!next.stopIdleBackground) cancelIdleStop(pkg, t)
        }
        publish(time(at))
    }

    /** Pause cancels work but preserves this boot's verified task and flow identities. */
    @Synchronized fun pause(value: Boolean, at: Long = 0) {
        if (paused == value) return
        paused = value
        for ((pkg, t) in tracks) {
            invalidate(pkg)
            t.due = null
            cancelIdleStop(pkg, t)
        }
        publish(time(at))
    }

    /** A lost fact source makes pending deadlines unusable. Recovery starts a new short review. */
    @Synchronized fun unknown(at: Long = 0) {
        ready = false
        for ((pkg, t) in tracks) {
            invalidate(pkg)
            t.due = null
            cancelIdleStop(pkg, t)
        }
        publish(time(at))
    }

    /**
     * Called before a framework-verified open can reach a process start. This invalidates old
     * work even if the new Activity opens and hides between two reconciliation snapshots.
     */
    @Synchronized fun opened(pkg: String, task: TaskKey?, source: OpenSource, at: Long = 0, snapshotSeq: Long = 0,
        eligible: Boolean? = null) {
        val t = track(pkg) ?: return
        val now = time(at)
        t.lastMutationSeq = maxOf(t.lastMutationSeq, snapshotSeq)
        invalidate(pkg)
        t.stopped = false
        t.closing = false
        t.initialClose = false
        t.restricted = false
        t.idleSince = null
        t.lastActiveAt = now
        t.due = null
        t.observation = null
        t.openedUntil = maxOf(t.openedUntil, now + OPEN_CONFIRM_MS)
        if (task != null && task.userId == 0 && (boot == null || task.boot == boot)) {
            t.activate(task, eligible)
        }
        // The source is an enum produced by the adapter, never an application-provided string.
        t.reason = "opened_${source.name.lowercase()}"
        publish(now)
    }

    /** Android owns Activity admission. Cancel an old stop before its process can start. */
    @Synchronized fun starting(pkg: String, at: Long = 0, snapshotSeq: Long = 0) {
        val t = track(pkg) ?: return
        val now = time(at)
        t.lastMutationSeq = maxOf(t.lastMutationSeq, snapshotSeq)
        invalidate(pkg)
        cancelIdleStop(pkg, t)
        t.due = null
        t.openedUntil = now + rule.hiddenReviewMs
        if (!t.closing) t.reason = "opening_activity"
        publish(now)
    }

    /** Missing caller facts never justify an immediate stop of a potentially legitimate start. */
    @Synchronized fun reviewLater(pkg: String, at: Long = 0) {
        val t = track(pkg) ?: return
        val now = time(at)
        invalidate(pkg)
        cancelIdleStop(pkg, t)
        t.due = null
        t.openedUntil = now + rule.hiddenReviewMs
        publish(now)
    }

    /** Visible windows protect all their packages, even inside excluded/shared tasks. */
    @Synchronized fun visible(pkg: String, task: TaskKey?, value: Boolean, at: Long = 0, token: String? = null,
        snapshotSeq: Long = 0, eligible: Boolean? = null) {
        val t = track(pkg) ?: return
        val now = time(at)
        t.lastMutationSeq = maxOf(t.lastMutationSeq, snapshotSeq)
        if (token != null) {
            if (value) visibleWindows[token] = pkg else visibleWindows.remove(token)
        }
        val anyVisible = if (token == null) value else pkg in visibleWindows.values
        if (anyVisible) {
            if (!t.visible) t.lastActiveAt = now
            invalidate(pkg)
            t.visible = true
            t.stopped = false
            t.restricted = false
            t.closing = false
            t.initialClose = false
            t.idleSince = null
            t.due = null
            // A document displayed during an active session continues that session. Hidden
            // sibling tasks do not inherit it; reconciliation still verifies task ownership.
            if (task != null && value) t.activate(task, eligible)
        } else if (t.visible) {
            invalidate(pkg)
            t.visible = false
            reviewFlows(now)
        }
        publish(now)
    }

    /** Retain close events during initialization. Only a verified native removal marks [userClosed]. */
    @Synchronized fun removed(task: TaskKey, owner: String?, userClosed: Boolean, at: Long = 0, snapshotSeq: Long = 0) {
        val pkg = owner ?: taskOwners[task] ?: return
        val t = track(pkg) ?: return
        t.lastMutationSeq = maxOf(t.lastMutationSeq, snapshotSeq)
        if (task in t.activated) invalidate(pkg)
        if (t.remove(task, userClosed, baselined)) {
            t.close()
        }
        publish(time(at))
    }

    private inline fun List<TaskFact>.filterToKeys(matches: (TaskFact) -> Boolean): Set<TaskKey> {
        val result = HashSet<TaskKey>()
        for (task in this) if (matches(task)) result += task.key
        return result
    }

    @Synchronized fun reconcile(world: WorldSnapshot, at: Long = 0) {
        val now = time(at)
        if (!world.complete || world.userId != 0 || world.tasks.size > MAX_TASKS) {
            unknown(now)
            return
        }
        val first = boot != world.boot
        if (!first && world.snapshotSeq > 0 && world.snapshotSeq < lastSnapshotSeq) return
        if (boot != null && first) {
            operations.clear()
            visibleWindows.clear()
            notificationsKnown = false
            for ((pkg, t) in tracks) {
                invalidate(pkg)
                t.activated.clear()
                t.cards = emptySet()
                t.candidates = emptySet()
                t.activeCandidates = emptySet()
                t.closing = false
                t.initialClose = false
                t.restricted = false
                t.due = null
                t.idleCached = false
                t.idleSince = null
                t.hasNotification = false
                t.openedUntil = 0
                t.widgetUntil = 0
                t.uncertainTasks.clear()
                t.stopped = false
                t.lastMutationSeq = 0
            }
            ready = false
        }
        boot = world.boot
        lastSnapshotSeq = world.snapshotSeq
        fun newer(pkg: String) = world.snapshotSeq > 0 && (tracks[pkg]?.lastMutationSeq ?: 0) > world.snapshotSeq
        world.windows?.let { windows ->
            visibleWindows.values.removeAll { !newer(it) }
            visibleWindows.putAll(windows.filterValues { !newer(it) })
        }
        val byOwner = HashMap<String, MutableList<TaskFact>>()
        val visiblePackages = HashSet(world.visiblePackages)
        for (task in world.tasks) {
            if (task.key.userId != 0) continue
            visiblePackages.addAll(task.visiblePackages)
            if (task.key.boot == world.boot) byOwner.getOrPut(task.owner) { ArrayList() }.add(task)
        }
        for (pkg in byOwner.keys) track(pkg)
        for (pkg in visiblePackages) track(pkg)
        for ((pkg, t) in tracks) {
            if (newer(pkg)) continue
            val owned = byOwner[pkg].orEmpty()
            val eligible = if (owned.isEmpty()) emptySet() else owned.filterToKeys { it.eligible }
            // Historical recents without live participants do not prove a new open.
            val liveEligible = if (eligible.isEmpty()) emptySet() else owned.filterToKeys {
                it.eligible && (it.participants.isNotEmpty() || it.visiblePackages.isNotEmpty())
            }
            val wasCards = t.cards
            val appeared = if (liveEligible.isEmpty()) emptySet() else liveEligible - t.activeCandidates
            if (!first && appeared.any { it !in t.activated }) {
                // A missed open is uncertainty, not permission. Cancel the old stop and wait for
                // event provenance. It must never kill a newly opened session using an old ticket.
                invalidate(pkg)
                t.due = null
                cancelIdleStop(pkg, t)
                t.uncertainTasks += appeared - t.activated
            }
            val onScreen = pkg in visiblePackages
            if (onScreen != t.visible) {
                invalidate(pkg)
                if (onScreen) { t.restricted = false; t.closing = false; t.idleSince = null; t.lastActiveAt = now }
            }
            t.visible = onScreen
            if (onScreen) {
                // Continue a verified session only through tasks actually displayed by its owner.
                // This also covers a visible document when the window callback is unavailable.
                for (task in owned) if (pkg in task.visiblePackages) t.activated += task.key
            }
            // PiP and other temporary recents eligibility changes do not end task identity.
            val present = if (owned.isEmpty()) emptySet() else owned.mapTo(HashSet()) { it.key }
            t.activated.retainAll(present)
            t.uncertainTasks.retainAll(present)
            t.uncertainTasks.removeAll(t.activated)
            t.cards = if (eligible.isEmpty() || t.activated.isEmpty()) emptySet() else eligible.intersect(t.activated)
            if (t.cards.isNotEmpty()) {
                t.openedUntil = 0
                if (t.reason == "user_closed") t.closing = false
            }
            t.candidates = eligible
            t.activeCandidates = liveEligible
            if (t.initialClose) {
                if (t.cards.isEmpty() && !onScreen) t.close()
                t.initialClose = false
            }
            if (wasCards != t.cards) invalidate(pkg)
            if (t.cards.isNotEmpty() || onScreen) {
                cancelIdleStop(pkg, t)
                t.due = null
                t.stopped = false
                t.observation = null
            }
        }
        taskOwners = taskOwners.filterValues(::newer) + world.tasks.filterNot { newer(it.owner) }.associate { it.key to it.owner }
        baselined = true
        ready = true
        reviewFlows(now)
        publish(now)
    }

    /** Components describe lifecycle tracking; application sessions authorize dependencies. */
    @Synchronized fun beginFlow(
        source: String,
        sourceActivity: String?,
        target: CallTarget,
        at: Long = 0,
        observed: Boolean = false,
        systemBinding: Boolean = false,
        systemDependency: Boolean = false,
    ): Long? {
        val now = time(at)
        if (systemDependency && (!observed || source != target.packageName || target.component.isNullOrBlank() ||
                target.kind !in SYSTEM_DEPENDENCIES ||
                apps[source]?.let(::systemBound) != true)) return null
        if (systemBinding) {
            if (observed || target.kind != EntryKind.BIND || target.component.isNullOrBlank()) return null
            flows.values.firstOrNull { it.systemBinding && it.source == source && it.grants.any { g -> g.target == target } }
                ?.let { return it.id }
        }
        if (!systemBinding) flows.values.firstOrNull { !it.systemBinding && it.source == source &&
                it.grants.any { g -> g.target.packageName == target.packageName } }?.let { existing ->
            val grant = Grant(apps[source] ?: return null, target)
            if (existing.grantCount >= MAX_FLOW_TARGETS && existing.grants.none { it == grant }) {
                unknown(now)
                return null
            }
            operations.grant(existing, grant, now + rule.hiddenReviewMs)
            tracks[target.packageName]?.let { cancelIdleStop(target.packageName, it) }
            invalidate(target.packageName)
            publish(now)
            return existing.id
        }
        if (track(source) == null || track(target.packageName) == null || flows.size >= MAX_FLOWS) return null
        val id = ++serial
        val f = Flow(id, source, sourceActivity, observed, systemBinding)
        operations.grant(f, Grant(apps.getValue(source), target), now + rule.hiddenReviewMs)
        flows[id] = f
        tracks[target.packageName]?.let { cancelIdleStop(target.packageName, it) }
        invalidate(target.packageName)
        invalidate(source)
        publish(now)
        return id
    }

    /** Native accepted calls from a live session can extend that session without touch proofs. */
    @Synchronized fun extendFlow(id: Long, from: String, target: CallTarget, at: Long = 0): Boolean {
        val f = flows[id] ?: return false
        if (f.systemBinding || !f.contains(from) || track(target.packageName) == null) return false
        val grant = Grant(apps.getValue(from), target)
        if (f.grantCount >= MAX_FLOW_TARGETS && f.grants.none { it == grant }) return false
        val now = time(at)
        operations.grant(f, grant, now + rule.hiddenReviewMs)
        tracks[target.packageName]?.let { cancelIdleStop(target.packageName, it) }
        invalidate(target.packageName)
        publish(now)
        return true
    }

    /** Dependencies may only address an existing participant and an exact resolved component. */
    @Synchronized fun dependency(id: Long, from: String, target: CallTarget, at: Long = 0): Boolean {
        val f = flows[id] ?: return false
        if (!f.contains(target.packageName) || target.component.isNullOrBlank() ||
            target.kind !in DEPENDENCIES) return false
        return extendFlow(id, from, target, at)
    }

    @Synchronized fun beginLaunch(source: String, sourceActivity: String, token: String, target: CallTarget): Boolean {
        val existing = flowFor(source, sourceActivity)
        val flow = if (existing != null && extendFlow(existing, source, target)) existing
            else beginFlow(source, sourceActivity, target, observed = true)
        if (flow == null) return false
        operations.rememberLaunch(token, flow, target)
        return true
    }

    @Synchronized fun completeLaunch(originalToken: String, token: String, success: Boolean): Boolean {
        val tracked = operations.completeLaunch(originalToken, token, success) ?: return false
        val now = time(0)
        reviewFlows(now)
        publish(now)
        return tracked
    }

    @Synchronized fun componentStarted(token: String, caller: AppKey, target: CallTarget, at: Long = 0): Boolean {
        val flow = flowForCall(caller, target)?.let(flows::get) ?: return false
        val work = flow.targets[target.packageName] ?: return false
        operations.register(work, token, binding = false)
        invalidate(target.packageName)
        publish(time(at))
        return true
    }

    @Synchronized fun bindingStarted(token: String, caller: AppKey, target: CallTarget): Boolean {
        flowFor(caller.packageName)?.let { dependency(it, caller.packageName, target) }
        val flow = flowForCall(caller, target) ?: return false
        return bind(flow, token, target, caller = caller)
    }

    @Synchronized fun widgetRemoving(pkg: String, at: Long = 0) {
        val t = track(pkg) ?: return
        val now = time(at)
        t.widgetUntil = maxOf(t.widgetUntil, now + WIDGET_ENQUEUE_MS)
        t.due = null
        invalidate(pkg)
        publish(now)
    }

    @Synchronized fun widgetQueued(token: String, caller: AppKey, target: CallTarget, at: Long = 0): Boolean {
        if (apps[caller.packageName] != caller) return false
        if (flowForCall(caller, target) == null && beginFlow(caller.packageName, null, target, at) == null) return false
        return componentStarted(token, caller, target, at)
    }

    @Synchronized fun bind(id: Long, token: String, target: CallTarget, at: Long = 0, caller: AppKey? = null): Boolean {
        val f = flows[id] ?: return false
        val work = f.targets[target.packageName] ?: return false
        val grant = if (caller == null) work.grants.singleOrNull { it.target == target }
            else work.grants.firstOrNull { it.target == target && it.caller == caller }
        if (grant == null) return false
        // These are actual native connections, not component metadata. Track all accepted work;
        // the native lifetime review removes ended records even when a callback was missed.
        operations.register(work, token, binding = true)
        work.finished = true
        invalidate(target.packageName)
        publish(time(at))
        return true
    }

    @Synchronized fun unbind(token: String, at: Long = 0): Boolean {
        if (!operations.ended(token, binding = true)) return false
        val now = time(at)
        reviewFlows(now)
        publish(now)
        return true
    }

    @Synchronized fun componentRemoved(token: String, at: Long = 0): Boolean {
        if (!operations.ended(token, binding = false)) return false
        val now = time(at)
        reviewFlows(now)
        publish(now)
        return true
    }

    @Synchronized fun activityFinished(token: String, at: Long = 0): Boolean {
        var changed = operations.ended(token, binding = false)
        for (flow in flows.values) if (flow.sourceActivity == token) {
            flow.sourceActivity = null
            flow.targets.values.forEach { it.finished = true }
            changed = true
        }
        if (!changed) return false
        val now = time(at)
        reviewFlows(now)
        publish(now)
        return true
    }

    /** Visible work stays protected. Hidden operations use lifecycle completion or a short fallback. */
    private fun reviewFlows(now: Long) {
        for (flow in flows.values.toList()) {
            for (target in flow.targets.values.toList()) {
                if (tracks[target.packageName]?.visible == true) target.reviewAt = now + rule.hiddenReviewMs
                else if (!target.live && (target.finished || now >= target.reviewAt)) {
                    operations.remove(flow, target.packageName)
                    invalidateEndedWork(target.packageName)
                }
            }
            if (flow.targets.isEmpty()) invalidateEndedWork(flow.source)
        }
    }

    private fun invalidateEndedWork(pkg: String) {
        tracks[pkg]?.let {
            invalidate(pkg)
            it.due = null
        }
    }

    /** Carry over packages already stopped by Android before this boot without starting sweeps. */
    @Synchronized fun seedStopped(packages: Set<String>, at: Long = 0) {
        val now = time(at)
        for (pkg in packages) {
            if (pkg in rule.essential) continue
            val t = track(pkg) ?: continue
            if (t.running || t.closing || t.stopped || permitted(t, now)) continue
            t.stopped = true
            t.restricted = true
            t.idleSince = null
            invalidate(pkg)
        }
        publish(now)
    }

    /** Known running evidence permits a targeted review, never an initialization sweep. */
    @Synchronized fun runningWithoutPermission(pkg: String, at: Long = 0) {
        val t = track(pkg) ?: return
        val now = time(at)
        t.running = true
        t.stopped = false
        t.idleCached = false
        cancelIdleStop(pkg, t)
        if (!t.restricted) { publish(now); return }
        t.closing = true
        t.reason = "closed_app_restarted"
        publish(now)
    }

    /** The first running snapshot is a baseline; later process starts permit targeted review. */
    @Synchronized internal fun running(packages: Set<String>, at: Long = 0, baseline: Boolean) {
        updateProcessStates(packages.associateWith { ACTIVE_UNKNOWN_ADJ }, null, at, baseline)
    }

    /**
     * Refresh running process priorities and active status-bar notifications.
     * Only packages whose processes are all cached-empty (curAdj in 900..999) and that hold no
     * active notification qualify for delayed cardless idle stops.
     */
    @Synchronized fun updateProcessStates(
        runningAdjs: Map<String, Int>,
        activeNotifications: Set<String>?,
        at: Long = 0,
        baseline: Boolean,
    ) {
        val now = time(at)
        notificationsKnown = activeNotifications != null
        for (pkg in runningAdjs.keys) track(pkg)
        for ((pkg, t) in tracks) {
            val minAdj = runningAdjs[pkg]
            val isRunning = minAdj != null
            val isIdleCached = minAdj != null && minAdj in CACHED_MIN_ADJ..CACHED_MAX_ADJ
            val hasNotification = activeNotifications != null && pkg in activeNotifications
            val started = !t.running && isRunning
            t.running = isRunning
            t.idleCached = isIdleCached
            if (activeNotifications != null) t.hasNotification = hasNotification
            if (started) t.stopped = false
            if (!baseline && started && t.restricted) {
                t.closing = true
                t.reason = "closed_app_restarted"
                t.due = null
                t.idleSince = null
            }
            if (!isRunning || !isIdleCached || !notificationsKnown || hasNotification || !rule.stopIdleBackground || permitted(t, now)) {
                cancelIdleStop(pkg, t)
            } else if (!t.closing && !t.stopped && t.idleSince == null) {
                t.idleSince = now
            }
        }
        publish(now)
    }

    /** Suspend cardless idle stops when process sampling fails. */
    @Synchronized fun clearIdleCandidates(at: Long = 0) {
        for ((pkg, t) in tracks) {
            t.idleCached = false
            cancelIdleStop(pkg, t)
        }
        publish(time(at))
    }

    /** An active notification protects a cardless background app from idle auto-stop. */
    @Synchronized fun notificationPosted(pkg: String, at: Long = 0) {
        val t = track(pkg) ?: return
        if (t.hasNotification) return
        t.hasNotification = true
        cancelIdleStop(pkg, t)
        publish(time(at))
    }

    /** Allowed external background entry resets any pending cardless idle stop window. */
    @Synchronized fun backgroundActivity(pkg: String, at: Long = 0) {
        val t = tracks[pkg] ?: return
        if (t.idleSince == null && !(t.closing && t.reason == "unlicensed_running")) return
        t.idleCached = false
        cancelIdleStop(pkg, t)
        publish(time(at))
    }

    @Synchronized fun stops(at: Long = 0): List<StopTicket> {
        val now = time(at)
        if (!ready || paused || !rule.enabled) return emptyList()
        reviewFlows(now)
        val result = ArrayList<StopTicket>()
        for ((pkg, t) in tracks) {
            if (t.closing && t.reason == "unlicensed_running" &&
                (!rule.stopIdleBackground || !t.running || !t.idleCached || t.hasNotification || !notificationsKnown || permitted(t, now))) {
                cancelIdleStop(pkg, t)
                continue
            }
            if (!t.closing && !t.stopped && t.running && t.idleCached && notificationsKnown && !t.hasNotification &&
                rule.stopIdleBackground && !permitted(t, now)) {
                val since = t.idleSince ?: now.also { t.idleSince = it }
                if (now - since >= rule.hiddenReviewMs) {
                    t.closing = true
                    t.reason = "unlicensed_running"
                    t.due = null
                    invalidate(pkg)
                }
            } else if (!t.closing && (!t.running || !t.idleCached || t.hasNotification || !notificationsKnown || !rule.stopIdleBackground || permitted(t, now))) {
                t.idleSince = null
            }
            if (!t.closing || t.stopped || permitted(t, now)) {
                t.due = null
                continue
            }
            val revision = revisions[pkg] ?: 0
            if (t.observation == revision && rule.observe) continue
            val due = t.due
            if (due == null) t.due = now + rule.reviewMs
            else if (now >= due) result += StopTicket(t.app, revision, rule.generation, t.reason)
        }
        publish(now)
        return result
    }

    /** Recheck only this UID; a live change cannot restart another UID's idle clock. */
    @Synchronized fun recheckIdleGroup(ticket: StopTicket, group: Set<String>, adjs: Map<String, Int>,
        notifications: Set<String>?, at: Long = 0): Boolean {
        if (notifications != null && ticket.app.packageName in adjs && group.all { pkg ->
                pkg !in notifications && adjs[pkg]?.let { it in CACHED_MIN_ADJ..CACHED_MAX_ADJ } != false
            }) return true
        for (pkg in group) tracks[pkg]?.let { t ->
            t.idleCached = false
            if (notifications != null && pkg in notifications) t.hasNotification = true
            cancelIdleStop(pkg, t)
        }
        publish(time(at))
        return false
    }

    enum class StopCheck { VALID, CANCELED, PROTECTED }

    /** Final memory check; the adapter also checks Android identity and facts before this point. */
    fun valid(ticket: StopTicket, group: Set<String> = emptySet()) = checkStop(ticket, group) == StopCheck.VALID

    fun checkStop(ticket: StopTicket, group: Set<String>): StopCheck {
        val p = published
        val v = p.states[ticket.app.packageName] ?: return StopCheck.CANCELED
        val current = p.ready && !p.paused && p.rule.enabled && !p.rule.observe &&
            p.rule.generation == ticket.configGeneration && p.apps[ticket.app.packageName] == ticket.app &&
            p.versions[ticket.app.packageName] == ticket.revision &&
            (v.state == "pending" || (ticket.reason == "manual" && !v.visible && v.flows == 0 && v.state in MANUAL_STATES))
        return when {
            !current -> StopCheck.CANCELED
            ticket.reason == "unlicensed_running" && group.any { p.states[it]?.hasNotification == true } -> StopCheck.CANCELED
            ticket.app.uid < 10000 || sharedUidBlocksStop(p, ticket.app, group) -> StopCheck.PROTECTED
            else -> StopCheck.VALID
        }
    }

    fun sharedUidBlocksEntry(app: AppKey, group: Set<String>): Boolean = sharedUidBlocksEntry(published, app, group)

    private fun sharedUidBlocksStop(p: Published, app: AppKey, group: Set<String>): Boolean = group.any { pkg ->
        pkg != app.packageName && (p.apps[pkg]?.let { member ->
            val state = p.states[pkg]
            member.uid != app.uid || pkg in p.rule.essential || member in p.rule.exceptions ||
                (state?.state ?: "managed") !in UNPROTECTED_STATES ||
                (state != null && state.running && state.state == "managed")
        } ?: true)
    }

    private fun sharedUidBlocksEntry(p: Published, app: AppKey, group: Set<String>): Boolean = group.any { pkg ->
        pkg != app.packageName && (p.apps[pkg]?.let { member ->
            member.uid != app.uid || pkg in p.rule.essential || member in p.rule.exceptions ||
                pkg !in p.restricted || p.states[pkg]?.let { it.visible || it.cards > 0 || it.flows > 0 ||
                it.state in OPENING_STATES } == true
        } ?: true)
    }

    /** An explicit stop can revoke a background card, never visible work or an operation. */
    @Synchronized fun manual(pkg: String): StopTicket? {
        track(pkg) ?: return null
        publish(time(lastNow))
        val v = published.states[pkg] ?: return null
        if (v.visible || v.flows > 0 || v.state !in MANUAL_OR_PENDING) return null
        return StopTicket(v.app, revisions[pkg] ?: 0, rule.generation, "manual")
    }

    @Synchronized fun completed(ticket: StopTicket, success: Boolean, observed: Boolean, at: Long = 0) {
        val t = tracks[ticket.app.packageName] ?: return
        if (t.app != ticket.app || revisions[t.app.packageName] != ticket.revision) return
        val now = time(at)
        if (observed) {
            t.observation = ticket.revision
            t.due = null
        } else if (success) {
            t.stopped = true
            t.restricted = true
            t.running = false
            t.idleCached = false
            t.idleSince = null
            t.hasNotification = false
            t.closing = false
            t.due = null
            // Android can retain a stopped task's thumbnail. A manual stop revokes its old
            // activation; that thumbnail must not authorize a later background wake-up.
            t.activated.clear()
            t.cards = emptySet()
            t.openedUntil = 0
            t.uncertainTasks.clear()
        } else t.due = now + RETRY_MS
        publish(now)
    }

    /** Bounded, in-memory entry check. Other users and unknown identities are never managed. */
    fun entry(userId: Int, target: CallTarget, caller: AppKey? = null): EntryDecision {
        val p = published
        if (userId != 0) return EntryDecision(true, "other_user")
        if (target.kind == EntryKind.ACTIVITY) return EntryDecision(true, "android_activity")
        if (!p.ready || p.paused || !p.rule.enabled) return EntryDecision(true, "unknown_or_paused")
        val app = p.apps[target.packageName] ?: return EntryDecision(true, "unknown_identity")
        if (target.packageName in p.rule.essential) return EntryDecision(true, "essential")
        if (app in p.rule.exceptions) return EntryDecision(true, "exception")
        val v = p.states[target.packageName] ?: return EntryDecision(true, "not_closed")
        if (v.state in ALLOWED_STATES) return EntryDecision(true, v.state)
        if (v.state == "opening") return EntryDecision(true, "open_confirm")
        if (v.state == "uncertain") return EntryDecision(true, "task_provenance_unknown", true)
        if (v.flows > 0) return EntryDecision(true, "operation")
        if (target.packageName !in p.restricted) return EntryDecision(true, "not_closed")
        if (caller == null || p.apps[caller.packageName] != caller || caller.uid < 10000)
            return EntryDecision(true, "caller_unknown_or_system")
        if (hasSession(caller)) return EntryDecision(true, "active_caller")
        return EntryDecision(p.rule.observe, if (p.rule.observe) "observe_closed_background" else "closed_background", true)
    }

    fun views(): List<PermissionView> = published.states.values.toList()
    fun hasCard(app: AppKey): Boolean = published.apps[app.packageName] == app &&
        published.states[app.packageName]?.let { it.cards > 0 && it.state in CARD_STATES } == true
    internal fun liveFlowIds(): Set<Long> = synchronized(this) { flows.keys.toSet() }
    @Synchronized fun hasPendingWork(): Boolean =
        tracks.values.any { it.due != null || it.openedUntil > lastNow || it.widgetUntil > lastNow } ||
            flows.values.any { it.targets.values.any { target -> !target.live } }
    @Synchronized fun operationTokens(): Set<String> = operations.tokens()
    @Synchronized fun systemBound(app: AppKey): Boolean = apps[app.packageName] == app && flows.values.any { f ->
        f.systemBinding && f.targets[app.packageName]?.live == true
    }
    fun flowFor(pkg: String, activity: String? = null): Long? = synchronized(this) {
        flows.values.singleOrNull { f -> !f.systemBinding && f.contains(pkg) &&
            (activity == null || f.sourceActivity == activity || activity in f.targets[pkg]?.activities.orEmpty()) }?.id
    }
    fun flowForCall(caller: AppKey, target: CallTarget): Long? = synchronized(this) {
        // An exact system binding takes precedence over ordinary flows.
        fun match(system: Boolean) = flows.values.singleOrNull { f ->
            f.systemBinding == system && f.targets[target.packageName]?.grants?.any { it.caller == caller && it.target == target } == true
        }
        match(true)?.id ?: match(false)?.id
    }

    fun hasSession(app: AppKey): Boolean = published.apps[app.packageName] == app &&
        published.states[app.packageName]?.let { it.visible || it.cards > 0 || it.flows > 0 || it.state == "opening" } == true
    fun isRestricted(pkg: String): Boolean = pkg in published.restricted
    fun hasIdleCandidate(pkg: String): Boolean = pkg in published.idleCandidates
    fun flowDetails(): List<String> = synchronized(this) {
        flows.values.map { f ->
            val stage = if (f.observed) "observed" else "active"
            "${f.id}:${f.source}:${f.targets.keys.take(4).joinToString(",")}" +
                "; components=${f.grantCount}; bindings=${f.targets.values.sumOf { it.bindings.size }};" +
                " activities=${f.targets.values.sumOf { it.activities.size }}; $stage"
        }
    }

    private fun permitted(t: CardState, now: Long): Boolean =
        t.app in rule.exceptions || t.app.packageName in rule.essential || t.visible ||
            t.cards.isNotEmpty() || t.openedUntil > now || t.widgetUntil > now || t.uncertainTasks.isNotEmpty() ||
            flows.values.any { it.contains(t.app.packageName) }

    private fun cancelIdleStop(pkg: String, t: CardState) {
        t.idleSince = null
        if (t.closing && t.reason == "unlicensed_running") {
            t.closing = false
            t.due = null
            invalidate(pkg)
        }
    }

    private fun track(pkg: String): CardState? = tracks[pkg] ?: apps[pkg]?.let { CardState(it).also { track -> tracks[pkg] = track; invalidate(pkg) } }
    private fun invalidate(pkg: String) { revisions[pkg] = ++serial }
    private fun time(at: Long) = clock?.invoke() ?: at

    private fun publish(now: Long) {
        // A backwards fake/device clock must disable enforcement until a fresh snapshot arrives.
        if (now < lastNow) ready = false
        lastNow = now
        val flowCounts = HashMap<String, Int>()
        for (f in flows.values) {
            flowCounts[f.source] = (flowCounts[f.source] ?: 0) + 1
            for (pkg in f.targets.keys) if (pkg != f.source) flowCounts[pkg] = (flowCounts[pkg] ?: 0) + 1
        }
        val states = LinkedHashMap<String, PermissionView>(tracks.size)
        val restricted = HashSet<String>()
        val idleCandidates = HashSet<String>()
        for ((pkg, t) in tracks) {
            if (t.restricted) restricted += pkg
            if (t.idleSince != null || (t.closing && t.reason == "unlicensed_running")) idleCandidates += pkg
            val activeFlows = (flowCounts[pkg] ?: 0) + if (t.widgetUntil > now) 1 else 0
            val reasons = rule.essential[pkg].orEmpty()
            val state = when {
                pkg in rule.essential -> "essential"
                t.app in rule.exceptions -> "exception"
                t.visible -> "visible"
                t.cards.isNotEmpty() -> "card"
                activeFlows > 0 -> "operation"
                t.openedUntil > now -> "opening"
                t.uncertainTasks.isNotEmpty() -> "uncertain"
                t.stopped -> "stopped"
                t.closing -> "pending"
                else -> "managed"
            }
            states[pkg] = PermissionView(t.app, t.cards.size, t.visible, activeFlows, state, reasons, t.due, t.running, t.lastActiveAt, t.hasNotification)
        }
        published = Published(
            rule, ready, paused, apps, states, revisions.toMap(),
            restricted, idleCandidates,
        )
    }

    companion object {
        private val SYSTEM_DEPENDENCIES = setOf(EntryKind.SERVICE, EntryKind.BIND, EntryKind.PROVIDER)
        private val DEPENDENCIES = setOf(EntryKind.SERVICE, EntryKind.BIND, EntryKind.PROVIDER, EntryKind.BROADCAST)
        private val MANUAL_STATES = setOf("card", "managed", "stopped")
        private val UNPROTECTED_STATES = setOf("managed", "pending", "stopped")
        private val OPENING_STATES = setOf("opening", "uncertain")
        private val MANUAL_OR_PENDING = setOf("card", "managed", "pending", "stopped")
        private val ALLOWED_STATES = setOf("essential", "exception", "visible", "card")
        private val CARD_STATES = setOf("card", "visible")
        const val OPEN_CONFIRM_MS = 3_000L
        const val RETRY_MS = 30_000L
        const val CACHED_MIN_ADJ = 900
        const val CACHED_MAX_ADJ = 999
        private const val ACTIVE_UNKNOWN_ADJ = 899
        private const val WIDGET_ENQUEUE_MS = 10_000L
        private const val MAX_TASKS = 512
        private const val MAX_FLOWS = 128
        private const val MAX_FLOW_TARGETS = 32
    }
}
