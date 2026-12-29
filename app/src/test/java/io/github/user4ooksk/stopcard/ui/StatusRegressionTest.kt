package io.github.user4ooksk.stopcard.ui

import io.github.user4ooksk.stopcard.model.*
import io.github.user4ooksk.stopcard.module.ModuleProtocol.ModuleState
import io.github.user4ooksk.stopcard.ui.activity.ActivityViewModel.Filter
import io.github.user4ooksk.stopcard.ui.activity.activityCutoff
import io.github.user4ooksk.stopcard.ui.activity.filter
import io.github.user4ooksk.stopcard.ui.home.sameHomeStatus
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class StatusRegressionTest {
    @Test fun idleStopsBelongToBackgroundControl() {
        assertEquals(Filter.BLOCKED, StopEvent(1, 2, "a", StopReason.UNLICENSED_RUNNING).filter())
        assertEquals(Filter.CARD, StopEvent(1, 2, "a", StopReason.CARD_REMOVED).filter())
    }

    @Test fun sevenCalendarDatesIncludeToday() {
        val today = LocalDate.of(2026, 3, 10)
        fun midnight(date: LocalDate) = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(midnight(today.minusDays(6)), activityCutoff(midnight(today)))
    }

    @Test fun roleAndRowBothProtectThirdPartyApps() {
        val app = InstalledApp("a", "A", false)
        assertTrue(app.automaticallyProtected(null, setOf("vpn")))
        assertTrue(app.automaticallyProtected(RunningApp("a", state = "essential"), emptySet()))
        assertFalse(app.automaticallyProtected(null, emptySet()))
    }

    @Test fun homeDeduplicatesHeartbeatButKeepsNewDeadlineAndRoles() {
        val a = ModuleState(heartbeatElapsed = 1, apps = listOf(RunningApp("a", stopInMs = 500)))
        val b = a.copy(heartbeatElapsed = 101, apps = listOf(RunningApp("a", stopInMs = 400)))
        assertTrue(sameHomeStatus(a, b))
        assertFalse(sameHomeStatus(a, b.copy(heartbeatElapsed = 102)))
        assertFalse(sameHomeStatus(a, b.copy(essentialReasons = mapOf("a" to setOf("vpn")))))
    }
}
