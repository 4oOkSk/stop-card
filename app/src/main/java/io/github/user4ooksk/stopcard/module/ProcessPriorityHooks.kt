package io.github.user4ooksk.stopcard.module

import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.Process
import io.github.user4ooksk.stopcard.module.FrameworkReflection.ProcessOrigin
import io.github.user4ooksk.stopcard.policy.*
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

internal class ProcessPriorityHooks(private val reflection: FrameworkReflection, private val sink: FrameworkCallbacks) {
    @Volatile var ams: Any? = null
    @Volatile var systemUiUid = -1
    private val systemUiProcesses = ConcurrentHashMap<Int, Int>()
    private val modernProcess = runCatching {
        Class.forName("com.android.server.am.psc.ProcessRecordInternal", false, reflection.loader)
    }.getOrNull()
    private val isIsolatedUid = runCatching {
        Process::class.java.getDeclaredMethod("isIsolated", Int::class.javaPrimitiveType).apply { isAccessible = true }
    }.getOrNull()
    private var nativePriorityWriter: Method? = null
    private val stopCommit = StopCommit({
        val failure = IllegalStateException("Missing verified AMS commit")
        reflection.unavailable("force_stop_commit", failure)
        sink.fault("force_stop_commit", failure)
    }, sink::stopGuard)

    fun install() {
        processHooks()
        keepAliveHooks()
        forceStopHook()
    }

    private fun processHooks() {
        reflection.hook("process_service_origin", "com.android.server.am.ActiveServices", "bringUpServiceLocked", {
            it.returnType == String::class.java && reflection.names(it) == listOf("com.android.server.am.ServiceRecord", "int",
                "boolean", "boolean", "boolean", "boolean", "boolean", "int")
        }, before = { p ->
            val record = p.args[0] ?: return@hook
            val component = reflection.field(record, "name") as? ComponentName ?: return@hook
            reflection.processOrigins.set(ProcessOrigin(component.packageName, component.flattenToString(),
                reflection.field(record, "mRecentCallingUid") as Int, reflection.field(record, "mRecentCallingPackage") as? String))
        })
        reflection.hook("process_broadcast_origin", "com.android.server.am.BroadcastQueueImpl", "scheduleReceiverColdLocked", {
            it.returnType == Boolean::class.javaPrimitiveType && reflection.names(it) == listOf("com.android.server.am.BroadcastProcessQueue")
        }, before = { p ->
            val queue = p.args[0] ?: return@hook
            val record = reflection.call(queue, "getActive") ?: return@hook
            val receivers = reflection.field(record, "receivers") as? List<*> ?: return@hook
            val receiver = receivers.getOrNull(reflection.call(queue, "getActiveIndex") as Int) ?: return@hook
            val info = (receiver as? android.content.pm.ResolveInfo)?.activityInfo ?: return@hook
            reflection.processOrigins.set(ProcessOrigin(info.packageName, ComponentName(info.packageName, info.name).flattenToString(),
                reflection.field(record, "callingUid") as Int, reflection.field(record, "callerPackage") as? String))
        })
        reflection.hook("process_start", "com.android.server.am.ProcessList", "startProcessLocked", {
            it.returnType.name == "com.android.server.am.ProcessRecord" && reflection.names(it) == listOf(
                "java.lang.String", "android.content.pm.ApplicationInfo", "boolean", "int", "com.android.server.am.HostingRecord",
                "int", "boolean", "boolean", "int", "boolean", "int", "java.lang.String", "java.lang.String", "java.lang.String",
                "[Ljava.lang.String;", "java.lang.Runnable")
        }, before = { p ->
            val processName = p.args[0] as? String ?: return@hook
            val info = p.args[1] as? ApplicationInfo ?: return@hook
            if (info.uid / 100000 != 0 || p.args[7] == true || p.args[9] == true) return@hook
            val hosting = p.args[4] ?: return@hook
            val type = reflection.call(hosting, "getType") as? String ?: return@hook
            val origin = reflection.processOrigins.get()?.takeIf { it.target == info.packageName }
            val decision = sink.processStart(info.packageName, info.uid, processName, type,
                origin?.component, origin?.uid ?: Binder.getCallingUid(), origin?.source)
            if (!decision.allow) p.result = null // Native failure before ProcessRecord creation or Zygote work.
        })
        reflection.hook("ui_process_identity", "com.android.server.am.ProcessRecord", "setPid", {
            it.returnType == Void.TYPE && reflection.names(it) == listOf("int")
        }, before = { p ->
            val previous = reflection.call(p.thisObject, "getPid") as Int
            sink.processChanged(previous)
            sink.processChanged(p.args[0] as Int)
            systemUiProcesses.remove(previous)
            systemUiProcesses.remove(p.args[0] as Int)
        }, after = { p ->
            if (p.hasThrowable()) return@hook
            val info = reflection.field(p.thisObject, "info") as ApplicationInfo
            val uid = reflection.field(p.thisObject, "uid") as Int
            val pid = p.args[0] as Int
            if (pid <= 0 || !regularProcess(uid, info)) return@hook
            sink.processStarted(info.packageName, uid)
            if (info.packageName == "com.android.systemui" && reflection.field(p.thisObject, "processName") == "com.android.systemui") {
                systemUiProcesses[pid] = uid
            }
        })
    }

