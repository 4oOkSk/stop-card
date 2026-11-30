package io.github.user4ooksk.stopcard.ui

import io.github.user4ooksk.stopcard.ClearHistoryResult
import io.github.user4ooksk.stopcard.bridge.ModuleClient
import io.github.user4ooksk.stopcard.bridge.ModuleClient.CommandOutcome
import io.github.user4ooksk.stopcard.model.ControlResult

fun ControlResult.feedback(): String = when (this) {
    is ControlResult.Applied -> if (enabled) "已恢复卡片规则" else "已暂停卡片规则"
    is ControlResult.PendingConfirmation -> "待确认（配置代次 $generation）\n$message"
    is ControlResult.Failed -> "操作失败：$message"
}

fun synchronizationMessage(sync: ModuleClient.Synchronization): String? = when {
    sync.reloadRequired -> "需要重新载入系统配置。请前往设置 → 故障恢复。" + sync.error?.let { "\n$it" }.orEmpty()
    sync.error != null -> "配置同步失败：${sync.error}"
    sync.pending -> "配置待生效（代次 ${sync.generation}），等待模块确认。"
    else -> null
}

fun ClearHistoryResult.feedback(): String {
    val localMessage = when (val result = local) {
        ClearHistoryResult.Local.Cleared -> "本地记录已清除。"
        is ClearHistoryResult.Local.Failed -> "本地记录清除失败：${result.message}"
    }
    val moduleMessage = when (val result = module) {
        is CommandOutcome.Completed -> if (result.receipt == "cleared") "模块日志已清除。" else "模块未确认日志清除。"
        is CommandOutcome.Rejected -> "模块拒绝清除日志：${commandReason(result.message)}"
        is CommandOutcome.TimedOut -> "等待模块清除日志超时，结果待确认。"
        is CommandOutcome.Failed -> "模块日志清除失败：${result.message}"
    }
    return "$localMessage\n$moduleMessage"
}

fun CommandOutcome.stopFeedback(packages: Collection<String>): String = when (this) {
    is CommandOutcome.Completed -> {
        val results = packages.distinct().map { outcomes[it] }
        val stopped = results.count { it == "stopped" }
        val batch = outcomes["<batch>"]
        if (results.size == 1) {
            when (val result = results.single() ?: batch) {
                "stopped" -> "应用已停止。"
                null -> "模块回执缺少该应用，停止结果待确认。"
                else -> "未停止应用：${commandReason(result)}"
            }
        } else {
            buildList {
                val prefix = if (stopped in 1 until results.size) "部分成功：" else ""
                add("${prefix}已停止 $stopped/${results.size} 个应用。")
                results.filterNotNull().filter { it != "stopped" }.groupingBy { it }.eachCount().forEach { (result, count) ->
                    add("${commandReason(result)}：$count 个。")
                }
                if (batch != null) add("批次已中止：${commandReason(batch)}。")
                val unconfirmed = results.count { it == null }
                if (unconfirmed > 0) add("$unconfirmed 个应用缺少停止结果。")
                if (omitted > 0) add("模块回执省略了 $omitted 项明细。")
            }.joinToString("\n")
        }
    }
    is CommandOutcome.Rejected -> "停止请求被拒绝：${commandReason(message)}"
    is CommandOutcome.TimedOut -> "等待停止回执超时，结果待确认。"
    is CommandOutcome.Failed -> "停止请求失败：$message"
}

private fun commandReason(code: String): String = when (code) {
    "protected" -> "当前状态受保护"
    "stale_generation", "configuration_missing" -> "模块配置已变化"
    "installation_changed", "identity_unknown" -> "应用安装身份已变化或无法确认"
    "observe_or_paused", "observed" -> "模块处于观察或暂停状态"
    "expired" -> "命令已过期"
    "already_processed" -> "命令已处理"
    "invalid" -> "命令无效"
    "card_changed" -> "应用卡片状态已变化"
    "canceled" -> "停止前状态已变化"
    "failed" -> "系统停止操作失败"
    else -> code
}
