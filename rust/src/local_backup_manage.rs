//! A local deletion is authorized by a private snapshot, never by a path from the editor.
use serde_json::{json, Map, Value};
use std::collections::BTreeSet;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf};

const INDEXES: [&str; 5] = [
    "appList.json",
    "appList.txt",
    "manifest.tsv",
    "app_details_bundle.tar",
    "app_details_bundle.tar.zst",
];
const MAX_INDEX: u64 = 256 * 1024 * 1024;
fn fail(s: &str) -> io::Error {
    io::Error::other(s)
}
// Some emulated storage implementations support filesystem barriers only at mount level.
fn sync_directory(dir: &File) -> io::Result<()> {
    match dir.sync_all() {
        Err(err) if matches!(err.raw_os_error(), Some(22 | 95 | 38)) => {
            unsafe extern "C" { fn syncfs(fd: std::ffi::c_int) -> std::ffi::c_int; }
            if unsafe { syncfs(dir.as_raw_fd()) } != 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(())
        }
        result => result,
    }
}
fn fd_path(fd: &File) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", fd.as_raw_fd()))
}
fn directory(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(
            speedbackup_native_rs::O_DIRECTORY_NATIVE | speedbackup_native_rs::O_NOFOLLOW_NATIVE,
        )
        .open(path)
}
fn regular(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE | speedbackup_native_rs::O_NONBLOCK)
        .open(path)?;
    if !file.metadata()?.is_file() {
        return Err(fail("not a regular file"));
    }
    Ok(file)
}
fn bounded(path: &Path, limit: u64) -> io::Result<Vec<u8>> {
    let mut out = Vec::new();
    regular(path)?.take(limit + 1).read_to_end(&mut out)?;
    if out.len() as u64 > limit {
        return Err(fail("index exceeds size limit"));
    }
    Ok(out)
}
fn write_new(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut f = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(path)?;
    f.write_all(bytes)?;
    f.sync_all()
}
fn mkdir(path: &Path) -> io::Result<()> {
    fs::DirBuilder::new().mode(0o700).create(path)
}
fn id(m: &fs::Metadata) -> Value {
    json!([m.dev(), m.ino()])
}
fn stamp(m: &fs::Metadata) -> Value {
    json!([
        m.dev(),
        m.ino(),
        m.len(),
        m.mtime(),
        m.mtime_nsec(),
        m.ctime(),
        m.ctime_nsec()
    ])
}
fn object(v: &Value) -> io::Result<&Map<String, Value>> {
    v.as_object().ok_or_else(|| fail("invalid snapshot"))
}
fn read_json(path: &Path) -> io::Result<Value> {
    serde_json::from_slice(&bounded(path, MAX_INDEX)?).map_err(io::Error::from)
}
fn digest(path: &Path) -> io::Result<String> {
    super::sha256_reader_hex(regular(path)?)
}
fn exists(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}
fn open_root_at(path: &Path, stage: &mut &'static str, primary: Option<(&Path, &fs::Metadata)>) -> io::Result<File> {
    *stage = "ROOT_VALIDATE";
    if !path.is_absolute()
        || path.parent().is_none()
        || ["/sys", "/proc", "/dev"]
            .iter()
            .any(|p| path.starts_with(p))
    {
        return Err(fail("invalid backup root"));
    }
    *stage = "ROOT_OPEN";
    // Android/Linux O_PATH keeps an inode anchor without requesting read/list
    // permission on ancestors. O_DIRECTORY|O_NOFOLLOW still rejects symlinks,
    // and lookup of the next component still requires directory search permission.
    const O_PATH: i32 = 0o10000000;
    let anchor = |path: &Path| OpenOptions::new().read(true)
        .custom_flags(O_PATH | speedbackup_native_rs::O_DIRECTORY_NATIVE | speedbackup_native_rs::O_NOFOLLOW_NATIVE)
        .open(path);
    let mut dir = anchor(Path::new("/"))?;
    let mut parts = path.components().peekable();
    let mut prefix = PathBuf::from("/");
    while let Some(part) = parts.next() {
        match part {
            Component::RootDir => {}
            Component::Normal(name) => {
                let next = fd_path(&dir).join(name);
                if parts.peek().is_some() {
                    *stage = "ROOT_ANCESTOR";
                    dir = anchor(&next)?;
                } else {
                    *stage = "ROOT_TARGET";
                    dir = directory(&next)?;
                }
                if let Some((canonical, expected)) = primary {
                    prefix.push(name);
                    if prefix.as_path() == canonical {
                        *stage = "ROOT_ALIAS";
                        verify_primary_directory(&dir.metadata()?, expected)?;
                    }
                }
            }
            _ => { *stage = "ROOT_VALIDATE"; return Err(fail("invalid backup root component")); }
        }
    }
    Ok(dir)
}
fn verify_primary_directory(candidate: &fs::Metadata, trusted: &fs::Metadata) -> io::Result<()> {
    if candidate.is_dir() && trusted.is_dir() && (candidate.dev(), candidate.ino()) == (trusted.dev(), trusted.ino()) {
        Ok(())
    } else {
        Err(fail("primary storage alias does not match the trusted directory"))
    }
}
pub(super) fn leaf(name: &str) -> bool {
    super::orphan_plan::app(name)
        && !matches!(
            name,
            "telephony" | "sms" | "contacts" | "calllog" | "Android"
        )
}
pub(super) fn payload(name: &str) -> bool {
    super::appdetails_is_payload_tail(name)
        || matches!(name, "base.apk" | "nmsl.apk")
        || (name.starts_with("split_")
            && name.ends_with(".apk")
            && !name.chars().any(char::is_control))
}
fn detail_package(dir: &Path) -> io::Result<String> {
    let body = bounded(&dir.join("app_details.json"), 16 * 1024 * 1024)?;
    std::str::from_utf8(&body)
        .ok()
        .and_then(super::orphan_metadata_package)
        .ok_or_else(|| fail("missing or ambiguous backup identity"))
}
fn app_evidence(dir: &File) -> io::Result<Value> {
    let base = fd_path(dir);
    let pkg = detail_package(&base)?;
    let mut files = Map::new();
    let mut has_payload = false;
    let mut mixed = false;
    for item in fs::read_dir(&base)? {
        let item = item?;
        let Ok(name) = item.file_name().into_string() else {
            mixed = true;
            continue;
        };
        let m = fs::symlink_metadata(item.path())?;
        if !m.is_file()
            || (!payload(&name)
                && !matches!(
                    name.as_str(),
                    "app_details.json" | "recover.sh" | "backup.sh" | "upload.sh"
                ))
        {
            mixed = true;
            continue;
        }
        has_payload |= payload(&name) && m.len() > 0;
        files.insert(name, stamp(&m));
    }
    if !has_payload {
        return Err(fail("no backup payload"));
    }
    Ok(json!({"pkg":pkg,"dir":id(&dir.metadata()?),"files":files,"mixed":mixed}))
}
pub(super) fn discover(path: &Path) -> bool {
    path.file_name().and_then(|n| n.to_str()).is_some_and(leaf)
        && directory(path).and_then(|d| app_evidence(&d)).is_ok()
}
pub(super) fn plan(root: &Path, work: &Path) -> io::Result<()> {
    let mut stage = "ROOT_ALIAS";
    let mut index = None;
    let result = plan_at(root, work, &mut stage, &mut index);
    if let Err(error) = &result {
        let errno = error.raw_os_error().filter(|n| (1..=4095).contains(n)).unwrap_or(0);
        if let Some(kind) = index {
            eprintln!("SB_LOCAL_PLAN stage=INDEX_{kind}_{stage} errno={errno}");
        } else {
            eprintln!("SB_LOCAL_PLAN stage={stage} errno={errno}");
        }
    }
    result
}
fn plan_at(root: &Path, work: &Path, stage: &mut &'static str, index: &mut Option<&'static str>) -> io::Result<()> {
    // Permit Android's OS-owned standard alias, then traverse each real component using anchored FDs.
    let primary_alias = Path::new("/storage/self/primary");
    let (root, opened, primary_id) = if let Ok(suffix) = root.strip_prefix(primary_alias) {
        let canonical = fs::canonicalize("/sdcard")?;
        if canonical.parent().is_none() { return Err(fail("invalid primary storage directory")); }
        let trusted = fs::metadata("/sdcard")?;
        verify_primary_directory(&fs::metadata(primary_alias)?, &trusted)?;
        let target = canonical.join(suffix);
        let opened = open_root_at(&target, stage, Some((&canonical, &trusted)))?;
        (target, opened, Some(id(&trusted)))
    } else {
        let target = if let Ok(suffix) = root.strip_prefix("/sdcard") {
            fs::canonicalize("/sdcard")?.join(suffix)
        } else { root.to_owned() };
        let opened = open_root_at(&target, stage, None)?;
        (target, opened, None)
    };
    let base = fd_path(&opened);
    let mut apps = Map::new();
    let mut owners = Map::new();
    *stage = "ENUMERATE";
    for item in fs::read_dir(&base)? {
        *stage = "CHILD_ENTRY";
        let item = item?;
        let Some(name) = item.file_name().into_string().ok().filter(|n| leaf(n)) else {
            continue;
        };
        *stage = "CHILD_TYPE";
        if !item.file_type()?.is_dir() {
            continue;
        }
        *stage = "CHILD_OPEN";
        let dir = directory(&item.path())?;
        if let Ok(app) = app_evidence(&dir) {
            owners.insert(name.clone(), app["pkg"].clone());
            apps.insert(name, app);
        } else if let Ok(pkg) = detail_package(&fd_path(&dir)) {
            owners.insert(name, json!(pkg));
        }
    }
    let before = work.join("before");
    *stage = "WORK_BEFORE";
    mkdir(&before)?;
    *stage = "WORK_AFTER";
    mkdir(&work.join("after"))?;
    let mut indexes = Map::new();
    for name in INDEXES {
        *index = Some(match name {
            "appList.json" => "APP_LIST_JSON", "appList.txt" => "APP_LIST_TXT",
            "manifest.tsv" => "MANIFEST", "app_details_bundle.tar" => "BUNDLE_TAR",
            "app_details_bundle.tar.zst" => "BUNDLE_ZST", _ => unreachable!("unknown index type"),
        });
        let path = base.join(name);
        *stage = "PROBE";
        if !exists(&path)? {
            continue;
        }
        *stage = "OPEN";
        let mut input = regular(&path)?;
        *stage = "STAT";
        let m = input.metadata()?;
        if m.len() > MAX_INDEX {
            *stage = "LIMIT";
            return Err(fail("metadata exceeds size limit"));
        }
        let out = before.join(name);
        *stage = "CREATE_COPY";
        let mut copy = OpenOptions::new().create_new(true).write(true).mode(0o600).open(&out)?;
        *stage = "COPY";
        let count = io::copy(&mut (&mut input).take(MAX_INDEX + 1), &mut copy)?;
        *stage = "RESTAT";
        let after = input.metadata()?;
        *stage = "STAMP";
        if count != m.len() || after.len() != count {
            return Err(fail("backup index changed while reading"));
        }
        *stage = "HASH";
        let sha = digest(&out)?;
        *stage = "STAMP";
        if stamp(&m) != stamp(&after) {
            // Some FUSE mounts settle timestamps on the first read after publication.
            // Accept the original copy only if a stable second read verifies every byte.
            use std::io::Seek;
            input.rewind()?;
            let second = input.metadata()?;
            if second.len() != count
                || super::sha256_reader_hex((&mut input).take(count + 1))? != sha
                || stamp(&second) != stamp(&input.metadata()?)
            {
                return Err(fail("backup index changed while reading"));
            }
        }
        if id(&regular(&path)?.metadata()?) != id(&m) {
            return Err(fail("backup index replaced while reading"));
        }
        indexes.insert(name.into(), json!({"id":id(&m),"sha":sha}));
    }
    *index = None;
    let rows = apps
        .iter()
        .map(|(n, v)| format!("{n}\t{}\n", v["pkg"].as_str().unwrap()))
        .collect::<String>();
    *stage = "CANDIDATES_WRITE";
    write_new(&work.join("candidates.tsv"), rows.as_bytes())?;
    *stage = "ROOT_RESTAT";
    let root_id = id(&opened.metadata()?);
    *stage = "SNAPSHOT_SERIALIZE";
    let mut snapshot = json!({"root":root,"id":root_id,"apps":apps,"owners":owners,"indexes":indexes});
    if let Some(primary_id) = primary_id { snapshot["primaryStorageId"] = primary_id; }
    let snapshot = serde_json::to_vec(&snapshot)?;
    *stage = "SNAPSHOT_WRITE";
    write_new(&work.join("snapshot.json"), &snapshot)
}
fn selected(work: &Path, snap: &Value) -> io::Result<Vec<String>> {
    let mut names = BTreeSet::new();
    for row in fs::read_to_string(work.join("selected.tsv"))?.lines() {
        let (name, pkg) = row
            .split_once('\t')
            .ok_or_else(|| fail("invalid selection"))?;
        if !leaf(name)
            || snap["apps"].get(name).and_then(|x| x["pkg"].as_str()) != Some(pkg)
            || !names.insert(name.to_owned())
        {
            return Err(fail("selected row is outside the trusted snapshot"));
        }
    }
    if names.is_empty() {
        return Err(fail("empty selection"));
    }
    Ok(names.into_iter().collect())
}
pub(super) fn prepare_lists(work: &Path) -> io::Result<()> {
    let snap = read_json(&work.join("snapshot.json"))?;
    let chosen = selected(work, &snap)?.into_iter().collect::<BTreeSet<_>>();
    let mut packages: BTreeSet<&str> = chosen
        .iter()
        .filter_map(|name| snap["apps"][name]["pkg"].as_str())
        .collect();
    for (name, pkg) in object(&snap["owners"])? {
        if !chosen.contains(name) {
            if let Some(pkg) = pkg.as_str() {
                packages.remove(pkg);
            }
        }
    }
    for name in ["appList.json", "appList.txt"] {
        let before = work.join("before").join(name);
        if !exists(&before)? {
            continue;
        }
        let bytes = bounded(&before, MAX_INDEX)?;
        let text =
            std::str::from_utf8(&bytes).map_err(|_| fail("unrecognized app list encoding"))?;
        let filtered = if name.ends_with(".json") {
            let mut doc: Value = serde_json::from_slice(&bytes)?;
            if doc["schema"] != "speedbackup.list.v1" || doc["kind"] != "apps" {
                return Err(fail("unrecognized app list schema"));
            }
            let rows = doc["items"]
                .as_array_mut()
                .ok_or_else(|| fail("invalid app list"))?;
            let len = rows.len();
            rows.retain(|v| !v["pkg"].as_str().is_some_and(|p| packages.contains(p)));
            if rows.len() == len {
                continue;
            }
            serde_json::to_vec(&doc)?
        } else {
            text.split_inclusive('\n')
                .filter(|line| {
                    let fields: Vec<_> = line
                        .trim()
                        .trim_start_matches(['#', '＃', '!', '！'])
                        .split_whitespace()
                        .collect();
                    fields.len() != 2 || !packages.contains(fields[1])
                })
                .collect::<String>()
                .into_bytes()
        };
        if bytes != filtered {
            write_new(&work.join("after").join(name), &filtered)?;
        }
    }
    Ok(())
}

