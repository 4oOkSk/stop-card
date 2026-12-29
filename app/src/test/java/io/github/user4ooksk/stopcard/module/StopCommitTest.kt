package io.github.user4ooksk.stopcard.module

import io.github.user4ooksk.stopcard.policy.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class StopCommitTest {
    private val app = AppKey(0, "example.app", 10_001, 1, "signer")
    private val rule = AccessRule(enabled = true, observe = false, generation = 1)

    @Test fun reopenPauseOrNewGenerationAfterPreliminaryGuardRejectsTheAmsCommit() {
        val changes: List<(PermissionPolicy) -> Unit> = listOf(
            { it.opened(app.packageName, null, OpenSource.ACTIVITY, 2) },
            { it.pause(true, 2) },
            { it.configure(rule.copy(generation = 2), 2) },
        )
        for (change in changes) {
            val policy = PermissionPolicy().apply {
                setApps(listOf(app), 0)
                configure(rule, 0)
                pause(false, 0)
                reconcile(WorldSnapshot(emptyList(), emptySet(), true, "boot"), 1)
            }
            val ticket = policy.manual(app.packageName)!!
            val lock = Any()
            var checks = 0
            var entered = false
            val commit = StopCommit {
                checks++
                assertEquals(checks == 2, Thread.holdsLock(lock))
                policy.valid(ticket)
            }
            val stopped = commit.run(app.packageName, 0) {
                entered = true
                change(policy)
                synchronized(lock) {
                    val cancellation = commit.cancellation(app.packageName, 0, Thread.holdsLock(lock))
                    if (cancellation != null) throw InvocationTargetException(cancellation)
                    fail("Native force-stop proceeded with an invalid ticket")
                }
            }
            assertTrue(entered)
            assertFalse(stopped)
            assertEquals(2, checks)
            assertNull(commit.cancellation(app.packageName, 0, true))
        }
    }

    @Test fun onlyTheMatchingPackageAndUserAreGuardedAndValidAttemptsCommit() {
        var checks = 0
        val commit = StopCommit { checks++; true }
        assertTrue(commit.run(app.packageName, 0) {
            assertNull(commit.cancellation("other.app", 0, true))
            assertNull(commit.cancellation(app.packageName, 10, true))
            assertNull(commit.cancellation(app.packageName, 0, true))
        })
        assertEquals(2, checks)
    }

    @Test fun nativeReturnWithoutMatchingCommitIsNotSuccess() {
        var faults = 0
        val commit = StopCommit({ faults++ }) { true }
        assertFalse(commit.run("a", 0) { })
        assertFalse(commit.run("a", 0) { commit.cancellation("b", 0, true) })
        assertFalse(commit.run("a", 0) { commit.cancellation("a", 1, true) })
        assertFalse(commit.run("a", 0) { commit.cancellation("a", 0, false) })
        assertEquals(4, faults)
    }

    @Test fun normalLockedVetoDoesNotDegradeTheHook() {
        var allowed = true
        val commit = StopCommit({ fail("Veto is not a hook failure") }) { allowed }
        assertFalse(commit.run("a", 0) {
            allowed = false
            throw checkNotNull(commit.cancellation("a", 0, true))
        })
    }
}
