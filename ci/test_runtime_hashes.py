"""Regression coverage for the build-time runtime hashes and APK payload."""
import hashlib
import io
import tempfile
import unittest
import zipfile
from pathlib import Path

from runtime_hashes import REQUIRED_TOOLS, parse_manifest, synchronize, verify_apk


class RuntimeHashesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.tools = self.root / "tools"
        self.tools.mkdir()
        self.manifest = self.root / "runtime-sha256.txt"
        rows = []
        for name in sorted(REQUIRED_TOOLS):
            data = name.encode()
            (self.tools / name).write_bytes(data)
            rows.append(f"{name} {hashlib.sha256(data).hexdigest()}\n")
        self.rows = "".join(rows).encode()
        self.manifest.write_bytes(self.rows)
        (self.tools / "tools.sh").write_text("#!/system/bin/sh\n", encoding="ascii")

    def check(self):
        synchronize(self.manifest, self.tools, {}, check=True)

    def test_script_without_hash_table_and_modified_tool(self):
        self.check()
        (self.tools / "busybox").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "busybox: runtime SHA mismatch"):
            self.check()

    def test_exact_inventory(self):
        rows = self.rows.splitlines(keepends=True)
        for invalid in [rows[1:], rows + rows[:1], rows + [rows[0].replace(b"busybox ", b"extra ")]]:
            with self.subTest(rows=len(invalid)), self.assertRaises(ValueError):
                parse_manifest(b"".join(invalid))

    def test_partial_build_only_publishes_its_artifact(self):
        built = self.root / "new.dex"
        built.write_bytes(b"new dex")
        before = parse_manifest(self.rows)
        synchronize(self.manifest, self.tools, {"classes.dex": built}, check=False)
        self.check()
        self.assertEqual((self.tools / "classes.dex").read_bytes(), built.read_bytes())
        after = parse_manifest(self.manifest.read_bytes())
        self.assertEqual([n for n in before if before[n] != after[n]], ["classes.dex"])
        with self.assertRaises(ValueError):
            synchronize(self.manifest, self.tools, {"busybox": built}, check=False)

    def test_packaged_tools_and_build_only_manifest(self):
        entries = parse_manifest(self.rows)
        for tamper, leak in [(False, False), (True, False), (False, True)]:
            with self.subTest(tamper=tamper, leak=leak), zipfile.ZipFile(io.BytesIO(), "w") as apk:
                for name in entries:
                    filename = name + ".payload" if name == "classes.dex" else name
                    data = (self.tools / name).read_bytes()
                    apk.writestr("assets/backend/tools/" + filename, b"changed" if tamper and name == "tar" else data)
                if leak:
                    apk.writestr("assets/runtime-sha256.txt", self.rows)
                if tamper or leak:
                    with self.assertRaises(ValueError):
                        verify_apk(apk, entries)
                else:
                    verify_apk(apk, entries)


if __name__ == "__main__":
    unittest.main()
