package io.github.user4ooksk.stopcard.module

import org.junit.Assert.*
import org.junit.Test

class ModuleControlStateTest {
    @Test fun syncAndTileBindingsNeverInvalidateRoles() {
        assertFalse(SystemEntry.SYSTEM_BINDING.refreshRoles(false))
        assertFalse(SystemEntry.SYSTEM_BINDING.refreshRoles(true))
        assertTrue(SystemEntry.VPN_BINDING.refreshRoles(false))
        assertFalse(SystemEntry.VPN_BINDING.refreshRoles(true))
        assertTrue(SystemEntry.WIDGET_BROADCAST.refreshRoles(true))
    }

    @Test fun sustainedEventsKeepOneSamplePerSecondPerKey() {
        val events = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val accepted = (0L..3000L step 100).filter { events.allowEvent("a", it) }
        org.junit.Assert.assertEquals(listOf(0L, 1000L, 2000L, 3000L), accepted)
        assertTrue(events.allowEvent("b", 3000))
    }

    @Test fun invalidationDuringEitherReadCannotBeAcknowledgedByItsOldResult() {
        val state = ModuleControlState()
        for ((generation, invalidate) in listOf(state.facts to state::invalidateFacts, state.config to state::invalidateConfig)) {
            assertTrue(generation.complete(generation.begin()))
            val started = generation.begin()
            Thread { invalidate() }.apply { start(); join(2_000); assertFalse(isAlive) }
            assertFalse(generation.complete(started))
            assertFalse(generation.fresh)
            assertTrue(generation.complete(generation.begin()))
        }
    }

    @Test fun tickCannotRestoreReadinessAfterInvalidationEvenIfRefreshAlreadyFinished() {
        val state = ModuleControlState()
        val oldTick = state.beginTick()
        state.invalidateFacts()
        assertTrue(state.facts.complete(state.facts.begin()))
        assertTrue(state.config.complete(state.config.begin()))
        assertFalse(state.reconcile(oldTick))
        assertFalse(state.ready)
        assertTrue(state.reconcile(state.beginTick()))
        assertTrue(state.ready)
        state.invalidateConfig()
        assertFalse(state.ready)
    }
}
