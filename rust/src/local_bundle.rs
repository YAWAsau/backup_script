//! Prepare replacement metadata indexes in the transaction's private directory.
//! The bundled GNU tar understands the original formats, including long names.
//! All member reads go to stdout. No archive path is extracted onto storage.
use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File};
use std::io::{self, Read, Seek, Write};
use std::path::Path;
use std::process::{Command, Stdio};

const INDEX_LIMIT: u64 = 32 << 20;
const TAR_LIMIT: u64 = 512 << 20;
type Selected = BTreeMap<String, String>;

fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn bounded_copy(input: impl Read, mut output: impl Write, limit: u64) -> io::Result<()> {
    if io::copy(&mut input.take(limit + 1), &mut output)? > limit {
        return Err(invalid("metadata index exceeds limit"));
    }
    Ok(())
}

fn small_file(path: &Path) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    bounded_copy(File::open(path)?, &mut bytes, INDEX_LIMIT)?;
    Ok(bytes)
}

fn utf8(bytes: &[u8]) -> io::Result<&str> {
    std::str::from_utf8(bytes).map_err(|_| invalid("invalid UTF-8 metadata index"))
}

fn component(s: &str) -> bool {
    !s.is_empty()
        && !matches!(s, "." | "..")
        && !s.contains(['/', '\\'])
        && !s.chars().any(char::is_control)
}

fn selected_rows(bytes: &[u8]) -> io::Result<Selected> {
    let mut rows = Selected::new();
    for row in utf8(bytes)?.lines() {
        let (name, pkg) = row
            .split_once('\t')
            .ok_or_else(|| invalid("missing selected package"))?;
        if !component(name) || !component(pkg) || rows.insert(name.into(), pkg.into()).is_some() {
            return Err(invalid("invalid or duplicate selected package"));
        }
    }
    if rows.is_empty() {
        return Err(invalid("no selection"));
    }
    Ok(rows)
}

fn filter_manifest(bytes: &[u8], selected: &Selected) -> io::Result<(Vec<u8>, BTreeSet<String>)> {
    let mut kept = Vec::new();
    let mut removed = BTreeSet::new();
    for line in utf8(bytes)?.split_inclusive('\n') {
        let mut fields = line.trim_end_matches(['\r', '\n']).split('\t');
        let name = fields.next().unwrap_or_default();
        if let Some(pkg) = selected.get(name) {
            if fields.next() != Some(pkg.as_str()) || !removed.insert(name.to_owned()) {
                return Err(invalid("selected package differs from metadata manifest"));
            }
        } else {
            kept.extend_from_slice(line.as_bytes());
        }
    }
    Ok((kept, removed))
}

fn checked(cmd: &mut Command) -> io::Result<()> {
    if cmd.status()?.success() {
        Ok(())
    } else {
        Err(invalid("metadata archive utility failed"))
    }
}

fn capture(cmd: &mut Command, dst: impl Write, limit: u64) -> io::Result<()> {
    let mut child = cmd.stdout(Stdio::piped()).spawn()?;
    let result = bounded_copy(child.stdout.take().unwrap(), dst, limit);
    if result.is_err() {
        let _ = child.kill();
    }
    let status = child.wait()?;
    result?;
    if status.success() {
        Ok(())
    } else {
        Err(invalid("unreadable metadata archive"))
    }
}

fn tar(bin: &Path) -> Command {
    let mut command = Command::new(bin);
    command.env_remove("TAR_OPTIONS").env("LC_ALL", "C");
    command
}

// GNU tar escapes arbitrary filename bytes in the C locale. Decode its listing
// before comparing whole names, and feed exact originals back via a NUL list.
fn member_name(line: &[u8]) -> io::Result<String> {
    let mut bytes = Vec::new();
    let mut chars = line.iter().copied();
    while let Some(ch) = chars.next() {
        if ch != b'\\' {
            bytes.push(ch);
            continue;
        }
        match chars.next() {
            Some(first @ b'0'..=b'3') => {
                let mut value = first - b'0';
                for _ in 0..2 {
                    let digit = chars
                        .next()
                        .filter(|c| matches!(c, b'0'..=b'7'))
                        .ok_or_else(|| invalid("invalid tar listing escape"))?;
                    value = value * 8 + (digit - b'0');
                }
                bytes.push(value);
            }
            _ => {
                return Err(invalid(
                    "unsupported control or backslash in archive member",
                ))
            }
        }
    }
    let name = utf8(&bytes)?;
    let plain = name
        .strip_prefix("./")
        .unwrap_or(name)
        .trim_end_matches('/');
    if name != "./" && (plain.is_empty() || !plain.split('/').all(component)) {
        return Err(invalid("unsafe metadata archive member"));
    }
    Ok(name.into())
}

fn members(bin: &Path, archive: &Path) -> io::Result<BTreeMap<String, String>> {
    let mut raw = Vec::new();
    capture(
        tar(bin)
            .args(["--list", "--absolute-names", "--quoting-style=escape", "-f"])
            .arg(archive),
        &mut raw,
        INDEX_LIMIT,
    )?;
    let mut entries = BTreeMap::new();
    for line in raw.split(|b| *b == b'\n').filter(|line| !line.is_empty()) {
        let name = member_name(line)?;
        let key = name.strip_prefix("./").unwrap_or(&name).to_owned();
        if entries.insert(key, name).is_some() {
            return Err(invalid("duplicate metadata archive member"));
        }
    }
    Ok(entries)
}

