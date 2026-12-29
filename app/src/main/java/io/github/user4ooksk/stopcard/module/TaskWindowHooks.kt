package io.github.user4ooksk.stopcard.module

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Binder
import io.github.user4ooksk.stopcard.module.OperationLifetimes.Kind
import io.github.user4ooksk.stopcard.policy.*
import java.util.function.Consumer

internal class TaskWindowHooks(
    private val reflection: FrameworkReflection,
    private val boot: String,
    private val sink: FrameworkCallbacks,
    private val lifetimes: OperationLifetimes,
    private val trustedSystemUi: (Int, Int) -> Boolean,
) {
    @Volatile var atm: Any? = null
    @Volatile var recent: Any? = null
    @Volatile var launcherUids = emptySet<Int>()
    @Volatile private var knownTasks = emptyMap<Int, TaskFact>()
    @Volatile private var snapshotSeq = 0L

    fun recentsCaller(uid: Int, pid: Int): Boolean = uid in launcherUids || trustedSystemUi(uid, pid)
    fun launcherCaller(uid: Int): Boolean = uid in launcherUids

    fun install() {
        taskHooks()
        shortcutHook()
        activityHooks()
    }

    fun reconcileActivities(tracked: Set<String>) {
        val tasks = atm ?: error("Task service not captured")
        synchronized(reflection.field(tasks, "mGlobalLock")!!) {
            lifetimes.review(Kind.ACTIVITY, tracked, { record, _ -> reflection.call(record, "getTask") != null }, sink::activityFinished)
        }
    }

    private fun taskHooks() {
        reflection.hook("task_add", "com.android.server.wm.RecentTasks", "add", {
            it.returnType == Void.TYPE && reflection.names(it) == listOf("com.android.server.wm.Task")
        }, after = { sink.wake() })
        reflection.hook("task_remove", "com.android.server.wm.RecentTasks", "remove", {
            it.returnType == Void.TYPE && reflection.names(it) == listOf("com.android.server.wm.Task")
        }, before = { p ->
            p.args[0]?.let(::removalFact)?.let { sink.removed(it.task, it.owner, false, it.snapshotSeq) }
            sink.wake()
        })
        reflection.hook("user_task_close", "com.android.server.wm.ActivityTaskSupervisor", "removeTask", {
            it.returnType == Void.TYPE && reflection.names(it).take(4) == listOf("com.android.server.wm.Task", "boolean", "boolean", "java.lang.String") &&
                (it.parameterCount == 4 || reflection.names(it).drop(4) == listOf("int", "int", "java.lang.String"))
        }, before = { p ->
            val task = p.args[0] ?: return@hook
            val t = removalFact(task) ?: run { sink.wake(); return@hook }
            val reason = (p.args[3] as? String).orEmpty()
            // The permission-checked removal route is explicit even after Binder identity is
            // cleared. AppTask.finishAndRemoveTask uses a different native reason and does not
            // request process killing; trimming and display cleanup also have separate reasons.
            if (explicitTaskRemoval(p.args[2] == true, reason)) {
                sink.taskClosed(t)
            } else sink.removed(t.task, t.owner, false, t.snapshotSeq)
        })
        reflection.hook("recents_open", "com.android.server.wm.ActivityTaskSupervisor", "startActivityFromRecents", {
            it.returnType == Int::class.javaPrimitiveType && reflection.names(it).take(3) == listOf("int", "int", "int")
        }, before = { p ->
            if (p.args[1] as Int !in launcherUids && !trustedSystemUi(p.args[1] as Int, p.args[0] as Int)) return@hook
            reflection.launchSource.set(OpenSource.RECENTS)
            val t = knownTasks[p.args[2] as Int]
            if (t != null) {
                val target = ActivityFact("recents:${t.key.taskId}", t.owner, -1, t.key, false, snapshotSeq + 1, t.eligible)
                val fact = LaunchFact(null, target, "", OpenSource.RECENTS)
                p.setObjectExtra("stopcard.launch", fact)
                sink.launch(fact)
            }
        }, after = { p ->
            val fact = p.getObjectExtra("stopcard.launch") as? LaunchFact ?: return@hook
            val lock = atm?.let { reflection.field(it, "mGlobalLock") } ?: return@hook
            synchronized(lock) {
                val observed = fact.copy(target = fact.target.copy(snapshotSeq = snapshotSeq + 1))
                sink.launched(observed, !p.hasThrowable() && (p.result as? Int ?: -1) >= 0)
            }
        })
    }

    private fun shortcutHook() {
        reflection.hook("shortcut_open", "com.android.server.pm.LauncherAppsService\$LauncherAppsImpl", "startShortcut", {
            val parameters = listOf(
                "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
                "android.graphics.Rect", "android.os.Bundle", "int")
            it.returnType == Boolean::class.javaPrimitiveType && reflection.names(it) in listOf(parameters, listOf("android.os.IBinder") + parameters)
        }, before = {
            if (Binder.getCallingUid() in launcherUids) reflection.launchSource.set(OpenSource.LAUNCHER)
        })
    }

    private fun activityHooks() {
        reflection.hook("activity", "com.android.server.wm.ActivityStarter", "startActivityInner", {
            it.returnType == Int::class.javaPrimitiveType && reflection.names(it).take(2) == listOf("com.android.server.wm.ActivityRecord", "com.android.server.wm.ActivityRecord")
        }, before = { p ->
            val r = p.args[0] ?: return@hook
            val target = activityFact(r)
            if (target.uid / 100000 != 0) return@hook
            val callingUid = reflection.field(r, "launchedFromUid") as Int
            val source = p.args[1]?.let(::activityFact)
                ?: reflection.pendingCaller.get()
            val intent = reflection.field(r, "intent") as? Intent
            val info = reflection.field(r, "info") as ActivityInfo
            val component = ComponentName(info.packageName, info.name).flattenToString()
            val evidence = reflection.launchSource.get() ?: when {
                callingUid in launcherUids && intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) -> OpenSource.LAUNCHER
                else -> null
            }
            val fact = LaunchFact(source, target, component, evidence)
            p.setObjectExtra("stopcard.launch", fact)
            sink.launch(fact) // Observation only. Android owns permission and BAL decisions.
        }, after = { p ->
            val original = p.getObjectExtra("stopcard.launch") as? LaunchFact ?: return@hook
            val fallback = p.args[0] ?: return@hook
            val result = p.result as? Int ?: -1
            val actual = if (result in 0..3) reflection.field(p.thisObject, "mLastStartActivityRecord") ?: fallback else fallback
            val fact = original.copy(target = activityFact(actual, sampleEligibility = true))
            if (sink.launched(fact, !p.hasThrowable() && result in 0..3, original.target.token))
                lifetimes.started(fact.target.token, actual, Kind.ACTIVITY)
            sink.wake()
        })
        for ((method, visible) in listOf("onWindowsVisible" to true, "onWindowsGone" to false)) {
            reflection.hook("window_$visible", "com.android.server.wm.ActivityRecord", method, {
                it.returnType == Void.TYPE && it.parameterCount == 0
            }, after = { p ->
                val fact = activityFact(p.thisObject, sampleEligibility = visible).copy(visible = visible)
                sink.window(fact)
                sink.wake()
            })
        }
        reflection.hook("activity_finish", "com.android.server.wm.ActivityRecord", "removeFromHistory", {
            it.returnType == Void.TYPE && reflection.names(it) == listOf("java.lang.String")
        }, after = { p ->
            val token = reflection.token(reflection.field(p.thisObject, "token") ?: p.thisObject)
            finished(token)
            sink.wake()
        })
    }

    private fun finished(token: String) {
        lifetimes.ended(token)
        sink.activityFinished(token)
    }

    /** Full recent tasks plus all Activity records, including shared tasks, split-screen and PiP. */
    fun snapshot(): WorldSnapshot {
        val service = atm ?: error("Task service not captured")
        val recents = recent ?: error("RecentTasks not captured")
        val lock = reflection.field(service, "mGlobalLock") ?: error("Task lock unavailable")
        return synchronized(lock) {
            val list = reflection.field(recents, "mTasks") as? List<*> ?: error("Recent tasks unavailable")
            require(list.size <= 512) { "Task snapshot exceeds limit" }
            val tasks = list.mapNotNull { task -> task?.let { taskFact(it, recents) } }
            val root = reflection.field(service, "mRootWindowContainer") ?: error("Window root unavailable")
            val visible = HashSet<String>()
            val windows = HashMap<String, String>()
            var count = 0
            reflection.call(root, "forAllActivities", Consumer<Any> { record ->
                require(++count <= 4096) { "Activity snapshot exceeds limit" }
                if (!visible(record)) return@Consumer
                val info = reflection.field(record, "info") as ActivityInfo
                if (info.applicationInfo.uid / 100000 != 0) return@Consumer
                visible += info.packageName
                windows[reflection.token(reflection.field(record, "token") ?: record)] = info.packageName
            }, true)
            knownTasks = tasks.filter { it.key.userId == 0 }.associateBy { it.key.taskId }
            WorldSnapshot(tasks, visible, true, boot, windows = windows, snapshotSeq = ++snapshotSeq)
        }
    }

    // Removal also visits organizer/root containers and tasks whose activities are already gone.
    // These are not necessarily app cards. Read only identity, never traverse their teardown state.
    internal fun removalFact(task: Any): TaskCloseFact? {
        val user = reflection.field(task, "mUserId") as Int
        if (user != 0) return null
        val id = reflection.field(task, "mTaskId") as Int
        val owner = taskOwner(task, id) ?: return null
        return TaskCloseFact(TaskKey(user, id, boot), owner, snapshotSeq + 1)
    }

    private fun taskOwner(task: Any, taskId: Int = -1): String? =
        (reflection.field(task, "realActivity") as? ComponentName)?.packageName
            ?: (reflection.call(task, "getBaseIntent") as? Intent)?.component?.packageName
            ?: knownTasks[taskId]?.owner

    internal fun taskFact(task: Any, recents: Any?): TaskFact? {
        val user = reflection.field(task, "mUserId") as Int
        if (user != 0) return null
        val id = reflection.field(task, "mTaskId") as Int
        val intent = reflection.call(task, "getBaseIntent") as? Intent
        val participants = HashSet<String>()
        val visible = HashSet<String>()
        var count = 0
        reflection.call(task, "forAllActivities", Consumer<Any> { r ->
            require(++count <= 1024) { "Task Activity limit" }
            val pkg = (reflection.field(r, "info") as ActivityInfo).packageName
            participants += pkg
            if (visible(r)) visible += pkg
        }, true)
        val owner = taskOwner(task, id) ?: when {
            participants.isEmpty() -> return null
            participants.size == 1 -> participants.first()
            else -> error("Task has ambiguous owner")
        }
        val eligible = recents != null && reflection.call(recents, "isVisibleRecentTask", task) == true &&
            intent != null && intent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS == 0
        return TaskFact(TaskKey(user, id, boot), owner, participants, visible, eligible)
    }

    private fun visible(record: Any) = reflection.call(record, "isVisible") == true ||
        reflection.call(record, "isVisibleRequested") == true

    private fun activityFact(record: Any, sampleEligibility: Boolean = false): ActivityFact {
        val info = reflection.field(record, "info") as ActivityInfo
        val task = reflection.call(record, "getTask")
        val key = task?.let { TaskKey(reflection.field(it, "mUserId") as Int, reflection.field(it, "mTaskId") as Int, boot) }
        val visible = visible(record)
        val recents = recent
        val eligible = if (task == null || recents == null || !sampleEligibility || taskOwner(task) != info.packageName) null else {
            val intent = reflection.call(task, "getBaseIntent") as? Intent
            reflection.call(recents, "isVisibleRecentTask", task) == true && intent != null &&
                intent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS == 0
        }
        return ActivityFact(reflection.token(reflection.field(record, "token") ?: record), info.packageName, info.applicationInfo.uid, key, visible,
            snapshotSeq + 1, eligible)
    }
}
