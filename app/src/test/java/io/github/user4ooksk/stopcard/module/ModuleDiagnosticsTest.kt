package io.github.user4ooksk.stopcard.module

import io.github.user4ooksk.stopcard.model.RunningApp
import io.github.user4ooksk.stopcard.policy.AppKey
import io.github.user4ooksk.stopcard.policy.PermissionView
import org.junit.Assert.*
import org.junit.Test

class ModuleDiagnosticsTest {
    @Test fun countdownUsesAbsoluteDeadlineAndHealthChangesBypassHeartbeat() {
        val publication = StatePublication()
        val app = AppKey(0, "test.app", 10001, 1, "signer")
        fun emit(now: Long, due: Long, ready: Boolean = true): Boolean {
            val view = PermissionView(app, 0, false, 0, "pending", emptySet(), due)
            val state = ModuleProtocol.ModuleState(heartbeatElapsed = now, ready = ready,
                apps = listOf(RunningApp(app.packageName, stopInMs = due - now)))
            return publication.accept(state, listOf(view))
        }
        assertTrue(publication.shouldSample(0))
        assertFalse(publication.shouldSample(249))
        assertTrue(publication.shouldSample(250))
        assertTrue(emit(0, 4000))
        assertFalse(emit(500, 4000))
        assertTrue(emit(1000, 4000))
        assertTrue(emit(1250, 4250))
        assertTrue(emit(1500, 4250, false))
    }
}