fn snapshot_root(snap: &Value) -> io::Result<File> {
    let name = snap["root"]
        .as_str()
        .ok_or_else(|| fail("missing backup root"))?;
    let mut stage = "ROOT_VALIDATE";
    let root = open_root_at(Path::new(name), &mut stage, None)?;
    if id(&root.metadata()?) != snap["id"] {
        return Err(fail("backup root was replaced"));
    }
    Ok(root)
}
fn index_matches(base: &Path, snap: &Value) -> io::Result<()> {
    for name in INDEXES {
        let p = base.join(name);
        match snap["indexes"].get(name) {
            Some(original) => {
                if id(&regular(&p)?.metadata()?) != original["id"] || digest(&p)? != original["sha"]
                {
                    return Err(fail(&format!("{name} 已變更，請重新開啟備份管理")));
                }
            }
            None => {
                if exists(&p)? {
                    return Err(fail(&format!("新增了 {name}，請重新開啟備份管理")));
                }
            }
        }
    }
    Ok(())
}
fn renameat2_noreplace(from: &Path, to: &Path) -> io::Result<()> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    #[cfg(target_arch = "aarch64")]
    let n = 276;
    #[cfg(target_arch = "x86_64")]
    let n = 316;
    #[cfg(target_arch = "arm")]
    let n = 382;
    #[cfg(target_arch = "x86")]
    let n = 353;
    #[cfg(not(any(
        target_arch = "aarch64",
        target_arch = "x86_64",
        target_arch = "arm",
        target_arch = "x86"
    )))]
    let n = -1;
    if n < 0 {
        return Err(fail("atomic no-replace rename unavailable"));
    }
    let from = CString::new(from.as_os_str().as_bytes())?;
    let to = CString::new(to.as_os_str().as_bytes())?;
    if unsafe {
        speedbackup_native_rs::syscall(n, -100i32, from.as_ptr(), -100i32, to.as_ptr(), 1u32)
    } != 0
    {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}
