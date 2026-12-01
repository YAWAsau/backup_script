"""Safety and retention tests using isolated temporary directories only."""
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

MODULE = Path(__file__).resolve().parents[1] / 'rust/cache.py'
spec = importlib.util.spec_from_file_location('cache', MODULE)
cache = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cache)


class CacheTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='sb-cache-tests-')
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / 'cache'
        self.root.mkdir()

    def entry(self, number, age=0, size=1024):
        p = self.root / f'project-{number:016x}'
        cache.touch(p)
        (p / 'object').write_bytes(b'x' * size)
        (p / cache.MARKER).write_text(json.dumps({'owner': cache.OWNER, 'used': time.time()-age}))
        return p

    def test_expiry_preserves_recent_and_unmarked(self):
        old = self.entry(1, age=8*86400)
        recent = self.entry(2)
        unmarked = self.root / 'project-0000000000000003'
        unmarked.mkdir()
        (unmarked / 'precious').write_text('keep')
        cache.sweep(self.root)
        self.assertFalse(old.exists())
        self.assertTrue(recent.exists())
        self.assertEqual((unmarked / 'precious').read_text(), 'keep')

    def test_total_budget_evicts_oldest(self):
        old = self.entry(1, age=100)
        recent = self.entry(2)
        budget = cache.tree_size(recent) + 1
        result = cache.sweep(self.root, limit=budget)
        self.assertFalse(old.exists())
        self.assertTrue(recent.exists())
        self.assertLessEqual(result['bytes'], budget)

    def test_oversized_single_cache_is_evicted(self):
        huge = self.entry(1)
        cache.sweep(self.root, limit=1)
        self.assertFalse(huge.exists())

    def test_escape_and_root_deletion_refused(self):
        outside = self.base / 'source'
        outside.mkdir()
        for path in (outside, self.root):
            with self.assertRaises(ValueError):
                cache.remove_tree(self.root, path)
        self.assertTrue(outside.exists())

    def test_junction_refused_without_touching_target(self):
        p = self.entry(1)
        outside = self.base / 'private'
        outside.mkdir()
        (outside / 'key').write_text('never delete')
        subprocess.run(['cmd', '/c', 'mklink', '/J', str(p/'redirect'), str(outside)], check=True, capture_output=True)
        with self.assertRaises(ValueError):
            cache.sweep(self.root, limit=1)
        self.assertEqual((outside / 'key').read_text(), 'never delete')

    def test_wrong_owner_is_preserved(self):
        p = self.entry(1, age=9*86400)
        (p/cache.MARKER).write_text(json.dumps({'owner': 'not-ours', 'used': 0}))
        cache.sweep(self.root, limit=1)
        self.assertTrue(p.exists())

    def test_history_retains_three_and_preserves_unmarked(self):
        project = self.base / 'project'
        root = project / 'out-history'
        root.mkdir(parents=True)
        for i in range(5):
            p = root / f'20261126-00000{i}-abcdef12'
            p.mkdir()
            (p / '.managed-history').write_text('speedbackup-history-v1')
        old = root / '20261125-000000-abcdef12'
        old.mkdir()
        (old / 'original-backup').write_text('keep')
        cache.trim_history(project)
        self.assertEqual(len(list(root.iterdir())), 4)
        self.assertTrue(old.exists())
        self.assertFalse((root / '20261126-000000-abcdef12').exists())

    def test_failed_script_keeps_exit_code_and_cleans_stage(self):
        import os
        project = self.base / 'project'
        project.mkdir()
        (project / 'Cargo.toml').write_text('[package]\nname="fixture"\nversion="0.1.0"\n')
        script = project / 'fixture.ps1'
        script.write_text("New-Item -ItemType Directory -Force (Join-Path $env:CARGO_TARGET_DIR 'validated-fixture') | Out-Null\n"
                          "[IO.File]::WriteAllText((Join-Path $PSScriptRoot 'published'), 'keep')\nexit 7\n")
        env = os.environ.copy()
        env['LOCALAPPDATA'] = str(self.base / 'local')
        result = subprocess.run([sys.executable, str(MODULE), '--project', str(project), '--script', str(script),
                                 '--powershell', 'powershell.exe'], env=env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 7, result.stdout + result.stderr)
        managed = self.base / 'local/SpeedBackup/CargoCache'
        self.assertEqual(list(managed.rglob('validated-*')), [])
        self.assertEqual((project / 'published').read_text(), 'keep')

    def test_running_orphan_prevents_cleanup(self):
        child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(30)'])
        try:
            active = self.root / '.active.json'
            active.write_text(json.dumps({'owner': cache.OWNER, 'phase': 'running', 'pid': child.pid}))
            with self.assertRaises(RuntimeError):
                cache.recover_activity(self.root)
            self.assertTrue(active.exists())
        finally:
            child.terminate()
            child.wait()
        cache.recover_activity(self.root)
        self.assertFalse(active.exists())

    def test_killed_manager_leaves_child_protected(self):
        import os
        import signal
        project = self.base / 'orphan-project'
        project.mkdir()
        (project / 'Cargo.toml').write_text('[package]\nname="fixture"\nversion="0.1.0"\n')
        script = project / 'sleep.ps1'
        script.write_text('Start-Sleep -Seconds 30\n')
        env = os.environ.copy()
        env['LOCALAPPDATA'] = str(self.base / 'orphan-local')
        command = [sys.executable, str(MODULE), '--project', str(project)]
        parent = subprocess.Popen(command + ['--script', str(script), '--powershell', 'powershell.exe'],
                                  env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        active = self.base / 'orphan-local/SpeedBackup/CargoCache/.active.json'
        child_pid = None
        try:
            deadline = time.time() + 10
            while time.time() < deadline:
                if active.exists():
                    data = json.loads(active.read_text('utf-8'))
                    if data.get('phase') == 'running':
                        child_pid = data['pid']
                        break
                time.sleep(0.05)
            self.assertIsNotNone(child_pid)
            parent.kill()
            parent.wait()
            result = subprocess.run(command + ['--gc'], env=env, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('still running', result.stderr)
            self.assertTrue(active.exists())
        finally:
            if parent.poll() is None:
                parent.kill()
                parent.wait()
            if child_pid is not None:
                try:
                    os.kill(child_pid, signal.SIGTERM)
                except OSError:
                    pass

    def test_ambiguous_interrupted_launch_fails_closed(self):
        active = self.root / '.active.json'
        active.write_text(json.dumps({'owner': cache.OWNER, 'phase': 'launching'}))
        with self.assertRaises(RuntimeError):
            cache.recover_activity(self.root)
        self.assertTrue(active.exists())

    def test_lease_excludes_second_process(self):
        signal = self.base/'acquired'
        code = ('import sys; from pathlib import Path; sys.path.insert(0,sys.argv[1]); '
                'import cache;\nwith cache.lease(Path(sys.argv[2])): Path(sys.argv[3]).write_text("yes")')
        with cache.lease(self.root):
            p = subprocess.Popen([sys.executable, '-c', code, str(MODULE.parent), str(self.root), str(signal)], stdout=subprocess.DEVNULL)
            try:
                time.sleep(1)
                self.assertIsNone(p.poll())
                self.assertFalse(signal.exists())
            except BaseException:
                p.kill()
                p.wait()
                raise
        self.assertEqual(p.wait(timeout=10), 0)
        self.assertEqual(signal.read_text(), 'yes')


if __name__ == '__main__':
    unittest.main()
