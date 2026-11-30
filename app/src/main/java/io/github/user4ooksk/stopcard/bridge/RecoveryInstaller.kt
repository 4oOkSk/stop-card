package io.github.user4ooksk.stopcard.bridge

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.UUID

/** Installs the independent boot and heartbeat monitor. */
class RecoveryInstaller(private val context: Context) {
    private val root = RootShell()
    private val primaryUser: Boolean get() = context.applicationInfo.uid / 100_000 == 0

    suspend fun install(): Boolean = withContext(Dispatchers.IO) {
        if (!primaryUser) return@withContext false
        val files = listOf("module.prop", "disable.sh", "post-fs-data.sh", "service.sh")
        val stageFiles = files.joinToString("\n") { name ->
            val content = asset(name)
            val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val mode = if (name.endsWith(".sh")) "0700" else "0600"
            """
                printf '%s' ${RootShell.quote(content)} > "${'$'}stage/$name"
                chmod $mode "${'$'}stage/$name"
                hash=${'$'}(sha256sum "${'$'}stage/$name")
                test "${'$'}{hash%% *}" = '$digest'
                ${if (mode == "0700") "/system/bin/sh -n \"${'$'}stage/$name\"" else ""}
            """.trimIndent()
        }
        root.exec("""
            set -eu
            umask 077
            recovery=/data/adb/stop_card_recovery
            module=/data/adb/modules/stop_card_guard
            test ! -L /data/adb/modules && test -d /data/adb/modules
            test ! -L "${'$'}recovery"
            if test ! -d "${'$'}recovery"; then mkdir -m 0700 "${'$'}recovery" || test -d "${'$'}recovery"; fi
            test "${'$'}(stat -c '%u:%g:%a' "${'$'}recovery")" = 0:0:700
            (set -C; : > "${'$'}recovery/install.lock") 2>/dev/null || true
            test ! -L "${'$'}recovery/install.lock" && test -f "${'$'}recovery/install.lock"
            (
                flock -n 0 || exit 1
                test ! -L "${'$'}module" && { test ! -e "${'$'}module" || test -d "${'$'}module"; }
                test ! -L "${'$'}recovery/disable.sh" && { test ! -e "${'$'}recovery/disable.sh" || test -f "${'$'}recovery/disable.sh"; }
                stage=${'$'}(mktemp -d /data/adb/modules/.stop_card_guard.XXXXXXXX)
                old="${'$'}stage.old"
                helper=
                committed=0
                cleanup() {
                    if test "${'$'}committed" = 0 && test -d "${'$'}old"; then
                        if test -d "${'$'}module"; then mv -fT "${'$'}module" "${'$'}stage"; fi
                        mv -fT "${'$'}old" "${'$'}module"
                    fi
                    if test -n "${'$'}helper"; then rm -f "${'$'}helper"; fi
                    rm -rf "${'$'}stage" "${'$'}old"
                }
                trap cleanup EXIT
                $stageFiles
                helper=${'$'}(mktemp "${'$'}recovery/.disable.XXXXXXXX")
                cp -p "${'$'}stage/disable.sh" "${'$'}helper"
                cmp -s "${'$'}stage/disable.sh" "${'$'}helper"
                if test -d "${'$'}module"; then mv -fT "${'$'}module" "${'$'}old"; fi
                mv -fT "${'$'}stage" "${'$'}module"
                mv -fT "${'$'}helper" "${'$'}recovery/disable.sh" || {
                    if test ! -d "${'$'}old"; then mv -fT "${'$'}module" "${'$'}stage"; fi
                    exit 1
                }
                committed=1
                rm -f "${'$'}recovery/rearm"
                # Terminate an older monitor only after verifying its complete process identity.
                SC_LIBRARY_ONLY=1
                . "${'$'}module/disable.sh"
                if test -f "${'$'}recovery/monitor.pid" && test ! -L "${'$'}recovery/monitor.pid"; then
                    read -r old_pid old_start < "${'$'}recovery/monitor.pid" || true
                    if sc_number "${'$'}{old_pid:-}" && sc_number "${'$'}{old_start:-}" &&
                        test "${'$'}(sc_start_time "${'$'}old_pid")" = "${'$'}old_start" &&
                        tr '\000' '\n' < "/proc/${'$'}old_pid/cmdline" | grep -Fxq "${'$'}module/service.sh" &&
                        test "${'$'}(sc_start_time "${'$'}old_pid")" = "${'$'}old_start"; then
                        kill "${'$'}old_pid" 2>/dev/null || true
                    fi
                fi
                if command -v setsid >/dev/null 2>&1; then
                    nohup setsid /system/bin/sh "${'$'}module/service.sh" </dev/null >/dev/null 2>&1 &
                else
                    nohup /system/bin/sh "${'$'}module/service.sh" </dev/null >/dev/null 2>&1 &
                fi
            ) < "${'$'}recovery/install.lock"
        """.trimIndent()).ok
    }

    suspend fun disable(): Boolean = withContext(Dispatchers.IO) {
        primaryUser && runHelper().ok
    }

    /** Pause remains in place after the emergency lock has been cleared. */
    suspend fun rearm(): Boolean = withContext(Dispatchers.IO) {
        if (!primaryUser || !root.pause()) return@withContext false
        val token = UUID.randomUUID().toString()
        try {
            runHelper("--wait-rearm", token, timeoutMs = 9_000).ok
        } finally {
            // The helper traps normal exits. This also cleans up after an interrupted root shell.
            withContext(NonCancellable) { runHelper("--cancel-rearm", token, timeoutMs = 2_000) }
        }
    }

    private suspend fun runHelper(action: String = "", token: String = "", timeoutMs: Long = 8_000): RootShell.Result {
        val script = asset("disable.sh")
        return root.exec("set -- ${if (action.isEmpty()) "" else "$action ${RootShell.quote(token)}"}\n$script",
            timeoutMs = timeoutMs)
    }

    private fun asset(name: String): String = context.assets.open("recovery/$name").bufferedReader().use { it.readText() }
}
