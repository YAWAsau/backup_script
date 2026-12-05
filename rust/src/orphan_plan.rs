//! Read-only orphan decisions from explicit, fresh inputs. Never deletes files.
use std::collections::{BTreeSet, HashSet};
use std::fs;
use std::io;
use std::path::Path;

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn component(name: &str) -> bool {
    !name.is_empty()
        && name != "."
        && name != ".."
        && !name
            .chars()
            .any(|c| c.is_control() || "/\\\";!".contains(c))
}

pub(super) fn app(name: &str) -> bool {
    component(name) && !name.chars().any(|c| "*?[]".contains(c)) && !name.starts_with('.') && !matches!(name, "tools" | "wifi" | "Media" | "log" | "communications")
}

pub fn package(name: &str) -> bool {
    !name.is_empty()
        && name.split('.').all(|part| {
            !part.is_empty() && part.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
        })
}

pub fn roots(text: &str, mode: &str, subdir: &str) -> io::Result<BTreeSet<String>> {
    if !component(subdir) {
        return Err(invalid("unsafe backup root"));
    }
    let mut names = BTreeSet::new();
    for line in text.lines().filter(|line| !line.is_empty()) {
        match mode {
            "webdav" => {
                let row: Vec<_> = line.split('\t').collect();
                if row.len() != 3 || !matches!(row[0], "DIR" | "FILE" | "BUNDLE") {
                    return Err(invalid("invalid typed root row"));
                }
                if !component(row[1]) || row[2] != format!("{}/{}", subdir, row[1]) {
                    return Err(invalid("root row outside selected backup"));
                }
                if row[0] == "DIR" && app(row[1]) {
                    names.insert(row[1].to_owned());
                }
            }
            "smb" => {
                let parts: Vec<_> = line.split('/').collect();
                if parts.iter().any(|p| !component(p)) {
                    return Err(invalid("unsafe relative file row"));
                }
                // A payload proves an app directory exists; root infra is ignored.
                if parts.len() == 2
                    && app(parts[0])
                    && matches!(
                        parts[1],
                        "apk.tar"
                            | "apk.tar.zst"
                            | "user.tar"
                            | "user.tar.zst"
                            | "user_de.tar"
                            | "user_de.tar.zst"
                            | "data.tar"
                            | "data.tar.zst"
                            | "obb.tar"
                            | "obb.tar.zst"
                            | "hma.tar"
                            | "hma.tar.zst"
                            | "thanox.tar"
                            | "thanox.tar.zst"
                    )
                {
                    names.insert(parts[0].to_owned());
                }
            }
            _ => return Err(invalid("unknown roots format")),
        }
    }
    Ok(names)
}

pub fn installed(text: &str) -> io::Result<HashSet<String>> {
    let mut set = HashSet::new();
    for line in text.lines().filter(|line| !line.is_empty()) {
        if !package(line) {
            return Err(invalid("invalid installed package row"));
        }
        set.insert(line.to_owned());
    }
    if set.is_empty() {
        return Err(invalid("empty installed snapshot"));
    }
    Ok(set)
}

#[cfg(test)]
pub fn run(
    roots_file: &Path,
    mode: &str,
    subdir: &str,
    bundle: &Path,
    installed_file: &Path,
    prefix: &str,
    metadata_package: impl Fn(&str) -> Option<String>,
) -> io::Result<String> {
    run_with_scope(roots_file, mode, subdir, bundle, installed_file, prefix, metadata_package, false)
}