    fun trustedSystemUi(uid: Int, pid: Int): Boolean =
        uid >= 0 && uid == systemUiUid && pid > 0 && systemUiProcesses[pid] == uid

    private fun keepAliveHooks() {
        nativePriorityWriter = runCatching {
            Class.forName("com.android.server.am.ProcessList", false, reflection.loader).getDeclaredMethod("writeLmkd",
                ByteBuffer::class.java, ByteBuffer::class.java)
                .also { require(it.returnType == Boolean::class.javaPrimitiveType && java.lang.reflect.Modifier.isStatic(it.modifiers)); it.isAccessible = true }
        }.getOrElse { reflection.unavailable("extra_keep_alive", it); return }
        reflection.hook("extra_keep_alive", "com.android.server.am.ProcessList", "writeLmkd", {
            it.returnType == Boolean::class.javaPrimitiveType && reflection.names(it) == listOf("java.nio.ByteBuffer", "java.nio.ByteBuffer")
        }, before = { p ->
            if (!sink.hasPriorities()) return@hook
            val buf = p.args[0] as? java.nio.ByteBuffer ?: return@hook
            LmkdPriority.rewrite(buf, sink::priority)?.let { p.args[0] = it }
        })
        val cachedReasons = runCatching {
            listOf("SUBREASON_TOO_MANY_CACHED", "SUBREASON_TOO_MANY_EMPTY", "SUBREASON_TRIM_EMPTY")
                .mapTo(HashSet()) { android.app.ApplicationExitInfo::class.java.getDeclaredField(it).apply { isAccessible = true }.getInt(null) }
        }.getOrElse { reflection.unavailable("cached_retention", it); return }
        reflection.hook("cached_retention", "com.android.server.am.ProcessRecord", "killLocked", {
            it.returnType == Void.TYPE && reflection.names(it) == listOf("java.lang.String", "java.lang.String", "int", "int",
                "android.app.ApplicationExitInfo\$AnrInfo", "boolean", "boolean")
        }, before = { p ->
            if (p.args[2] != android.app.ApplicationExitInfo.REASON_OTHER || p.args[3] !in cachedReasons) return@hook
            val app = p.thisObject
            val pid = reflection.call(app, "getPid") as Int
            val uid = reflection.field(app, "uid") as Int
            if (sink.priority(pid, uid, 900) < 900) p.result = null
        })
    }

    private data class PrioritySample(val pid: Int, val uid: Int, val curAdj: Int, val epoch: Long)

    /** Worker only. Sample under native locks, then perform the potentially blocking LMKD writes. */
    fun recomputePriority(changedPids: Set<Int>): Set<Int> {
        val service = checkNotNull(ams) { "Process service unavailable" }
        val writer = checkNotNull(nativePriorityWriter) { "Native LMKD writer unavailable" }
        val samples = synchronized(service) {
            synchronized(reflection.field(service, "mProcLock")!!) {
                processRecords(service).mapNotNull { record ->
                    if (record == null) return@mapNotNull null
                    val pid = reflection.call(record, "getPid") as Int
                    if (pid <= 0 || pid !in changedPids) return@mapNotNull null
                    PrioritySample(pid, reflection.field(record, "uid") as Int,
                        reflection.call(processState(record), "getCurAdj") as Int, sink.processEpoch(pid))
                }
            }
        }
        val pending = HashSet<Int>()
        for (sample in samples) {
            if (sample.curAdj == 1001 || sink.processEpoch(sample.pid) != sample.epoch) {
                pending += sample.pid
                continue
            }
            // API 37 LMK_PROCPRIO wire format from ProcessList.setOomAdj(IIIZ).
            val score = sink.priority(sample.pid, sample.uid, sample.curAdj)
            val request = ByteBuffer.allocate(24).putInt(1).putInt(sample.pid).putInt(sample.uid)
                .putInt(score).putInt(0).putInt(0)
            if (sink.processEpoch(sample.pid) != sample.epoch || writer.invoke(null, request, null) != true ||
                sink.processEpoch(sample.pid) != sample.epoch) pending += sample.pid
        }
        return pending
    }

