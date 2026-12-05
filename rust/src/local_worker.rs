//! Fence a local App worker and compute directory identities in the worker's mount namespace.
use speedbackup_native_rs::{
    event_condition::PathWake, pidfd_open, poll, proc_stat, PollFd, POLLIN,
};
use std::collections::BTreeSet;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufRead, Write};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf};

unsafe extern "C" {
    fn getppid() -> i32;
    fn getpgrp() -> i32;
    fn getpgid(pid: i32) -> i32;
    fn setpgid(pid: i32, group: i32) -> i32;
    fn flock(fd: i32, operation: i32) -> i32;
}

fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn number(text: &str) -> io::Result<i32> {
    text.parse().map_err(|_| invalid())
}
fn fd(pid: i32) -> io::Result<OwnedFd> {
    Ok(unsafe { OwnedFd::from_raw_fd(pidfd_open(pid)?) })
}
fn stat(pid: i32) -> io::Result<String> {
    Ok(String::from_utf8_lossy(&fs::read(format!("/proc/{pid}/stat"))?).into_owned())
}
fn gone(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::NotFound || e.raw_os_error() == Some(3)
}
fn checked_event(fds: &mut [PollFd], timeout: i32) -> io::Result<()> {
    loop {
        let rc = unsafe { poll(fds.as_mut_ptr(), fds.len() as _, timeout) };
        if rc >= 0 {
            return Ok(());
        }
        let e = io::Error::last_os_error();
        if e.kind() != io::ErrorKind::Interrupted {
            return Err(e);
        }
    }
}
fn interest(fd: i32) -> PollFd {
    PollFd {
        fd,
        events: POLLIN,
        revents: 0,
    }
}

fn group_of(s: &str) -> Option<i32> {
    proc_stat::field(s, 2).and_then(|g| number(g).ok())
}

fn pending(job: &Path, group: i32, pid: Option<i32>, reason: &str) -> io::Error {
    let record = pid.and_then(|p| stat(p).ok()).unwrap_or_default();
    let state = proc_stat::field(&record, 0).unwrap_or("-");
    let started = proc_stat::starttime(&record).unwrap_or("-");
    let message = format!("LOCAL_WORKER_FENCE_PENDING job={} group={group} pid={} start={started} state={state} reason={reason}\n",
        job.file_name().unwrap_or_default().to_string_lossy(), pid.unwrap_or(0));
    let path = job.join(".local-worker-pending");
    if fs::read_to_string(&path).ok().as_ref() != Some(&message) {
        eprint!("{message}");
        if let Ok(mut log) = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .mode(0o600)
            .custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE)
            .open(path)
        {
            let _ = log.write_all(message.as_bytes());
        }
    }
    io::ErrorKind::WouldBlock.into()
}

