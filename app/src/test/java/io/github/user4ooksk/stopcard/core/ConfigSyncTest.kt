package io.github.user4ooksk.stopcard.core

import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.model.ControlResult
import io.github.user4ooksk.stopcard.module.ModuleProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class ConfigSyncTest {
    private val config = ModuleProtocol.Config(enabled = true, observeOnly = false, configGeneration = 17)

    @Test fun backgroundSyncSkipsOnlyCleanConfirmedWrites() = runBlocking {
        suspend fun applies(
            written: ModuleProtocol.Config? = config,
            connected: ModuleProtocol.ModuleState? = agent(17),
            sync: ModuleClient.Synchronization = ModuleClient.Synchronization(),
            dirty: Boolean = false,
        ): Boolean {
            var applied = false
            syncIfNeeded(AtomicBoolean(dirty), sync, written, connected) { applied = true }
            return applied
        }
        assertFalse(applies())
        assertTrue(applies(written = null))
        assertTrue(applies(connected = null))
        assertTrue(applies(connected = agent(16)))
        assertTrue(applies(connected = agent(17).copy(configLoaded = false)))
        assertTrue(applies(sync = ModuleClient.Synchronization(pending = true)))
        assertTrue(applies(sync = ModuleClient.Synchronization(error = "retry")))
        assertTrue(applies(dirty = true))
    }

    @Test fun cancelledWriteRestoresDirtyAndRetryPreservesNewChanges() = runBlocking {
        val dirty = AtomicBoolean(true)
        val sync = ModuleClient.Synchronization()
        val cancellation = CancellationException("interrupted")
        try {
            syncIfNeeded(dirty, sync, config, agent(17)) {
                assertFalse(dirty.get())
                throw cancellation
            }
            fail("Expected cancellation")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
        assertTrue(dirty.get())
        syncIfNeeded(dirty, sync, config, agent(17)) { dirty.set(true) }
        assertTrue(dirty.get())
        syncIfNeeded(dirty, sync, config, agent(17)) { }
        assertFalse(dirty.get())
    }

    @Test fun `settings failure after applying room rules keeps reload pending without advancing generation`() = runBlocking {
        var recordedGeneration = 16L
        var reloadRequired = false
        var rulesRestored = false
        try {
            reloadConfiguration(
                load = { config },
                requireReload = { reloadRequired = true },
                restoreRules = { assertTrue(reloadRequired); rulesRestored = true },
                storeSettings = { throw IOException("DataStore write failed") },
                commitGeneration = { recordedGeneration = it; reloadRequired = false },
            )
            fail("Expected DataStore error")
        } catch (e: IOException) {
            assertEquals("DataStore write failed", e.message)
        }
        assertTrue(rulesRestored)
        assertTrue(reloadRequired)
        assertEquals(16L, recordedGeneration)
    }

    @Test fun `successful reload commits after both local stores`() = runBlocking {
        val steps = mutableListOf<String>()
        val loaded = reloadConfiguration(
            load = { steps += "disk"; config },
            requireReload = { steps += "pending" },
            restoreRules = { steps += "room" },
            storeSettings = { steps += "settings" },
            commitGeneration = { steps += "generation=$it" },
        )
        assertEquals(config, loaded)
        assertEquals(listOf("disk", "pending", "room", "settings", "generation=17"), steps)
    }

    @Test fun `configuration confirmation timeout leaves pause intact`() = runBlocking {
        var released = false
        val result = confirmAndResume(config, timeoutMs = 100, sample = { agent(16) }, resume = {
            released = true
            true
        })
        assertFalse(released)
        assertEquals(17L, (result as ControlResult.PendingConfirmation).generation)
    }

    @Test fun `resume waits for the target generation mode and pause together`() = runBlocking {
        val samples = ArrayDeque(listOf(agent(16), agent(17, observeOnly = true), agent(17, paused = false), agent(17)))
        var released = 0
        val result = confirmAndResume(config, sample = { if (released == 0) samples.removeFirst() else agent(17, paused = false).copy(ready = true) }, resume = {
            assertTrue(samples.isEmpty())
            assertEquals(17L, it.configGeneration)
            assertFalse(it.observeOnly)
            assertTrue(it.paused)
            released++
            true
        })
        assertEquals(ControlResult.Applied(enabled = true), result)
        assertEquals(1, released)
    }

    private fun agent(generation: Long, observeOnly: Boolean = false, paused: Boolean = true) =
        ModuleProtocol.ModuleState(configLoaded = true, configGeneration = generation, observeOnly = observeOnly, paused = paused)

    @Test fun unpausedAgentMustBecomeReadyBeforeReportingApplied() = runBlocking {
        var released = false
        val result = confirmAndResume(config, timeoutMs = 100,
            sample = { agent(17, paused = !released) }, resume = { released = true; true })
        assertTrue(released)
        assertEquals("配置已确认，等待模块就绪", (result as ControlResult.PendingConfirmation).message)
    }
}
