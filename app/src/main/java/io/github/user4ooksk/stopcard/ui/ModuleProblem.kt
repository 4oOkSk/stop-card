package io.github.user4ooksk.stopcard.ui

import io.github.user4ooksk.stopcard.bridge.ModuleClient.FailureReason

fun moduleProblem(reason: FailureReason): String = when (reason) {
    FailureReason.PRIMARY_USER_ONLY -> "请在主用户空间打开 Stop Card。"
    FailureReason.STATE_MISSING -> "找不到模块状态。请在 LSPosed 或 Vector 中启用模块，勾选“系统框架”，然后重启。"
    FailureReason.READ_TIMEOUT -> "读取模块状态超时。请重试，持续异常时检查 Root 授权。"
    FailureReason.READ_FAILED -> "无法读取模块状态。请检查 Root 授权和设置中的诊断。"
    FailureReason.PARSE_FAILED -> "模块状态格式异常。请重启，持续异常时查看诊断。"
    FailureReason.VERSION_MISMATCH -> "模块版本不匹配。请重启以加载当前版本。"
    FailureReason.DIFFERENT_BOOT -> "尚未收到本次开机的模块心跳。请稍后重试。"
    FailureReason.STALE_HEARTBEAT -> "模块心跳已过期。请重试，仍未恢复时重启手机。"
    FailureReason.DIFFERENT_AGENT -> "无法确认当前的模块进程。请重试，仍未恢复时重启手机。"
}

fun moduleProblem(code: String?): String = when (code?.substringBefore(':')) {
    "configuration_missing" -> "系统配置缺失。请完成引导，或在设置中检查配置同步。"
    "configuration_invalid" -> "系统配置无效。请在设置 → 故障恢复中重新载入配置。"
    "configuration_stale" -> "系统配置代次已变化。请在设置 → 故障恢复中重新载入配置。"
    "task" -> "读取最近任务失败。请查看诊断，持续异常时重启手机。"
    "running" -> "采样运行状态失败。请稍后重试，持续异常时查看诊断。"
    "control", "control_observer" -> "系统控制通道异常。请在设置中查看诊断。"
    "storage" -> "模块读写存储失败。请检查存储空间并查看诊断。"
    "priority" -> "有卡应用优先级更新失败。请在设置中查看诊断。"
    "unlock_observer", "package_observer", "settings_observer", "network_observer", "role_observer" ->
        "系统状态监听异常。请在设置中查看诊断。"
    else -> "模块尚未就绪。请稍后重试，持续异常时查看诊断。"
}