fn rewrite_tar(bin: &Path, work: &Path, archive: &Path, selected: &Selected) -> io::Result<bool> {
    let mut entries = members(bin, archive)?;
    let manifest = entries
        .remove("manifest.tsv")
        .ok_or_else(|| invalid("bundle missing manifest.tsv"))?;
    let mut bytes = Vec::new();
    capture(
        tar(bin)
            .args(["-xOf"])
            .arg(archive)
            .args(["--no-recursion", "--no-wildcards", "--"])
            .arg(&manifest),
        &mut bytes,
        INDEX_LIMIT,
    )?;
    let (kept, removed) = filter_manifest(&bytes, selected)?;
    let mut names = vec![manifest.clone()];
    for name in selected.keys() {
        let dir = format!("{name}/");
        let json = format!("{dir}app_details.json");
        match (entries.remove(&json), removed.contains(name)) {
            (Some(actual), true) => names.push(actual),
            (None, false) => continue,
            _ => return Err(invalid("manifest and selected bundle member disagree")),
        }
        // Directory selectors must never expand to unrelated siblings.
        if !entries.keys().any(|k| k != &dir && k.starts_with(&dir)) {
            if let Some(actual) = entries.remove(&dir) {
                names.push(actual);
            }
        }
    }
    if removed.is_empty() {
        return Ok(false);
    }
    let list = work.join("bundle-drop.nul");
    let mut file = File::create(&list)?;
    for actual in names {
        file.write_all(actual.as_bytes())?;
        file.write_all(&[0])?;
    }
    drop(file);
    checked(
        tar(bin)
            .args([
                "--delete",
                "--no-recursion",
                "--no-wildcards",
                "--anchored",
                "-f",
            ])
            .arg(archive)
            .args(["--null", "--verbatim-files-from", "-T"])
            .arg(list),
    )?;
    let scratch = work.join("bundle-map");
    fs::create_dir_all(&scratch)?;
    fs::write(scratch.join("manifest.tsv"), kept)?;
    checked(
        tar(bin)
            .arg("-rf")
            .arg(archive)
            .arg("-C")
            .arg(scratch)
            .arg("--")
            .arg(&manifest),
    )?;
    entries.insert("manifest.tsv".into(), manifest);
    if members(bin, archive)? != entries {
        return Err(invalid("unrelated metadata member changed"));
    }
    Ok(true)
}

fn prepare_bundle(work: &Path, name: &str, zstd: &Path, selected: &Selected) -> io::Result<()> {
    let source = work.join("before").join(name);
    let dest = work.join("after").join(name);
    let plain = work.join("bundle-stage.tar");
    let mut input = File::open(&source)?;
    let mut magic = [0u8; 4];
    input.read_exact(&mut magic)?;
    input.rewind()?;
    let compressed = magic == [0x28, 0xb5, 0x2f, 0xfd];
    let tmp = File::create(&plain)?;
    if compressed {
        capture(
            Command::new(zstd).args(["-dcq"]).stdin(input),
            tmp,
            TAR_LIMIT,
        )?;
    } else {
        bounded_copy(input, tmp, TAR_LIMIT)?;
    }
    if !rewrite_tar(&zstd.with_file_name("tar"), work, &plain, selected)? {
        return fs::remove_file(plain);
    }
    if compressed {
        checked(
            Command::new(zstd)
                .args(["-3", "-q", "-c"])
                .stdin(File::open(&plain)?)
                .stdout(File::create(dest)?),
        )?;
    } else {
        fs::rename(&plain, dest)?;
        return Ok(());
    }
    fs::remove_file(plain)
}

pub(super) fn prepare(work: &Path, zstd: &Path) -> io::Result<()> {
    if !zstd.is_absolute() {
        return Err(invalid("absolute bundled codec path required"));
    }
    let selected = selected_rows(&small_file(&work.join("selected.tsv"))?)?;
    for name in [
        "manifest.tsv",
        "app_details_bundle.tar",
        "app_details_bundle.tar.zst",
    ] {
        let path = work.join("before").join(name);
        match fs::symlink_metadata(&path) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Ok(m) if m.is_file() => (),
            Ok(_) => return Err(invalid("metadata snapshot is not a regular file")),
            Err(e) => return Err(e),
        }
        if name == "manifest.tsv" {
            let (kept, removed) = filter_manifest(&small_file(&path)?, &selected)?;
            if !removed.is_empty() {
                fs::write(work.join("after").join(name), kept)?;
            }
        } else {
            prepare_bundle(work, name, zstd, &selected)?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn manifest_keeps_sibling_bytes_and_rejects_reused_folder() {
        let chosen = selected_rows(b"A\torg.example.a\n").unwrap();
        let data = b"A\torg.example.a\t12\tabc\nAB\torg.example.b\t9\tx\r\n";
        let (kept, removed) = filter_manifest(data, &chosen).unwrap();
        assert_eq!(kept, b"AB\torg.example.b\t9\tx\r\n");
        assert!(removed.contains("A"));
        assert!(filter_manifest(b"A\torg.other\t19\ty\n", &chosen).is_err());
    }

    #[test]
    fn gnu_listing_decodes_names_without_accepting_control_characters() {
        assert_eq!(
            member_name(br"./\345\256\211\345\205\250/app_details.json").unwrap(),
            "./安全/app_details.json"
        );
        assert!(member_name(br"App\nmetadata/app_details.json").is_err());
        assert!(member_name(b"../sibling/app_details.json").is_err());
    }
}