    private fun processState(record: Any): Any = if (modernProcess?.isInstance(record) == true) record else reflection.field(record, "mState")!!
    private fun processRecords(service: Any): List<*> {
        val list = reflection.field(reflection.field(service, "mProcessList")!!, "mLruProcesses") as List<*>
        require(list.size <= 4096)
        return list
    }

    /** Worker-only process identity snapshot. RSS reads happen after releasing native locks. */
    fun priorityProcesses(apps: Map<String, AppKey>): List<PriorityProcess> {
        val service = checkNotNull(ams) { "Process service unavailable" }
        return synchronized(service) {
            synchronized(reflection.field(service, "mProcLock")!!) {
                processRecords(service).mapNotNull { record ->
                    if (record == null) return@mapNotNull null
                    val info = reflection.field(record, "info") as ApplicationInfo
                    val app = apps[info.packageName]?.takeIf { it.uid == info.uid } ?: return@mapNotNull null
                    val pid = reflection.call(record, "getPid") as Int
                    val processName = reflection.field(record, "processName") as String
                    val state = processState(record)
                    val modern = state === record
                    val shownUi = reflection.call(state, if (modern) "getHasShownUi" else "hasShownUi") == true
                    val uid = reflection.field(record, "uid") as Int
                    if (pid <= 0 || !regularProcess(uid, info) || (!shownUi && processName != info.processName)) null
                    else PriorityProcess(app, pid, processName, 0, sink.processEpoch(pid), reflection.call(state, "getCurAdj") as Int)
                }
            }
        }
    }

    fun runningProcessAdjs(): Map<String, Int> {
        val service = ams ?: error("No process service")
        return synchronized(service) {
            synchronized(reflection.field(service, "mProcLock")!!) {
                buildMap {
                    for (record in processRecords(service)) {
                        if (record == null) continue
                        val info = reflection.field(record, "info") as ApplicationInfo
                        val uid = reflection.field(record, "uid") as Int
                        if ((reflection.call(record, "getPid") as Int) <= 0 || !regularProcess(uid, info)) continue
                        val rawAdj = reflection.call(processState(record), "getCurAdj") as Int
                        // Only confirmed cached priorities (900..999) count as idle; invalid/starting
                        // values such as 1001 are normalized below 900 so they stay protected.
                        val adj = if (rawAdj in PermissionPolicy.CACHED_MIN_ADJ..PermissionPolicy.CACHED_MAX_ADJ) rawAdj
                            else minOf(rawAdj, PermissionPolicy.CACHED_MIN_ADJ - 1)
                        ProcessPackages.forEach(record, info.packageName) { pkg ->
                            val previous = this[pkg]
                            if (previous == null || adj < previous) this[pkg] = adj
                        }
                    }
                }
            }
        }
    }

    /** Worker only. Android owns its lock scopes and complete native teardown. */
    fun forceStop(ticket: StopTicket): Boolean {
        val service = ams ?: error("ActivityManagerService not captured")
        return stopCommit.run(ticket.app.packageName, ticket.app.userId) {
            reflection.call(service, "forceStopPackage", ticket.app.packageName, ticket.app.userId)
        }
    }

    private fun forceStopHook() {
        reflection.hook("force_stop_commit", "com.android.server.am.ActivityManagerService", "forceStopPackageLocked", {
            it.returnType == Boolean::class.javaPrimitiveType && reflection.names(it) == listOf(
                "java.lang.String", "int", "boolean", "boolean", "boolean", "boolean", "boolean", "boolean", "int", "java.lang.String")
        }, before = { p ->
            if (p.args[4] == true) {
                stopCommit.cancellation(p.args[0] as? String, p.args[8] as Int, Thread.holdsLock(p.thisObject))
                    ?.let { p.throwable = it }
            }
        })
    }

