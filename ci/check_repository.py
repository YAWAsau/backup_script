#!/usr/bin/env python3
"""CI source/runtime integrity and packaging checks; never runs Android tools."""
import argparse
import hashlib
import json
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import tomllib
import zipfile
from pathlib import Path
from check_copy_routes import check as check_copy_routes
from check_dex_apk import verify_dex_signer

ROOT = Path(__file__).resolve().parent.parent
REQUIRED_TOOLS = {
    'busybox', 'classes.dex', 'cmd', 'dex_check.sh', 'find',
    'keycheck', 'smbclient', 'speednative', 'tar', 'zstd',
}
TEXT_SUFFIXES = {'.sh', '.rs', '.java', '.kt', '.kts', '.ps1', '.toml', '.yml', '.yaml'}
# Imported source/test fixtures retain upstream encodings and shell dialects.
UPSTREAM_PREFIXES = ('rust/vendor/', 'tar/upstream/', 'zstd/upstream/', 'smb/baseline-overlay/')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def git(*args):
    return subprocess.check_output(['git', *args], cwd=ROOT)


def runtime_table(script):
    blocks = list(re.finditer(r"(?m)^\s*done <<'SB_TOOL_SHA_TABLE'\n(.*?)^SB_TOOL_SHA_TABLE$", script, re.S))
    require(len(blocks) == 1, 'Expected exactly one runtime SHA table')
    entries = {}
    for line in blocks[0].group(1).splitlines():
        match = re.fullmatch(r'([A-Za-z0-9_.-]+) ([0-9a-f]{64})', line)
        require(match is not None, f'Malformed runtime SHA row: {line!r}')
        name, digest = match.groups()
        require(name not in entries, f'Duplicate runtime SHA row: {name}')
        entries[name] = digest
    require(REQUIRED_TOOLS <= entries.keys(), 'Missing required runtime SHA rows')
    return entries


def verify_runtime(directory):
    require(not (directory / 'jq').exists(), 'Retired runtime tool must be removed: tools/jq')
    script = (directory / 'tools.sh').read_bytes().decode('utf-8')
    require('\r' not in script, 'tools.sh must use LF')
    entries = runtime_table(script)
    for name, expected in entries.items():
        path = directory / name
        require(path.is_file() and not path.is_symlink(), f'Missing regular runtime file: {name}')
        actual = sha256(path.read_bytes())
        require(actual == expected, f'{name}: runtime SHA mismatch; expected {expected}, got {actual}')
    host = json.loads((ROOT / 'webview/embedded/metadata.json').read_text(encoding='utf-8'))
    verify_dex_signer(directory / 'classes.dex', host['certificate_sha256'])
    import runpy
    guard = runpy.run_path(str(ROOT / 'ci/verify_smb_rng.py'))
    guard['verify'](directory / 'smbclient')
    print(f'Runtime SHA: {len(entries)} files match')


def check_diagnostic_capabilities():
    """Reject stale startup gates before they can ship and block first launch."""
    subprocess.run([sys.executable, str(ROOT / 'ci/generate_capabilities.py'), '--check'], check=True)
    rust = (ROOT / 'rust/src/json_caps.rs').read_text(encoding='utf-8')
    contract = re.search(r'const CAPS_DIAGNOSTIC:.*?=\s*&\[(.*?)\];', rust, re.S)
    require(contract is not None, 'Missing Rust diagnostic capability contract')
    declared = re.findall(r'"([^"]+)"', contract.group(1))
    required = set(declared)
    require(len(declared) == len(required), 'Duplicate diagnostic capability')
    require(bool(required), 'Empty diagnostic capability contract')
    java = (ROOT / 'dex/app/src/main/java/com/xayah/dex/AppStateEngine.java').read_text(encoding='utf-8')
    enabled = set(re.findall(r'addCapability\(capabilities,\s*"([^"]+)",\s*true\s*,', java))
    missing = sorted(required - enabled)
    require(not missing, f'Diagnostic capabilities missing from Dex declarations: {missing}')
    print(f'Diagnostic capability declarations: {len(required)} match')