fn is_noreplace_unsupported(err: &io::Error) -> bool {
    // Android MediaProvider FUSE and FAT/exFAT return EINVAL (22) for non-zero renameat2 flags;
    // older kernels or other filesystems may return ENOSYS (38) or EOPNOTSUPP (95).
    matches!(err.raw_os_error(), Some(22 | 38 | 95))
}
fn move_dir_reserved(from: &Path, to: &Path) -> io::Result<()> {
    // POSIX guarantees rename(dir, target) can only replace an empty directory,
    // never a regular file, symlink, or non-empty directory. mkdir(to) atomically
    // fails with EEXIST if anything already exists at `to`.
    mkdir(to)?;
    let reserved_id = match directory(to).and_then(|d| d.metadata().map(|m| id(&m))) {
        Ok(rid) => rid,
        Err(e) => {
            let _ = fs::remove_dir(to);
            return Err(e);
        }
    };
    if let Err(err) = fs::rename(from, to) {
        if fs::symlink_metadata(to)
            .ok()
            .is_some_and(|m| id(&m) == reserved_id)
        {
            let _ = fs::remove_dir(to);
        }
        return Err(err);
    }
    Ok(())
}
fn move_file_fallback(from: &Path, to: &Path) -> io::Result<()> {
    // Prefer atomic hard_link + unlink when supported by the filesystem.
    match fs::hard_link(from, to) {
        Ok(()) => {
            if let Err(err) = fs::remove_file(from) {
                if let (Ok(sm), Ok(dm)) = (fs::symlink_metadata(from), fs::symlink_metadata(to)) {
                    if id(&sm) == id(&dm) {
                        let _ = fs::remove_file(to);
                    }
                }
                return Err(err);
            }
            return Ok(());
        }
        // A normal rename can overwrite an entry created after a separate existence
        // check. Propagate the link error and let the journal roll back instead.
        Err(err) => Err(err),
    }
}
fn move_new(from: &Path, to: &Path) -> io::Result<()> {
    match renameat2_noreplace(from, to) {
        Ok(()) => Ok(()),
        Err(err) if is_noreplace_unsupported(&err) => {
            let meta = fs::symlink_metadata(from)?;
            if meta.is_dir() {
                move_dir_reserved(from, to)
            } else if meta.is_file() {
                move_file_fallback(from, to)
            } else {
                Err(err)
            }
        }
        Err(err) => Err(err),
    }
}
// Run only after the original transaction was successfully rolled back. Compare
// moves between two pinned directories on the same volume as the failed move.
fn diagnose_directory_move(root: &File) -> io::Result<String> {
    let mut nonce = [0; 16];
    File::open("/dev/urandom")?.read_exact(&mut nonce)?;
    let path = fd_path(root).join(format!(".speedbackup-probe-{:032x}", u128::from_ne_bytes(nonce)));
    mkdir(&path)?;
    let sandbox = directory(&path)?;
    let base = fd_path(&sandbox);
    // Keep open descriptors so cleanup can verify each entry's identity.
    let mut owned = vec![(path, sandbox, true)];
    let result = (|| -> io::Result<String> {
        let dest = base.join(".stage");
        mkdir(&dest)?;
        let stage = directory(&dest)?;
        let out = fd_path(&stage);
        owned.push((dest, stage, true));
        let file = base.join("file");
        let file_fd = OpenOptions::new().write(true).create_new(true).open(&file)?;
        owned.push((file.clone(), file_fd, false));
        let file_move = renameat2_noreplace(&file, &out.join("file"));
        if file_move.is_ok() { owned.last_mut().unwrap().0 = out.join("file"); }

        let dir = base.join("dir");
        mkdir(&dir)?;
        let dir_fd = directory(&dir)?;
        let payload = fd_path(&dir_fd).join("payload");
        let dir_index = owned.len();
        owned.push((dir.clone(), dir_fd, true));
        let payload_fd = OpenOptions::new().write(true).create_new(true).open(&payload)?;
        owned.push((payload, payload_fd, false));
        let dir_move = renameat2_noreplace(&dir, &out.join("dir"));
        if dir_move.is_ok() { owned[dir_index].0 = out.join("dir"); }

        // Plain rename is a probe only. Use an empty reservation we created.
        // A directory cannot replace a regular file or a non-empty directory.
        let reserved = if dir_move.is_ok() { base.join("reserved") } else { out.join("reserved") };
        mkdir(&reserved)?;
        owned.push((reserved.clone(), directory(&reserved)?, true));
        let plain_move = fs::rename(&owned[dir_index].0, &reserved);
        if plain_move.is_ok() {
            owned.pop(); // The empty reservation was consumed.
            owned[dir_index].0 = reserved;
        }
        let code = |r: &io::Result<()>| match r {
            Ok(()) => 0, Err(e) => e.raw_os_error().unwrap_or(-1),
        };
        Ok(format!("file_noreplace={} dir_noreplace={} dir_plain_reserved={}",
                   code(&file_move), code(&dir_move), code(&plain_move)))
    })();
    let mut report = result.unwrap_or_else(|e| format!("setup_error={e}"));
    while let Some((entry, fd, is_dir)) = owned.pop() {
        let cleanup = (|| -> io::Result<()> {
            if id(&fs::symlink_metadata(&entry)?) != id(&fd.metadata()?) {
                return Err(fail("probe entry changed"));
            }
            if is_dir { fs::remove_dir(entry) } else { fs::remove_file(entry) }
        })();
        if let Err(e) = cleanup {
            report.push_str(&format!(" cleanup_error={e}"));
            break;
        }
    }
    Ok(report)
}
fn check_file(p: &Path, expected: &Value) -> io::Result<()> {
    if fs::symlink_metadata(p).is_ok_and(|m| m.is_file() && stamp(&m) == *expected) {
        Ok(())
    } else {
        Err(fail("backup file changed; kept for inspection"))
    }
}
fn moved_file(p: &Path, expected: &Value) -> io::Result<()> {
    let m = fs::symlink_metadata(p)?;
    let now = stamp(&m);
    if m.is_file() && (0..5).all(|i| now[i] == expected[i]) {
        Ok(())
    } else {
        Err(fail("moved backup file changed"))
    }
}
fn cleanup_app(target: &Path, app: &Value, staged_id: &Value) -> io::Result<()> {
    if !exists(target)? {
        return Ok(());
    }
    let fd = directory(target)?;
    if id(&fd.metadata()?) != *staged_id {
        return Err(fail("staged app directory replaced"));
    }
    let base = fd_path(&fd);
    for entry in fs::read_dir(&base)? {
        let e = entry?;
        let name = e
            .file_name()
            .into_string()
            .map_err(|_| fail("foreign file in staged backup"))?;
        let expected = app["files"]
            .get(&name)
            .ok_or_else(|| fail("foreign file in staged backup"))?;
        moved_file(&e.path(), expected)?;
    }
    for (name, expected) in object(&app["files"])? {
        let p = base.join(name);
        if exists(&p)? {
            moved_file(&p, expected)?;
            fs::remove_file(p)?;
        }
    }
    if id(&fs::symlink_metadata(target)?) != *staged_id {
        return Err(fail("staged directory changed"));
    }
    fs::remove_dir(target)
}
fn index_digest(p: &Path, sha: &Value) -> io::Result<()> {
    if sha.as_str() != Some(digest(p)?.as_str()) {
        return Err(fail("staged index changed"));
    }
    Ok(())
}
fn safe_work_name(work: &Path) -> io::Result<&str> {
    work.file_name()
        .and_then(|n| n.to_str())
        .filter(|n| {
            n.strip_prefix("op.")
                .is_some_and(|s| s.len() == 8 && s.bytes().all(|b| b.is_ascii_alphanumeric()))
        })
        .ok_or_else(|| fail("invalid private journal name"))
}
// A detached/replaced volume keeps its journal. Compare lexical volume paths as
// well as canonical and inode ancestry, since Android exposes FUSE and raw aliases.
fn volume_path(p: &Path) -> PathBuf {
    if let Ok(part) = p.strip_prefix("/mnt/media_rw") {
        return Path::new("/storage").join(part);
    }
    // FUSE and its backing user directory often have different inode numbers.
    // Compare these conventional spellings for the recovery block only.
    if let Ok(part) = p.strip_prefix("/data/media") {
        let mut entries = part.components();
        if let Some(Component::Normal(name)) = entries.next() {
            if let Some(user) = name.to_str() {
                if user.parse::<u32>().is_ok_and(|n| n.to_string() == user) {
                    return Path::new("/storage/emulated").join(name).join(entries.as_path());
                }
            }
        }
    }
    // This lexical mapping only prevents a potentially overlapping operation
    // while recovery is pending, including when the volume is disconnected.
    if let Ok(part) = p.strip_prefix("/sdcard").or_else(|_| p.strip_prefix("/storage/self/primary")) {
        return PathBuf::from(format!(
            "/storage/emulated/{}",
            speedbackup_native_rs::host_user()
        ))
        .join(part);
    }
    p.to_owned()
}
fn overlaps(a: &Path, b: &Path) -> bool {
    let a = volume_path(a);
    let b = volume_path(b);
    let same_tree = |a: &Path, b: &Path| a.starts_with(b) || b.starts_with(a);
    if same_tree(&a, &b) {
        return true;
    }
    if let (Ok(a), Ok(b)) = (fs::canonicalize(&a), fs::canonicalize(&b)) {
        if same_tree(&a, &b) {
            return true;
        }
    }
    let is_ancestor = |one: &Path, other: &Path| {
        fs::metadata(one).ok().is_some_and(|m| {
            other.ancestors().any(|parent| {
                fs::metadata(parent)
                    .ok()
                    .is_some_and(|p| p.dev() == m.dev() && p.ino() == m.ino())
            })
        })
    };
    is_ancestor(&a, &b) || is_ancestor(&b, &a)
}
pub(super) fn guard(store: &Path, scopes: &[String]) -> io::Result<()> {
    let Err(problem) = recover(store) else {
        return Ok(());
    };
    if scopes.iter().any(|s| s == "--exclusive") {
        return Err(problem);
    }
    // An idle menu or a remote-only task never needs the local backup tree.
    if !scopes.is_empty() {
        let journal = read_json(&store.join("active"))?;
        let name = journal["work"]
            .as_str()
            .ok_or_else(|| fail("invalid pending journal"))?;
        if safe_work_name(Path::new(name))? != name {
            return Err(fail("invalid pending journal"));
        }
        let snap = read_json(&store.join(name).join("snapshot.json"))?;
        let old = Path::new(
            snap["root"]
                .as_str()
                .ok_or_else(|| fail("missing pending root"))?,
        );
        if scopes
            .iter()
            .any(|p| !Path::new(p).is_absolute() || overlaps(old, Path::new(p)))
        {
            return Err(problem);
        }
    }
    eprintln!("local backup recovery deferred for its original source: {problem}");
    Ok(())
}
pub(super) fn recover(store: &Path) -> io::Result<()> {
    recover_active(store).map(|_| ())
}
#[derive(Clone, Copy)]
enum Recovery { NoJournal, RolledBack, Finalized }
fn recover_active(store: &Path) -> io::Result<Recovery> {
    let active = store.join("active");
    if !exists(&active)? {
        return Ok(Recovery::NoJournal);
    }
    let journal = read_json(&active)?;
    let name = journal["work"]
        .as_str()
        .ok_or_else(|| fail("invalid recovery pointer"))?;
    if safe_work_name(Path::new(name))? != name {
        return Err(fail("invalid recovery pointer"));
    }
    let work = store.join(name);
    let snap = read_json(&work.join("snapshot.json"))?;
    let root = snapshot_root(&snap)?;
    let base = fd_path(&root);
    let target = base.join(format!(".speedbackup-delete-{name}"));
    let committed = exists(&work.join("committed"))?;
    if exists(&target)? {
        let tx = directory(&target)?;
        if id(&tx.metadata()?) != journal["dir"] {
            return Err(fail("recovery directory was replaced"));
        }
        let stage = fd_path(&tx);
        let selected = selected(&work, &snap)?;
        let indexes = object(&journal["indexes"])?;
        // A failed move never authorizes removing a replacement at either endpoint.
        for (i, app) in selected.iter().enumerate() {
            let parked = stage.join(format!("app-{i}"));
            let live = base.join(app);
            let entry = &snap["apps"][app];
            let mixed = entry["mixed"] == true;
            let staged_id = if mixed {
                &journal["mixed"][app]
            } else {
                &entry["dir"]
            };
            if committed {
                cleanup_app(&parked, entry, staged_id)?;
            } else if mixed {
                if !exists(&parked)? {
                    continue;
                }
                let original = directory(&live)?;
                let park = directory(&parked)?;
                if id(&original.metadata()?) != entry["dir"] || id(&park.metadata()?) != *staged_id
                {
                    return Err(fail("mixed backup was replaced during rollback"));
                }
                for (file, expected) in object(&entry["files"])? {
                    let saved = fd_path(&park).join(file);
                    let dst = fd_path(&original).join(file);
                    if exists(&saved)? {
                        move_new(&saved, &dst)?;
                    } else {
                        moved_file(&dst, expected)?;
                    }
                }
                sync_directory(&original)?;
                fs::remove_dir(&parked)?;
            } else if exists(&parked)? {
                move_new(&parked, &live)?;
            } else if id(&fs::symlink_metadata(&live)?) != snap["apps"][app]["dir"] {
                return Err(fail("cannot confirm original app during rollback"));
            }
        }
        for (index, sha) in indexes {
            if !INDEXES.contains(&index.as_str()) {
                return Err(fail("invalid recovery index"));
            }
            let live = base.join(index);
            let old = stage.join(format!("old-{index}"));
            let new = stage.join(format!("new-{index}"));
            if exists(&old)? {
                if committed {
                    index_digest(&old, &snap["indexes"][index]["sha"])?;
                    fs::remove_file(&old)?;
                } else {
                    if exists(&live)? {
                        index_digest(&live, sha)?;
                        move_new(&live, &new)?;
                    }
                    move_new(&old, &live)?;
                }
            }
            if exists(&new)? {
                index_digest(&new, sha)?;
                fs::remove_file(new)?;
            }
        }
        sync_directory(&tx)?;
        fs::remove_dir(&target)?;
        sync_directory(&root)?;
    }
    fs::remove_file(active)?;
    directory(store)?.sync_all()?;
    // Private journal is no longer reachable or required.
    fs::remove_dir_all(work)?;
    Ok(if committed { Recovery::Finalized } else { Recovery::RolledBack })
}
pub(super) fn commit(work: &Path) -> io::Result<()> {
    commit_with_app_move(work, move_new)
}
fn commit_with_app_move(work: &Path, app_move: impl Fn(&Path, &Path) -> io::Result<()>) -> io::Result<()> {
    let store = work
        .parent()
        .ok_or_else(|| fail("missing private job directory"))?;
    let name = safe_work_name(work)?;
    if exists(&store.join("active"))? {
        return Err(fail("previous transaction still active"));
    }
    let snap = read_json(&work.join("snapshot.json")).map_err(|e| fail(&format!("讀取選取快照：{e}")))?;
    let chosen = selected(work, &snap).map_err(|e| fail(&format!("核對所選項目：{e}")))?;
    let root = snapshot_root(&snap).map_err(|e| fail(&format!("驗證備份根目錄：{e}")))?;
    let base = fd_path(&root);
    index_matches(&base, &snap).map_err(|e| fail(&format!("核對原索引：{e}。尚未刪除任何項目")))?;
    for n in &chosen {
        let live = directory(&base.join(n)).and_then(|dir| app_evidence(&dir))
            .map_err(|e| fail(&format!("核對所選應用 {n}：{e}。尚未刪除任何項目")))?;
        if live != snap["apps"][n] {
            return Err(fail(&format!("所選應用 {n} 已變更，尚未刪除任何項目。請重新開啟備份管理")));
        }
    }
    let target = base.join(format!(".speedbackup-delete-{name}"));
    if let Some(expected) = snap.get("primaryStorageId") {
        let trusted = fs::metadata("/sdcard")?;
        verify_primary_directory(&fs::metadata("/storage/self/primary")?, &trusted)?;
        if id(&trusted) != *expected { return Err(fail("primary storage changed since selection")); }
    }
    mkdir(&target).map_err(|e| fail(&format!("建立交易暫存目錄：{e}")))?;
    let tx = directory(&target).map_err(|e| fail(&format!("開啟交易暫存目錄：{e}")))?;
    let stage = fd_path(&tx);
    let mut indexes = Map::new();
    let mut created = Vec::new();
    let mut mixed = Map::new();
    let setup = (|| -> io::Result<()> {
        for entry in fs::read_dir(work.join("after"))? {
            let e = entry?;
            let index = e
                .file_name()
                .into_string()
                .map_err(|_| fail("unknown prepared index"))?;
            if !INDEXES.contains(&index.as_str()) || snap["indexes"].get(&index).is_none() {
                return Err(fail("unexpected index output"));
            }
            let next = stage.join(format!("new-{index}"));
            let original = base.join(&index);
            let old = regular(&original)?;
            let mode = old.metadata()?.mode() & 0o777;
            let dest = OpenOptions::new()
                .create_new(true)
                .write(true)
                .mode(mode)
                .open(&next)?;
            created.push((next.clone(), dest));
            let dest = &mut created.last_mut().expect("just pushed index").1;
            io::copy(&mut regular(&e.path())?, dest).map_err(|e| fail(&format!("複製新索引 {index}：{e}")))?;
            if super::publish_file::auto_preserve(&original)? {
                super::publish_file::preserve_stage(&old, dest, mode).map_err(|e| fail(&format!("保留索引屬性 {index}：{e}")))?;
            }
            dest.sync_all().map_err(|e| fail(&format!("同步新索引 {index}：{e}")))?;
            indexes.insert(index, json!(digest(&next)?));
        }
        for (i, app) in chosen
            .iter()
            .enumerate()
            .filter(|(_, n)| snap["apps"][*n]["mixed"] == true)
        {
            let parked = stage.join(format!("app-{i}"));
            mkdir(&parked)?;
            mixed.insert(app.clone(), id(&directory(&parked)?.metadata()?));
        }
        sync_directory(&tx).map_err(|e| fail(&format!("同步交易目錄：{e}")))?;
        sync_directory(&root).map_err(|e| fail(&format!("同步備份根目錄：{e}")))?;
        let record = json!({"work":name,"dir":id(&tx.metadata()?),"indexes":indexes,"mixed":mixed});
        let intent = work.join("intent");
        write_new(&intent, &serde_json::to_vec(&record)?).map_err(|e| fail(&format!("寫入交易意圖：{e}")))?;
        directory(work)?.sync_all()?;
        move_new(&intent, &store.join("active")).map_err(|e| fail(&format!("發布復原紀錄：{e}")))?;
        directory(store)?.sync_all().map_err(|e| fail(&format!("同步復原紀錄目錄：{e}")))?;
        Ok(())
    })();
    if let Err(e) = setup {
        let cleanup = (|| -> io::Result<()> {
            if exists(&store.join("active"))? {
                return Err(fail("交易紀錄已發布，需重新開啟備份管理完成復原"));
            } else {
                for (path, fd) in &created {
                    if id(&fs::symlink_metadata(path)?) != id(&fd.metadata()?) {
                        return Err(fail("staged index replaced"));
                    }
                    fs::remove_file(path)?;
                }
                for (i, app) in chosen.iter().enumerate() {
                    if mixed.contains_key(app) {
                        fs::remove_dir(stage.join(format!("app-{i}")))?;
                    }
                }
                if id(&fs::symlink_metadata(&target)?) != id(&tx.metadata()?) { return Err(fail("staging directory replaced")); }
                fs::remove_dir(&target)?;
            }
            Ok(())
        })();
        return Err(match cleanup {
            Ok(()) => fail(&format!("準備刪除交易：{e}。已清除暫存，原備份未變更")),
            Err(c) => fail(&format!("準備刪除交易：{e}。清理未完成：{c}")),
        });
    }
    let mut probe_einval = false;
    let apply = (|| -> io::Result<()> {
        index_matches(&base, &snap).map_err(|e| fail(&format!("核對原索引：{e}")))?;
        for (i, n) in chosen.iter().enumerate() {
            let parked = stage.join(format!("app-{i}"));
            let app = &snap["apps"][n];
            if app["mixed"] == true {
                let original = directory(&base.join(n))?;
                let park = directory(&parked)?;
                if id(&original.metadata()?) != app["dir"] || id(&park.metadata()?) != mixed[n] {
                    return Err(fail("mixed backup directory changed"));
                }
                for (file, expected) in object(&app["files"])? {
                    let src = fd_path(&original).join(file);
                    let dst = fd_path(&park).join(file);
                    check_file(&src, expected).map_err(|e| fail(&format!("核對所選檔案 {n}/{file}：{e}")))?;
                    move_new(&src, &dst).map_err(|e| fail(&format!("暫存所選檔案 {n}/{file}：{e}")))?;
                    moved_file(&dst, expected).map_err(|e| fail(&format!("驗證暫存檔案 {n}/{file}：{e}")))?;
                }
                sync_directory(&original).map_err(|e| fail(&format!("同步來源目錄 {n}：{e}")))?;
                sync_directory(&park).map_err(|e| fail(&format!("同步暫存項目 {n}：{e}")))?;
            } else {
                app_move(&base.join(n), &parked).map_err(|e| {
                    probe_einval = e.raw_os_error() == Some(22);
                    fail(&format!("暫存所選應用 {n}：{e}"))
                })?;
                if app_evidence(&directory(&parked)?).map_err(|e| fail(&format!("驗證暫存應用 {n}：{e}")))? != *app {
                    return Err(fail("selected backup was replaced"));
                }
            }
        }
        for (index, sha) in &indexes {
            let old = stage.join(format!("old-{index}"));
            move_new(&base.join(index), &old).map_err(|e| fail(&format!("暫存原索引 {index}：{e}")))?;
            index_digest(&old, &snap["indexes"][index]["sha"]).map_err(|e| fail(&format!("驗證原索引 {index}：{e}")))?;
            move_new(&stage.join(format!("new-{index}")), &base.join(index)).map_err(|e| fail(&format!("發布新索引 {index}：{e}")))?;
            index_digest(&base.join(index), sha).map_err(|e| fail(&format!("驗證新索引 {index}：{e}")))?;
        }
        sync_directory(&tx).map_err(|e| fail(&format!("同步交易目錄：{e}")))?;
        sync_directory(&root).map_err(|e| fail(&format!("同步備份根目錄：{e}")))?;
        write_new(&work.join("committed"), b"1\n").map_err(|e| fail(&format!("寫入提交標記：{e}")))?;
        directory(work)?.sync_all().map_err(|e| fail(&format!("同步提交標記：{e}")))
    })();
    match (apply, recover_active(store)) {
        (Ok(()), Ok(Recovery::Finalized)) => Ok(()),
        (Err(e), Ok(Recovery::RolledBack)) if probe_einval => {
            let report = diagnose_directory_move(&root).unwrap_or_else(|e| format!("probe_error={e}"));
            Err(fail(&format!("刪除失敗：{e}。已還原原備份與索引\nSB_LOCAL_RENAME_DIAG {report}")))
        }
        (Err(e), Ok(Recovery::RolledBack)) => Err(fail(&format!("刪除失敗：{e}。已還原原備份與索引"))),
        (Err(e), Ok(Recovery::Finalized)) => Err(fail(&format!("刪除已提交：{e}。已完成提交後清理"))),
        (Err(e), Err(c)) => Err(fail(&format!("刪除失敗：{e}。復原未完成：{c}"))),
        (Ok(()), Err(c)) => Err(fail(&format!("刪除已提交，收尾失敗：{c}"))),
        (Err(e), Ok(Recovery::NoJournal)) => Err(fail(&format!("刪除失敗：{e}。未找到交易紀錄，無法確認復原結果"))),
        (Ok(()), Ok(Recovery::RolledBack)) => Err(fail("復原時沒有提交標記，已還原原備份與索引")),
        (Ok(()), Ok(Recovery::NoJournal)) => Err(fail("已寫入提交標記，但找不到復原紀錄，無法確認清理結果")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture(tag: &str) -> io::Result<(PathBuf, PathBuf, PathBuf)> {
        let top = std::env::temp_dir().join(format!("sb-manage-{tag}-{}", std::process::id()));
        mkdir(&top)?;
        let root = top.join("Backup_tar_0");
        let store = top.join("private");
        let work = store.join("op.1234abcd");
        mkdir(&root)?;
        mkdir(&store)?;
        mkdir(&work)?;
        for (name, pkg) in [("Keep", "org.keep"), ("Select", "org.selected")] {
            let child = root.join(name);
            mkdir(&child)?;
            write_new(
                &child.join("app_details.json"),
                serde_json::to_string(&json!({"App":{"apk_version":"1","PackageName":pkg}}))?
                    .as_bytes(),
            )?;
            write_new(&child.join("user_de.tar"), b"data-only fixture")?;
        }
        write_new(
            &root.join("appList.txt"),
            b"Keep org.keep\nSelect org.selected\n",
        )?;
        Ok((top, root, work))
    }
    #[test]
    fn directory_einval_rolls_back_before_probing() -> io::Result<()> {
        let (top, root, work) = fixture("rename-probe")?;
        let before = fs::read(root.join("appList.txt"))?;
        plan(&root, &work)?;
        write_new(&work.join("selected.tsv"), b"Keep\torg.keep\nSelect\torg.selected\n")?;
        prepare_lists(&work)?;
        let err = commit_with_app_move(&work, |from, to| {
            if from.ends_with("Select") { Err(io::Error::from_raw_os_error(22)) }
            else { move_new(from, to) }
        }).unwrap_err();
        assert!(err.to_string().contains("已還原原備份與索引\nSB_LOCAL_RENAME_DIAG file_noreplace=0 dir_noreplace=0 dir_plain_reserved=0"));
        assert_eq!(fs::read(root.join("appList.txt"))?, before);
        assert_eq!(fs::read_dir(&root)?.count(), 3);
        for app in ["Keep", "Select"] {
            assert_eq!(fs::read(root.join(app).join("user_de.tar"))?, b"data-only fixture");
        }
        assert_eq!(diagnose_directory_move(&directory(&root)?)?,
                   "file_noreplace=0 dir_noreplace=0 dir_plain_reserved=0");
        assert_eq!(fs::read_dir(&root)?.count(), 3);
        fs::remove_dir_all(top)
    }
    #[test]
    fn data_only_mixed_tree_keeps_foreign_children_and_siblings() -> io::Result<()> {
        let (top, root, work) = fixture("dataonly")?;
        write_new(&root.join("Select/notes.txt"), b"canary")?;
        std::os::unix::fs::symlink(root.join("Keep"), root.join("Select/link"))?;
        plan(&root, &work)?;
        write_new(&work.join("selected.tsv"), b"Select\torg.selected\n")?;
        prepare_lists(&work)?;
        commit(&work)?;
        assert_eq!(fs::read(root.join("Select/notes.txt"))?, b"canary");
        assert!(fs::symlink_metadata(root.join("Select/link"))?.is_symlink());
        assert_eq!(
            fs::read(root.join("Keep/user_de.tar"))?,
            b"data-only fixture"
        );
        assert!(!root.join("Select/app_details.json").exists());
        assert_eq!(fs::read(root.join("appList.txt"))?, b"Keep org.keep\n");
        fs::remove_dir_all(top)
    }
    #[test]
    fn changed_selected_object_and_tampered_choice_are_rejected() -> io::Result<()> {
        let (top, root, work) = fixture("stale")?;
        plan(&root, &work)?;
        write_new(&work.join("selected.tsv"), b"../Keep\torg.keep\n")?;
        assert!(prepare_lists(&work).is_err());
        fs::write(work.join("selected.tsv"), "Select\torg.selected\n")?;
        prepare_lists(&work)?;
        fs::rename(root.join("Select"), root.join("moved"))?;
        std::os::unix::fs::symlink(root.join("Keep"), root.join("Select"))?;
        assert!(commit(&work).is_err());
        assert!(root.join("moved/user_de.tar").is_file());
        assert!(root.join("Keep/user_de.tar").is_file());
        assert!(!work.parent().unwrap().join("active").exists());
        fs::remove_dir_all(top)
    }
    #[test]
    fn missing_volume_defers_only_the_original_scope() -> io::Result<()> {
        let (top, root, work) = fixture("unplug")?;
        plan(&root, &work)?;
        write_new(&work.join("selected.tsv"), b"Select\torg.selected\n")?;
        let tx = root.join(".speedbackup-delete-op.1234abcd");
        mkdir(&tx)?;
        let record = json!({"work":"op.1234abcd","dir":id(&directory(&tx)?.metadata()?),"indexes":{},"mixed":{}});
        let store = work.parent().unwrap();
        write_new(&store.join("active"), &serde_json::to_vec(&record)?)?;
        move_new(&root.join("Select"), &tx.join("app-0"))?;
        let away = top.join("detached");
        fs::rename(&root, &away)?;
        mkdir(&root)?;
        write_new(&root.join("replacement-card"), b"untouched")?;
        let same = vec![root.to_string_lossy().into_owned()];
        let other = vec![top.join("OtherBackup").to_string_lossy().into_owned()];
        guard(store, &[])?;
        guard(store, &other)?;
        assert!(guard(store, &same).is_err());
        assert!(guard(store, &["--exclusive".into()]).is_err());
        assert!(store.join("active").exists());
        assert_eq!(fs::read(root.join("replacement-card"))?, b"untouched");
        fs::rename(&root, top.join("new-card"))?;
        fs::rename(&away, &root)?;
        guard(store, &same)?;
        assert!(!store.join("active").exists());
        assert!(root.join("Select/user_de.tar").is_file());
        fs::remove_dir_all(top)
    }
    #[test]
    fn uncommitted_move_recovers_using_private_journal() -> io::Result<()> {
        let (top, root, work) = fixture("undo")?;
        plan(&root, &work)?;
        write_new(&work.join("selected.tsv"), b"Select\torg.selected\n")?;
        let tx = root.join(".speedbackup-delete-op.1234abcd");
        mkdir(&tx)?;
        let record = json!({"work":"op.1234abcd","dir":id(&directory(&tx)?.metadata()?),"indexes":{},"mixed":{}});
        write_new(
            &work.parent().unwrap().join("active"),
            &serde_json::to_vec(&record)?,
        )?;
        move_new(&root.join("Select"), &tx.join("app-0"))?;
        recover(work.parent().unwrap())?;
        assert_eq!(
            fs::read(root.join("Select/user_de.tar"))?,
            b"data-only fixture"
        );
        assert!(!tx.exists());
        fs::remove_dir_all(top)
    }
    #[test]
    fn reserved_dir_and_file_fallbacks_preserve_no_replace_semantics() -> io::Result<()> {
        let top = std::env::temp_dir().join(format!("sb-manage-fallback-{}", std::process::id()));
        mkdir(&top)?;
        let src_dir = top.join("src_dir");
        mkdir(&src_dir)?;
        write_new(&src_dir.join("payload"), b"dir-body")?;
        let existing_file = top.join("existing_file");
        write_new(&existing_file, b"keep-file")?;
        let existing_dir = top.join("existing_dir");
        mkdir(&existing_dir)?;

        // Directory fallback refuses to overwrite an existing file or directory.
        assert_eq!(
            move_dir_reserved(&src_dir, &existing_file).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        assert_eq!(fs::read(&existing_file)?, b"keep-file");
        assert_eq!(
            move_dir_reserved(&src_dir, &existing_dir).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        // Directory fallback succeeds to a fresh target.
        let dst_dir = top.join("dst_dir");
        move_dir_reserved(&src_dir, &dst_dir)?;
        assert!(!src_dir.exists());
        assert_eq!(fs::read(dst_dir.join("payload"))?, b"dir-body");

        // File fallback refuses to overwrite an existing file or directory.
        let src_file = top.join("src_file");
        write_new(&src_file, b"file-body")?;
        let before_id = id(&fs::symlink_metadata(&src_file)?);
        assert_eq!(
            move_file_fallback(&src_file, &existing_file).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        assert_eq!(fs::read(&existing_file)?, b"keep-file");
        assert_eq!(
            move_file_fallback(&src_file, &existing_dir).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        // File fallback succeeds and preserves (dev, ino).
        let dst_file = top.join("dst_file");
        move_file_fallback(&src_file, &dst_file)?;
        assert!(!src_file.exists());
        assert_eq!(fs::read(&dst_file)?, b"file-body");
        assert_eq!(id(&fs::symlink_metadata(&dst_file)?), before_id);

        // A competing writer and the fallback must never both claim the same name.
        let contested = top.join("contested");
        let barrier = std::sync::Barrier::new(2);
        std::thread::scope(|scope| -> io::Result<()> {
            let writer = scope.spawn(|| {
                barrier.wait();
                write_new(&contested, b"concurrent writer")
            });
            barrier.wait();
            let moved = move_file_fallback(&dst_file, &contested);
            let written = writer.join().unwrap();
            assert_ne!(moved.is_ok(), written.is_ok());
            if written.is_ok() {
                assert_eq!(fs::read(&contested)?, b"concurrent writer");
                assert_eq!(fs::read(&dst_file)?, b"file-body");
            } else {
                assert_eq!(fs::read(&contested)?, b"file-body");
            }
            Ok(())
        })?;
        fs::remove_dir_all(top)
    }
    #[test]
    fn commit_succeeds_with_reserved_dir_fallback() -> io::Result<()> {
        let (top, root, work) = fixture("reserved-commit")?;
        plan(&root, &work)?;
        write_new(&work.join("selected.tsv"), b"Select\torg.selected\n")?;
        prepare_lists(&work)?;
        commit_with_app_move(&work, move_dir_reserved)?;
        assert!(!root.join("Select").exists());
        assert_eq!(fs::read(root.join("Keep/user_de.tar"))?, b"data-only fixture");
        assert_eq!(fs::read(root.join("appList.txt"))?, b"Keep org.keep\n");
        fs::remove_dir_all(top)
    }
}
