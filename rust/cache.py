"""Bounded Windows Cargo caches. Only marked caches under our root are removable."""
from __future__ import annotations
import argparse
import contextlib
import csv
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import time

OWNER = 'speedbackup-cargo-cache-v1'
MARKER = '.speedbackup-cache.json'
LIMIT = 20 * 1024**3
AGE = 7 * 86400


def plain(path: Path) -> None:
    """Reject every reparse point, including junctions and ancestor redirects."""
    for p in (path, *path.parents):
        try:
            attributes = p.lstat().st_file_attributes
        except FileNotFoundError:
            continue
        if attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
            raise ValueError(f'Reparse point refused: {p}')


def tree_size(path: Path) -> int:
    plain(path)
    size = 0
    for base, dirs, files in os.walk(path, followlinks=False, onerror=lambda e: (_ for _ in ()).throw(e)):
        for name in dirs + files:
            p = Path(base) / name
            plain(p)
            if p.is_file():
                size += p.stat().st_size
    return size


def remove_tree(root: Path, path: Path) -> None:
    root = root.absolute()
    path = path.absolute()
    plain(root)
    if path == root or not path.resolve().is_relative_to(root.resolve()):
        raise ValueError(f'Deletion escapes cache root: {path}')
    tree_size(path)  # Validate the complete tree before recursive removal.
    shutil.rmtree(path)


@contextlib.contextmanager
def lease(root: Path):
    import msvcrt
    plain(root)
    root.mkdir(parents=True, exist_ok=True)
    lock = root / '.lease'
    plain(lock)
    with lock.open('a+b') as f:
        if f.tell() == 0:
            f.write(b'0')
            f.flush()
        waiting = False
        while True:
            try:
                f.seek(0)
                msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
                break
            except OSError:
                if not waiting:
                    print('[CACHE] Waiting for another managed build/cleanup.', flush=True)
                    waiting = True
                time.sleep(0.5)
        try:
            yield
        finally:
            f.seek(0)
            msvcrt.locking(f.fileno(), msvcrt.LK_UNLCK, 1)


def touch(path: Path) -> None:
    plain(path)
    path.mkdir(parents=True, exist_ok=True)
    plain(path / MARKER)
    temporary = path / (MARKER + '.tmp')
    plain(temporary)
    temporary.write_text(json.dumps({'owner': OWNER, 'used': time.time()}), encoding='utf-8')
    os.replace(temporary, path / MARKER)


def sweep(root: Path, limit: int = LIMIT, age: float = AGE) -> dict:
    plain(root)
    entries = []
    for p in root.iterdir():
        if not re.fullmatch(r'project-[0-9a-f]{16}', p.name):
            continue
        plain(p)
        marker = p / MARKER
        if not marker.is_file():
            continue  # Never adopt an unmarked directory.
        plain(marker)
        meta = json.loads(marker.read_text('utf-8'))
        if meta.get('owner') != OWNER:
            continue
        entries.append((float(meta['used']), p, tree_size(p)))
    total = sum(x[2] for x in entries)
    deleted = []
    for used, p, size in sorted(entries):
        if time.time() - used > age or total > limit:
            remove_tree(root, p)
            total -= size
            deleted.append(p.name)
    return {'bytes': total, 'limitBytes': limit, 'removed': deleted}


def trim_history(project: Path) -> None:
    root = project / 'out-history'
    if not root.exists():
        return
    plain(root)
    histories = []
    for p in root.iterdir():
        if not re.fullmatch(r'[0-9]{8}-[0-9]{6}-[0-9a-f]{8}', p.name):
            continue
        plain(p)
        marker = p / '.managed-history'
        plain(marker)
        if marker.is_file() and marker.read_text('utf-8') == 'speedbackup-history-v1':
            histories.append(p)
    for p in sorted(histories, key=lambda p: p.name, reverse=True)[3:]:
        remove_tree(root, p)


def cargo_running() -> bool:
    # Be conservative about builds started outside this wrapper or orphaned by interruption.
    result = subprocess.run(['tasklist', '/FO', 'CSV', '/NH'], capture_output=True, text=True, check=True)
    names = {'cargo.exe', 'rustc.exe', 'rustdoc.exe', 'clippy-driver.exe'}
    return any(row and row[0].lower() in names for row in csv.reader(result.stdout.splitlines()))


def safe_sweep(root: Path) -> None:
    if cargo_running():
        print('[CACHE] Cleanup deferred: another Rust process is active.', flush=True)
        return
    print('[CACHE] ' + json.dumps(sweep(root)), flush=True)


