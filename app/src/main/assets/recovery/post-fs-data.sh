#!/system/bin/sh
# Record the attempt before late_start or system_server can fail.
MODDIR=${0%/*}
SC_LIBRARY_ONLY=1
. "$MODDIR/disable.sh"
sc_init_recovery && sc_recovery_locked sc_begin_boot