def check_device_keys():
    source = (ROOT / 'dex/app/src/main/java/com/xayah/dex/DeviceModelDb.java').read_text(encoding='utf-8')
    keys = re.findall(r'put\(m,\s*"([^"]+)"', source)
    normalized = [re.sub(r'[^A-Z0-9]', '', key.strip().upper()) for key in keys]
    require(bool(keys) and all(normalized), 'Empty device model keys')
    require(len(normalized) == len(set(normalized)), 'Duplicate normalized device model key')
    print(f'Device model keys: {len(keys)} unique normalized keys')


def check_freezer_capabilities():
    native = (ROOT / 'rust/src/bin/cgfreezer.rs').read_text(encoding='utf-8')
    declared = set(re.search(r'const CAPS: &str = "([^"]+)"', native).group(1).split(','))
    shell = (ROOT / 'tools/tools.sh').read_text(encoding='utf-8')
    required = set(re.search(r'^SPEEDBACKUP_CGROUP_FREEZER_REQUIRED_CAPS="([^"]+)"', shell, re.M).group(1).split())
    # Every added native token must be consciously classified as a startup
    # requirement or as an optional diagnostic/legacy interface.
    optional = set('backend-probe binder-freeze binder-info cgroup-v1-freezer cgroup-v2-events check-root '
                   'daemon-control-plain-lines-v2 daemon-single-owner-v1 daemon-stats-detail-v1 freeze '
                   'freeze-peer-cancel-v1 kill-report-v2 last-error-v1 pid-cache pidfd-kill-v1 proc-snapshot-v1 '
                   'proc-wchan-v1 rust-convergence-source-v1 scan subscribe-logd thaw thaw-package-isolated-v1 '
                   'uid-cache uid-wchan-v1'.split())
    require(required <= declared, f'Freezer startup requirements not declared: {sorted(required-declared)}')
    require(declared == required | optional, f'Unclassified or stale freezer capabilities: {sorted(declared ^ (required | optional))}')
    diagnostic = (ROOT / 'tools/dex_check.sh').read_text(encoding='utf-8')
    checked = set(re.search(r'for _cg_need in ([^;]+); do', diagnostic).group(1).split())
    require(required <= checked, f'Freezer requirements absent from dex_check: {sorted(required-checked)}')
    print(f'Freezer capability contract: {len(required)} gated, {len(optional)} optional')


def check_soc_data():
    def unique_pairs(pairs):
        out = {}
        for key, value in pairs:
            require(key not in out, f'Duplicate SoC JSON key: {key}')
            out[key] = value
        return out
    data = json.loads((ROOT / 'tools/soc.json').read_text(encoding='utf-8'), object_pairs_hook=unique_pairs)
    for key, row in data.items():
        require(key == key.strip() and key, f'Untrimmed SoC key: {key!r}')
        require(not re.search(r'X{4,}|Y{4,}', key), f'Unverified placeholder SoC key: {key}')
        require(isinstance(row, dict), f'Invalid SoC row: {key}')
        for field in ('VENDOR', 'NAME', 'MEMORY', 'CHANNELS'):
            value = row.get(field)
            require(isinstance(value, str) and value == value.strip(), f'Invalid SoC {field}: {key}')
    print(f'SoC table: {len(data)} unique trimmed rows; no placeholder keys')


def check_owned_source_inventory():
    listed = set(json.loads((ROOT / 'source-package.json').read_text(encoding='utf-8'))['files'])
    owned = set()
    for folder in ('dex/app/src/main/java', 'rust/src', 'webview/app/src/main/java'):
        owned.update(p.relative_to(ROOT).as_posix() for p in (ROOT / folder).rglob('*')
                     if p.is_file() and p.suffix in {'.java', '.kt', '.rs'})
    require(not owned - listed, f'Runtime sources missing from release inventory: {sorted(owned - listed)}')
    with tempfile.TemporaryDirectory(prefix='sb-verification-policy-') as work:
        subprocess.run(['javac', '-encoding', 'UTF-8', '-d', work,
                        str(ROOT / 'dex/app/src/main/java/com/xayah/dex/InstallVerificationPolicy.java'),
                        str(ROOT / 'ci/tests/InstallVerificationPolicyTest.java')], check=True)
        subprocess.run(['java', '-cp', work, 'com.xayah.dex.InstallVerificationPolicyTest'], check=True)
    print(f'Owned runtime source inventory: {len(owned)} files covered')


