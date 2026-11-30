#!/system/bin/sh
# Also sourced by the early boot and late_start scripts.
SC_DIR=${SC_DIR:-/data/system/stop_card}
SC_ROOT=${SC_ROOT:-/data/adb/stop_card_recovery}
SC_PROC=${SC_PROC:-/proc}

sc_number() { case "$1" in ''|*[!0-9]*) return 1 ;; *) return 0 ;; esac; }

sc_private() {
    [ ! -L "$1" ] || return 1
    if [ ! -d "$1" ]; then mkdir -m 0700 "$1" || [ -d "$1" ] || return 1; fi
    [ ! -L "$1" ] && [ -d "$1" ] && [ "$(stat -c '%u:%g:%a' "$1")" = 0:0:700 ]
}

sc_init_recovery() {
    umask 077
    sc_private "$SC_ROOT" || return 1
    SC_BOOT=$(cat "$SC_PROC/sys/kernel/random/boot_id") && [ -n "$SC_BOOT" ]
}

sc_init_shared() {
    [ ! -L "$SC_DIR" ] || return 1
    if [ ! -d "$SC_DIR" ]; then mkdir "$SC_DIR" || [ -d "$SC_DIR" ] || return 1; fi
    (
        cd -P "$SC_DIR" && [ "$(pwd -P)" = "$SC_DIR" ] &&
            chown 0:1000 . && chmod 1770 . && sc_private .root || exit 1
        restorecon . .root 2>/dev/null || true
    )
}

sc_init() { sc_init_recovery && sc_init_shared; }

sc_lock_file() {
    (set -C; : > "$SC_ROOT/$1") 2>/dev/null || true
    [ ! -L "$SC_ROOT/$1" ] && [ -f "$SC_ROOT/$1" ] && [ "$(stat -c '%u:%g:%a' "$SC_ROOT/$1")" = 0:0:600 ]
}

sc_recovery_locked() {
    sc_lock_file control.lock || return 1
    (
        flock 0 || exit 1
        "$@"
    ) < "$SC_ROOT/control.lock"
}

sc_with_shared() (
    [ ! -L "$SC_DIR" ] && cd -P "$SC_DIR" && [ "$(pwd -P)" = "$SC_DIR" ] && sc_private .root || exit 1
    "$@"
)

sc_locked() { sc_recovery_locked sc_with_shared "$@"; }

# The temporary directory is private and on the same filesystem as the destination.
sc_atomic() {
    sc_target=$1 sc_tempdir=$2 sc_mode=$3 sc_owner=$4 sc_seq=0
    [ ! -L "$sc_target" ] && { [ ! -e "$sc_target" ] || [ -f "$sc_target" ]; } || return 1
    while :; do
        sc_seq=$((sc_seq + 1))
        sc_tmp=$sc_tempdir/.recovery.$$.$sc_seq.tmp
        if (set -C; : > "$sc_tmp") 2>/dev/null; then break; fi
        [ "$sc_seq" -lt 32 ] || return 1
    done
    if cat > "$sc_tmp" && chown "$sc_owner" "$sc_tmp" && chmod "$sc_mode" "$sc_tmp" &&
        [ ! -L "$sc_target" ] && mv -fT "$sc_tmp" "$sc_target"; then
        restorecon "$sc_target" 2>/dev/null || true
        return 0
    fi
    rm -f "$sc_tmp"
    return 1
}

sc_uptime() {
    read -r sc_up sc_unused < "$SC_PROC/uptime" && sc_number "${sc_up%%.*}" || return 1
    printf '%s\n' "${sc_up%%.*}"
}

sc_start_time() {
    sc_number "$1" || return 1
    # The executable name is parenthesized and may contain spaces or ')'.
    sed 's/^.*) //' "$SC_PROC/$1/stat" 2>/dev/null | awk 'NF >= 20 && $20 ~ /^[0-9]+$/ { print $20 }'
}

sc_system_server() {
    SC_CURRENT_PID=$(pidof system_server)
    SC_CURRENT_PID=${SC_CURRENT_PID%% *}
    SC_CURRENT_START=$(sc_start_time "$SC_CURRENT_PID")
    sc_number "$SC_CURRENT_PID" && sc_number "$SC_CURRENT_START"
}

sc_disable() {
    sc_reason=$1
    sc_nonce=$(cat "$SC_PROC/sys/kernel/random/uuid") && [ -n "$sc_nonce" ] || return 1
    sc_time=$(sc_uptime) || sc_time=$(date +%s) || return 1
    printf '%s\nlock_id=%s-%s-%s-%s\n' "$sc_reason" "$SC_BOOT" "$sc_time" "$$" "$sc_nonce" |
        sc_atomic ./emergency_disabled .root 0640 0:1000 || return 1
    rm -f .root/rearm "$SC_ROOT/rearm"
    printf '%s\n' "$sc_reason" | sc_atomic "$SC_ROOT/last-failure" "$SC_ROOT" 0600 0:0 || true
    sync ./emergency_disabled . "$SC_ROOT" 2>/dev/null || sync
    return 0
}

