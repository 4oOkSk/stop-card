package io.github.user4ooksk.stopcard.module

import android.os.IBinder
import android.os.IInterface
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import io.github.user4ooksk.stopcard.policy.EntryKind
import io.github.user4ooksk.stopcard.policy.OpenSource
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/** Checked native reflection and Hook registration for the system_server class loader. */
internal class FrameworkReflection(val loader: ClassLoader, private val sink: FrameworkCallbacks) {
    val capabilities = ConcurrentHashMap<String, HookCapability>()
    private val disabled = ConcurrentHashMap.newKeySet<String>()
    private val fields = object : ClassValue<ConcurrentHashMap<String, Field>>() {
        override fun computeValue(type: Class<*>) = ConcurrentHashMap<String, Field>()
    }
    private class Calls {
        val zero = ConcurrentHashMap<String, Method>()
        val one = ConcurrentHashMap<String, ConcurrentHashMap<Class<*>, Method>>()
        val many = ConcurrentHashMap<Pair<String, List<Class<*>?>>, Method>()
        val delivery = ConcurrentHashMap<Int, Delivery>()
    }
    private val methods = object : ClassValue<Calls>() {
        override fun computeValue(type: Class<*>) = Calls()
    }
    internal data class Delivery(val scheduled: Boolean, val terminal: Boolean)
    fun delivery(record: Any, state: Int): Delivery {
        val cache = methods.get(record.javaClass).delivery
        return cache[state] ?: Delivery(call(record, "deliveryStateToString", state) == "SCHEDULED",
            call(record, "isDeliveryStateTerminal", state) == true).also { if (state in 0..63) cache[state] = it }
    }
    val launchSource = ThreadLocal<OpenSource?>()
    val pendingObserved = ThreadLocal<Boolean?>()
    val pendingCaller = ThreadLocal<ActivityFact?>()
    val serviceCalls = ThreadLocal<ServiceCall?>()
    val processOrigins = ThreadLocal<ProcessOrigin?>()

    data class ServiceCall(val kind: EntryKind, val source: String?, val uid: Int, val pid: Int, var record: Any? = null)
    data class ProcessOrigin(val target: String, val component: String?, val uid: Int, val source: String?)

