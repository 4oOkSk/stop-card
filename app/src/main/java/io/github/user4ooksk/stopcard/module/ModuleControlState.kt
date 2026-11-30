package io.github.user4ooksk.stopcard.module

import java.util.concurrent.atomic.AtomicLong

/** Invalidation can run on a hook/observer thread. Loaded generations belong to the worker. */
internal class ModuleControlState {
    internal class Generation {
        private val invalidationGen = AtomicLong()
        @Volatile private var loadedGen = -1L

        val fresh: Boolean get() = loadedGen == invalidationGen.get()
        fun invalidate() { invalidationGen.incrementAndGet() }
        fun begin(): Long = invalidationGen.get()

        fun complete(start: Long): Boolean {
            if (start != invalidationGen.get()) return false
            loadedGen = start
            return fresh
        }
    }

    val facts = Generation()
    val config = Generation()
    private val reconciliation = Generation()
    val ready: Boolean get() = reconciliation.fresh && facts.fresh && config.fresh

    fun beginTick(): Long = reconciliation.begin()
    fun withdraw() = reconciliation.invalidate()
    fun reconcile(start: Long) = facts.fresh && config.fresh && reconciliation.complete(start)

    fun invalidateFacts() {
        facts.invalidate()
        withdraw()
    }

    fun invalidateConfig() {
        config.invalidate()
        withdraw()
    }
}
