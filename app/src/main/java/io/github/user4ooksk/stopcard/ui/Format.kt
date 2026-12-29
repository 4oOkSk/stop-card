package io.github.user4ooksk.stopcard.ui

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.user4ooksk.stopcard.R
import io.github.user4ooksk.stopcard.model.StopEvent
import io.github.user4ooksk.stopcard.model.StopReason
import io.github.user4ooksk.stopcard.policy.EntryKind
import io.github.user4ooksk.stopcard.ui.activity.wakeEntry
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.time.Instant
import java.time.ZoneId
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import java.util.Date

/** "0:42" style countdown. */
fun countdownLabel(millis: Long): String {
    val total = ((millis + 999) / 1_000).coerceAtLeast(0)
    return if (total >= 3_600) {
        "%d:%02d:%02d".format(total / 3_600, total % 3_600 / 60, total % 60)
    } else {
        "%d:%02d".format(total / 60, total % 60)
    }
}

@Composable
fun reasonLabel(reason: StopReason): String = when (reason) {
    StopReason.CARD_REMOVED -> "最后一张卡移除"
    StopReason.MANUAL -> "手动停止"
    StopReason.UNLICENSED_RUNNING -> "无许可后台运行"
    StopReason.CLOSED_APP_RESTARTED -> "已停止应用后台重启"
    StopReason.OBSERVE -> "观察：本来会停止"
    StopReason.ERROR -> "状态或执行错误"
    StopReason.BLOCKED -> "已拦截后台唤醒"
}

@Composable
fun eventSummary(event: StopEvent): String {
    val wake = event.wakeEntry()
    if (wake != null) {
        val action = if (event.reason == StopReason.OBSERVE) "观察：本来会拦截" else "已拦截"
        val caller = wake.caller?.let { " · 来自 $it" }.orEmpty()
        return "$action${entryLabel(wake.kind)}$caller"
    }
    return when {
        event.reason == StopReason.BLOCKED && event.detail == "shared_uid_or_role" -> "共享进程或角色保护，未停止"
        event.reason == StopReason.ERROR && event.detail.isNotBlank() -> "状态或执行错误 · ${event.detail.take(80)}"
        else -> reasonLabel(event.reason)
    }
}

private fun entryLabel(kind: EntryKind): String = when (kind) {
    EntryKind.ACTIVITY -> "页面启动"
    EntryKind.SERVICE -> "服务启动"
    EntryKind.BIND -> "服务绑定"
    EntryKind.BROADCAST -> "广播唤醒"
    EntryKind.PROVIDER -> "内容提供器"
    EntryKind.JOB -> "计划任务"
    EntryKind.ALARM -> "闹钟唤醒"
    EntryKind.PENDING_INTENT -> "延迟操作"
    EntryKind.PROCESS -> "进程启动"
    EntryKind.NOTIFICATION -> "通知入队"
}

@Composable
fun relativeTime(time: Long, now: Long): String {
    val elapsed = now - time
    return when {
        elapsed < DateUtils.MINUTE_IN_MILLIS -> stringResource(R.string.time_just_now)
        elapsed < DateUtils.HOUR_IN_MILLIS -> stringResource(R.string.time_minutes_ago, (elapsed / DateUtils.MINUTE_IN_MILLIS).toInt())
        elapsed < 6 * DateUtils.HOUR_IN_MILLIS -> stringResource(R.string.time_hours_ago, (elapsed / DateUtils.HOUR_IN_MILLIS).toInt())
        else -> dayAndTime(time, now)
    }
}

@Composable
fun timeOfDay(time: Long): String {
    val context = LocalContext.current
    val formatter = remember(context, LocalConfiguration.current.locales, DateFormat.is24HourFormat(context), ZoneId.systemDefault()) {
        DateFormat.getTimeFormat(context)
    }
    return formatter.format(Date(time))
}

@Composable
fun dayLabel(dayStart: Long, now: Long): String {
    val today = startOfDay(now)
    return when (dayStart) {
        today -> stringResource(R.string.time_today)
        startOfDay(today - 1) -> stringResource(R.string.time_yesterday)
        else -> DateUtils.formatDateTime(
            LocalContext.current, dayStart,
            DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL,
        )
    }
}

@Composable
private fun dayAndTime(time: Long, now: Long): String {
    val day = dayLabel(startOfDay(time), now)
    return "$day, ${timeOfDay(time)}"
}

/** Local midnight of the day [time] falls in. */
fun startOfDay(time: Long): Long = daysBefore(time, 0)

/** Local midnight that starts the day after [time]. */
fun nextDayStart(time: Long): Long = daysBefore(time, -1)

/** Emits the start of today, and again whenever a new day begins. */
fun dayStarts(): Flow<Long> = flow {
    while (true) {
        val now = System.currentTimeMillis()
        emit(startOfDay(now))
        delay(nextDayStart(now) - now + 1_000)
    }
}

/** Local midnight [days] days before the day of [time]. */
fun daysBefore(time: Long, days: Int): Long {
    val zone = ZoneId.systemDefault()
    return Instant.ofEpochMilli(time).atZone(zone).toLocalDate().minusDays(days.toLong())
        .atStartOfDay(zone).toInstant().toEpochMilli()
}
