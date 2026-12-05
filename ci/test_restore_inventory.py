from pathlib import Path
import os
import re
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent.parent
SOURCE = (ROOT / "tools/tools.sh").read_text(encoding="utf-8")
BASH = os.environ.get("SB_TEST_BASH") or shutil.which("bash") or "C:/Program Files/Git/bin/bash.exe"


def extract(name):
    match = re.search(r"^" + re.escape(name) + r"\(\) \{\n.*?^}", SOURCE, re.M | re.S)
    assert match is not None, name
    return match.group()


def inventory_cases():
    header = "RESTORE_MAPS_1\t0\n"
    rows = "com.fixture.one\t12345\t9007199254740993\ncom.fixture.two\t-1\t2\ncom.fixture.three\t12347\t-1\n"
    valid = header + rows + "END_RESTORE_MAPS_1\t3\n"
    cases = {
        "valid": (valid, "", True),
        "leading_zero_user": (valid, "USER_ID=000", True),
        "unowned_directory": (valid, "SPEEDBACKUP_RUN_TMPDIR_OWN=0", False),
        "mismatched_directory": (valid, "SPEEDBACKUP_RUN_TMPDIR=/other", False),
        "invalid_user": (valid, "typeset +i USER_ID; USER_ID=invalid", False),
        "stage_failure": (valid, "mktemp() { return 1; }", False),
        "transport_failure": (valid, "RETURN_CODE=1", False),
        "wrong_user": (valid.replace("MAPS_1\t0", "MAPS_1\t10"), "", False),
        "missing_header": (rows + "END_RESTORE_MAPS_1\t3\n", "", False),
        "missing_footer": (header + rows, "", False),
        "wrong_count": (valid.replace("MAPS_1\t3", "MAPS_1\t4"), "", False),
        "duplicate": (header + rows + rows + "END_RESTORE_MAPS_1\t6\n", "", False),
        "extra_footer": (valid + "END_RESTORE_MAPS_1\t3\n", "", False),
        "after_footer": (valid + "com.extra\t10\t20\n", "", False),
        "invalid_uid": (valid.replace("12345", "1x"), "", False),
        "negative_uid": (valid.replace("12345", "-2"), "", False),
        "invalid_version": (valid.replace("9007199254740993", "1e9"), "", False),
        "extra_column": (valid.replace("12345\t", "12345\textra\t"), "", False),
        "invalid_package": (valid.replace("com.fixture.one", "../escape"), "", False),
        "embedded_nul": (valid.replace("com.fixture.one", "com.fixture.\0one"), "", False),
        "empty": (header + "END_RESTORE_MAPS_1\t0\n", "", False),
        "no_uid": (header + "com.fixture.one\t-1\t1\nEND_RESTORE_MAPS_1\t1\n", "", False),
        "no_version": (header + "com.fixture.one\t1\t-1\nEND_RESTORE_MAPS_1\t1\n", "", False),
        "awk_failure": (valid, "awk() { return 1; }", False),
        "publish_failure": (valid, "mv() { return 1; }", False),
        "partial_publish": (valid, 'mv() { command mv "$2" "$5/"; return 1; }', False),
        "old_dex_format": ('{"packageName":"com.fixture.one","uid":12345}\n', "", False),
    }
    return cases