sc_lock_id() {
    [ ! -L ./emergency_disabled ] && [ -f ./emergency_disabled ] || return 1
    sc_id=$(sed -n '2s/^lock_id=\([A-Za-z0-9_-][A-Za-z0-9_-]*\)$/\1/p' ./emergency_disabled) || return 1
    if [ -z "$sc_id" ]; then
        sc_id=$(sha256sum ./emergency_disabled) || return 1
        sc_id=legacy-${sc_id%% *}
    fi
    printf '%s\n' "$sc_id"
}

# ready.json is a flat object emitted by ModuleDiagnostics. Require unambiguous field types.
sc_heartbeat() {
    SC_READY_ELAPSED= SC_READY_STATUS=
    [ ! -L ./ready.json ] && [ -f ./ready.json ] || return 1
    sc_ready=$(
        (
            exec 0< ./ready.json || exit 1
            sc_ready_path=$(readlink /proc/self/fd/0) || exit 1
            case "$sc_ready_path" in "$SC_DIR/ready.json"|"$SC_DIR/ready.json (deleted)") ;; *) exit 1 ;; esac
            test -f /proc/self/fd/0 || exit 1
            head -c 1024
        ) | awk -v boot="$SC_BOOT" -v pid="$SC_CURRENT_PID" '
        NR != 1 { bad = 1; next }
        !/^[[:space:]]*\{[^{}]*\}[[:space:]]*$/ { bad = 1; next }
        {
            sub(/^[[:space:]]*\{/, ""); sub(/\}[[:space:]]*$/, "")
            n = split($0, values, ",")
            for (i = 1; i <= n; i++) {
                if (split(values[i], field, ":") != 2) { bad = 1; continue }
                for (j = 1; j <= 2; j++) {
                    sub(/^[[:space:]]+/, "", field[j]); sub(/[[:space:]]+$/, "", field[j])
                }
                if (seen[field[1]]++) bad = 1
                if (field[1] == "\"boot\"") validBoot = (field[2] == "\"" boot "\"")
                else if (field[1] == "\"pid\"") validPid = (field[2] ~ /^[1-9][0-9]*$/ && field[2] == pid)
                else if (field[1] == "\"elapsed\"" && field[2] ~ /^[1-9][0-9]*$/ && length(field[2]) <= 14) elapsed = field[2]
                else if (field[1] == "\"status\"" && field[2] ~ /^"(ready|observing|waiting_configuration|paused|failed|starting)"$/)
                    status = substr(field[2], 2, length(field[2]) - 2)
                else bad = 1
            }
        }
        END { if (!bad && validBoot && validPid && status != "" && elapsed != "") print elapsed, status }
    ')
    [ -n "$sc_ready" ] || return 1
    SC_READY_ELAPSED=${sc_ready%% *}
    SC_READY_STATUS=${sc_ready#* }
}

sc_healthy_status() {
    case "$1" in ready|observing|waiting_configuration|paused) return 0 ;; *) return 1 ;; esac
}

