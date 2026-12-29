#!/system/bin/sh
# KernelSU/Magisk late_start service.
sc_tick() {
    sc_read_boot_record
    SC_NOW=$(sc_uptime) || return 1
    SC_CLEAN=0
    if [ -n "$(getprop sys.shutdown.requested)" ] || [ -n "$(getprop sys.powerctl)" ]; then SC_CLEAN=1; fi
    if sc_system_server; then
        if [ "$SC_CURRENT_PID:$SC_CURRENT_START" != "$SC_PID:$SC_START" ]; then
            if [ "$SC_PID" != 0 ] && [ "$SC_CLEAN" = 0 ]; then
                if [ "$((SC_NOW - SC_LAST_FAIL))" -gt 300 ]; then SC_FAILURES=0; fi
                SC_FAILURES=$((SC_FAILURES + 1))
                SC_LAST_FAIL=$SC_NOW
            fi
            SC_PID=$SC_CURRENT_PID SC_START=$SC_CURRENT_START SC_AGENT_SEEN_AT=0
        fi
        if sc_heartbeat; then
            SC_AGE=$((SC_NOW * 1000 - SC_READY_ELAPSED))
            if [ "$SC_AGE" -ge -2000 ] && [ "$SC_AGE" -le 45000 ]; then
                if [ "$SC_READY_STATUS" = failed ] && [ "$SC_CLEAN" = 0 ] && [ ! -e ./emergency_disabled ]; then
                    sc_disable repeated_agent_control_failure || true
                elif sc_healthy_status "$SC_READY_STATUS"; then
                    if [ "$SC_READY_ELAPSED" -gt "$SC_AGENT_SEEN_AT" ]; then SC_AGENT_SEEN_AT=$SC_READY_ELAPSED; fi
                    if [ "$SC_NOW" -ge 120 ] && [ "$SC_AGE" -le 20000 ]; then SC_HEALTHY=1; fi
                fi
            fi
        fi
    fi
    # The persisted emergency marker records a successful stale-heartbeat report.
    if [ "$SC_CLEAN" = 0 ] && [ "$SC_AGENT_SEEN_AT" -gt 0 ] &&
        [ "$((SC_NOW * 1000 - SC_AGENT_SEEN_AT))" -gt 45000 ] && [ ! -e ./emergency_disabled ]; then
        sc_disable agent_heartbeat_stale || true
    fi
    if [ "$SC_CLEAN" = 0 ] && [ "$SC_FAILURES" -ge 2 ] && [ ! -e ./emergency_disabled ]; then
        sc_disable repeated_system_server_failure || true
    fi
    sc_save_boot_record || return 1
    if [ "$SC_CLEAN" = 0 ]; then sc_try_rearm || true; fi
    SC_STATUS=watching
    if [ -e ./emergency_disabled ]; then SC_STATUS=paused; fi
    printf '{"protocol":3,"boot":"%s","elapsed":%s,"status":"%s","failures":%s,"pid":%s}\n' \
        "$SC_BOOT" "$((SC_NOW * 1000))" "$SC_STATUS" "$SC_FAILURES" "$SC_PID" |
        sc_atomic ./recovery.json .root 0640 0:1000
}

sc_monitor() {
    SC_TRIES=0
    until flock -n 0; do
        SC_TRIES=$((SC_TRIES + 1))
        [ "$SC_TRIES" -lt 7 ] || return 0
        sleep 1
    done
    SC_SELF_START=$(sc_start_time "$$")
    sc_number "$SC_SELF_START" || return 1
    printf '%s %s\n' "$$" "$SC_SELF_START" | sc_atomic "$SC_ROOT/monitor.pid" "$SC_ROOT" 0600 0:0 || return 1
    sc_recovery_locked sc_begin_boot || return 1
    while [ ! -e "$MODDIR/disable" ]; do
        sc_locked sc_tick || printf '%s\n' 'Stop Card recovery: monitor update failed' >&2
        sleep 5
    done
}

if [ "${SC_LIBRARY_ONLY:-0}" != 1 ]; then
    MODDIR=${0%/*}
    SC_LIBRARY_ONLY=1
    . "$MODDIR/disable.sh" || exit 1
    sc_init && sc_lock_file monitor.lock || exit 1
    sc_monitor < "$SC_ROOT/monitor.lock"
fi
