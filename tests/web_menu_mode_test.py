"""Check shell menu modes before a controller or UI session is created."""
import os
import re
import shutil
import subprocess
import unittest
from pathlib import Path


class WebMenuModeTest(unittest.TestCase):
    def test_only_supported_modes_reach_menu_setup(self):
        script = Path(__file__).resolve().parents[1] / "tools" / "tools.sh"
        source = script.read_text(encoding="utf-8")
        selection = re.search(r"^_speedbackup_web_select\(\) \{\n.*?^\}$", source, re.M | re.S)
        self.assertIsNotNone(selection)
        fixture = r"""
_speedbackup_run_tmp_path() { echo "setup $mode" >&2; return 1; }
for mode in 0 1 page local-sets multi input confirm update unknown; do
    _SPEEDBACKUP_WEB_CHOICE=stale
    _speedbackup_web_select Title Choice Back "$mode"
    [[ $? = 65 && -z $_SPEEDBACKUP_WEB_CHOICE ]] || exit 1
done
"""
        bash = os.environ.get("SB_TEST_BASH") or shutil.which("bash") or str(
            Path(os.environ.get("ProgramFiles", "")) / "Git/bin/bash.exe"
        )
        result = subprocess.run([bash, "--noprofile", "--norc"], input=(selection[0] + "\n" + fixture).encode("utf-8"),
                                capture_output=True, timeout=10)
        stderr = result.stderr.decode("utf-8")
        self.assertEqual(result.returncode, 0, stderr)
        self.assertEqual(stderr.splitlines(), [
            "setup 0", "setup 1", "setup page", "setup local-sets",
            "setup multi", "setup input", "setup confirm",
        ])


if __name__ == "__main__":
    unittest.main()