sc_read_request() {
    sc_request_lock= sc_request_boot= sc_request_deadline= sc_request_token=
    [ ! -L .root/rearm ] && [ -f .root/rearm ] || return 1
    {
        read -r sc_request_lock && read -r sc_request_boot &&
            read -r sc_request_deadline && read -r sc_request_token
    } < .root/rearm || return 1
    case "$sc_request_lock:$sc_request_boot:$sc_request_deadline:$sc_request_token" in
        lock_id=*:boot_id=*:deadline=*:request_id=*) ;;
        *) return 1 ;;
    esac
    sc_request_lock=${sc_request_lock#lock_id=}
    sc_request_boot=${sc_request_boot#boot_id=}
    sc_request_deadline=${sc_request_deadline#deadline=}
    sc_request_token=${sc_request_token#request_id=}
    sc_number "$sc_request_deadline" && [ "${#sc_request_deadline}" -le 12 ]
}

sc_request_rearm() {
    case "$1" in ''|*[!A-Za-z0-9_-]*) return 1 ;; esac
    sc_id=$(sc_lock_id) && sc_now=$(sc_uptime) || return 1
    printf 'lock_id=%s\nboot_id=%s\ndeadline=%s\nrequest_id=%s\n' "$sc_id" "$SC_BOOT" "$((sc_now + 15))" "$1" |
        sc_atomic .root/rearm .root 0600 0:0
}

sc_cancel_rearm() {
    if sc_read_request && [ "$sc_request_token" = "$1" ]; then rm -f .root/rearm; fi
}

sc_finish_rearm() {
    sc_cancel_rearm "$1" && [ ! -e ./emergency_disabled ] && [ ! -L ./emergency_disabled ]
}

sc_try_rearm() {
    sc_read_request || return 1
    sc_now=$(sc_uptime) || return 1
    if [ "$sc_request_boot" != "$SC_BOOT" ] || [ "$sc_now" -gt "$sc_request_deadline" ] ||
        [ "$sc_request_lock" != "$(sc_lock_id)" ]; then
        rm -f .root/rearm
        return 1
    fi
    sc_system_server && sc_heartbeat && sc_healthy_status "$SC_READY_STATUS" || return 1
    sc_age=$((sc_now * 1000 - SC_READY_ELAPSED))
    [ "$sc_age" -ge -2000 ] && [ "$sc_age" -le 20000 ] || return 1
    [ "$SC_CURRENT_START" = "$(sc_start_time "$SC_CURRENT_PID")" ] || return 1
    # The same lock covers this check, the deletion, and every new emergency lock.
    [ "$sc_request_lock" = "$(sc_lock_id)" ] || return 1
    sc_read_boot_record
    if [ "$SC_PREVIOUS_BOOT" != "$SC_BOOT" ]; then SC_CLEAN=0 SC_HEALTHY=0; fi
    SC_PID=$SC_CURRENT_PID SC_START=$SC_CURRENT_START
    SC_FAILURES=0 SC_LAST_FAIL=0 SC_AGENT_SEEN_AT=$SC_READY_ELAPSED
    sc_save_boot_record || return 1
    rm -f ./emergency_disabled || return 1
    rm -f .root/rearm
}

sc_read_boot_record() {
    SC_PREVIOUS_BOOT= SC_CLEAN=0 SC_HEALTHY=0 SC_FAILURES=0
    SC_PID=0 SC_START=0 SC_LAST_FAIL=0 SC_AGENT_SEEN_AT=0
    if [ -r "$SC_ROOT/boot-attempt" ]; then
        read -r SC_PREVIOUS_BOOT SC_CLEAN SC_HEALTHY SC_FAILURES SC_PID SC_START SC_LAST_FAIL SC_AGENT_SEEN_AT < "$SC_ROOT/boot-attempt"
    elif [ -r "$SC_ROOT/last-boot" ]; then
        read -r SC_PREVIOUS_BOOT sc_wall SC_CLEAN SC_FAILURES sc_started sc_pid sc_failed < "$SC_ROOT/last-boot"
    fi
    for sc_value in "$SC_CLEAN" "$SC_HEALTHY" "$SC_FAILURES" "$SC_PID" "$SC_START" "$SC_LAST_FAIL" "$SC_AGENT_SEEN_AT"; do
        if ! sc_number "$sc_value" || [ "${#sc_value}" -gt 14 ]; then
            SC_PREVIOUS_BOOT= SC_CLEAN=0 SC_HEALTHY=0 SC_FAILURES=0
            SC_PID=0 SC_START=0 SC_LAST_FAIL=0 SC_AGENT_SEEN_AT=0
            break
        fi
    done
}

sc_save_boot_record() {
    printf '%s %s %s %s %s %s %s %s\n' "$SC_BOOT" "$SC_CLEAN" "$SC_HEALTHY" "$SC_FAILURES" \
        "$SC_PID" "$SC_START" "$SC_LAST_FAIL" "$SC_AGENT_SEEN_AT" |
        sc_atomic "$SC_ROOT/boot-attempt" "$SC_ROOT" 0600 0:0
}

sc_begin_boot() {
    sc_read_boot_record
    if [ "$SC_PREVIOUS_BOOT" != "$SC_BOOT" ]; then
        if [ -n "$SC_PREVIOUS_BOOT" ] && [ "$SC_CLEAN" = 0 ] && [ "$SC_HEALTHY" = 0 ]; then
            SC_FAILURES=$((SC_FAILURES + 1))
        else
            SC_FAILURES=0
        fi
        SC_CLEAN=0 SC_HEALTHY=0 SC_PID=0 SC_START=0 SC_LAST_FAIL=0 SC_AGENT_SEEN_AT=0
        sc_save_boot_record || return 1
        sync "$SC_ROOT/boot-attempt" "$SC_ROOT" 2>/dev/null || sync
    fi
    if [ "$SC_FAILURES" -ge 2 ]; then
        sc_init_shared && sc_with_shared sc_lock_unclean_boot
    fi
}

sc_lock_unclean_boot() { [ -f ./emergency_disabled ] && [ ! -L ./emergency_disabled ] || sc_disable repeated_unclean_boot; }

if [ "${SC_LIBRARY_ONLY:-0}" != 1 ]; then
    sc_init || exit 1
    case "${1:-}" in
        --request-rearm) sc_locked sc_request_rearm "${2:-}" ;;
        --cancel-rearm) sc_locked sc_cancel_rearm "${2:-}" ;;
        --rearm-once) sc_locked sc_try_rearm ;;
        --wait-rearm)
            sc_token=${2:-}
            trap 'sc_locked sc_cancel_rearm "$sc_token"' EXIT
            sc_locked sc_request_rearm "$sc_token" || exit 1
            for sc_attempt in 1 2 3 4 5 6 7 8 9 10 11 12; do
                sc_locked sc_try_rearm || true
                [ -e "$SC_DIR/emergency_disabled" ] || exit 0
                sleep 0.5
            done
            sc_locked sc_finish_rearm "$sc_token" ;;
        '')
            sc_locked sc_disable manual_emergency_disable || exit 1
            printf '%s\n' 'Stop Card emergency marker written.' ;;
        *) exit 1 ;;
    esac
fi