def test_maps():
    cases = inventory_cases()
    with tempfile.TemporaryDirectory(prefix="sb-inventory-ci-") as temporary:
        assert Path(temporary).resolve().parent == Path(tempfile.gettempdir()).resolve()
        for name, (fixture, injection, expected) in cases.items():
            folder = Path(temporary) / name
            folder.mkdir()
            (folder / "input").write_bytes(fixture.encode())
            script = extract("_prepare_package_inventory_maps") + "\n" + extract("prepare_restore_inventory_maps") + """
cd "$1" || exit 99
TMPDIR="$PWD"; SPEEDBACKUP_RUN_TMPDIR="$PWD"; SPEEDBACKUP_RUN_TMPDIR_OWN=1
SPEED_DEBUG_ERR_LOG=/dev/null; USER_ID=0; RETURN_CODE=0
appinventory() {
    [[ "$*" = "restoreMaps all refresh" ]] || return 98
    cat input
    return "$RETURN_CODE"
}
_speed_debug_log() { echo "$1" >> events; }
""" + injection + "\nprepare_restore_inventory_maps\n"
            local = folder / "test.sh"
            local.write_text(script, encoding="utf-8", newline="\n")
            result = subprocess.run([BASH, str(local), str(folder)], capture_output=True, timeout=20)
            assert (result.returncode == 0) == expected, (name, result.returncode, result.stderr)
            paths = [folder / filename for filename in (".pkg_uid", ".pkg_ver", ".installed_pkgs")]
            if expected:
                assert (folder / "events").read_text().splitlines() == [
                    "RESTORE_INVENTORY_MAPS_OK source=single-request refresh=1"]
                assert paths[0].read_text() == "com.fixture.one\t12345\ncom.fixture.three\t12347\n"
                assert paths[1].read_text() == "com.fixture.one\t9007199254740993\ncom.fixture.two\t2\n"
                assert paths[2].read_text() == "com.fixture.one\ncom.fixture.two\ncom.fixture.three\n"
            else:
                assert all(not path.exists() for path in paths), name
            assert not list(folder.glob(".restore_inventory.*")), name
    return len(cases)


def test_backup_maps():
    valid = ("BACKUP_MAPS_1\t10\n"
             "com.a\t1012345\t9007199254740993\t/base path/base.apk\t/base path/split.apk\n"
             "com.b\t-1\t0\nandroid\t1000\t-1\t/system/framework/framework-res.apk\n"
             "END_BACKUP_MAPS_1\t3\n")
    script_text = "\n".join(map(extract, ("_prepare_package_inventory_maps", "prepare_backup_inventory_maps"))) + r'''
cd "$1" || exit 1
TMPDIR="$PWD"; SPEEDBACKUP_RUN_TMPDIR="$PWD"; SPEEDBACKUP_RUN_TMPDIR_OWN=1; USER_ID=10
SPEED_DEBUG_ERR_LOG=/dev/null
_speed_debug_log() { :; }
appinventory() { [[ "$*" = 'backupMaps all refresh' ]] || return 98; cat input; }
_prepare_timed() { echo "$1" >> timings; "$@"; }
prepare_pkg_uid_map() { echo uid >> fallback; }
prepare_pkg_ver_map() { echo ver >> fallback; }
prepare_pkg_apk_path_map() { echo apk >> fallback; }
prepare_backup_inventory_maps
'''
    with tempfile.TemporaryDirectory(prefix="sb-backup-inventory-") as temporary:
        for name, data in {"valid": valid, "truncated": valid.rsplit("END_", 1)[0],
                           "wrong_user": valid.replace("_1\t10", "_1\t0"),
                           "malformed_path": valid.replace("/base path/base", "relative/base"),
                           "legacy_dex": '{"packageName":"com.a"}\n'}.items():
            folder = Path(temporary) / name
            folder.mkdir()
            (folder / "input").write_text(data, encoding="utf-8", newline="\n")
            script = folder / "test.sh"
            script.write_text(script_text, encoding="utf-8", newline="\n")
            subprocess.run([BASH, str(script), str(folder)], check=True, timeout=20)
            assert not (folder / ".installed_pkgs").exists()
            if name == "valid":
                assert not (folder / "fallback").exists()
                assert (folder / ".pkg_uid").read_text() == "com.a\t1012345\nandroid\t1000\n"
                assert (folder / ".pkg_ver").read_text() == "com.a\t9007199254740993\ncom.b\t0\n"
                assert (folder / ".pkg_apk_paths").read_text() == (
                    "com.a\t/base path/base.apk\ncom.a\t/base path/split.apk\nandroid\t/system/framework/framework-res.apk\n")
            else:
                assert (folder / "timings").read_text().splitlines() == [
                    "prepare_pkg_uid_map", "prepare_pkg_ver_map", "prepare_pkg_apk_path_map"]
                assert (folder / "fallback").read_text().splitlines() == ["uid", "ver", "apk"]
                assert not list(folder.glob(".pkg_*"))