    fun captureClass(name: String, capability: String, action: (Any) -> Unit) {
        try {
            val type = Class.forName(name, false, loader)
            XposedBridge.hookAllConstructors(type, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    guarded(capability) { action(param.thisObject); sink.wake() }
                }
            })
            capabilities[capability] = HookCapability("installed", listOf("$name.<init>"))
        } catch (e: Throwable) { unavailable(capability, e) }
    }

    fun token(value: Any): String {
        val binder = when (value) {
            is IBinder -> value
            is IInterface -> value.asBinder() ?: value
            else -> value
        }
        return "${binder.javaClass.name}:${System.identityHashCode(binder)}"
    }

    private enum class Save { ORIGIN, SERVICE, LAUNCH, NONE }

    fun hook(
        capability: String, className: String, name: String, matches: (Method) -> Boolean,
        before: ((XC_MethodHook.MethodHookParam) -> Unit)? = null,
        after: ((XC_MethodHook.MethodHookParam) -> Unit)? = null,
    ) {
        val save = when {
            capability in PROCESS_ORIGINS -> Save.ORIGIN
            capability.endsWith("_context") -> Save.SERVICE
            capability == "pending_intent" || capability == "recents_open" || capability == "shortcut_open" -> Save.LAUNCH
            else -> Save.NONE
        }
        val handles = ArrayList<XC_MethodHook.Unhook>()
        try {
            val type = Class.forName(className, false, loader)
            val found = type.declaredMethods.filter { it.name == name && matches(it) }
            require(found.isNotEmpty()) { "No supported $className.$name contract" }
            for (method in found) handles += XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // Save context even when a capability was disabled by an earlier invocation.
                    // The paired finally must restore an enclosing call's exact provenance.
                    when (save) {
                        Save.ORIGIN -> processOrigins.get()?.let { param.setObjectExtra("stopcard.processOrigin", it) }
                        Save.SERVICE -> serviceCalls.get()?.let { param.setObjectExtra("stopcard.previous", it) }
                        Save.NONE -> Unit
                        Save.LAUNCH -> {
                            launchSource.get()?.let { param.setObjectExtra("stopcard.previous", it) }
                            pendingObserved.get()?.let { param.setObjectExtra("stopcard.pendingObserved", it) }
                            pendingCaller.get()?.let { param.setObjectExtra("stopcard.pendingCaller", it) }
                        }
                    }
                    if (before != null) guarded(capability) { before(param) }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        if (after != null) guarded(capability) { after(param) }
                    } finally {
                        // Restore provenance even if a capability disabled itself during entry.
                        // Nested service/PI calls must not leave trust on the Binder thread.
                        when (save) {
                            Save.ORIGIN -> processOrigins.set(param.getObjectExtra("stopcard.processOrigin") as? ProcessOrigin)
                            Save.SERVICE -> serviceCalls.set(param.getObjectExtra("stopcard.previous") as? ServiceCall)
                            Save.NONE -> Unit
                            Save.LAUNCH -> {
                                launchSource.set(param.getObjectExtra("stopcard.previous") as? OpenSource)
                                pendingObserved.set(param.getObjectExtra("stopcard.pendingObserved") as? Boolean)
                                pendingCaller.set(param.getObjectExtra("stopcard.pendingCaller") as? ActivityFact)
                            }
                        }
                    }
                }
            })
            capabilities[capability] = HookCapability("installed", found.map { it.toGenericString() })
        } catch (e: Throwable) {
            handles.asReversed().forEach { runCatching { it.unhook() } }
            unavailable(capability, e)
        }
    }

    inline fun guarded(capability: String, action: () -> Unit) {
        if (capability in disabled) return
        try { action() }
        catch (e: Throwable) {
            disabled += capability
            val previous = capabilities[capability]
            capabilities[capability] = HookCapability("degraded", previous?.methods.orEmpty(),
                detail = "${e.javaClass.simpleName}: ${e.message.orEmpty().take(160)}")
            sink.fault(capability, e)
        }
    }

    fun unavailable(capability: String, e: Throwable) {
        capabilities[capability] = HookCapability("unavailable", detail = "${e.javaClass.simpleName}: ${e.message}")
    }
    fun names(method: Method) = method.parameterTypes.map { it.name }

    private fun resolveField(type: Class<*>, name: String): Field {
        val cache = fields.get(type)
        cache[name]?.let { return it }
        var current: Class<*>? = type
        while (current != null) {
            val field = current.declaredFields.firstOrNull { it.name == name }
            if (field != null) {
                field.isAccessible = true
                cache[name] = field
                return field
            }
            current = current.superclass
        }
        error("Missing field ${type.name}#$name")
    }

    fun field(instance: Any, name: String): Any? = resolveField(instance.javaClass, name).get(instance)

    fun setField(instance: Any, name: String, value: Any) = resolveField(instance.javaClass, name).set(instance, value)

    fun call(instance: Any, name: String): Any? {
        val cache = methods.get(instance.javaClass).zero
        val method = cache[name] ?: resolveMethod(instance.javaClass, name, emptyArray()).also { cache[name] = it }
        return method.invoke(instance)
    }

    fun call(instance: Any, name: String, arg: Any?): Any? {
        val calls = methods.get(instance.javaClass).one
        val cache = calls[name] ?: calls.computeIfAbsent(name) { ConcurrentHashMap() }
        val key = arg?.javaClass ?: Void.TYPE
        val method = cache[key] ?: resolveMethod(instance.javaClass, name, arrayOf(arg)).also { cache[key] = it }
        return method.invoke(instance, arg)
    }

    fun call(instance: Any, name: String, vararg args: Any?): Any? {
        val cache = methods.get(instance.javaClass).many
        val key = name to args.map { it?.javaClass }
        val method = cache[key] ?: resolveMethod(instance.javaClass, name, args).also { cache[key] = it }
        return method.invoke(instance, *args)
    }

    private fun resolveMethod(type: Class<*>, name: String, args: Array<out Any?>): Method {
        var current: Class<*>? = type
        while (current != null) {
            current.declaredMethods.firstOrNull { method ->
                method.name == name && method.parameterCount == args.size && method.parameterTypes.indices.all { i ->
                    val arg = args[i]
                    if (arg == null) !method.parameterTypes[i].isPrimitive else boxed(method.parameterTypes[i]).isInstance(arg)
                }
            }?.let { it.isAccessible = true; return it }
            current = current.superclass
        }
        error("Missing method ${type.name}#$name")
    }

    private fun boxed(type: Class<*>): Class<*> = when (type) {
        Int::class.javaPrimitiveType -> Int::class.javaObjectType
        Long::class.javaPrimitiveType -> Long::class.javaObjectType
        Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
        Float::class.javaPrimitiveType -> Float::class.javaObjectType
        else -> type
    }

    private companion object {
        val PROCESS_ORIGINS = setOf("process_service_origin", "process_broadcast_origin")
    }
}
