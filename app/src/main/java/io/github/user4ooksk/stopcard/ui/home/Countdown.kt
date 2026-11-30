package io.github.user4ooksk.stopcard.ui.home

internal fun stopDeadline(heartbeatElapsed: Long, stopInMs: Long): Long? =
    (heartbeatElapsed + stopInMs).takeIf { stopInMs >= 0 }