    fun discover() {
        if (reflection.capabilities["force_stop"] == null) runCatching {
            val service = ams ?: error("No activity service")
            val method = service.javaClass.getMethod("forceStopPackage", String::class.java, Int::class.javaPrimitiveType)
            require(method.returnType == Void.TYPE)
            reflection.capabilities["force_stop"] = HookCapability("installed", listOf(method.toGenericString()), "native force-stop; Android owns locking")
        }.onFailure { reflection.unavailable("force_stop", it) }
        // Hooks may be enabled after SystemUI started, for example after an independent pause.
        // Seed from real ProcessRecords; setPid keeps this cache safe against later PID reuse.
        if (systemUiProcesses.isEmpty() && reflection.capabilities["ui_process_identity"]?.status == "installed") {
            val pids = ams?.let { reflection.field(it, "mPidsSelfLocked") }
            if (pids != null) synchronized(pids) {
                val count = reflection.call(pids, "size") as Int
                require(count <= 4096) { "Process inventory exceeds limit" }
                for (i in 0 until count) {
                    val record = reflection.call(pids, "valueAt", i) ?: continue
                    val info = reflection.field(record, "info") as? ApplicationInfo ?: continue
                    val uid = reflection.field(record, "uid") as Int
                    if (info.packageName == "com.android.systemui" && reflection.field(record, "processName") == info.packageName &&
                        uid == systemUiUid && regularProcess(uid, info)) {
                        val pid = reflection.call(record, "getPid") as Int
                        if (pid > 0) systemUiProcesses[pid] = info.uid
                    }
                }
            }
        }
    }


    private fun regularProcess(uid: Int, info: ApplicationInfo): Boolean {
        // Android reserves app IDs 20000..29999 for SDK sandboxes and 90000..99999 for isolation.
        if (uid !in 0 until 100_000 || uid != info.uid || uid in 20_000..29_999) return false
        val isolated = runCatching { isIsolatedUid?.invoke(null, uid) as? Boolean }.getOrNull()
        return !(isolated ?: (uid in 90_000..99_999))
    }
}

/** Called under AMS and mProcLock. Only the wrapper's own accessors may read its mutable package map. */
internal object ProcessPackages {
    private fun getter(type: Class<*>, names: List<String>, allowMap: Boolean): Method? {
        var best: Method? = null
        var priority = names.size
        var current: Class<*>? = type
        scan@ while (current != null) {
            for (method in current.declaredMethods) {
                val rank = names.indexOf(method.name)
                if (rank !in 0 until priority || method.parameterCount != 0) continue
                val result = method.returnType
                if (Array<Any>::class.java.isAssignableFrom(result) || Collection::class.java.isAssignableFrom(result) ||
                    (allowMap && Map::class.java.isAssignableFrom(result))) {
                    best = method
                    priority = rank
                    if (rank == 0) break@scan
                }
            }
            current = current.superclass
        }
        return best?.apply { isAccessible = true }
    }

    private val wrapperLists = object : ClassValue<(Any) -> Any?>() {
        override fun computeValue(type: Class<*>): (Any) -> Any? {
            val method = getter(type, listOf("getPackageListLocked", "getPackageList", "getPackageNames"), allowMap = true)
            return { method?.invoke(it) }
        }
    }

    private val packageLists = object : ClassValue<(Any) -> Any?>() {
        override fun computeValue(type: Class<*>): (Any) -> Any? {
            val method = getter(type, listOf("getPackageList", "getProcessPackageNames"), allowMap = false)
            if (method != null) return { method.invoke(it) }
            val field = generateSequence(type) { it.superclass }.firstNotNullOfOrNull { current ->
                val fields = current.declaredFields
                fields.firstOrNull { it.name == "mPkgList" } ?: fields.firstOrNull { it.name == "pkgList" }
            } ?: return { null }
            field.isAccessible = true
            return { record ->
                when (val value = field.get(record)) {
                    null, is Array<*>, is Collection<*>, is Map<*, *> -> value
                    else -> wrapperLists.get(value.javaClass)(value)
                }
            }
        }
    }

    fun read(record: Any): Any? = packageLists.get(record.javaClass)(record)

    inline fun forEach(record: Any, primary: String, visit: (String) -> Unit) {
        visit(primary)
        when (val packages = read(record)) {
            is Array<*> -> {
                require(packages.size <= 4096)
                for (pkg in packages) if (pkg is String) visit(pkg)
            }
            is Collection<*> -> {
                require(packages.size <= 4096)
                for (pkg in packages) if (pkg is String) visit(pkg)
            }
            is Map<*, *> -> {
                require(packages.size <= 4096)
                for (pkg in packages.keys) if (pkg is String) visit(pkg)
            }
            null -> Unit
        }
    }
}