def test_backup_installed_names():
    functions = "\n".join(map(extract, ("_installed_app_packages", "_backup_installed_app_packages")))
    script = functions + r"""
set -eu
cd "$1" || exit 1
SPEED_DEBUG_ERR_LOG=/dev/null
_backup_expected_user=10
_backup_expected_names=$'android\ncom.demo\ncom.topjohnwu.magisk\nice.message'
_speed_debug_log() { :; }
/system/bin/cmd() {
    [[ "$*" = "package list packages --user 10" ]] || return 1
    cat response
    return "$cmd_status"
}
appinventory() {
    [[ "$*" = 'pkgName all refresh' && "$USER_ID" = "$requested" ]] || return 1
    echo call >> fallback
    cat dex
    return "$dex_status"
}
requested=10; cmd_status=0; dex_status=0
printf '%s\n' package:ice.message package:com.demo package:android package:com.topjohnwu.magisk > response
[[ "$(_backup_installed_app_packages 10)" = $'android\ncom.demo' && ! -e fallback ]]
printf '%s\n' android com.current > dex
for scenario in truncated changed malformed empty failed-cmd wrong-user; do
    case $scenario in
        truncated) printf '%s\n' package:android > response ;;
        changed) printf '%s\n' package:android package:com.new > response ;;
        malformed) printf '%s\n' package:android error > response ;;
        empty) : > response ;;
        failed-cmd) printf '%s\n' "$_backup_expected_names" | sed 's/^/package:/' > response; cmd_status=1 ;;
        wrong-user) cmd_status=0; requested=0 ;;
    esac
    : > fallback
    [[ "$(_backup_installed_app_packages "$requested")" = $'android\ncom.current' && -s fallback ]]
done
for scenario in failed-dex malformed-dex; do
    case $scenario in
        failed-dex) dex_status=1 ;;
        malformed-dex) dex_status=0; printf '%s\n' android 'security exception' > dex ;;
    esac
    if _backup_installed_app_packages "$requested" > result; then exit 2; fi
    [[ ! -s result ]]
done
"""
    with tempfile.TemporaryDirectory(prefix="sb-backup-names-") as temporary:
        subprocess.run([BASH, "-s", "--", temporary], input=script.encode(), check=True, timeout=20)


