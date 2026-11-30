package io.github.user4ooksk.stopcard.ui

import io.github.user4ooksk.stopcard.ClearHistoryResult
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.bridge.ModuleClient.CommandOutcome
import io.github.user4ooksk.stopcard.model.StopEvent
import io.github.user4ooksk.stopcard.model.StopReason
import io.github.user4ooksk.stopcard.module.ModuleProtocol.ModuleState
import io.github.user4ooksk.stopcard.ui.activity.foldEvents
import io.github.user4ooksk.stopcard.ui.home.stopDeadline
import io.github.user4ooksk.stopcard.ui.settings.diagnosticsSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLogicTest {
    @Test fun `same stop deadline survives later snapshots of an active countdown`() {
        assertEquals(12_000L, stopDeadline(10_000, 2_000))
        assertEquals(12_000L, stopDeadline(11_450, 550))
        assertEquals(12_000L, stopDeadline(12_000, 0))
        assertNull(stopDeadline(12_000, -1))
    }

    @Test fun `only repeated events with the same entry and caller fold together`() {
        val events = listOf(
            wake(5, "broadcast", "caller.a"),
            wake(4, "broadcast", "caller.a"),
            wake(3, "broadcast", "caller.b"),
            wake(2, "service", "caller.b"),
            wake(1, "service", "caller.b", reason = StopReason.OBSERVE),
        )
        val folded = foldEvents(events)
        assertEquals(listOf(5L, 3L, 2L, 1L), folded.map { it.event.id })
        assertEquals(listOf(2, 1, 1, 1), folded.map { it.count })
        assertEquals(2, foldEvents(listOf(wake(2, "job", "caller.a", StopReason.OBSERVE), wake(1, "job", "caller.b", StopReason.OBSERVE))).size)
    }

    @Test fun `stop results count successful targets and expose partial or unconfirmed outcomes`() {
        val receipt = CommandOutcome.Completed(
            1, "{}", mapOf("a" to "stopped", "b" to "protected", "<batch>" to "stale_generation"),
        )
        val batch = receipt.stopFeedback(listOf("a", "b", "c"))
        assertTrue(batch.contains("部分成功：已停止 1/3"))
        assertTrue(batch.contains("受保护"))
        assertTrue(batch.contains("配置已变化"))
        assertTrue(batch.contains("1 个应用缺少停止结果"))
        assertTrue(receipt.stopFeedback(listOf("c")).contains("配置已变化"))
        assertTrue(CommandOutcome.TimedOut(2).stopFeedback(listOf("a")).contains("待确认"))
    }

    @Test fun `local clear and module clear each report their result`() {
        val result = ClearHistoryResult(ClearHistoryResult.Local.Cleared, CommandOutcome.TimedOut(2))
        assertTrue(result.feedback().contains("本地记录已清除"))
        assertTrue(result.feedback().contains("等待模块清除日志超时"))
        val failedLocal = ClearHistoryResult.Local.Failed("测试错误")
        val clearedModule = CommandOutcome.Completed(3, "cleared")
        assertTrue(ClearHistoryResult(failedLocal, clearedModule).feedback().contains("模块日志已清除"))
    }

    @Test fun `diagnostic summary excludes raw sensitive fields`() {
        val snapshot = ModuleState(
            sdk = 36,
            pid = 23456,
            cardControl = "degraded:private.package",
            lastError = "task:private.exception",
            diagnosticDetails = mapOf("wake_relations" to "private.caller -> private.app; private.component"),
        )
        val sync = ModuleClient.Synchronization(error = "private.file")
        val summary = diagnosticsSummary(ModuleClient.State.Connected(snapshot), sync, emptySet())
        assertTrue(summary.contains("Android API 36"))
        assertTrue(summary.contains("配置同步失败"))
        assertFalse(summary.contains("private."))
        assertFalse(summary.contains("23456"))
    }

    private fun wake(id: Long, kind: String, caller: String, reason: StopReason = StopReason.BLOCKED) =
        StopEvent(id, id * 1_000, "target", reason, "$kind:closed_background; from=$caller; component=component.$id")
}