// The original watcher is a member of the worker group and pins its numeric
// ID. A replacement may only acquire that authority through a living member
// holding this job's private FD. Without a witness, only marked processes
// may be signalled; an unproven remaining group keeps the result pending.
fn stop_members(group: i32, members: &File, mut anchored: bool, job: &Path) -> io::Result<bool> {
    let me = std::process::id() as i32;
    let mut found = false;
    let marker = members.metadata()?;
    let marked = |pid: i32| {
        fs::metadata(format!("/proc/{pid}/fd/9"))
            .is_ok_and(|f| f.dev() == marker.dev() && f.ino() == marker.ino())
    };
    loop {
        // mksh and its child tools inherit this shared open-file description.
        // A helper that opens another process group is still fenced by the lease.
        let lease_blocked = if unsafe { flock(members.as_raw_fd(), 2 | 4) } == 0 {
            false
        } else {
            let e = io::Error::last_os_error();
            if e.kind() != io::ErrorKind::WouldBlock {
                return Err(e);
            }
            true
        };
        let mut victims = Vec::new();
        let mut unproven = None;
        for entry in fs::read_dir("/proc")? {
            let name = entry?.file_name();
            let Some(pid) = name.to_str().and_then(|s| s.parse::<i32>().ok()) else {
                continue;
            };
            if pid <= 1 || pid == me {
                continue;
            }
            let mut pg = unsafe { getpgid(pid) };
            if pg < 0 {
                let error = io::Error::last_os_error();
                if gone(&error) {
                    continue;
                }
                // Some vendor policies restrict getpgid for unrelated domains
                // but expose their ordinary proc stat record.
                pg = match stat(pid) {
                    Ok(s) => group_of(&s).ok_or_else(invalid)?,
                    Err(e) if gone(&e) => continue,
                    Err(_) => return Err(error),
                };
            }
            if (group <= 1 || pg != group) && !(lease_blocked && marked(pid)) {
                continue;
            }
            let belongs = |s: &str, anchored: bool| {
                !matches!(proc_stat::field(s, 0), Some("Z" | "X"))
                    && (anchored && group_of(s) == Some(group) || lease_blocked && marked(pid))
            };
            let s = match stat(pid) {
                Ok(s) => s,
                Err(e) if gone(&e) => continue,
                Err(e) => return Err(e),
            };
            if !anchored
                && group > 1
                && group_of(&s) == Some(group)
                && !matches!(proc_stat::field(&s, 0), Some("Z" | "X"))
            {
                unproven.get_or_insert(pid);
            }
            if !belongs(&s, anchored) {
                continue;
            }
            let pinned = match fd(pid) {
                Ok(f) => f,
                Err(e) if gone(&e) => continue,
                Err(e) => return Err(e),
            };
            let s = match stat(pid) {
                Ok(s) => s,
                Err(e) if gone(&e) => continue,
                Err(e) => return Err(e),
            };
            if !belongs(&s, anchored) {
                continue;
            }
            if !anchored
                && group > 1
                && group_of(&s) == Some(group)
                && marked(pid)
                && unsafe { setpgid(0, group) } == 0
            {
                let mut witness = [interest(pinned.as_raw_fd())];
                checked_event(&mut witness, 0)?;
                if witness[0].revents != 0
                    || !marked(pid)
                    || !stat(pid).is_ok_and(|s| group_of(&s) == Some(group))
                {
                    return Err(io::ErrorKind::WouldBlock.into());
                }
                anchored = true;
            }
            let rc = unsafe {
                speedbackup_native_rs::syscall(
                    424,
                    pinned.as_raw_fd(),
                    9i32,
                    std::ptr::null::<u8>(),
                    0i32,
                )
            };
            if rc != 0 {
                let e = io::Error::last_os_error();
                if !gone(&e) {
                    return Err(e);
                }
            }
            victims.push((pid, pinned));
        }
        if victims.is_empty() {
            if lease_blocked || !anchored && unproven.is_some() {
                return Err(pending(
                    job,
                    group,
                    unproven,
                    if lease_blocked {
                        "lease-held"
                    } else {
                        "unproven-group"
                    },
                ));
            }
            return Ok(found);
        }
        found = true;
        for (pid, victim) in victims {
            let mut event = [interest(victim.as_raw_fd())];
            checked_event(&mut event, 2000)?;
            if event[0].revents == 0 {
                return Err(pending(job, group, Some(pid), "kill-pending"));
            }
        }
    }
}

