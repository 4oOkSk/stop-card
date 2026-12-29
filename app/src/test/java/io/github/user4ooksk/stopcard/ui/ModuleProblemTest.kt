package io.github.user4ooksk.stopcard.ui

import io.github.user4ooksk.stopcard.bridge.ModuleClient.FailureReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleProblemTest {
    @Test fun `connection failures identify causes and next steps`() {
        val expected = mapOf(
            FailureReason.PRIMARY_USER_ONLY to "主用户空间",
            FailureReason.STATE_MISSING to "系统框架",
            FailureReason.READ_TIMEOUT to "超时",
            FailureReason.READ_FAILED to "无法读取",
            FailureReason.PARSE_FAILED to "格式异常",
            FailureReason.VERSION_MISMATCH to "版本不匹配",
            FailureReason.DIFFERENT_BOOT to "本次开机",
            FailureReason.STALE_HEARTBEAT to "心跳已过期",
            FailureReason.DIFFERENT_AGENT to "当前的模块进程",
        )
        assertEquals(FailureReason.entries.toSet(), expected.keys)
        expected.forEach { (reason, fragment) -> assertTrue(moduleProblem(reason).contains(fragment)) }
    }

    @Test fun `configuration codes and error prefixes produce actionable results`() {
        assertTrue(moduleProblem("configuration_missing").contains("配置缺失"))
        assertTrue(moduleProblem("configuration_invalid").contains("配置无效"))
        assertTrue(moduleProblem("configuration_stale").contains("重新载入"))
        assertTrue(moduleProblem("task:IllegalStateException").contains("最近任务"))
        assertTrue(moduleProblem("running:SecurityException").contains("采样运行状态"))
        assertTrue(moduleProblem("control:IOException").contains("系统控制通道"))
        assertTrue(moduleProblem("storage:queue_full").contains("存储空间"))
        assertTrue(moduleProblem("unlock_observer:SecurityException").contains("系统状态监听"))
        assertEquals(moduleProblem(null), moduleProblem("Root 配置异常、版本不同或心跳过期"))
    }

    @Test fun `current force-stop and widget hooks have user facing labels`() {
        assertEquals("系统提交强停前复核", capabilityLabel("force_stop_commit"))
        assertEquals("小组件移除", capabilityLabel("widget_removal"))
        assertEquals("小组件移除", capabilityLabel("widget_deleteAppWidgetId"))
    }
}
