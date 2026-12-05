"""Exercise the production freezer/producer loop with scripted daemon responses."""
from pathlib import Path
import os
import re
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SHELL = (ROOT / 'tools/tools.sh').read_text(encoding='utf-8')


def function(name):
    start = SHELL.index('\n' + name + '() {') + 1
    end = SHELL.index('\n}', start) + 2
    return SHELL[start:end] + '\n'


class ArchiveAttemptTest(unittest.TestCase):
    def test_native_capability_handshake(self):
        # Actual candidate1 DEX ENSURE framing. Use the complete current native
        # CSV to check both endpoints, and reject lookalikes and conflicting rows.
        bash = shutil.which('bash') or str(Path(os.environ.get('ProgramFiles', '')) / 'Git/bin/bash.exe')
        source = (ROOT / 'rust/src/bin/cgfreezer.rs').read_text(encoding='utf-8')
        csv = re.search(r'const CAPS: &str = "([^"]+)";', source).group(1)
        first, last = csv.split(',')[0], csv.split(',')[-1]
        raw = 'CGFREEZER_DAEMON_CAPS ok=true protocol=line-v9-backend-select-r485 caps=' + csv + ' parentDirect=true'
        legacy = 'CGROUP_FREEZE_DAEMON_ENSURE ok=true reason=qa-cap hello=- caps=' + raw.replace(' ', '_')
        cases = [(raw, 0), (legacy, 0), (legacy + '|', 0), (legacy + '\n' + raw, 0),
                 (legacy.replace('caps=' + first + ',', 'caps=pre-' + first + ','), 1),
                 (legacy.replace(last + '_parentDirect', last + '-extra_parentDirect'), 1),
                 (legacy + '\n' + raw.replace('ok=true', 'ok=false'), 1),
                 (raw + '\n' + raw, 1), ('unrelated ' + csv, 1)]
        with tempfile.TemporaryDirectory() as directory:
            body = function('_speedbackup_cgfreezer_caps_file_ok')
            body += f'SPEEDBACKUP_CGROUP_FREEZER_REQUIRED_CAPS="{first} {last}"\n'
            for i, (message, expected) in enumerate(cases):
                (Path(directory) / str(i)).write_text(message + '\n', encoding='utf-8', newline='\n')
                body += f'_speedbackup_cgfreezer_caps_file_ok {i}; [[ $? = {expected} ]] || exit {20+i}\n'
            subprocess.run([bash, '-s'], cwd=directory, input=body.encode(), check=True)

    def test_release_restores_token_and_preserves_external_freeze(self):
        bash = shutil.which('bash') or str(Path(os.environ.get('ProgramFiles', '')) / 'Git/bin/bash.exe')
        logic = function('_operation_result_read') + function('_cgroup_freezer_stop_token')
        harness = r'''
set -eu
_speed_debug_log() { :; }; _cgroup_freezer_log_key_lines() { :; }; _cgroup_freezer_compact_out() { :; }
_webdav_tmp_path() { printf '%s/%s' "$PWD" "$1"; }
_cgroup_freezer_wchan_confirm_pkg() { printf '%s\n' "$4" >> expects; return 1; }
_cgroup_freezer_wchan_corrective_pkg() { printf 'unexpected sweep\n' >&2; exit 19; }
_cgroup_freezer_remove_state_token() { printf '%s\n' "$1" >> retired; }
dex_hiddenapi_raw() {
    [[ "$*" = 'cgroupFreezeStop 41 0 com.fixture' ]] || exit 20
    printf '%s\n' "$*" >> calls
    case "$policy:$(wc -l < calls)" in
        fail:*|retry:1|wrong:1) return 1 ;;
        wrong:2) local reported=99 ;;
        *) local reported=41 ;;
    esac
    printf 'SBRESULT\t1\tcgroup-stop\tok\t0\t%s\t-\t-\t-\t-\t-\ttrue\ttrue\t-\t-\n' "$reported"
}
run_case() {
    local policy=$1 expected_rc=$2 expected_calls=$3 expected_retired=$4 actual=0
    : > calls; : > expects; : > retired
    _cgroup_freezer_stop_token 41 final com.fixture backup_app_scope 1 || actual=$?
    [[ $actual = "$expected_rc" && $(cat expects) = any && $(wc -l < calls) -eq $expected_calls &&
       $(wc -l < retired) -eq $expected_retired ]] || exit 22
}
run_case ok 0 1 1
run_case retry 0 2 1
run_case fail 1 2 0
run_case wrong 1 2 0
'''
        with tempfile.TemporaryDirectory() as directory:
            subprocess.run([bash, '-s'], cwd=directory, input=(logic + harness).encode(), check=True)

    def test_local_archive_rename_rejects_destination_directory(self):
        bash = shutil.which('bash') or str(Path(os.environ.get('ProgramFiles', '')) / 'Git/bin/bash.exe')
        harness = r'''
set -eu
busybox=host_applet
host_applet() {
    if [[ $inject_race = 1 ]]; then mkdir -- "$dst"; fi
    command "$@"
}
mkdir stage
for name in apk user; do
    for ext in .tar .tar.zst; do
        base=$name; dst=$base$ext; staged=stage/$name$ext
        if [[ $ext = .tar ]]; then old=$base.tar.zst; else old=$base.tar; fi
        printf staged > "$staged"; printf previous > "$old"
        mkdir "$dst"
        inject_race=0
        if _backup_publish_local_archive "$staged" "$base" "$ext"; then exit 1; fi
        [[ -f $staged && -f $base.tar.incomplete && $(cat "$old") = previous ]]
        rmdir "$dst"  # fails if mv put any archive inside the directory
        inject_race=1
        if _backup_publish_local_archive "$staged" "$base" "$ext"; then exit 2; fi
        [[ -f $staged && -f $base.tar.incomplete && $(cat "$old") = previous ]]
        rmdir "$dst"
        inject_race=0; printf replaced > "$dst"
        _backup_publish_local_archive "$staged" "$base" "$ext"
        [[ $(cat "$dst") = staged && ! -e $staged && ! -e $old && -f $base.tar.incomplete ]]
        rm -- "$dst" "$base.tar.incomplete"
    done
done
'''
        with tempfile.TemporaryDirectory() as directory:
            subprocess.run([bash, '-s'], cwd=directory,
                           input=(function('_backup_publish_local_archive') + harness).encode(), check=True)

    def test_local_publication_resumes_at_first_unfinished_step(self):
        bash = shutil.which('bash') or str(Path(os.environ.get('ProgramFiles', '')) / 'Git/bin/bash.exe')
        logic = function('_manifest_add').replace('_manifest_add()', '_append_manifest()')
        logic += function('_backup_finish_publications')
        harness = r'''
set -eu
TMPDIR=$PWD; Backup=$PWD/backup; mkdir -p "$Backup/A" "$Backup/B"
_BACKUP_COMMIT_COUNT=2; _BACKUP_COMMIT_KEYS=(A/apk B/user); _BACKUP_COMMIT_ATTEMPTS=(1 1)
_BACKUP_COMMIT_INPUT=(100 200); _BACKUP_COMMIT_OUTPUT=(90 170)
: > "$Backup/A/apk.tar.incomplete"; : > "$Backup/B/user.tar.incomplete"
_manifest_add() { [[ $1 != B/user || $fault != manifest ]] && _append_manifest "$1"; }
_backup_payload_stats_record_success() {
    [[ $1 != B/user || $fault != event ]] && printf '%s %s %s\n' "$@" >> events
}
fault=manifest
if _backup_finish_publications; then exit 1; fi
[[ $(cat "$TMPDIR/.backup_manifest") = A/apk && $(cat events) = 'A/apk 100 90' ]]
[[ ! -e $Backup/A/apk.tar.incomplete && -f $Backup/B/user.tar.incomplete ]]
fault=event
if _backup_finish_publications; then exit 2; fi
[[ $(cat "$TMPDIR/.backup_manifest") = $'A/apk\nB/user' && $(cat events) = 'A/apk 100 90' ]]
fault=none; _backup_finish_publications; _backup_finish_publications
[[ $(cat "$TMPDIR/.backup_manifest") = $'A/apk\nB/user' && $(cat events) = $'A/apk 100 90\nB/user 200 170' ]]
[[ $_BACKUP_COMMIT_COUNT = 0 && ! -e $Backup/B/user.tar.incomplete ]]
'''
        with tempfile.TemporaryDirectory() as directory:
            subprocess.run([bash, '-s'], cwd=directory, input=(logic + harness).encode(), check=True)

    def test_user_keystore_is_committed_with_its_archive(self):
        bash = shutil.which('bash') or str(Path(os.environ.get('ProgramFiles', '')) / 'Git/bin/bash.exe')
        logic = ''.join(function(n) for n in (
            '_backup_data_impl', '_backup_data_stage_record_success', '_backup_publish_local_archive',
            '_backup_confirm_local_publication', '_backup_finish_publications',
        ))
        harness = r'''
set -e
name1=Fixture; name2=com.fixture; Backup=$PWD/backup; Backup_folder=$Backup/$name1; app_details=$Backup_folder/app_details.json
path=$PWD; path2=$PWD/user; mkdir -p "$path2/$name2" "$Backup_folder"; Compression_method=tar
busybox=host_applet; host_applet() { command "$@"; }
remote_type=''; remote_stream=0; SIZE_user=1
_backup_fingerprint_get() { _BACKUP_FINGERPRINT_RET=new; }; _dir_size() { _DIR_SIZE_RET=10; }
Backup_metadata_once() { :; }; _archive_exists() { [[ -f $1.tar ]]; }
stream_enabled() { return 1; }; remote_enabled() { return 1; }; _kv_lookup_set() { _KV_RET=12345; }
_keystore_cli_list_for_uid() { _KEYSTORE_LIST_RET=$'a\nb'; }; echoRgb() { :; }
_backup_pkg_unsafe_live_skip_hit() { [[ $CASE = unsafe ]]; }
_backup_app_quiesce_scope_cache_hit() { return 0; }; partition_info() { Skip=0; }
_backup_data_archive_stage() { printf new > "$3.tar"; if [[ $CASE = dirty ]]; then result=65; else result=0; fi; }
_backup_stage_validate_and_ratio() { _SBB_LOCAL_RECEIPT=1; _SBB_KEY=Fixture/user; _SBB_ATTEMPT=1; result=0; }
_archive_output_path() { printf '%s.tar' "$1"; }
_backup_payload_stats_record_success() { printf '%s\n' "$1" >> published; }
_backup_guard_invalid() { return 1; }; _manifest_add() { :; }; _mark_changed() { :; }; _speed_debug_log() { :; }
_appdetails_set_keystore() { printf '%s' "$3" > "$1"; }
_app_details_update_data_stage() { :; }
for CASE in dirty unsafe clean; do
    printf previous > "$Backup_folder/user.tar"; printf false > "$app_details"
    _backup_data_impl user "$path2" || :
    if [[ $CASE = clean ]]; then
        [[ $(cat "$Backup_folder/user.tar") = new && $(cat "$app_details") = true ]] || exit 1
        [[ ! -e $Backup_folder/user.tar.incomplete && $(cat published) = Fixture/user ]] || exit 3
    else
        [[ $(cat "$Backup_folder/user.tar") = previous && $(cat "$app_details") = false ]] || exit 2
        [[ ! -e $Backup_folder/user.tar.incomplete && ! -e published ]] || exit 4
    fi
done
'''
        with tempfile.TemporaryDirectory() as directory:
            subprocess.run([bash, '-s'], cwd=directory, input=(logic + harness).encode(), check=True)

    def test_read_windows(self):
        bash = shutil.which('bash') or str(Path(os.environ.get('ProgramFiles', '')) / 'Git/bin/bash.exe')
        logic = ''.join(function(n) for n in (
            '_backup_attempt_command', '_backup_attempt_hard_failure', '_backup_attempt_rejected', '_backup_attempt_read_complete',
            '_backup_guarded_read', '_tar_raw_last_op_changed_as_read_only', '_speedbackup_protected_command', 'tar',
            '_backup_local_dir_attempt', '_backup_stream_dir_attempt',
            '_cgroup_freezer_pkg_enabled', '_cgroup_freezer_start_app_impl',
        ))
        # Git Bash lacks Android /proc. Substitute the UUID provider only.
        logic = logic.replace('/proc/sys/kernel/random/uuid', '<(printf "fixture-%s\\n" "$_read_attempt")')
        harness = r'''
set -eu
TMPDIR=$PWD; BACKUP_TAR_CONTEXT_PKG=com.test; BACKUP_TAR_CONTEXT_ENTRY=user
CGROUP_FREEZER_APP_TOKEN=ok; CGROUP_FREEZER_APP_STAGE=backup_app_scope; CGROUP_FREEZER_APP_PKG=com.test
echoRgb() { printf '%s\n' "$1" >> messages; }; _speed_debug_log() { :; }
sleep() { :; }  # deterministic guard retry bounds
_raw_log=$PWD/attempt.log; : > "$_raw_log"
_cgroup_freezer_daemon_sock_call() {
    local op=${1%% *} n=0
    printf '%s\n' "$1" >> calls
    if [[ $op = ATTEMPT_BEGIN ]]; then
        if [[ $1 = *" retry" && -n ${retry_begin:-} ]]; then
            printf 'CGFREEZER_ATTEMPT result=%s\n' "$retry_begin" > "$2"
        else
            printf 'CGFREEZER_ATTEMPT result=%s\n' "${begin:-ARMED}" > "$2"
        fi
    elif [[ $op = ATTEMPT_ABORT ]]; then
        printf 'CGFREEZER_ATTEMPT result=CLEAN\n' > "$2"
    else
        n=$(wc -l < reads)
        printf 'CGFREEZER_ATTEMPT result=%s\n' "${finishes[n-1]}" > "$2"
        [[ ${extra:-} != yes ]] || printf 'trailing garbage' >> "$2"
    fi
}
_remote_stream_publish() {
    [[ $2 != 0 ]] || { echo 'unexpected publish' >&2; exit 9; }
    printf 'discard\n' >> discards
    rm -f -- "$1"
    return 1
}
producer() {
    local rc=$producer_rc
    if [[ ${recover_after:-0} -gt 0 && ${_read_attempt:-0} -gt $recover_after ]]; then rc=0; fi
    printf 'read\n' >> reads
    printf 'stage' > receipt
    if [[ -n ${_freeze_seal:-} && ${lose_receipt:-no} != yes ]]; then
        ( _backup_attempt_read_complete "$rc" )
        # A thaw reported only while waiting for upload acknowledgement must
        # not invalidate a previously sealed source-read window.
        [[ ${late_event:-no} != yes ]] || finishes=(DIRTY)
    fi
    return "$rc"
}
run_case() {
    local want_rc=$1 want_reads=$2 want_discard=$3 actual=0
    local _freeze_was_armed=0 _guard_rereads=0 _guard_waits=0
    : > calls; : > reads; : > discards; : > messages
    _REMOTE_STREAM_RECEIPT=$PWD/receipt
    rm -f "$_REMOTE_STREAM_RECEIPT.guard-rejected"
    _backup_guarded_read producer || actual=$?
    [[ $actual = "$want_rc" && $(wc -l < reads) -eq $want_reads && $(wc -l < discards) -eq $want_discard ]] || {
        cat calls >&2; echo "expected $want_rc/$want_reads/$want_discard got $actual/$(wc -l < reads)/$(wc -l < discards)" >&2; exit 10;
    }
}
producer_rc=0; finishes=(CLEAN); run_case 0 1 0
late_event=yes; run_case 0 1 0; unset late_event
finishes=(DIRTY); run_case 0 1 0
grep -q '一致性未驗證' messages
producer_rc=1; recover_after=1
printf 'tar: input: file changed as we read it\n' > "$_raw_log"
finishes=(DIRTY CLEAN); run_case 0 2 1
[[ $(cat calls) = $'ATTEMPT_BEGIN 0 com.test fixture-0\nATTEMPT_FINISH 0 com.test fixture-0\nATTEMPT_BEGIN 0 com.test fixture-1 retry\nATTEMPT_FINISH 0 com.test fixture-1' ]]
recover_after=2; finishes=(DIRTY DIRTY CLEAN); run_case 0 3 2
unset recover_after
finishes=(DIRTY DIRTY DIRTY DIRTY); run_case 65 4 4
[[ -f "$_REMOTE_STREAM_RECEIPT.guard-rejected" ]]
producer_rc=0
finishes=(HARD); run_case 74 1 0; [[ -s .cgroup_attempt_failed ]]
begin=UNGUARDED; run_case 74 0 0; unset begin
begin=UNSUPPORTED; run_case 65 0 0; unset begin
producer_rc=1
for retry_begin in HARD NO_PIDS UNSUPPORTED UNSTABLE; do
    finishes=(DIRTY); run_case 65 1 1
    [[ -f "$_REMOTE_STREAM_RECEIPT.guard-rejected" ]]
done
unset retry_begin
producer_rc=0
lose_receipt=yes; run_case 74 1 0; grep -q ATTEMPT_ABORT calls; unset lose_receipt
extra=yes; finishes=(CLEAN); run_case 74 1 0; unset extra
printf 'tar: input: Read error at byte 0, reading 512 bytes\n' >> "$_raw_log"
producer_rc=2; finishes=(DIRTY); run_case 2 1 0
producer_rc=1; run_case 65 1 0
producer_rc=130; run_case 130 1 0; grep -q ATTEMPT_ABORT calls
SPEEDBACKUP_STOP_REQUESTED=1; run_case 130 0 0; unset SPEEDBACKUP_STOP_REQUESTED
producer_rc=0; CGROUP_FREEZER_APP_TOKEN=''; run_case 0 1 0; [[ ! -s calls ]]

# Exercise the real local and network tar pipelines; the receiver must observe
# an already sealed read before acknowledging the upload with no payload corruption.
CGROUP_FREEZER_APP_TOKEN=ok; SPEEDBACKUP_TAR_PROGRESS=0
_speedbackup_protect_pid() { :; }; _comp=tar; cd_to=$PWD; pack_name=payload.txt
out_base=$PWD/pending; _raw_log=$PWD/tar.log; printf payload > "$pack_name"
_stream_raw_log=$_raw_log; _stream_rel=app/user.tar; unset _REMOTE_STREAM_RECEIPT
real_local() { printf 'read\n' >> reads; _backup_local_dir_attempt; }
real_stream() { printf 'read\n' >> reads; _backup_stream_dir_attempt; }
_stream_upload_with_receipt() {
    cat > wire.tar || return 1
    [[ -s $_freeze_seal ]] || return 25
    printf staged > "$_REMOTE_STREAM_RECEIPT"
}
finishes=(DIRTY); _freeze_was_armed=0; _guard_rereads=0; _guard_waits=0; : > calls; : > reads
_backup_guarded_read real_local || exit 20
[[ $(command tar -xOf pending.tar payload.txt) = payload && $(wc -l < reads) -eq 1 ]] || exit 21
_REMOTE_STREAM_RECEIPT=$PWD/stream.receipt
_freeze_was_armed=0; : > calls; : > reads; : > discards
_backup_guarded_read real_stream || exit 22
[[ $(command tar -xOf wire.tar payload.txt) = payload && $(wc -l < reads) -eq 1 && ! -s discards ]] || exit 23
begin=UNSUPPORTED; rc=0; _backup_guarded_read real_stream || rc=$?
[[ $rc = 65 && $(wc -l < reads) -eq 1 ]] || exit 24; unset begin

# Classify the real tar diagnostic. Stage rejection remains distinct from
# a network failure: only changed-source warnings may retry here.
_stream_raw_log=$PWD/actual-last-op.log
for entry in user user_de data obb media; do
    BACKUP_TAR_CONTEXT_ENTRY=$entry
    printf 'BEGIN kind=compress\ntar: old: Read error\nBEGIN kind=compress\ntar: source: file changed as we read it\n' > "$_stream_raw_log"
    producer_rc=1; recover_after=1; finishes=(DIRTY CLEAN); run_case 0 2 1
done
unset recover_after
_UPLOAD_RETRY_MARK=$PWD/network-retry; : > "$_UPLOAD_RETRY_MARK"
finishes=(DIRTY)
producer_rc=5; run_case 5 1 0
producer_rc=0; run_case 65 1 0
rm -f -- "$_UPLOAD_RETRY_MARK"; unset _UPLOAD_RETRY_MARK
# A truncated read or compressor/transport error cannot be accepted or
# converted into a changed-source reread.
for producer_rc in 2 76; do
    finishes=(CLEAN); run_case "$producer_rc" 1 0
    finishes=(DIRTY); run_case "$producer_rc" 1 0
done
producer_rc=0
_cgroup_freezer_enabled() { :; }; _speedbackup_self_package() { [[ $1 = self ]]; }
_pkg_is_quiesce_never_pause() { [[ $1 = protected ]]; }
_speedbackup_hard_freeze_pkg() { return 1; }; _speedbackup_cgroup_fast_settle_pkg() { [[ $1 = com.test ]]; }
_speedbackup_cgroup_fast_settle_default_ime_pkg() { return 1; }; _speedbackup_cgroup_fast_settle_default_home_pkg() { return 1; }
Backup_Mode=true; No_backupdata=0; unset SPEEDBACKUP_CGROUP_FREEZER
_cgroup_freezer_pkg_enabled com.test backup_app_scope
if _cgroup_freezer_pkg_enabled protected backup_app_scope || _cgroup_freezer_pkg_enabled self backup_app_scope ||
   _cgroup_freezer_pkg_enabled ordinary backup_app_scope; then exit 11; fi
_cgroup_freezer_pkg_enabled com.test restore_app_scope
No_backupdata=0; SPEEDBACKUP_CGROUP_FREEZER=off; if _cgroup_freezer_pkg_enabled com.test backup_app_scope; then exit 11; fi
unset SPEEDBACKUP_CGROUP_FREEZER
_cgroup_freezer_cleanup_stale_once() { :; }; _cgroup_freezer_batch_session_note_app() { :; }; _restore_trace_mark() { :; }
CGROUP_FREEZER_APP_TOKEN=''; CGROUP_FREEZER_APP_IDLE_TOKEN=''
_process_observer_foreground_status() { PROCESS_OBSERVER_DIRECT_ALIVE=false; return 1; }
dex_hiddenapi_raw() { echo 'ineligible native operation' >&2; exit 12; }
_cgroup_freezer_start_app_impl com.test Test backup_app_scope ordinary_backup || exit 12

# The app can disappear between the observer hint and native discovery. A positive
# skipped Java token owns release/refresh bookkeeping but does not own a Rust scope.
_process_observer_foreground_status() { PROCESS_OBSERVER_DIRECT_ALIVE=true; return 0; }
_webdav_tmp_path() { printf '%s/%s' "$PWD" "$1"; }
_operation_result_read() { [[ ${3:-} = skipped ]] || return 1; _OP_RESULT_STATE=skipped; _OP_RESULT_TOKEN=41; }
dex_hiddenapi_raw() { :; }; _cgroup_freezer_token_state_file() { printf '%s/token' "$PWD"; }
_cgroup_freezer_log_key_lines() { :; }; _cgroup_freezer_terminal_start_result() { :; }
_cgroup_freezer_wchan_confirm_pkg() { :; }; _cgroup_freezer_compact_out() { :; }
_cgroup_freezer_start_app_impl com.test Test backup_app_scope ordinary_backup || exit 26
[[ $CGROUP_FREEZER_APP_TOKEN = 41 && $CGROUP_FREEZER_APP_IDLE_TOKEN = 41 && -s token ]] || exit 27
run_case 0 1 0; [[ ! -s calls ]] || exit 28
'''
        with tempfile.TemporaryDirectory() as directory:
            subprocess.run([bash, '-s'], cwd=directory, input=(logic + harness).encode(), check=True)


if __name__ == '__main__':
    unittest.main()