fn watch(parent: i32, worker: i32, start: &str, job: &Path) -> io::Result<i32> {
    if parent <= 1 || worker <= 1 || unsafe { getppid() } != parent {
        return Err(invalid());
    }
    let owner = fd(parent)?;
    let work = fd(worker)?;
    if unsafe {
        speedbackup_native_rs::syscall(424, work.as_raw_fd(), 0i32, std::ptr::null::<u8>(), 0i32)
    } != 0
    {
        return Err(io::Error::last_os_error());
    }
    let details = stat(worker)?;
    if proc_stat::field(&details, 1).and_then(|v| number(v).ok()) != Some(parent)
        || proc_stat::field(&details, 2).and_then(|v| number(v).ok()) != Some(worker)
        || proc_stat::starttime(&details) != Some(start)
        || unsafe { getpgrp() } == worker
    {
        return Err(invalid());
    }
    let pool = job.parent().ok_or_else(invalid)?;
    let run = pool.parent().ok_or_else(invalid)?;
    let leader = number(fs::read_to_string(run.join("owner.pid"))?.trim())?;
    if leader <= 1 {
        return Err(invalid());
    }
    let leader_fd = fd(leader)?;
    let saved = fs::read_to_string(run.join("owner.identity"))?;
    let (boot, leader_start) = saved.trim().split_once(':').ok_or_else(invalid)?;
    if proc_stat::starttime(&stat(leader)?) != Some(leader_start)
        || fs::read_to_string("/proc/sys/kernel/random/boot_id")?.trim() != boot
    {
        return Err(io::Error::other("operation owner identity changed"));
    }
    let lease = File::open(pool.join("fence"))?;
    let members = File::open(job.join("members"))?;
    if speedbackup_native_rs::event_condition::path_pid(
        &job.join("armed"),
        "exists",
        worker,
        start,
        std::time::Duration::from_secs(5),
    ) != 0
    {
        return Err(invalid());
    }
    let marker = members.metadata()?;
    let worker_marker = fs::metadata(format!("/proc/{worker}/fd/9"))?;
    if !marker.is_file()
        || marker.nlink() != 1
        || marker.dev() != worker_marker.dev()
        || marker.ino() != worker_marker.ino()
    {
        return Err(invalid());
    }
    if unsafe { flock(lease.as_raw_fd(), 1) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let cancel = pool.join("cancel");
    let mut wake = PathWake::new(&[&cancel]);
    if wake.fd().is_none() {
        return Err(invalid());
    }
    if unsafe { setpgid(0, worker) } != 0 {
        return Err(io::Error::last_os_error());
    }
    if !cancel.exists() && unsafe { getppid() } == parent {
        writeln!(
            OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(job.join("ready.new"))?,
            "worker={worker} start={start} watcher={}",
            std::process::id()
        )?;
        // Check both pinned owners at the last point before admission. Death
        // just after the rename is an active-job cancellation handled below.
        let mut owners = [interest(owner.as_raw_fd()), interest(leader_fd.as_raw_fd())];
        checked_event(&mut owners, 0)?;
        if !cancel.exists()
            && owners.iter().all(|p| p.revents == 0)
            && unsafe { getppid() } == parent
        {
            fs::rename(job.join("ready.new"), job.join("ready"))?;
        }
    }
    let ended = loop {
        if cancel.exists() {
            break false;
        }
        let mut fds = [
            interest(owner.as_raw_fd()),
            interest(work.as_raw_fd()),
            interest(wake.fd().ok_or_else(invalid)?),
            interest(leader_fd.as_raw_fd()),
        ];
        checked_event(&mut fds, -1)?;
        if fds[0].revents != 0 || fds[3].revents != 0 {
            // The batch shell can itself be a subshell of the operation owner.
            // Prevent new admissions even when that intermediate shell survives.
            let _ = OpenOptions::new()
                .write(true)
                .create(true)
                .truncate(false)
                .mode(0o600)
                .open(&cancel);
            break false;
        }
        if fds[1].revents != 0 {
            break true;
        }
        if fds[2].revents != 0 {
            wake.drain();
        }
    };
    let stray = stop_members(worker, &members, true, job)?;
    fs::remove_file(job.join("members"))?;
    Ok(if ended && !stray && job.join("returned").is_file() {
        0
    } else {
        125
    })
}

fn rescue(job: &Path) -> io::Result<i32> {
    let pool = job.parent().ok_or_else(invalid)?;
    let run = pool.parent().ok_or_else(invalid)?;
    if !matches!(
        pool.file_name().and_then(|name| name.to_str()),
        Some("local-backup" | "local-restore")
    ) || !job
        .file_name()
        .and_then(|name| name.to_str())
        .is_some_and(|v| !v.is_empty() && v.bytes().all(|b| b.is_ascii_digit()))
    {
        return Err(invalid());
    }
    for dir in [job, pool, run] {
        let meta = fs::symlink_metadata(dir)?;
        if !meta.is_dir() || meta.uid() != 0 || meta.mode() & 0o077 != 0 {
            return Err(invalid());
        }
    }
    let path = job.join("members");
    let file = match OpenOptions::new()
        .read(true)
        .custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE)
        .open(&path)
    {
        Ok(file) => file,
        Err(e) if gone(&e) => return Ok(0),
        Err(e) => return Err(e),
    };
    let meta = file.metadata()?;
    if !meta.is_file() || meta.uid() != 0 || meta.nlink() != 1 || meta.mode() & 0o077 != 0 {
        return Err(invalid());
    }
    let identity = fs::read_to_string(run.join("owner.identity"))?;
    let (old_boot, start) = identity.trim().split_once(':').ok_or_else(invalid)?;
    let boot = fs::read_to_string("/proc/sys/kernel/random/boot_id")?;
    let valid_boot = |text: &str| {
        text.len() == 36
            && text.bytes().enumerate().all(|(i, b)| {
                if matches!(i, 8 | 13 | 18 | 23) {
                    b == b'-'
                } else {
                    b.is_ascii_hexdigit()
                }
            })
    };
    if !valid_boot(old_boot) || !valid_boot(boot.trim()) || start.parse::<u64>().is_err() {
        return Err(invalid());
    }
    if old_boot != boot.trim() {
        // No process or open file description survives a reboot. Never use
        // a previous boot's group ID to inspect or signal a current worker.
        if unsafe { flock(file.as_raw_fd(), 2 | 4) } != 0 {
            let e = io::Error::last_os_error();
            if e.kind() == io::ErrorKind::WouldBlock {
                return Ok(75);
            }
            return Err(e);
        }
        fs::remove_file(path)?;
        return Ok(0);
    }
    // No callback can start before the watcher atomically publishes ready.
    let group = match fs::read_to_string(job.join("ready")) {
        Err(e) if gone(&e) => 0,
        Err(e) => return Err(e),
        Ok(receipt) => {
            let mut f = receipt.split_ascii_whitespace();
            let pid = number(
                f.next()
                    .and_then(|s| s.strip_prefix("worker="))
                    .ok_or_else(invalid)?,
            )?;
            let start = f
                .next()
                .and_then(|s| s.strip_prefix("start="))
                .ok_or_else(invalid)?;
            if pid <= 1 || start.parse::<u64>().is_err() {
                return Err(invalid());
            }
            // Linux can reuse the leader's PID only after the original group
            // no longer references that ID. Never act on its replacement.
            if stat(pid).is_ok_and(|s| proc_stat::starttime(&s) != Some(start)) {
                0
            } else {
                pid
            }
        }
    };
    match stop_members(group, &file, false, job) {
        Ok(_) => {
            fs::remove_file(path)?;
            Ok(0)
        }
        Err(e) if e.kind() == io::ErrorKind::WouldBlock => Ok(75),
        Err(e) => Err(e),
    }
}

