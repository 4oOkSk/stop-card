package io.github.user4ooksk.stopcard.module

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import io.github.user4ooksk.stopcard.module.FrameworkReflection.ServiceCall
import io.github.user4ooksk.stopcard.module.OperationLifetimes.Kind
import io.github.user4ooksk.stopcard.policy.*
import java.util.concurrent.ConcurrentHashMap

internal class BackgroundComponentHooks(
    private val reflection: FrameworkReflection,
    private val sink: FrameworkCallbacks,
    private val lifetimes: OperationLifetimes,
    private val trustedSystemUi: (Int, Int) -> Boolean,
    private val recentsCaller: (Int, Int) -> Boolean,
    private val launcherCaller: (Int) -> Boolean,
) {
    private data class BroadcastOrigin(val caller: ActivityFact, val observed: Boolean)
    private val broadcastOrigins = java.util.WeakHashMap<Any, BroadcastOrigin>()
    @Volatile var nms: Any? = null
    @Volatile var providers = emptyMap<String, Triple<String, Int, String>>()
    private val notificationIntents = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var activeNotifications: Set<String>? = null
    private var lastNotificationScanAt = -5_000L

    fun install() {
        widgetHooks()
        serviceHooks()
        notificationHooks()
        broadcastHooks()
        providerHooks()
        jobHooks()
        alarmHooks()
        pendingIntentHooks()
    }

    private fun widgetHooks() {
        for ((method, parameters) in mapOf(
            "bindAppWidgetId" to listOf("java.lang.String", "int", "int", "android.content.ComponentName", "android.os.Bundle"),
            "deleteAppWidgetId" to listOf("java.lang.String", "int"),
            "deleteHost" to listOf("java.lang.String", "int"),
            "deleteAllHosts" to emptyList(),
        )) {
            reflection.hook("widget_$method", "com.android.server.appwidget.AppWidgetServiceImpl", method, {
                reflection.names(it) == parameters && it.returnType == (if (method == "bindAppWidgetId") Boolean::class.javaPrimitiveType else Void.TYPE)
            }, before = {
                val uid = Binder.getCallingUid()
                if (recentsCaller(uid, Binder.getCallingPid()) || uid == 1000 && Binder.getCallingPid() == android.os.Process.myPid())
                    sink.systemRolesChanged()
            }, after = {
                // Refresh again after the native lock is released, including failed requests.
                val uid = Binder.getCallingUid()
                if (recentsCaller(uid, Binder.getCallingPid()) || uid == 1000 && Binder.getCallingPid() == android.os.Process.myPid())
                    sink.systemRolesChanged()
            })
        }
        reflection.hook("widget_removal", "com.android.server.appwidget.AppWidgetServiceImpl", "removeWidgetLocked", {
            val n = reflection.names(it)
            it.returnType == Void.TYPE &&
                (n == listOf("com.android.server.appwidget.AppWidgetServiceImpl\$Widget") ||
                    n == listOf("com.android.server.appwidget.AppWidgetServiceImpl\$Widget", "boolean"))
        }, before = { p ->
            val widget = p.args[0] ?: return@hook
            val provider = reflection.field(widget, "provider") ?: return@hook
            val id = reflection.field(provider, "id") ?: return@hook
            val uid = reflection.field(id, "uid") as Int
            val component = reflection.field(id, "componentName") as ComponentName
            if (uid >= 0 && uid / 100000 == 0) sink.widgetRemoving(component.packageName)
        })
    }

    private fun serviceHooks() {
        for ((method, kind) in listOf("startServiceLocked" to EntryKind.SERVICE, "bindServiceLocked" to EntryKind.BIND)) {
            reflection.hook("${kind.name.lowercase()}_context", "com.android.server.am.ActiveServices", method, {
                val n = reflection.names(it)
                if (kind == EntryKind.SERVICE) n.take(7) == listOf("android.app.IApplicationThread", "android.content.Intent", "java.lang.String", "int", "int", "boolean", "java.lang.String") && it.returnType == ComponentName::class.java
                else n.take(5) == listOf("android.app.IApplicationThread", "android.os.IBinder", "android.content.Intent", "java.lang.String", "android.app.IServiceConnection") && n.takeLast(2) == listOf("java.lang.String", "int") && it.returnType == Int::class.javaPrimitiveType
            }, before = { p ->
                val source = if (kind == EntryKind.SERVICE) p.args[6] as? String else p.args[p.args.size - 2] as? String
                reflection.serviceCalls.set(ServiceCall(kind, source, if (kind == EntryKind.SERVICE) p.args[4] as Int else Binder.getCallingUid(), Binder.getCallingPid()))
            }, after = { p ->
                val context = reflection.serviceCalls.get()
                val record = context?.record
                if (record != null) {
                    val name = reflection.field(record, "name") as ComponentName
                    val success = !p.hasThrowable() && if (kind == EntryKind.SERVICE) p.result == name else (p.result as? Int ?: 0) > 0
                    // A bound service can still be executing onDestroy after its final unbind.
                    val id = if (kind == EntryKind.BIND && !success) "failed_bind:${reflection.token(record)}" else reflection.token(record)
                    if (sink.component(id, context.source, CallTarget(name.packageName, name.flattenToString(), kind), success))
                        lifetimes.started(id, record, Kind.SERVICE)
                }
            })
        }
        reflection.hook("service_lookup", "com.android.server.am.ActiveServices", "retrieveServiceLocked", {
            it.returnType.name == "com.android.server.am.ActiveServices\$ServiceLookupResult" && reflection.names(it).firstOrNull() == "android.content.Intent"
        }, after = { p ->
            val context = reflection.serviceCalls.get() ?: return@hook
            val result = p.result ?: return@hook
            val r = reflection.field(result, "record") ?: return@hook
            val name = reflection.field(r, "name") as ComponentName
            val info = reflection.field(r, "appInfo") as ApplicationInfo
            if (info.uid / 100_000 != 0) return@hook
            val target = CallTarget(name.packageName, name.flattenToString(), context.kind)
            // SystemUI must bind a tile before it can show its state or deliver a click.
            // Use the resolved, permission-protected service and the actual caller process;
            // a package name or QS_TILE action supplied by another app is insufficient.
            val permission = (reflection.field(r, "serviceInfo") as ServiceInfo).permission
            val action = (p.args[0] as? Intent)?.action
            val systemBinding = context.kind == EntryKind.BIND && info.uid / 100000 == 0 && when {
                context.source == "com.android.systemui" && trustedSystemUi(context.uid, context.pid) ->
                    action == android.service.quicksettings.TileService.ACTION_QS_TILE && permission == android.Manifest.permission.BIND_QUICK_SETTINGS_TILE
                context.source == "android" && context.uid == 1000 && context.pid == android.os.Process.myPid() ->
                    permission == android.Manifest.permission.BIND_VPN_SERVICE ||
                        action == "android.content.SyncAdapter"
                else -> false
            }
            val decision = if (systemBinding) sink.entry(0, target, context.uid, context.source, systemEntry =
                if (permission == android.Manifest.permission.BIND_VPN_SERVICE) SystemEntry.VPN_BINDING else SystemEntry.SYSTEM_BINDING)
                else entry(info.uid / 100000, target, context.uid, context.source)
            if (!decision.allow) {
                // Both callers check res == null before creating AppBindRecord/ConnectionRecord:
                // startServiceLocked returns null; bindServiceLocked returns 0 (not bound).
                p.result = null
            } else {
                context.record = r
                // The connection is tracked only after Android actually adds it, below.
            }
        })
        try {
            val type = Class.forName("com.android.server.am.ConnectionRecord", false, reflection.loader)
            XposedBridge.hookAllConstructors(type, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) = reflection.guarded("binding_lifetime") {
                    if (param.hasThrowable()) return@guarded
                    val context = reflection.serviceCalls.get() ?: return@guarded
                    val binding = reflection.field(param.thisObject, "binding") ?: return@guarded
                    val service = reflection.field(binding, "service") ?: return@guarded
                    if ((reflection.field(service, "appInfo") as ApplicationInfo).uid / 100_000 != 0) return@guarded
                    val name = reflection.field(service, "name") as ComponentName
                    val id = reflection.token(param.thisObject)
                    if (sink.binding(id, context.source, CallTarget(name.packageName, name.flattenToString(), EntryKind.BIND), true))
                        lifetimes.started(id, param.thisObject, Kind.BINDING)
                }
            })
            reflection.capabilities["binding_lifetime"] = HookCapability("installed", listOf("ConnectionRecord.<init>"))
        } catch (e: Throwable) { reflection.unavailable("binding_lifetime", e) }
        reflection.hook("binding_remove", "com.android.server.am.ActiveServices", "removeConnectionLocked", {
            it.returnType == Int::class.javaPrimitiveType && reflection.names(it).firstOrNull() == "com.android.server.am.ConnectionRecord"
        }, after = { p ->
            val conn = p.args[0] ?: return@hook
            val id = reflection.token(conn)
            lifetimes.ended(id)
            sink.binding(id, null, CallTarget("", kind = EntryKind.BIND), false)
        })
        // bringDownServiceLocked only schedules onDestroy. Release after Android processes the
        // completion (also used when the hosting process dies), never while onDestroy is running.
        reflection.hook("service_finish", "com.android.server.am.ActiveServices", "serviceDoneExecutingLocked", {
            it.returnType == Void.TYPE && reflection.names(it) == listOf("com.android.server.am.ServiceRecord", "boolean", "boolean", "boolean", "int")
        }, after = { p ->
            val r = p.args[0] ?: return@hook
            if (!p.hasThrowable() && p.args[2] == true && (reflection.field(r, "executeNesting") as Int) <= 0)
                finished(reflection.token(r))
        })
        reflection.hook("service_teardown", "com.android.server.am.ActiveServices", "bringDownServiceLocked", {
            it.returnType == Void.TYPE && reflection.names(it) in listOf(
                listOf("com.android.server.am.ServiceRecord", "boolean"),
                listOf("com.android.server.am.ServiceRecord", "boolean", "int"))
        }, after = { p ->
            val r = p.args[0] ?: return@hook
            // Cancelled pending services have no app callback. A scheduled destroy has nesting > 0.
            if (!p.hasThrowable() && reflection.field(r, "destroying") == false && reflection.field(r, "executeNesting") == 0)
                finished(reflection.token(r))
        })
    }

    private fun notificationHooks() {
        reflection.hook("notifications", "com.android.server.notification.NotificationManagerService", "checkDisqualifyingFeatures", {
            it.returnType == Boolean::class.javaPrimitiveType && reflection.names(it) == listOf("int", "int", "int", "java.lang.String", "com.android.server.notification.NotificationRecord", "boolean", "boolean")
        }, after = { p ->
            if (p.hasThrowable() || p.result != true) return@hook
            val record = p.args[4] ?: return@hook
            val sbn = reflection.call(record, "getSbn") ?: return@hook
            val pkg = reflection.call(sbn, "getPackageName") as? String ?: return@hook
            val user = p.args[0] as Int
            val decision = sink.entry(user, CallTarget(pkg, kind = EntryKind.NOTIFICATION), Binder.getCallingUid(), reflection.call(sbn, "getOpPkg") as? String)
            if (!decision.allow) {
                // Native identity/FGS policy has run, but the notification has not been queued.
                // Report the same not-shown outcome used by the native UPDATE_ONLY path.
                reflection.call(p.thisObject, "maybeReportForegroundServiceUpdate", record, false)
                p.result = false
            } else {
                if (user == 0) sink.notificationPosted(pkg)
                if (notificationIntents.size < 8192) runCatching { recordNotificationSbn(sbn, notificationIntents) }
            }
        })
    }

    private fun broadcastHooks() {
        // A PendingIntent returns before asynchronous delivery. Keep provenance on the actual
        // native broadcast record, never on the Binder thread that later dispatches a receiver.
        try {
            val type = Class.forName("com.android.server.am.BroadcastRecord", false, reflection.loader)
            XposedBridge.hookAllConstructors(type, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    reflection.guarded("broadcast_origin") {
                        val record = param.thisObject
                        val intent = reflection.field(record, "intent") as? Intent
                        val component = intent?.component
                        if (intent != null && component != null && intent.action in WIDGET_REMOVALS && reflection.field(record, "userId") == 0 &&
                            reflection.field(record, "callingUid") == 1000 && reflection.field(record, "callerPackage") == "android" &&
                            (reflection.field(record, "receivers") as? List<*>)?.isNotEmpty() == true) {
                            val id = reflection.token(record)
                            if (sink.widgetQueued(id, CallTarget(component.packageName, component.flattenToString(), EntryKind.BROADCAST)))
                                lifetimes.started(id, record, Kind.BROADCAST)
                        }
                        val origin = reflection.pendingCaller.get()?.let { BroadcastOrigin(it, reflection.pendingObserved.get() == true) }
                            ?: param.args.firstOrNull()?.takeIf(type::isInstance)?.let { synchronized(broadcastOrigins) { broadcastOrigins[it] } }
                            ?: return@guarded
                        if (reflection.field(param.thisObject, "callingUid") != origin.caller.uid) return@guarded
                        val receivers = reflection.field(param.thisObject, "receivers") as? List<*>
                        if (receivers != null && receivers.isEmpty()) return@guarded
                        synchronized(broadcastOrigins) {
                            if (broadcastOrigins.size >= 512 && !broadcastOrigins.containsKey(param.thisObject)) {
                                broadcastOrigins.keys.removeAll { rec ->
                                    val total = (reflection.field(rec, "receivers") as? List<*>)?.size ?: 0
                                    val done = reflection.field(rec, "terminalCount") as? Int ?: 0
                                    done >= total
                                }
                                if (broadcastOrigins.size >= 512) return@guarded
                            }
                            broadcastOrigins[param.thisObject] = origin
                        }
                    }
                }
            })
            reflection.capabilities["broadcast_origin"] = HookCapability("installed", listOf("BroadcastRecord.<init>"))
        } catch (e: Throwable) { reflection.unavailable("broadcast_origin", e) }
        reflection.hook("broadcast", "com.android.server.am.BroadcastSkipPolicy", "shouldSkipMessage", {
            // The Object overloads only forward and can be inlined by ART. Observe the native
            // policy bodies so cold and warm receivers both pass the same permission boundary.
            val types = reflection.names(it)
            it.returnType == String::class.java && types.size in 2..3 &&
                types[0] == "com.android.server.am.BroadcastRecord" &&
                types[1] in setOf("android.content.pm.ResolveInfo", "com.android.server.am.BroadcastFilter") &&
                (types.size == 2 || types[2] == "boolean")
        }, after = { p ->
            if (p.result != null || p.hasThrowable()) return@hook
            if (p.args.size == 3 && p.args[2] == true) return@hook // Native enqueue preflight is not delivery.
            val receiver = p.args[1] ?: return@hook
            val info = if (receiver is android.content.pm.ResolveInfo) receiver.activityInfo else null
            val pkg = info?.packageName ?: reflection.field(receiver, "packageName") as? String ?: return@hook
            val uid = info?.applicationInfo?.uid ?: reflection.field(receiver, "owningUid") as Int
            if (uid / 100_000 != 0) return@hook
            val component = info?.let { ComponentName(it.packageName, it.name).flattenToString() }
            val record = p.args[0] ?: return@hook
            val origin = synchronized(broadcastOrigins) { broadcastOrigins[record] }
            val callerUid = reflection.field(record, "callingUid") as Int
            val callerPackage = reflection.field(record, "callerPackage") as? String
            val target = CallTarget(pkg, component, EntryKind.BROADCAST)
            val intent = reflection.field(record, "intent") as? Intent ?: return@hook
            val widget = callerUid == 1000 && callerPackage == "android" && info != null &&
                intent.action in WIDGET_ACTIONS && intent.component == ComponentName(pkg, info.name)
            val decision = sink.entry(uid / 100000, target,
                callerUid, callerPackage, origin?.observed == true,
                if (widget) SystemEntry.WIDGET_BROADCAST else null)
            if (!decision.allow) p.result = "Stop Card: no runtime permission"
            else {
                val token = reflection.token(record)
                if (sink.component(token, callerPackage, target, true)) lifetimes.started(token, record, Kind.BROADCAST)
            }
            // The native queue consumes this reason in both cold and warm dispatch,
            // sets DELIVERY_SKIPPED, and advances completion/timeout state itself.
        })
        // The queue was renamed in Android 17. The record owns the actual state transition on
        // both versions; inspect its committed state, including no-op terminal transitions.
        reflection.hook("broadcast_lifetime", "com.android.server.am.BroadcastRecord", "setDeliveryState", {
            it.returnType == Boolean::class.javaPrimitiveType && reflection.names(it) in listOf(
                listOf("int", "int", "java.lang.String"), listOf("int", "int", "java.lang.String", "int"))
        }, before = { p ->
            val index = p.args[0] as Int
            val delivery = reflection.field(p.thisObject, "delivery") as? IntArray ?: return@hook
            if (index in delivery.indices) p.setObjectExtra("stopcard.delivery", delivery[index])
        }, after = { p ->
            if (p.hasThrowable()) return@hook
            val r = p.thisObject
            val index = p.args[0] as Int
            val delivery = reflection.field(r, "delivery") as? IntArray ?: return@hook
            val state = if (index in delivery.indices) delivery[index] else return@hook
            val previous = p.getObjectExtra("stopcard.delivery") as? Int ?: return@hook
            if (state == previous) return@hook
            val receivers = reflection.field(r, "receivers") as? List<*> ?: return@hook
            val receiver = receivers.getOrNull(index) ?: return@hook
            val info = (receiver as? android.content.pm.ResolveInfo)?.activityInfo
            val uid = info?.applicationInfo?.uid ?: reflection.field(receiver, "owningUid") as Int
            val pkg = info?.packageName ?: reflection.field(receiver, "packageName") as? String ?: return@hook
            val name = info?.let { ComponentName(it.packageName, it.name).flattenToString() }
            // Release ROMs can strip the compile-time constants; use the record's native names.
            val (scheduled, terminal) = reflection.delivery(r, state)
            val track = uid / 100_000 == 0 && (scheduled || (terminal && reflection.delivery(r, previous).scheduled))
            val complete = terminal && reflection.field(r, "terminalCount") == receivers.size
            if (!track && !complete) return@hook
            val token = reflection.token(r)
            if (track) {
                val id = "$token:$index"
                if (terminal) lifetimes.ended(id)
                if (sink.component(id, reflection.field(r, "callerPackage") as? String, CallTarget(pkg, name, EntryKind.BROADCAST), !terminal))
                    lifetimes.started(id, r, Kind.BROADCAST, index)
            }
            if (complete) {
                // An ordered broadcast may have no scheduled receiver between two deliveries.
                finished(token)
                synchronized(broadcastOrigins) { broadcastOrigins.remove(r) }
            }
        })
    }

    private fun providerHooks() {
        reflection.hook("provider", "com.android.server.am.ContentProviderHelper", "getContentProviderImpl", {
            it.returnType.name == "android.app.ContentProviderHolder" && reflection.names(it) == listOf("android.app.IApplicationThread", "java.lang.String", "android.os.IBinder", "int", "java.lang.String", "java.lang.String", "boolean", "int")
        }, before = { p ->
            val providerName = p.args[1] as? String ?: return@hook
            val owner = providers[providerName] ?: return@hook
            val user = p.args[7] as Int
            if (user != 0) return@hook
            val target = CallTarget(owner.first, owner.third, EntryKind.PROVIDER)
            val callerUid = (p.args[3] as Int).let { if (it < 0) Binder.getCallingUid() else it }
            val source = p.args[4] as? String
            p.setObjectExtra("stopcard.provider", target)
            p.setObjectExtra("stopcard.source", source)
            if (!entry(user, target, callerUid, source).allow) p.result = null
            // Null is the native unavailable-provider result. No stable/unstable reference or
            // ContentProviderConnection has been created at this entry point.
        }, after = { p ->
            val target = p.getObjectExtra("stopcard.provider") as? CallTarget ?: return@hook
            val source = p.getObjectExtra("stopcard.source") as? String
            val connection = if (!p.hasThrowable()) p.result?.let { reflection.field(it, "connection") } else null
            val id = connection?.let(reflection::token) ?: "provider_failed"
            if (sink.component(id, source, target, connection != null) && connection != null)
                lifetimes.started(id, connection, Kind.PROVIDER)
        })
        reflection.hook("provider_finish", "com.android.server.am.ContentProviderHelper", "handleProviderRemoval", {
            it.returnType == Void.TYPE && reflection.names(it) == listOf("com.android.server.am.ContentProviderConnection", "boolean", "boolean")
        }, after = { p ->
            val connection = p.args[0] ?: return@hook
            if (!p.hasThrowable() && reflection.call(connection, "totalRefCount") == 0) finished(reflection.token(connection))
        })
    }

    private fun jobHooks() {
        reflection.hook("job", "com.android.server.job.JobServiceContext", "executeRunnableJob", {
            it.returnType == Boolean::class.javaPrimitiveType && reflection.names(it) == listOf("com.android.server.job.controllers.JobStatus", "int")
        }, before = { p ->
            val job = p.args[0] ?: return@hook
            val info = reflection.call(job, "getJob") as? android.app.job.JobInfo ?: return@hook
            val uid = reflection.call(job, "getUid") as Int
            val component = info.service
            if (!sink.entry(uid / 100000, CallTarget(component.packageName, component.flattenToString(), EntryKind.JOB), uid).allow) p.result = false
            // false is the native pre-execution failure path. The concurrency manager handles
            // the unstarted context; mRunningJob and callbacks remain untouched.
        })
    }

    private fun alarmHooks() {
        reflection.hook("alarm", "com.android.server.alarm.AlarmManagerService\$DeliveryTracker", "deliverLocked", {
            it.returnType == Void.TYPE && reflection.names(it) == listOf("com.android.server.alarm.Alarm", "long")
        }, before = { p ->
            val alarm = p.args[0] ?: return@hook
            val uid = reflection.field(alarm, "creatorUid") as Int
            val pkg = reflection.field(alarm, "sourcePackage") as? String ?: reflection.field(alarm, "packageName") as? String ?: return@hook
            if (!sink.entry(uid / 100000, CallTarget(pkg, kind = EntryKind.ALARM), uid).allow) {
                val service = reflection.field(p.thisObject, "this\$0")!!
                val listener = reflection.field(alarm, "listener")
                val sent = if (listener == null) "mSendCount" else "mListenerCount"
                val finished = if (listener == null) "mSendFinishCount" else "mListenerFinishCount"
                val sendCount = reflection.field(service, sent) as Int
                val finishCount = reflection.field(service, finished) as Int
                val binder = listener?.let { reflection.call(it, "asBinder") as IBinder }
                val recipient = if (listener == null) null else reflection.field(service, "mListenerDeathRecipient") as IBinder.DeathRecipient
                // Once cleanup begins, never fall through and deliver the same alarm again.
                // All reflective reads are validated before committing the native rejection.
                p.result = null
                reflection.setField(service, sent, sendCount + 1)
                reflection.setField(service, finished, finishCount + 1)
                if (binder != null && recipient != null) binder.unlinkToDeath(recipient, 0)
            }
            // deliverAlarmsLocked still decrements the scheduled alarm count. DeliveryTracker
            // has not acquired its wake lock or posted listener/PI timeout accounting yet.
        })
    }

    private fun pendingIntentHooks() {
        reflection.hook("pending_intent", "com.android.server.am.PendingIntentRecord", "sendInner", {
            it.returnType == Int::class.javaPrimitiveType && reflection.names(it).take(4) == listOf("android.app.IApplicationThread", "int", "android.content.Intent", "java.lang.String")
        }, before = { p ->
            val key = reflection.field(p.thisObject, "key") ?: return@hook
            val creator = reflection.field(key, "packageName") as? String ?: return@hook
            val uid = reflection.field(p.thisObject, "uid") as Int
            reflection.pendingCaller.set(ActivityFact("pending:$uid", creator, uid, null, false))
            val sender = Binder.getCallingUid()
            if (trustedSystemUi(sender, Binder.getCallingPid())) {
                if (reflection.token(p.thisObject) in notificationIntents) reflection.launchSource.set(OpenSource.NOTIFICATION)
                else reflection.pendingObserved.set(true)
            } else if (launcherCaller(sender)) reflection.pendingObserved.set(true)
            // Gate the final resolved Activity/service/receiver after native user and fill-in
            // resolution. A creator package or mutable original Intent is not the target identity.
        })
    }

    private fun entry(userId: Int, target: CallTarget, sourceUid: Int = -1, sourcePackage: String? = null): EntryDecision {
        return sink.entry(userId, target, sourceUid, sourcePackage, reflection.pendingObserved.get() == true)
    }

    private fun finished(token: String) {
        lifetimes.ended(token)
        sink.activityFinished(token)
    }

    fun reconcileOperations(service: Any, tracked: Set<String>) {
        synchronized(service) {
            synchronized(reflection.field(service, "mProcLock")!!) {
                val services = reflection.field(service, "mServices")!!
                lifetimes.review(Kind.SERVICE, tracked, { record, _ ->
                    val map = reflection.call(reflection.field(services, "mServiceMap")!!, "get", reflection.field(record, "userId") as Int)
                    (map?.let { (reflection.field(it, "mServicesByInstanceName") as Map<*, *>).containsValue(record) } == true) ||
                        listOf("mPendingServices", "mRestartingServices", "mDestroyingServices").any {
                            (reflection.field(services, it) as Collection<*>).contains(record)
                        }
                }, sink::activityFinished)
                lifetimes.review(Kind.BINDING, tracked, { record, _ ->
                    val binding = reflection.field(record, "binding")!!
                    (reflection.field(binding, "connections") as Collection<*>).contains(record)
                }, { token ->
                    sink.binding(token, null, CallTarget("", kind = EntryKind.BIND), false)
                })
                lifetimes.review(Kind.PROVIDER, tracked, { record, _ ->
                    val provider = reflection.field(record, "provider")!!
                    reflection.field(record, "dead") != true && (reflection.call(record, "totalRefCount") as Int) > 0 &&
                        (0 until (reflection.call(provider, "numberOfConnections") as Int)).any {
                            reflection.call(provider, "getConnectionsAt", it) === record
                        }
                }, sink::activityFinished)
                lifetimes.review(Kind.BROADCAST, tracked, { record, receiver ->
                    if (receiver >= 0) !reflection.delivery(record, (reflection.field(record, "delivery") as IntArray)[receiver]).terminal
                    else (reflection.field(record, "terminalCount") as Int) < (reflection.field(record, "receivers") as List<*>).size
                }, sink::activityFinished)
            }
        }
    }

    private fun recordNotificationSbn(sbn: Any, target: MutableCollection<String>) {
        val notification = reflection.call(sbn, "getNotification") as? Notification ?: return
        fun addIntent(intent: PendingIntent?) { intent?.let { reflection.call(it, "getTarget") }?.let { target.add(reflection.token(it)) } }
        addIntent(notification.contentIntent)
        notification.actions.orEmpty().forEach { addIntent(it.actionIntent) }
    }

    fun activeNotificationPackages(): Set<String>? = activeNotifications

    fun refreshNotificationIntents(force: Boolean = false) {
        val service = nms ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && reflection.capabilities["notification_open"]?.status == "installed" && now - lastNotificationScanAt in 0 until 2_500) return
        lastNotificationScanAt = now
        runCatching {
            val lock = reflection.field(service, "mNotificationLock")!!
            val intents = HashSet<String>()
            val packages = HashSet<String>()
            synchronized(lock) {
                val list = reflection.field(service, "mNotificationList") as List<*>
                require(list.size <= 4096)
                for (record in list.filterNotNull()) {
                    val sbn = reflection.call(record, "getSbn") ?: continue
                    recordNotificationSbn(sbn, intents)
                    val pkg = reflection.call(sbn, "getPackageName") as? String
                    val uid = reflection.call(sbn, "getUid") as? Int ?: -1
                    if (!pkg.isNullOrBlank() && uid / 100_000 == 0) packages += pkg
                }
            }
            notificationIntents.retainAll(intents)
            notificationIntents.addAll(intents)
            activeNotifications = packages
            reflection.capabilities["notification_open"] = HookCapability("installed", detail = "SystemUI process and posted notification content/action PendingIntent identity")
        }.onFailure {
            notificationIntents.clear()
            activeNotifications = null
            reflection.unavailable("notification_open", it)
        }
    }

    private companion object {
        val WIDGET_REMOVALS = setOf("android.appwidget.action.APPWIDGET_DELETED", "android.appwidget.action.APPWIDGET_DISABLED")
        val WIDGET_ACTIONS = setOf(
            "android.appwidget.action.APPWIDGET_ENABLED", "android.appwidget.action.APPWIDGET_UPDATE",
            "android.appwidget.action.APPWIDGET_ENABLE_AND_UPDATE", "android.appwidget.action.APPWIDGET_OPTIONS_CHANGED",
            "android.appwidget.action.APPWIDGET_DELETED", "android.appwidget.action.APPWIDGET_DISABLED",
            "android.appwidget.action.APPWIDGET_RESTORED",
        )
    }
}