def test_restore_preflight_order():
    with tempfile.TemporaryDirectory(prefix="sb-inventory-order-") as temporary:
        root = Path(temporary)
        script = root / "test.sh"
        functions = "\n".join(extract(name) for name in ("Restore", "_prepare_timed", "_prepare_package_inventory_maps", "prepare_restore_inventory_maps"))
        script.write_text(functions + r"""
cd "$1" || exit 99
scenario=$2
TMPDIR=$PWD; SPEEDBACKUP_RUN_TMPDIR=$PWD; SPEEDBACKUP_RUN_TMPDIR_OWN=1
path2=$PWD; MODDIR=$PWD/Backup_0; SPEEDBACKUP_ENTRY_DIR=$MODDIR
SPEED_DEBUG_ERR_LOG=/dev/null; user=0; USER_ID=0
trace() { printf '%s\n' "$1" >> "$TMPDIR/events"; }
_restore_target_user_check() { trace target; [[ $scenario != invalid-user ]]; }
_maps_timeline_discard_deferred() { :; }
_speedbackup_operation_begin() { :; }
_restore_pending_verify_settings() { trace recover; [[ $scenario != recovery-blocked ]]; }
self_test() { :; }
_speedbackup_refresh_terminal_host() { :; }
_speed_time_refresh() { :; }
_speed_debug_log() { :; }
_appstate_require_main_capabilities() { :; }
_speedscan_require_main_capabilities() { :; }
_audio_playback_guard_prepare() { :; }
_action_foreground_dex_display() { :; }
echoRgb() { :; }
isBoolean() { return 1; }
# Git Bash on Windows does not ship rev. These fixture directory names are ASCII.
if ! command -v rev >/dev/null; then
    rev() { awk '{ for (i=length(); i; i--) printf "%s",substr($0,i,1); print "" }'; }
fi
appinventory() {
    [[ "$*" = "restoreMaps all refresh" ]] || exit 99
    trace inventory
    printf 'RESTORE_MAPS_1\t0\ncom.fixture.one\t12345\t1\n'
    [[ $scenario = corrupt-inventory ]] || printf 'END_RESTORE_MAPS_1\t1\n'
}
_applist_home_last_file() { :; }
_applist_home_last_text() { trace selection; printf '%s\n' "$1"; }
_appdetails_get_first_entry_name() { printf 'Fixture\n'; }
_appdetails_get_first_pkg() { [[ $scenario = missing-package ]] || printf 'com.fixture.one\n'; }
_appdetails_get_first_apk_version() { printf '1\n'; }
_speedscan_restore_payload_precheck() { trace single; }
_restore_prescan_show_summary() { trace capacity; [[ $scenario != space-blocked ]]; }
_telephony_restore_local() { trace extras; }
disable_verify() { trace apply; [[ $scenario != apply-fails ]]; }
_restore_install_verification_show_status() { trace status; }
Set_screen_pause_seconds() { trace start; exit 0; }
mkdir "$MODDIR" || exit 99
case $scenario in
    single|missing-package) printf '{}\n' > "$MODDIR/app_details.json" ;;
    empty-selection|extras) : > "$MODDIR/appList.txt" ;;
    *) printf 'Fixture com.fixture.one\n' > "$MODDIR/appList.txt" ;;
esac
if [[ $scenario = extras ]]; then _SELECTION_CONFIRMED_KIND=restore; _PICKER_CONFIRMED_EXTRAS=1; fi
Restore
""", encoding="utf-8", newline="\n")
        cases = {
            "invalid-user": (1, "target"),
            "recovery-blocked": (1, "target recover"),
            "corrupt-inventory": (1, "target recover inventory"),
            "empty-selection": (1, "target recover inventory"),
            "missing-package": (2, "target recover inventory"),
            "extras": (0, "target recover inventory extras"),
            "batch": (0, "target recover inventory selection capacity apply status start"),
            "single": (0, "target recover inventory single capacity apply status start"),
            "space-blocked": (1, "target recover inventory selection capacity"),
            "apply-fails": (1, "target recover inventory selection capacity apply"),
        }
        for name, (code, events) in cases.items():
            folder = root / name
            folder.mkdir()
            result = subprocess.run([BASH, str(script), str(folder), name], capture_output=True, timeout=20)
            assert not result.stderr, (name, result.stderr)
            assert result.returncode == code, (name, result.returncode, code)
            assert (folder / "events").read_text().splitlines() == events.split(), name
        return len(cases)


def test_package_lookup_index():
    names = ("_package_lookup_index_load", "_package_lookup_index_find",
             "_restore_tsv_find_row_set", "_restore_tsv_columns_set",
             "_restore_package_compare_apk_plan_set", "_backup_orphan_pkg_installed")
    with tempfile.TemporaryDirectory(prefix="sb-package-index-") as temporary:
        folder = Path(temporary)
        def row(key, action, reason):
            return "\t".join(["1", "app", key] + [""] * 21 + [action, reason])
        rows = [row("package", "apkAction", "apkReason"), row("com.app.z", "", "missing action"),
                row("com.app", "skip", "first"), row("com.app", "install", "duplicate"),
                row("com.app_a", "install", ""), row("android", "skip", "dotless"),
                "2\tapp\tcom.short", row("com.final", "install", "no trailing newline")]
        (folder / ".restore_package_compare_map.tsv").write_bytes("\n".join(rows).encode())
        (folder / ".installed_pkgs").write_bytes(b"com.app\ncom.app\ncom.app.z\ncom.app_a\nandroid\n001\n")
        script = folder / "test.sh"
        script.write_text("\n".join(map(extract, names)) + r"""
set -eu
cd "$1"; TMPDIR="$PWD"; SPEEDBACKUP_RUN_TMPDIR="$PWD"; SPEEDBACKUP_RUN_TMPDIR_OWN=1
SB_TAB=$'\t'; _package_index_source=; _package_index_count=0
map="$PWD/.restore_package_compare_map.tsv"; installed="$PWD/.installed_pkgs"
plans() {
    for p in com.app.z com.app com.app_a android com.short com.final com.nope; do
        _restore_package_compare_apk_plan_set "$p"
        printf '%s\t%s\t%s\n' "$p" "$_RESTORE_APK_PLAN_ACTION" "$_RESTORE_APK_PLAN_REASON"
    done
}
packages() {
    for p in com.app com.app.z com.app_a com.a com.missing android 'a[*]' 1 001; do
        if _backup_orphan_pkg_installed "$p"; then echo "$p yes"; else echo "$p no"; fi
    done
}
plans > legacy
_package_lookup_index_load "$map" plan
plans > indexed
cmp legacy indexed
packages > legacy
_package_lookup_index_load "$installed" installed
packages > indexed
cmp legacy indexed
SPEEDBACKUP_RUN_TMPDIR_OWN=0
if _package_lookup_index_load "$map" plan; then exit 3; fi
[[ -z $_package_index_source ]]
SPEEDBACKUP_RUN_TMPDIR_OWN=1; sort() { return 2; }
if _package_lookup_index_load "$installed" installed; then exit 4; fi
packages > indexed
cmp legacy indexed
prepare_installed_pkgs_map() { return 1; }
rm "$installed"
_backup_orphan_pkg_installed com.app && exit 5
[[ $? = 2 ]]
""", encoding="utf-8", newline="\n")
        subprocess.run([BASH, str(script), str(folder)], check=True, timeout=20)