def recover_activity(root: Path) -> None:
    active = root / '.active.json'
    plain(active)
    if not active.exists():
        return
    data = json.loads(active.read_text('utf-8'))
    if data.get('owner') != OWNER or data.get('phase') != 'running':
        raise RuntimeError('Interrupted launch or unknown activity marker; inspect the prior build before removing .active.json.')
    pid = int(data['pid'])
    result = subprocess.run(['tasklist', '/FI', f'PID eq {pid}', '/FO', 'CSV', '/NH'],
                            capture_output=True, text=True, check=True)
    if any(len(row) > 1 and row[1].isdigit() and int(row[1]) == pid
           for row in csv.reader(result.stdout.splitlines())):
        raise RuntimeError(f'Prior build process {pid} is still running; retry after it exits.')
    active.unlink()


def run_child(root: Path, command: list[str], project: Path, env: dict) -> int:
    active = root / '.active.json'
    temporary = root / '.active.tmp'
    plain(active)
    plain(temporary)

    def record(data):
        temporary.write_text(json.dumps(dict(owner=OWNER, **data)), encoding='utf-8')
        os.replace(temporary, active)

    record({'phase': 'launching'})
    try:
        child = subprocess.Popen(command, cwd=project, env=env)
    except BaseException:
        active.unlink()
        raise
    try:
        record({'phase': 'running', 'pid': child.pid})
        try:
            return child.wait()
        except KeyboardInterrupt:
            print('[CACHE] Interrupted; retaining lease until the child exits.', flush=True)
            while child.poll() is None:
                try:
                    child.wait()
                except KeyboardInterrupt:
                    pass
            raise
    finally:
        if child.poll() is not None:
            active.unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', type=Path, default=Path(__file__).resolve().parent)
    parser.add_argument('--build', action='store_true')
    parser.add_argument('--script', type=Path)
    parser.add_argument('--powershell')
    parser.add_argument('--clean', action='store_true')
    parser.add_argument('--gc', action='store_true')
    parser.add_argument('args', nargs=argparse.REMAINDER)
    args = parser.parse_args()
    root = Path(os.environ['LOCALAPPDATA']) / 'SpeedBackup' / 'CargoCache'
    project = args.project.resolve(strict=True)
    cargo_args = args.args[1:] if args.args[:1] == ['--'] else args.args
    if any(x == '--target-dir' or x.startswith('--target-dir=') or x == '--config' or x.startswith('--config=') for x in cargo_args):
        raise ValueError('Managed builds do not accept target-dir or config overrides; use project .cargo/config.toml.')
    if not args.gc and not (project / 'Cargo.toml').is_file():
        raise ValueError('Run from a Cargo.toml directory, or pass --project.')
    with lease(root):
        recover_activity(root)
        safe_sweep(root)
        if args.gc:
            return 0
        key = hashlib.sha256(str(project).casefold().encode()).hexdigest()[:16]
        target = root / ('project-' + key)
        if target.exists():
            plain(target / MARKER)
            if not (target / MARKER).is_file() or json.loads((target / MARKER).read_text('utf-8')).get('owner') != OWNER:
                raise ValueError(f'Unowned cache collision: {target}')
        if args.clean and target.exists():
            if cargo_running():
                raise RuntimeError('Cannot clean while another Rust process is active.')
            remove_tree(root, target)
        touch(target)
        official = subprocess.check_output(['rustup', 'which', 'cargo'], cwd=project, text=True).strip()
        env = os.environ.copy()
        # Direct cargo bypasses rustup's proxy setup. Pin its companion tools too,
        # or dependency directories with rust-toolchain files can switch rustc.
        toolbin = Path(official).parent
        env.update(CARGO_TARGET_DIR=str(target), CARGO_INCREMENTAL='0',
                   RUSTC=str(toolbin / 'rustc.exe'), RUSTDOC=str(toolbin / 'rustdoc.exe'),
                   RUSTUP_TOOLCHAIN=toolbin.parent.name,
                   PATH=str(toolbin) + os.pathsep + env.get('PATH', ''),
                   SPEEDBACKUP_MANAGED_CACHE=str(target), SPEEDBACKUP_OFFICIAL_CARGO=official)
        if args.build or args.script:
            if not args.powershell:
                raise ValueError('--powershell is required for script builds')
            script = args.script or Path(__file__).with_name('build_native.ps1')
            command = [args.powershell, '-NoProfile', '-File', str(script.resolve()), *cargo_args]
        else:
            command = [official, *(cargo_args or ['--version'])]
        print(f'[CACHE] Official Cargo: {official}\n[CACHE] Target: {target}', flush=True)
        # If interrupted, do not clean. A later invocation also checks orphan Rust processes.
        result = run_child(root, command, project, env)
        if target.exists():
            touch(target)
            for stage in target.glob('validated-*'):
                if stage.is_dir():
                    remove_tree(target, stage)
        if args.build:
            trim_history(project)
        safe_sweep(root)
        return result


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.SubprocessError, RuntimeError) as error:
        print(f'[CACHE ERROR] {error}', file=sys.stderr)
        sys.exit(1)
