"""Build-time SHA-256 inventory for the Android runtime tools."""
import argparse
import hashlib
import os
import re
import shutil
import tempfile
from contextlib import contextmanager
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "ci/runtime-sha256.txt"
REQUIRED_TOOLS = frozenset(("busybox", "classes.dex", "cmd", "dex_check.sh", "find",
                            "keycheck", "smbclient", "speednative", "tar", "zstd"))
GENERATED_TOOLS = {"classes.dex", "dex_check.sh", "speednative"}


def parse_manifest(data):
    entries = {}
    for line in data.decode("ascii").removesuffix("\n").split("\n"):
        match = re.fullmatch(r"([a-z0-9_.-]+) ([0-9a-f]{64})", line)
        if not match:
            raise ValueError(f"Malformed runtime SHA row: {line!r}")
        name, digest = match.groups()
        if name in entries:
            raise ValueError(f"Duplicate runtime SHA row: {name}")
        entries[name] = digest
    if entries.keys() != REQUIRED_TOOLS:
        raise ValueError(f"Incorrect runtime SHA inventory: {sorted(entries.keys() ^ REQUIRED_TOOLS)}")
    return entries


def file_hash(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Missing regular runtime file: {path}")
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify_files(directory, entries):
    for name, digest in entries.items():
        if file_hash(directory / name) != digest:
            raise ValueError(f"{name}: runtime SHA mismatch")


def verify_apk(archive, entries):
    names = archive.namelist()
    if any(name.rsplit("/", 1)[-1] == MANIFEST.name for name in names):
        raise ValueError("Build-time runtime SHA manifest found in APK")
    for name, digest in entries.items():
        asset = "classes.dex.payload" if name == "classes.dex" else name
        entry = "assets/backend/tools/" + asset
        if names.count(entry) != 1:
            raise ValueError(f"Missing or duplicate APK runtime entry: {entry}")
        with archive.open(entry) as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                raise ValueError(f"Packaged runtime SHA mismatch: {name}")


@contextmanager
def publish_lock(manifest):
    # Dex, Rust and source-version builds can publish different rows concurrently.
    key = hashlib.sha256(os.fsencode(os.path.normcase(str(manifest.resolve())))).hexdigest()
    with (Path(tempfile.gettempdir()) / f"speedbackup-runtime-{key}.lock").open("a+b") as lock:
        if os.name == "nt":
            import msvcrt
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def synchronize(manifest, directory, artifacts, *, check, verify_all=False):
    if not artifacts.keys() <= GENERATED_TOOLS or (not artifacts and not check):
        raise ValueError("Only generated Dex, self-check and Rust artifacts can be synchronized")
    with publish_lock(manifest):
        entries = parse_manifest(manifest.read_bytes())
        selected = entries if verify_all or not artifacts else {n: entries[n] for n in artifacts}
        if check:
            verify_files(directory, selected)
            for name, source in artifacts.items():
                if file_hash(source) != entries[name]:
                    raise ValueError(f"{name}: build output differs from runtime SHA")
            return
        verify_files(directory, {n: h for n, h in selected.items() if n not in artifacts})
        updated = entries.copy()
        with tempfile.TemporaryDirectory(dir=directory) as tmp_dir:
            tmp = Path(tmp_dir)
            replacements = []
            for name, source in artifacts.items():
                destination = directory / name
                digest = updated[name] = file_hash(source)
                if destination.is_symlink():
                    raise ValueError(f"Symlinked runtime destination: {destination}")
                if destination.exists() and file_hash(destination) == digest:
                    continue
                staged = tmp / name
                shutil.copy2(source, staged)
                if file_hash(staged) != digest:
                    raise ValueError(f"Runtime staging checksum mismatch: {name}")
                previous = tmp / (name + ".previous") if destination.exists() else None
                if previous is not None:
                    shutil.copy2(destination, previous)
                replacements.append((staged, destination, previous))
            published = []
            try:
                for staged, destination, previous in replacements:
                    os.replace(staged, destination)
                    published.append((destination, previous))
                if entries != updated:
                    with tempfile.NamedTemporaryFile(dir=manifest.parent, delete=False) as out:
                        staged_manifest = Path(out.name)
                    try:
                        staged_manifest.write_bytes("".join(f"{n} {h}\n" for n, h in updated.items()).encode("ascii"))
                        shutil.copymode(manifest, staged_manifest)
                        os.replace(staged_manifest, manifest)
                    finally:
                        staged_manifest.unlink(missing_ok=True)
            except BaseException:
                for destination, previous in reversed(published):
                    if previous is None:
                        destination.unlink()
                    else:
                        os.replace(previous, destination)
                raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("check", "sync"))
    parser.add_argument("--artifact", action="append", nargs=2, metavar=("NAME", "SOURCE"), default=[])
    parser.add_argument("--all", action="store_true", help="Also verify immutable runtime tools")
    args = parser.parse_args()
    artifacts = {name: Path(path) for name, path in args.artifact}
    if len(artifacts) != len(args.artifact):
        parser.error("Duplicate artifact")
    directory = ROOT / "tools" if (ROOT / "tools/tools.sh").is_file() else ROOT
    synchronize(MANIFEST, directory, artifacts, check=args.mode == "check", verify_all=args.all)