def test_orphan_confirmation():
    names = ("_orphan_backup_cleanup_dir", "_backup_orphan_pkg_installed", "_sb_println",
             "_sb_print_init", "_sb_file_has_exact_line", "_package_lookup_index_load",
             "_package_lookup_index_find")
    with tempfile.TemporaryDirectory(prefix="sb-orphan-confirm-") as temporary:
        root = Path(temporary)
        script = root / "test.sh"
        script.write_text("\n".join(map(extract, names)) + r"""
set -eu
cd "$1"; TMPDIR="$PWD"; SPEEDBACKUP_FILES="$PWD"; SPEED_DEBUG_RUN_DIR="$PWD"
SPEEDBACKUP_RUN_TMPDIR="$PWD"; SPEEDBACKUP_RUN_TMPDIR_OWN=1; SB_TAB=$'\t'
_speedbackup_app_interactive() { return 0; }
_speed_debug_log() { :; }; echoRgb() { :; }
_speedbackup_ui_must_rgb() { echo "$1" >> messages; }
_appdetails_get_first_pkg() { cat "$1"; }
prepare_installed_pkgs_map() { printf '%s\n' com.installed > "$TMPDIR/.installed_pkgs"; }
ask_yn() { calls=$((calls + 1)); [[ $calls -le $approve ]]; }
_speedscan_cmd() { [[ "$1:$2:$3:$5" = "selection-web:--prune:$PWD/appList.json:apps" ]]; cp "$4" pruned; }
base="$PWD/backups"; mkdir "$base"; touch appList.json
for entry in A B C D E Media; do
    mkdir "$base/$entry"
    case $entry in A|D) pkg=com.gone ;; *) pkg=com.installed ;; esac
    printf '%s\n' "$pkg" > "$base/$entry/app_details.json"
done
mkdir "$base/Legacy"
printf '%s\t%s\t%s\n' A com.gone "$base/A" Legacy com.legacy "$base/Legacy" Legacy com.legacy "$base/Legacy" > hint
for approve in 0 1 2; do
    calls=0; : > messages
    _orphan_backup_cleanup_dir "$base" "$PWD/appList.json" local "$PWD/hint"
    [[ $(tail -n +2 messages) = $'A [com.gone]\nD [com.gone]\nLegacy [com.legacy]' ]]
    if (( approve < 2 )); then
        [[ -d "$base/A" && -d "$base/D" && -d "$base/Legacy" && ! -e pruned ]]
    else
        [[ ! -e "$base/A" && ! -e "$base/D" && ! -e "$base/Legacy" && -d "$base/B" && -d "$base/Media" ]]
        [[ $(cat pruned) = $'com.gone\ncom.gone\ncom.legacy' ]]
    fi
done
""", encoding="utf-8", newline="\n")
        subprocess.run([BASH, str(script), str(root)], check=True, timeout=20)


