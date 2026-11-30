package io.github.user4ooksk.stopcard.ui.apps

import io.github.user4ooksk.stopcard.model.InstalledApp
import io.github.user4ooksk.stopcard.model.RunningApp
import io.github.user4ooksk.stopcard.module.ModuleProtocol.ModuleState
import org.junit.Assert.*
import org.junit.Test

class AppStatusTest {
    private val item = AppsViewModel.Item(InstalledApp("a", "A", false), null, false, statusKnown = true)
    private val complete = ModuleState(ready = true)

    @Test fun absenceAndUnavailableStateDoNotClaimForceStop() {
        assertEquals("未运行", item.statusLabel())
        assertEquals("状态待确认", item.copy(statusKnown = false, stopped = true).statusLabel())
        assertEquals("已停止", item.copy(stopped = true).statusLabel())
    }

    @Test fun cardsAndVisibleActivityTakePriorityOverOldStopState() {
        assertEquals("有卡片", item.copy(cards = 2, stopped = true).statusLabel())
        assertEquals("正在使用", item.copy(visible = true, stopped = true).statusLabel())
        assertEquals("临时运行", item.copy(running = true, state = "operation").statusLabel())
    }

    @Test fun absenceRequiresCompleteAndHealthySnapshots() {
        assertTrue(complete.isAppStatusKnown(null))
        for (snapshot in listOf(
            null,
            complete.copy(ready = false),
            complete.copy(stateTruncated = true),
            complete.copy(appsComplete = false),
            complete.copy(essentialComplete = false),
            complete.copy(runningSampleOk = false),
        )) {
            val shown = item.copy(statusKnown = snapshot.isAppStatusKnown(null))
            assertEquals("状态待确认", shown.statusLabel())
            assertFalse(shown.canStopNow)
        }
    }

    @Test fun openingIsVisibleBeforeTheProcessSamplerReportsRunning() {
        val row = RunningApp("a", state = "opening", running = false)
        val statusKnown = complete.copy(runningSampleOk = false).isAppStatusKnown(row)
        val opening = item.copy(state = row.state, running = row.running, statusKnown = statusKnown)
        assertEquals("正在打开", opening.statusLabel())
        assertTrue(opening.statusDetails().contains("正在打开应用。"))
        assertFalse(opening.canStopNow)
    }

    @Test fun detailsExplainProtectionWithoutExposingUnknownRawReason() {
        val protected = item.copy(reasons = setOf("app_widget", "vpn", "unknown/component"), state = "operation")
        val details = protected.statusDetails().joinToString()
        assertTrue(details.contains("桌面小组件"))
        assertTrue(details.contains("VPN"))
        assertTrue(details.contains("跨应用操作或系统绑定"))
        assertFalse(details.contains("unknown/component"))
    }
}
