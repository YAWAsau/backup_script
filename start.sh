#!/system/bin/sh
# Internal worker entry. The desktop launcher starts the console supervisor.
[[ -n ${SPEEDBACKUP_CONSOLE_DIR:-} ]] || exit 64
release_dir="$(cd "${0%/*}" && pwd -P)" || exit 1
conf_path="${SPEEDBACKUP_SHARED_CONFIG:?}"
tools_path="${conf_path%/*}/.speedbackup/tools"
MODDIR="${conf_path%/*}/work"
_sb_root="$MODDIR"
cd "$MODDIR" || exit 1
export SPEEDBACKUP_ENTRY_QUIET_TRAP=1 SPEEDBACKUP_ENTRY_MODE=0 SPEEDBACKUP_ENTRY_SCRIPT="$release_dir/start.sh"
. "$tools_path/tools.sh"