// Wait for any original watcher child. An already exited/reaped PID is ready.
fn wait_any(args: &[String]) -> io::Result<i32> {
    if args.is_empty() || args.len() > 3 {
        return Err(invalid());
    }
    let mut descriptors = Vec::new();
    for arg in args {
        let (pid, start) = arg.split_once(':').ok_or_else(invalid)?;
        let pid = number(pid)?;
        if pid <= 1 {
            return Err(invalid());
        }
        let pinned = match fd(pid) {
            Ok(f) => f,
            Err(e) if gone(&e) => return Ok(0),
            Err(e) => return Err(e),
        };
        let current = match stat(pid) {
            Ok(s) => s,
            Err(e) if gone(&e) => return Ok(0),
            Err(e) => return Err(e),
        };
        if proc_stat::starttime(&current) != Some(start)
            || proc_stat::field(&current, 1).and_then(|p| number(p).ok())
                != Some(unsafe { getppid() })
        {
            return Ok(0);
        }
        descriptors.push(pinned);
    }
    let mut events: Vec<_> = descriptors
        .iter()
        .map(|f| interest(f.as_raw_fd()))
        .collect();
    checked_event(&mut events, -1)?;
    Ok(0)
}

fn unescape(text: &str) -> String {
    text.replace("\\040", " ")
        .replace("\\011", "\t")
        .replace("\\012", "\n")
        .replace("\\134", "\\")
}
fn storage_bases(paths: &[&Path]) -> BTreeSet<PathBuf> {
    let mut bases = BTreeSet::new();
    for &path in paths {
        bases.insert(path.to_owned());
        if let Ok(canonical) = fs::canonicalize(path) {
            bases.insert(canonical);
        }
    }
    bases
}