pub fn run_with_scope(
    roots_file: &Path, mode: &str, subdir: &str, bundle: &Path,
    installed_file: &Path, prefix: &str,
    metadata_package: impl Fn(&str) -> Option<String>, all_apps: bool,
) -> io::Result<String> {
    let names = roots(&fs::read_to_string(roots_file)?, mode, subdir)?;
    // Explicit selection lists every verified backup. Only orphan detection depends
    // on a complete installed-package inventory.
    let installed = if all_apps { None } else { Some(installed(&fs::read_to_string(installed_file)?)?) };
    if !bundle.is_dir() {
        return Err(invalid("missing metadata bundle"));
    }
    let mut candidates = String::from("app\tpackage\treason\n");
    let mut decisions = String::from("app\tpackage\tdecision\n");
    let (mut checked, mut orphan, mut unknown) = (0, 0, 0);
    for name in &names {
        let directory = bundle.join(name);
        let file = directory.join("app_details.json");
        // Do not follow untrusted bundle symlinks outside its staging root.
        let ordinary = fs::symlink_metadata(&directory)
            .map(|m| m.is_dir())
            .unwrap_or(false)
            && fs::symlink_metadata(&file)
                .map(|m| m.is_file())
                .unwrap_or(false);
        let pkg = if ordinary {
            fs::read_to_string(&file)
                .ok()
                .and_then(|body| metadata_package(&body))
                .filter(|p| package(p))
        } else {
            None
        };
        match pkg {
            Some(pkg) => {
                checked += 1;
                if installed.as_ref().is_some_and(|packages| packages.contains(&pkg)) {
                    decisions.push_str(&format!("{name}\t{pkg}\tinstalled\n"));
                } else {
                    orphan += 1;
                    let reason = if all_apps { "manual_selection_required" } else { "package_not_installed" };
                    candidates.push_str(&format!("{name}\t{pkg}\t{reason}\n"));
                    decisions.push_str(&format!("{name}\t{pkg}\torphan\n"));
                }
            }
            None => {
                unknown += 1;
                decisions.push_str(&format!("{name}\t-\tmetadata_unavailable_or_invalid\n"));
            }
        }
    }
    // Callers use unique prefixes and must require success plus every output.
    fs::write(format!("{prefix}.candidates.tsv"), candidates)?;
    fs::write(format!("{prefix}.decisions.tsv"), decisions)?;
    let inventory = installed.map(|packages| packages.len().to_string()).unwrap_or_else(|| "not-queried".into());
    fs::write(format!("{prefix}.stats"), format!("remoteApps\t{}\nchecked\t{checked}\norphans\t{orphan}\nunknown\t{unknown}\ninstalledPkgs\t{inventory}\n", names.len()))?;
    Ok(format!("REMOTE_ORPHAN_PLAN\tOK\tremoteApps={}\tchecked={checked}\torphans={orphan}\tunknown={unknown}\tinstalledPkgs={inventory}\tschema=speedbackup.remote_orphan_plan.v1", names.len()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn typed_roots_preserve_names_and_ignore_infra() {
        let names = roots("DIR\tHideThanox\tBackup_zstd_0/HideThanox\nDIR\tApp t 名稱\tBackup_zstd_0/App t 名稱\nDIR\twifi\tBackup_zstd_0/wifi\nBUNDLE\tapp_details_bundle.tar.zst\tBackup_zstd_0/app_details_bundle.tar.zst\n", "webdav", "Backup_zstd_0").unwrap();
        assert_eq!(
            names.into_iter().collect::<Vec<_>>(),
            ["App t 名稱", "HideThanox"]
        );
    }

    #[test]
    fn roots_reject_mismatched_or_unsafe_rows() {
        for row in [
            "DIR\tApp\tOther/App",
            "DIR\t..\tBackup/..",
            "DIR\tApp\tBackup/App\textra",
            "UNKNOWN\tApp\tBackup/App",
        ] {
            assert!(roots(row, "webdav", "Backup").is_err());
        }
    }

    #[test]
    fn installed_snapshot_is_required_and_exact() {
        for input in [
            "",
            "package:com.example",
            "com.example\t10001",
            "com..example",
            "error: denied",
        ] {
            assert!(installed(input).is_err());
        }
        let set = installed("android\ncom.example\ncom.example\n").unwrap();
        assert_eq!(set.len(), 2);
        assert!(!set.contains("com.example.extra"));
    }

    #[test]
    fn smb_requires_payload_and_safe_relative_paths() {
        assert_eq!(
            roots(
                "HideThanox/apk.tar.zst\nOther/readme.txt\nappList.txt\n",
                "smb",
                "Backup"
            )
            .unwrap()
            .len(),
            1
        );
        assert!(roots("../Other/apk.tar.zst", "smb", "Backup").is_err());
    }

    #[test]
    fn complete_plan_unknowns_and_output_failures() {
        let temp = std::env::temp_dir().join(format!("sb-orphan-test-{}", std::process::id()));
        fs::create_dir_all(&temp).unwrap();
        let bundle = temp.join("bundle");
        for (name, pkg) in [
            ("Present", "com.present"),
            ("HideThanox", "com.absent"),
            ("Another t", "com.other"),
            ("Bad", "bad json"),
        ] {
            fs::create_dir_all(bundle.join(name)).unwrap();
            fs::write(bundle.join(name).join("app_details.json"), pkg).unwrap();
        }
        let input = temp.join("roots");
        fs::write(
            &input,
            ["Present", "HideThanox", "Another t", "Bad", "Missing"]
                .map(|a| format!("DIR\t{a}\tBackup/{a}\n"))
                .join(""),
        )
        .unwrap();
        let snapshot = temp.join("installed");
        fs::write(&snapshot, "com.present\n").unwrap();
        let prefix = temp.join("plan").to_string_lossy().into_owned();
        let parse = |body: &str| package(body).then(|| body.to_owned());
        let summary = run(
            &input, "webdav", "Backup", &bundle, &snapshot, &prefix, parse,
        )
        .unwrap();
        assert!(summary.contains("checked=3\torphans=2\tunknown=2"));
        let list = fs::read_to_string(format!("{prefix}.candidates.tsv")).unwrap();
        assert!(list.contains("HideThanox\tcom.absent\t"));
        assert!(list.contains("Another t\tcom.other\t"));
        assert!(!list.contains("com.present"));
        assert!(run(
            &input,
            "webdav",
            "Backup",
            &bundle,
            &snapshot,
            &format!("{prefix}/missing"),
            parse
        )
        .is_err());
        fs::write(&snapshot, "").unwrap();
        assert!(run(&input, "webdav", "Backup", &bundle, &snapshot, &prefix, parse).is_err());
        fs::remove_file(&snapshot).unwrap();
        let explicit = run_with_scope(&input, "webdav", "Backup", &bundle, &snapshot, &prefix, parse, true).unwrap();
        assert!(explicit.contains("checked=3\torphans=3\tunknown=2\tinstalledPkgs=not-queried"));
        assert!(fs::read_to_string(format!("{prefix}.candidates.tsv")).unwrap()
            .contains("Present\tcom.present\tmanual_selection_required"));
        assert!(run(&input, "webdav", "Backup", &bundle, &snapshot, &prefix, parse).is_err());
        fs::remove_dir_all(temp).unwrap();
    }
}

fn valid_delete_candidate(label: &str, id: &str) -> bool {
    match id {
        "@manage:calls" | "@manage:messages" | "@manage:wifi" => component(label),
        _ => match id.strip_prefix("@manage:media:") {
            Some(file) => component(file) && !file.starts_with('.') && !file.contains("..")
                && !file.contains(['*', '?', '[', ']'])
                && super::restore_item::archive_stem(file) == Some(label),
            None => app(label) && package(id),
        }
    }
}

#[cfg(test)]
#[test]
fn mixed_delete_candidates_validate_before_selecting() {
    let rows = "Demo\tcom.example.demo\nMedia\t@manage:media:Media.tar.zst\nWi-Fi 設定\t@manage:wifi\n通話紀錄\t@manage:calls\n訊息（簡訊／多媒體訊息）\t@manage:messages\n";
    assert_eq!(select_rows(rows, "1").unwrap(), "Demo\tcom.example.demo\n");
    assert_eq!(select_rows(rows, "2").unwrap(), "Media\t@manage:media:Media.tar.zst\n");
    assert_eq!(select_rows(rows, "2,1,2").unwrap(), rows.lines().take(2).map(|l| format!("{l}\n")).collect::<String>());
    for bad in ["x\t@manage:unknown", "../x\t@manage:wifi", "x\t@manage:media:../x.tar",
                "x\t@manage:media:x*.tar", "x\t@manage:media:y.tar", "x\t@manage:media:x.zip",
                "../App\tcom.example", "Demo\tcom..example", "x\t@manage:media:x.tar\textra"] {
        assert!(select_rows(&format!("{rows}{bad}\n"), "1").is_err());
    }
    for idx in ["0","6","1,-1","../2",""] { assert!(select_rows(rows, idx).is_err()); }
}

/// Input rows are the freshly validated candidate snapshot, never user paths.
pub fn select_rows(rows: &str, selection: &str) -> io::Result<String> {
    let lines: Vec<_> = rows.lines().collect();
    for line in &lines {
        let fields: Vec<_> = line.split('\t').collect();
        if fields.len() != 2 || !valid_delete_candidate(fields[0], fields[1]) {
            return Err(invalid("invalid candidate row"));
        }
    }
    let mut selected = BTreeSet::new();
    if selection.len() > 65536 { return Err(invalid("selection too long")); }
    for token in selection.split(|c: char| c == ',' || c.is_ascii_whitespace()).filter(|s| !s.is_empty()) {
        if !token.bytes().all(|b| b.is_ascii_digit()) { return Err(invalid("numbers only")); }
        let n: usize = token.parse().map_err(|_| invalid("invalid number"))?;
        if n == 0 || n > lines.len() { return Err(invalid("number outside displayed list")); }
        selected.insert(n - 1);
    }
    if selected.is_empty() { return Err(invalid("empty selection")); }
    Ok(selected.into_iter().map(|n| format!("{}\n", lines[n])).collect())
}

/// Canonical empty metadata produced by deleting the last App: exactly one
/// ordinary, zero-byte manifest. Do not reinterpret partial/unknown trees.
pub fn empty_bundle(root: &Path) -> io::Result<bool> {
    if !fs::symlink_metadata(root)?.is_dir() { return Ok(false); }
    let mut count = 0;
    for entry in fs::read_dir(root)? {
        let entry = entry?;
        if entry.file_name() != "manifest.tsv" || !entry.file_type()?.is_file()
            || entry.metadata()?.len() != 0 { return Ok(false); }
        count += 1;
    }
    Ok(count == 1)
}
