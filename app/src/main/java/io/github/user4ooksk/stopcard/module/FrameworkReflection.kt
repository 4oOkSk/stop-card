package io.github.user4ooksk.stopcard.module

import android.os.IBinder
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
    private val fields = ConcurrentHashMap<String, Field>()
    private val methods = ConcurrentHashMap<String, Method>()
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
        val binder = if (value is IBinder) value else runCatching { call(value, "asBinder") }.getOrNull() ?: value
        return "${binder.javaClass.name}:${System.identityHashCode(binder)}"
    }

    fun hook(
        capability: String, className: String, name: String, matches: (Method) -> Boolean,
        before: ((XC_MethodHook.MethodHookParam) -> Unit)? = null,
        after: ((XC_MethodHook.MethodHookParam) -> Unit)? = null,
    ) {
        val handles = ArrayList<XC_MethodHook.Unhook>()
        try {
            val type = Class.forName(className, false, loader)
            val found = type.declaredMethods.filter { it.name == name && matches(it) }
            require(found.isNotEmpty()) { "No supported $className.$name contract" }
            for (method in found) handles += XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // Save context even when a capability was disabled by an earlier invocation.
                    // The paired finally must restore an enclosing call's exact provenance.
                    when {
                        capability in PROCESS_ORIGINS -> param.setObjectExtra("stopcard.processOrigin", processOrigins.get())
                        capability.endsWith("_context") -> param.setObjectExtra("stopcard.previous", serviceCalls.get())
                        capability == "pending_intent" || capability == "recents_open" || capability == "shortcut_open" -> {
                            param.setObjectExtra("stopcard.previous", launchSource.get())
                            param.setObjectExtra("stopcard.pendingObserved", pendingObserved.get())
                            param.setObjectExtra("stopcard.pendingCaller", pendingCaller.get())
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
                        when {
                            capability in PROCESS_ORIGINS -> processOrigins.set(param.getObjectExtra("stopcard.processOrigin") as? ProcessOrigin)
                            capability.endsWith("_context") -> serviceCalls.set(param.getObjectExtra("stopcard.previous") as? ServiceCall)
                            capability == "pending_intent" || capability == "recents_open" || capability == "shortcut_open" -> {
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

    fun field(instance: Any, name: String): Any? {
        val key = "${instance.javaClass.name}#$name"
        val f = fields[key] ?: run {
            var type: Class<*>? = instance.javaClass
            var result: Field? = null
            while (type != null && result == null) {
                val current = type
                result = runCatching { current.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
                type = type.superclass
            }
            (result ?: error("Missing field $key")).also { fields[key] = it }
        }
        return f.get(instance)
    }

    fun setField(instance: Any, name: String, value: Any) {
        field(instance, name)
        fields["${instance.javaClass.name}#$name"]!!.set(instance, value)
    }

    fun call(instance: Any, name: String, vararg args: Any?): Any? {
        val key = "${instance.javaClass.name}#$name(${args.joinToString { it?.javaClass?.name ?: "null" }})"
        val m = methods[key] ?: run {
            var type: Class<*>? = instance.javaClass
            var result: Method? = null
            while (type != null && result == null) {
                result = type.declaredMethods.firstOrNull { method ->
                    method.name == name && method.parameterCount == args.size && method.parameterTypes.indices.all { i ->
                        val arg = args[i]
                        if (arg == null) !method.parameterTypes[i].isPrimitive else boxed(method.parameterTypes[i]).isInstance(arg)
                    }
                }
                type = type.superclass
            }
            (result ?: error("Missing method $key")).apply { isAccessible = true }.also { methods[key] = it }
        }
        return m.invoke(instance, *args)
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