fn key(
    path: &Path,
    mounts: &str,
    bases: &BTreeSet<PathBuf>,
    keys: &mut BTreeSet<String>,
) -> io::Result<()> {
    if !path.is_absolute()
        || path == Path::new("/")
        || path.components().any(|c| c == Component::ParentDir)
    {
        return Err(invalid());
    }
    let mut ancestor = path;
    let mut missing = Vec::new();
    let canonical = loop {
        match fs::canonicalize(ancestor) {
            Ok(p) => break p,
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                if fs::symlink_metadata(ancestor).is_ok() {
                    return Err(invalid());
                }
                missing.push(ancestor.file_name().ok_or_else(invalid)?);
                ancestor = ancestor.parent().ok_or_else(invalid)?;
            }
            Err(e) => return Err(e),
        }
    };
    let meta = fs::metadata(&canonical)?;
    if !meta.is_dir() {
        return Err(invalid());
    }
    if missing.is_empty() {
        keys.insert(format!("i/{}/{}", meta.dev(), meta.ino()));
    }
    let mut full = canonical;
    full.extend(missing.into_iter().rev());
    let mut deepest = 0;
    let mut physical_keys = BTreeSet::new();
    for line in mounts.lines() {
        let mut fields = line.split_ascii_whitespace().skip(2);
        let dev = fields.next().ok_or_else(invalid)?;
        let root = fields.next().ok_or_else(invalid)?;
        let mount = PathBuf::from(unescape(fields.next().ok_or_else(invalid)?));
        if mount != full && mount.starts_with(&full) {
            return Err(invalid());
        }
        if let Ok(relative) = full.strip_prefix(&mount) {
            let length = mount.as_os_str().len();
            if length > deepest {
                physical_keys.clear();
                deepest = length;
            }
            // Overmount records can describe different roots for one mount
            // point. Reserve all equally specific mappings regardless of order.
            if length == deepest {
                physical_keys.insert(path_key(
                    format!("p/{dev}"),
                    &PathBuf::from(unescape(root)).join(relative),
                )?);
            }
        }
    }
    if physical_keys.is_empty() {
        return Err(invalid());
    }
    keys.extend(physical_keys);
    // Android's emulated storage and its underlying private media directory
    // expose the same files through different filesystems and inode numbers.
    for base in bases {
        if let Ok(relative) = full.strip_prefix(base) {
            keys.insert(path_key("emulated".into(), relative)?);
        }
    }
    Ok(())
}

// APK packing globs the immediate directory only. Its inode matches a shared
// parent (including bind aliases) without locking unrelated subdirectories.
fn apk_parent_key(path: &Path) -> io::Result<String> {
    if !path.is_absolute()
        || path == Path::new("/")
        || path.components().any(|c| c == Component::ParentDir)
    {
        return Err(invalid());
    }
    let dir = fs::metadata(path)?;
    if !dir.is_dir() {
        return Err(invalid());
    }
    Ok(format!("i/{}/{}", dir.dev(), dir.ino()))
}

fn path_key(mut result: String, path: &Path) -> io::Result<String> {
    for component in path.components() {
        if let Component::Normal(c) = component {
            result.push('/');
            // Conservative case folding is required on emulated storage and FAT.
            for b in c.to_str().ok_or_else(invalid)?.to_lowercase().bytes() {
                use std::fmt::Write as _;
                write!(&mut result, "{b:02x}").map_err(|_| invalid())?;
            }
        }
    }
    Ok(result)
}