def check_versions():
    check_owned_source_inventory()
    subprocess.run([sys.executable, str(ROOT / 'ci/check_selftest.py')], check=True)
    check_diagnostic_capabilities()
    check_freezer_capabilities()
    check_device_keys()
    config = ROOT / 'versions.properties'
    if not config.exists():
        print('Versions: existing legacy scheme (no versions.properties)')
        return
    values = {}
    for line in config.read_text(encoding='utf-8').splitlines():
        line = line.strip()
        if not line or line.startswith('#'):
            continue
        key, value = line.split('=', 1)
        require(key not in values, f'Duplicate version key: {key}')
        require(re.fullmatch(r'v[1-9][0-9]{2,3}', value), f'Invalid version: {key}={value}')
        values[key] = value
    required = {'build', 'script', 'dex', 'cgfreezer', 'eventwait', 'filewatch',
                'netwatch', 'procwait', 'speedscan', 'uidexec', 'unixsock'}
    require(required == values.keys(), 'Missing or unknown component version keys')
    require((ROOT / 'VERSION').read_text().strip() == values['build'], 'VERSION differs from build')
    script = (ROOT / 'tools/tools.sh').read_text(encoding='utf-8')
    require(f'speedbackup_script_version="{values["script"]}"' in script, 'Script function version differs')
    if re.search(r'(?m)^speedbackup_patch_build=', script):
        require(f'speedbackup_patch_build="{values["build"]}"' in script, 'Script build version differs')
    for name in ('rust/build.rs', 'read_versions.ps1', 'sync_version.ps1', 'sync_artifacts.ps1', 'dex/release-version.properties'):
        require((ROOT / name).is_file(), f'Missing version build input: {name}')
    dex_versions = dict(line.split('=', 1) for line in
                        (ROOT / 'dex/release-version.properties').read_text(encoding='utf-8').splitlines()
                        if line.strip() and not line.lstrip().startswith('#'))
    require(dex_versions.get('version') == values['dex'] and
            dex_versions.get('build') == values['build'], 'Dex component/build version differs')
    self_check = (ROOT / 'tools/dex_check.sh').read_text(encoding='utf-8')
    require(f'DEX_CHECK_VERSION="{values["script"]}"' in self_check and
            f'DEX_CHECK_BUILD="{values["build"]}"' in self_check, 'Self-check component/build version differs')
    cargo = tomllib.loads((ROOT / 'rust/Cargo.toml').read_text(encoding='utf-8'))
    require(cargo['package']['version'] == f'{int(values["build"][1:])}.0.0', 'Cargo build version differs')
    host = json.loads((ROOT / 'webview/embedded/metadata.json').read_text(encoding='utf-8'))
    checker = (ROOT / 'dex/app/src/main/java/com/xayah/dex/AppListReturn.java').read_text(encoding='utf-8')
    require(host['version'] == int(dex_versions['versionCode']), 'APK version differs from release metadata')
    require('DexBuildInfo.PATCH_BUILD.equals(info.versionName)' in checker, 'DEX must verify the installed release')
    for name, digest in host['sources'].items():
        require(hashlib.sha256((ROOT / 'webview' / name).read_bytes()).hexdigest() == digest,
                f'Embedded APK source is stale: {name}')
    require(hashlib.sha256((ROOT / 'webview/embedded/speedbackup-webview.apk').read_bytes()).hexdigest() == host['apk_sha256'],
            'Embedded APK APK hash differs')
    verify_dex_signer(ROOT / 'tools/classes.dex', host['certificate_sha256'])
    built_dex = ROOT / 'dex/classes.dex'
    if built_dex.exists():
        require(built_dex.is_file() and
                built_dex.read_bytes() == (ROOT / 'tools/classes.dex').read_bytes(),
                'tools/classes.dex differs from dex/classes.dex')
    apk_bytes = (ROOT / 'webview/embedded/speedbackup-webview.apk').read_bytes()
    require((ROOT / 'tools/speednative').is_file(), 'Missing speednative executable')
    require(apk_bytes not in (ROOT / 'tools/speednative').read_bytes(), 'Rust still embeds the UI APK')
    print('APK source, package version and DEX signer pin checked')
    print('Versions: centralized component metadata checked')