def test_parallel_restore_receipts():
    names = ("_restore_pool_reaped", "_restore_pool_flush", "_restore_pool_report_count", "_restore_app_payload_failed")
    with tempfile.TemporaryDirectory(prefix="sb-restore-receipts-") as temporary:
        root = Path(temporary)
        script = root / "test.sh"
        script.write_text("\n".join(extract(name) for name in names) + r"""
set -e
cd "$1"
_restore_pool_root=$PWD; _restore_pool_count=3; _restore_pool_rows='1 2 3'
i=4; r=3; _restore_pool_reported=-1
_restore_pool_names=(unused One Two Three); _restore_pool_pkgs=(unused a.one a.two a.three)
_restore_pool_dirs=(unused /one /two /three); _restore_pool_trims=(0 0 0 0); _restore_pool_starts=(0 0 0 0)
mkdir 1 2 3
printf '0\n' > 1/payload.result
printf '2\n' > 2/payload.result
printf '0\n' > 3/payload.result
_local_pool_drain() {
    # The last worker died after publishing its payload receipt. The watcher
    # can finish jobs out of order and must override that premature success.
    _restore_pool_reaped 3 143; _restore_pool_reaped 2 0; _restore_pool_reaped 1 0
    touch joined
    return 1
}
echoRgb() { :; }; _speed_debug_log() { :; }
_restore_metadata_plan_prepare() { :; }; _restore_metadata_plan_invalidate() { :; }
_restore_app_progress_output() { :; }; _restore_notify_fixed_progress() { :; }
_local_worker_progress() { printf '%s %s %s\n' "$2" "$3" "$6" >> progress; }
_backup_overlay_event() { printf "$@" >> counts; }; notification_progress() { :; }
_restore_pool_report_count 0; _restore_pool_report_count 0
_restore_complete_app_data() {
    [[ -f joined ]] || exit 1
    printf '%s=%s\n' "$name2" "$_RESTORE_CURRENT_APP_FAILED" >> results
}
if _restore_pool_flush; then exit 1; fi
[[ $(cat results) = $'a.one=0\na.two=1\na.three=1' ]]
[[ $(cat progress) = $'1 a.one done\n2 a.two failed\n3 a.three failed' ]]
[[ $(cut -f2,3 counts) = $'0\t3\n1\t3\n2\t3\n3\t3' ]]
[[ $_RESTORE_OTHER_FAILED = 1 && $_RESTORE_APP_INCOMPLETE_APPS = 2 && $_RESTORE_APP_INCOMPLETE_COUNT = 3 ]]
_restore_pool_flush
[[ $(wc -l < results) -eq 3 ]]
""", encoding="utf-8", newline="\n")
        subprocess.run([BASH, str(script), str(root)], check=True, timeout=20)


def test_parallel_restore_guard_and_worker_failure():
    branch = re.search(r"(?m)^(\s*if ! _restore_app_guard_start; then\n[\s\S]*?^\s*fi$)", extract("Restore"))
    assert branch is not None
    script = r"""
_restore_app_guard_start() { return 1; }
_restore_pool_flush() { return "$drain_rc"; }
_restore_app_payload_failed() { marked=$1; }
_guard_app_release() { released=$1; }
_live_app_resume_paused() { resumed=1; }
_restore_trace_finish() { traced=$1; }
echoRgb() { :; }
run() {
    i=1; en=1; nskg=1; advanced=0
    marked=; released=; resumed=; traced=
    name1=Fixture; name2=com.fixture
    while [[ $i -le 2 ]]; do
        if [[ $i = 2 ]]; then advanced=1; break; fi
""" + branch.group(1) + r"""
        exit 1
    done
    [[ $marked = guard_unsafe && $released = com.fixture && $resumed = 1 && $traced = 125 ]] || exit 2
}
_restore_pool_root=/pool; drain_rc=1; run; [[ $advanced = 0 ]] || exit 3
drain_rc=0; run; [[ $advanced = 1 ]] || exit 4
_restore_pool_root=; drain_rc=1; run; [[ $advanced = 1 ]] || exit 5
"""
    for shell in {BASH, os.environ.get("SB_TEST_MKSH") or shutil.which("mksh")} - {None}:
        subprocess.run([shell, "-s"], input=script.encode("utf-8"), check=True, timeout=8)