pub fn run(args: &[String]) -> i32 {
    let result = (|| -> io::Result<i32> {
        match args {
            [cmd, parent, pid, start, dir] if cmd == "local-worker-watch" => {
                watch(number(parent)?, number(pid)?, start, Path::new(dir))
            }
            [cmd, rest @ ..] if cmd == "local-worker-any" => wait_any(rest),
            [cmd, dir] if cmd == "local-worker-rescue" => rescue(Path::new(dir)),
            [cmd, dest] if cmd == "local-worker-keys" => {
                let mounts = fs::read_to_string("/proc/self/mountinfo")?;
                let mut keys = BTreeSet::new();
                let bases =
                    storage_bases(&[Path::new("/storage/emulated"), Path::new("/data/media")]);
                key(Path::new(dest), &mounts, &bases, &mut keys)?;
                for entry in io::stdin().lock().lines() {
                    let path = entry?;
                    if let Some(parent) = path.strip_prefix("apk-parent\t") {
                        keys.insert(apk_parent_key(Path::new(parent))?);
                    } else if !path.is_empty() {
                        key(Path::new(&path), &mounts, &bases, &mut keys)?;
                    }
                }
                for k in keys {
                    writeln!(io::stdout().lock(), "{k}")?;
                }
                Ok(0)
            }
            _ => Err(invalid()),
        }
    })();
    result.unwrap_or_else(|e| {
        eprintln!("local worker: {e}");
        125
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn bind_aliases_missing_leaves_and_symlinks_share_keys() {
        let dir = std::env::temp_dir().join(format!("sb-pool-keys-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let root = fs::canonicalize(&dir).unwrap();
        for leaf in ["first", "second"] {
            fs::create_dir(root.join(leaf)).unwrap();
        }
        symlink(root.join("first"), root.join("link")).unwrap();
        let first_apk_parent = apk_parent_key(&root.join("first")).unwrap();
        assert_eq!(first_apk_parent, apk_parent_key(&root.join("link")).unwrap());
        assert_ne!(first_apk_parent, apk_parent_key(&root).unwrap());
        assert!(apk_parent_key(&root.join("missing")).is_err());
        let mount = |id: u32, name: &str| {
            format!(
                "{id} 1 2:3 /same {} rw - test disk rw\n",
                root.join(name).display()
            )
        };
        let mounts = format!("{}{}", mount(10, "first"), mount(11, "second"));
        let keys_for = |name: &str| {
            let mut keys = BTreeSet::new();
            key(&root.join(name), &mounts, &BTreeSet::new(), &mut keys).unwrap();
            keys
        };
        assert_eq!(keys_for("first/Folder/New"), keys_for("second/folder/new"));
        assert_eq!(keys_for("link/missing"), keys_for("first/missing"));
        assert_ne!(keys_for("first/foo"), keys_for("first/foobar"));
        let nested = format!("{mounts}{}", mount(12, "first/subdir"));
        assert!(key(
            &root.join("first"),
            &nested,
            &BTreeSet::new(),
            &mut BTreeSet::new()
        )
        .is_err());
        let alternate = mount(15, "first").replace("2:3 /same", "99:7 /alternate");
        let stacked = format!("{mounts}{alternate}");
        let reversed = format!("{alternate}{mounts}");
        let mut original_order = BTreeSet::new();
        let mut reversed_order = BTreeSet::new();
        let missing = root.join("first/new");
        key(&missing, &stacked, &BTreeSet::new(), &mut original_order).unwrap();
        key(&missing, &reversed, &BTreeSet::new(), &mut reversed_order).unwrap();
        assert_eq!(original_order, reversed_order);
        assert_eq!(original_order.len(), 2);
        let view = root.join("link");
        let private = root.join("second");
        let bases = storage_bases(&[&view, &private]);
        let distinct = format!(
            "{}{}",
            mount(10, "first"),
            mount(11, "second").replace("2:3 /same", "17:9 /media")
        );
        let mut first_view = BTreeSet::new();
        let mut second_view = BTreeSet::new();
        key(&view.join("0/Foo"), &distinct, &bases, &mut first_view).unwrap();
        key(&private.join("0/foo"), &distinct, &bases, &mut second_view).unwrap();
        assert!(first_view
            .intersection(&second_view)
            .any(|k| k.starts_with("emulated/")));
        fs::remove_dir_all(dir).unwrap();
    }
}