def check(shells=False):
    subprocess.run([sys.executable, str(ROOT / 'ci/generate_opencc_phrases.py'), '--check'], check=True)
    subprocess.run([sys.executable, str(ROOT / 'ci/generate_script_roundtrip.py'), '--check'], check=True)
    subprocess.run([sys.executable, str(ROOT / "ci/check_whitespace.py"), "--repository"], check=True)
    names = git('ls-files', '-z').decode('utf-8').rstrip('\0').split('\0')
    deleted = set(git('ls-files', '--deleted', '-z').decode('utf-8').rstrip('\0').split('\0'))
    names = [name for name in names if name not in deleted]
    for name in ['start.sh', 'tools/tools.sh', 'tools/dex_check.sh', 'tools/soc.json',
                 'rust/Cargo.toml', 'rust/Cargo.lock', 'rust/src/main.rs', 'rust/build.ps1',
                 'dex/build_dex.ps1', 'dex/gradlew', 'dex/gradlew.bat',
                 'dex/gradle/wrapper/gradle-wrapper.jar', 'dex/gradle/wrapper/gradle-wrapper.properties']:
        require((ROOT / name).is_file(), f'Missing required file: {name}')
    for name in names:
        if name.startswith(UPSTREAM_PREFIXES):
            continue
        path = ROOT / name
        if path.suffix not in TEXT_SUFFIXES and name != 'dex/gradlew':
            continue
        data = path.read_bytes()
        require(not data.startswith(b'\xef\xbb\xbf'), f'Unexpected UTF-8 BOM: {name}')
        require(b'\r' not in data, f'Expected LF line endings: {name}')
        data.decode('utf-8')
    check_soc_data()
    check_copy_routes(ROOT)
    cargo = tomllib.loads((ROOT / 'rust/Cargo.toml').read_text(encoding='utf-8'))
    lock = tomllib.loads((ROOT / 'rust/Cargo.lock').read_text(encoding='utf-8'))
    packages = lock['package']
    own = [p for p in packages if p['name'] == cargo['package']['name']]
    require(len(own) == 1 and own[0]['version'] == cargo['package']['version'], 'Cargo.lock package version differs')
    for package in packages:
        if package.get('source', '').startswith(('registry+', 'git+')):
            vendor = ROOT / 'rust/vendor' / package['name']
            require((vendor / '.cargo-checksum.json').is_file(), f"Missing vendored crate: {package['name']}")
            meta = tomllib.loads((vendor / 'Cargo.toml').read_text(encoding='utf-8'))
            require(meta['package']['version'] == package['version'], f"Vendored crate version differs: {package['name']}")
    with zipfile.ZipFile(ROOT / 'dex/gradle/wrapper/gradle-wrapper.jar') as wrapper:
        require(wrapper.testzip() is None, 'Corrupt Gradle wrapper JAR')
        require('org/gradle/wrapper/GradleWrapperMain.class' in wrapper.namelist(), 'Missing wrapper entry point')
    wrapper_props = (ROOT / 'dex/gradle/wrapper/gradle-wrapper.properties').read_text(encoding='utf-8')
    require(re.search(r'(?m)^distributionSha256Sum=[0-9a-f]{64}$', wrapper_props),
            'Gradle distribution SHA256 must be pinned')
    verify_runtime(ROOT / 'tools')
    check_versions()
    if shells:
        for shell in ('bash', 'mksh'):
            require(shutil.which(shell), f'{shell} is not installed')
            for name in names:
                if not name.startswith(UPSTREAM_PREFIXES) and (name.endswith('.sh') or name == 'dex/gradlew'):
                    subprocess.run([shell, '-n', str(ROOT / name)], cwd=ROOT, check=True)
        print('Shell syntax: Bash and mksh passed (scripts not executed)')
    subprocess.run([sys.executable, str(ROOT / 'ci/generate_licenses.py'), '--check'], check=True)
    print('Repository checks passed')


