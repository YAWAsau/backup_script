"""Exercise extracted production shell helpers in Android mksh; no backup data touched."""
import argparse, pathlib, re, subprocess, uuid
root = pathlib.Path(__file__).resolve().parents[1]
p = argparse.ArgumentParser()
p.add_argument('--adb', default='C:/platform-tools/adb.exe')
p.add_argument('--serial', required=True)
p.add_argument('--long-seconds', type=int, default=2)
p.add_argument('--source', type=pathlib.Path, default=root/'tools/tools.sh')
a = p.parse_args()
source = a.source.read_text(encoding='utf-8')
names = ['_speedbackup_runtime_log_scope', '_speedbackup_stream_pipeline_progress_file', '_speedbackup_stream_pipeline_config_set', '_speed_debug_disarm_if_run_gone', '_speed_debug_ensure_run_dir', '_speed_debug_log_path']
functions = []
for name in names:
    match = re.search(r'^'+re.escape(name)+r'\(\) \{\n.*?^\}', source, re.M|re.S)
    assert match, name
    functions.append(match.group().replace('_speed_debug_log_path() {', '_real_speed_debug_log_path() {'))
remote = '/data/local/tmp/sb-progress-test-'+uuid.uuid4().hex
script = 'TEST_SECONDS='+str(max(2,a.long_seconds))+'\n'+'\n'.join(functions) + r"""
fail=0
check() { if eval "$2"; then echo "PASS $1"; else echo "FAIL $1"; fail=$((fail+1)); fi; }
remote_type=webdav
SPEED_DEBUG_RUN_READY=0
_speed_debug_log_path() { echo /dev/null; return 1; }
_speedbackup_stream_pipeline_config_set
check disabled-log '[ "$_STREAM_PIPELINE_PROGRESS" = - ] && [ "$_STREAM_PIPELINE_IDLE_MS" = 0 ]'
SPEEDBACKUP_FILES="$1"
SPEED_DEBUG_RUN_DIR_REMOVED=1
SPEED_DEBUG_RUN_READY=1
SPEED_DEBUG_PACKED=1
_speedbackup_runtime_log_scope
check new-cycle '[ "$SPEED_DEBUG_RUN_DIR_REMOVED" = 0 ] && [ "$SPEED_DEBUG_RUN_READY" = 0 ] && [ "$SPEED_DEBUG_PACKED" = 0 ]'
mkdir -p "$SPEED_DEBUG_RUN_DIR"
SPEED_DEBUG_RUN_READY=1
_speed_debug_prepare_base() { return 0; }
resolved="$(_real_speed_debug_log_path webdav_daemon_info.log)"
resolved_rc=$?
check second-cycle-log-reopened '[ "$resolved_rc" = 0 ] && [ "$resolved" = "$SPEED_DEBUG_RUN_DIR/webdav_daemon_info.log" ]'
: > "$SPEED_DEBUG_RUN_DIR/webdav_daemon_info.log"
_speedbackup_stream_pipeline_config_set
check valid-log '[ "$_STREAM_PIPELINE_PROGRESS" = "$SPEED_DEBUG_RUN_DIR/webdav_daemon_info.log" ] && [ "$_STREAM_PIPELINE_IDLE_MS" = 180000 ]'
rm "$SPEED_DEBUG_RUN_DIR/webdav_daemon_info.log"
mkdir "$SPEED_DEBUG_RUN_DIR/webdav_daemon_info.log"
_speedbackup_stream_pipeline_config_set
check directory-rejected '[ "$_STREAM_PIPELINE_PROGRESS" = - ] && [ "$_STREAM_PIPELINE_IDLE_MS" = 0 ]'
SPEED_DEBUG_RUN_READY=0
SPEEDBACKUP_STREAM_PIPELINE_IDLE_MS=25000
_speedbackup_stream_pipeline_config_set
check explicit-timeout-preserved '[ "$_STREAM_PIPELINE_IDLE_MS" = 25000 ]'
unset SPEEDBACKUP_STREAM_PIPELINE_IDLE_MS
SPEEDBACKUP_STREAM_PIPELINE_WEBDAV_IDLE_MS=250
_speedbackup_stream_pipeline_config_set
sleep "$TEST_SECONDS" & child=$!
echo "$child" > "$1/pids"
"$1/speednative" eventwait pipeline-watch "$1/pids" - "$_STREAM_PIPELINE_PROGRESS" "$_STREAM_PIPELINE_IDLE_MS" "$((TEST_SECONDS*1000+10000))" regression
rc=$?
wait "$child"
check live-child-with-disabled-logs '[ "$rc" = 0 ]'
# The generic native watcher still accepts /dev/null; production shell callers
# now reject it. Keep this control case to demonstrate the original failure.
sleep 2 & child=$!
echo "$child" > "$1/pids"
"$1/speednative" eventwait pipeline-watch "$1/pids" - /dev/null 250 5000 old-behavior
rc=$?
wait "$child"
check original-false-idle-reproduced '[ "$rc" = 125 ]'
exit "$fail"
"""
cmd = [a.adb, '-s', a.serial]
subprocess.run(cmd+['shell','mkdir',remote],check=True)
try:
    subprocess.run(cmd+['push',str(root/'tools/speednative'),remote+'/speednative'],check=True,stdout=subprocess.DEVNULL)
    subprocess.run(cmd+['shell','chmod','700',remote+'/speednative'],check=True)
    run=subprocess.run(cmd+['shell','sh','-s','--',remote],input=script.encode(),stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
    print(run.stdout.decode(errors='replace'))
    raise SystemExit(run.returncode)
finally:
    # Only the UUID-owned fixture directory, never production data.
    assert re.fullmatch('/data/local/tmp/sb-progress-test-[a-f0-9]{32}',remote)
    subprocess.run(cmd+['shell','rm','-rf',remote],check=True)