def test_parallel_restore_conflict_keys():
    # Android's mksh treats unquoted pipes in shell patterns as alternation.
    # A regression on the first row hangs instead of returning "no conflict".
    shells = [BASH]
    mksh = os.environ.get("SB_TEST_MKSH") or shutil.which("mksh")
    if mksh:
        shells.append(mksh)
    script = extract("_restore_pool_conflicts") + r"""
_restore_pool_row_keys='u123 pcom.test.a d33:456'
_restore_pool_wave_keys=''
if _restore_pool_conflicts; then exit 1; fi
_restore_pool_wave_keys='u1234 pcom.test.ab d33:4567'
if _restore_pool_conflicts; then exit 2; fi
for shared in u123 pcom.test.a d33:456; do
    _restore_pool_wave_keys="u1234 $shared d99:12"
    _restore_pool_conflicts || exit 3
done
"""
    for shell in shells:
        subprocess.run([shell, "-s"], input=script.encode("utf-8"), check=True, timeout=8)


def test_parallel_restore_permissions():
    functions = "\n".join(extract(name) for name in ("_restore_app_permissions", "_run_evidence_dir_set"))
    with tempfile.TemporaryDirectory(prefix="sb-restore-owner-") as temporary:
        script = Path(temporary) / "test.sh"
        script.write_text(functions + r"""
cd "$1" || exit 1
SPEEDBACKUP_RUN_TMPDIR=$PWD; SPEEDBACKUP_RUN_TMPDIR_OWN=1
SPEED_DEBUG_RUN_DIR=$PWD/run_debug
mkdir -p "$SPEED_DEBUG_RUN_DIR"/local-restore-1 local-restore/{1,2}
: > receipts
_root_daemon_call_args_to_file() {
    printf '%s\n' "$1" >> receipts
    printf '10234\n' > "$1"
}
name2=app.one; sdk=34; user=0
for i in 1 2; do
    TMPDIR=$PWD/local-restore/$i; LOCAL_POOL_JOB_DIR=$TMPDIR
    _restore_app_permissions 10234:10234 "/data/user/0/$name2" || exit 2
    [[ $_RESTORE_OWNER_VERIFY_POLICY = android:10234:10234:34 ]] || exit 3
done
[[ $(sort -u receipts | wc -l) -eq 2 ]] || exit 4
[[ -f $PWD/.restore_owner_${$}_1 && -f $PWD/.restore_owner_${$}_2 ]] || exit 5
TMPDIR=$PWD/local-restore/1; i=2
if _restore_app_permissions 10234:10234 /data/user/0/app.one; then exit 6; fi
i=1; LOCAL_POOL_JOB_DIR=$TMPDIR; _restore_pool_evidence=$SPEED_DEBUG_RUN_DIR/local-restore-1
_run_evidence_dir_set
[[ $_RUN_EVIDENCE_DIR = "$_restore_pool_evidence" && $SPEED_DEBUG_RUN_DIR = "$PWD/run_debug" ]]
""", encoding="utf-8", newline="\n")
        for shell in {BASH, os.environ.get("SB_TEST_MKSH") or shutil.which("mksh")} - {None}:
            subprocess.run([shell, script.name, "."], cwd=script.parent, check=True, timeout=8)


if __name__ == "__main__":
    test_backup_maps()
    test_backup_installed_names()
    count = test_maps()
    order_cases = test_restore_preflight_order()
    test_package_lookup_index()
    test_orphan_confirmation()
    test_parallel_restore_receipts()
    test_parallel_restore_guard_and_worker_failure()
    test_parallel_restore_conflict_keys()
    test_parallel_restore_permissions()
    print(f"PASS {count} inventory cases, {order_cases} restore preflight cases, package lookup indexes, orphan confirmation and parallel restore checks")