def package():
    dex = ROOT / 'dex/classes.dex'
    native = ROOT / 'rust/out/speednative'
    require(dex.is_file() and native.is_file(), 'Missing fresh build outputs')
    require(dex.read_bytes()[:4] == b'dex\n', 'Invalid Dex magic')
    elf = native.read_bytes()
    require(elf[:6] == b'\x7fELF\x02\x01' and struct.unpack_from('<H', elf, 18)[0] == 183,
            'Expected Android arm64 ELF64')
    # The Rust builder additionally checks PIE, 16 KiB segments and API28/r30 notes.
    native_info = json.loads((ROOT / 'rust/out/BUILD_INFO.json').read_text(encoding='utf-8-sig'))
    versions = dict(line.split('=', 1) for line in (ROOT / 'versions.properties').read_text().splitlines()
                    if line.strip() and not line.startswith('#'))
    require(native_info.get('buildVersion') == versions['build'], 'Stale native build version')
    require(native_info.get('appletVersions') == {k: v for k, v in versions.items() if k not in ('build', 'script', 'dex')},
            'Stale native component versions')
    require(f'{sha256(elf)}  speednative' in native_info.get('sha256', []), 'Native build metadata hash differs')
    dex_info = json.loads((ROOT / 'dex/BUILD_INFO.json').read_text(encoding='utf-8'))
    require(dex_info.get('buildVersion') == versions['build'] and dex_info.get('componentVersion') == versions['dex']
            and dex_info.get('sha256') == sha256(dex.read_bytes()), 'Stale Dex build output')
    config = json.loads((ROOT / 'ci/toolchain.json').read_text(encoding='utf-8'))
    require(native_info['ndk'] == config['ndk'] and native_info['api'] == config['android_api'], 'Unexpected NDK/API build metadata')
    check_versions()
    apk = ROOT / 'webview/embedded/speedbackup-webview.apk'
    expected = {'tools/' + n for n in REQUIRED_TOOLS | {'tools.sh', 'soc.json'}}
    expected.update({'start.sh', 'backup_settings.json'})
    with zipfile.ZipFile(apk) as archive:
        require(archive.testzip() is None, 'APK CRC failure')
        native_entries = [n for n in archive.namelist() if n.startswith('lib/') and not n.endswith('/')]
        require({n.split('/')[1] for n in native_entries} == {'arm64-v8a'},
                'APK native libraries must target arm64-v8a exclusively')
        names = [n.removeprefix('assets/backend/') for n in archive.namelist()
                 if n.startswith('assets/backend/') and not n.endswith('/')]
        packed = {name: name for name in expected}
        packed['tools/classes.dex'] = 'tools/classes.dex.payload'
        require(sorted(names) == sorted(packed.values()), 'Unexpected APK payload inventory')
        dex_entry = archive.getinfo('assets/backend/' + packed['tools/classes.dex'])
        require(dex_entry.compress_type == zipfile.ZIP_DEFLATED, 'Backend Dex must be compressed')
        for name, asset in packed.items():
            require(archive.read('assets/backend/' + asset) == (ROOT / name).read_bytes(),
                    f'Stale APK component: {name}')
    output = ROOT / 'ci-output'
    output.mkdir(exist_ok=True)
    target = output / f"SpeedBackup-{versions['build']}.apk"
    shutil.copyfile(apk, target)
    print(f'Packaged {target.name} SHA256 {sha256(target.read_bytes())}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['check', 'package'])
    parser.add_argument('--shells', action='store_true')
    args = parser.parse_args()
    try:
        check(args.shells) if args.command == 'check' else package()
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError, zipfile.BadZipFile) as exc:
        print(f'CI ERROR: {exc}', file=sys.stderr)
        sys.exit(1)
