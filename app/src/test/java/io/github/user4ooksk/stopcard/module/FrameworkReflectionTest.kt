package io.github.user4ooksk.stopcard.module

import android.os.IBinder
import android.os.IInterface
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class FrameworkReflectionTest {
    private val loader = javaClass.classLoader!!
    private val reflection = FrameworkReflection(loader, Proxy.newProxyInstance(loader,
        arrayOf(FrameworkCallbacks::class.java)) { _, _, _ -> error("Unexpected callback") } as FrameworkCallbacks)

    private open class Base {
        private var score = 1
        fun value() = score
        fun value(i: Int) = score + i
        fun value(s: String) = s
    }
    private class Record : Base() {
        var calls = 0
        fun asBinder(): Any = error("Not a Binder interface")
        fun deliveryStateToString(state: Int): String { calls++; return if (state == 2) "SCHEDULED" else "DONE" }
        fun isDeliveryStateTerminal(state: Int) = state == 3
    }

    @Test fun inheritedFieldsAndOverloadedMethodsUseSeparateCaches() {
        val record = Record()
        reflection.setField(record, "score", 4)
        repeat(2) {
            assertEquals(4, reflection.field(record, "score"))
            assertEquals(4, reflection.call(record, "value"))
            assertEquals(6, reflection.call(record, "value", 2))
            assertEquals("s", reflection.call(record, "value", "s"))
            assertTrue(reflection.delivery(record, 2).scheduled)
            assertTrue(reflection.delivery(record, 3).terminal)
        }
        assertEquals(2, record.calls)
    }

    @Test fun onlyBinderInterfacesAreUnwrapped() {
        val binder = Proxy.newProxyInstance(loader, arrayOf(IBinder::class.java)) { _, _, _ -> error("Unexpected call") } as IBinder
        val iface = object : IInterface { override fun asBinder() = binder }
        assertEquals(reflection.token(binder), reflection.token(iface))
        val record = Record()
        assertEquals("${record.javaClass.name}:${System.identityHashCode(record)}", reflection.token(record))
    }
}
