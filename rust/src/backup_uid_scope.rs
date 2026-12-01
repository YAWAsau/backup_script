//! Backup scopes belong to the daemon, not an archive worker or the APK.
//! A UID hold has its own crash guardian; the on-disk record is committed
//! before writing the kernel control and names the exact cgroup inode.
use super::*;
use std::collections::{HashMap, HashSet};
use std::os::fd::OwnedFd;
use std::os::unix::fs::FileExt;
use std::os::unix::process::CommandExt;
use std::process::{Command, Stdio};

#[derive(Clone, Debug, PartialEq, Eq)]
struct Lease {
    user: i32,
    uid: i32,
    token: i32,
    pkg: String,
    daemon: i32,
    daemon_start: u64,
    owner: i32,
    owner_start: u64,
    dev: u64,
    ino: u64,
    boot: String,
    layout: &'static str,
}

fn app_uid(user: i32, uid: i32) -> bool {
    user >= 0 && uid / 100000 == user && (10000..=19999).contains(&(uid % 100000))
}
fn uid_path(layout: &str, uid: i32) -> PathBuf {
    let base = Path::new("/sys/fs/cgroup");
    let parent = if layout == "root" {
        base.to_owned()
    } else {
        base.join(layout)
    };
    parent.join(format!("uid_{uid}"))
}
fn valid_package(pkg: &str) -> bool {
    is_valid_pkg_name(pkg) && pkg.split('.').all(|component| !component.is_empty())
}
fn valid_nonce(n: &str) -> bool {
    !n.is_empty()
        && n.len() <= 64
        && n.bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"_-".contains(&c))
}
fn boot_id() -> io::Result<String> {
    let text = fs::read_to_string("/proc/sys/kernel/random/boot_id")?;
    let id = text.trim();
    if id.len() != 36 || !id.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
        return Err(invalid());
    }
    Ok(id.to_owned())
}
impl Lease {
    fn path(&self) -> PathBuf {
        uid_path(self.layout, self.uid)
    }
    fn journal(&self, root: &Path) -> PathBuf {
        root.join(format!(".cgroup_leases/uid-{}.hold", self.uid))
    }
    fn intent(&self, root: &Path) -> PathBuf {
        root.join(format!(
            ".cgroup_leases/uid-{}-{}-{}.intent",
            self.uid, self.daemon, self.token
        ))
    }
    fn encode(&self) -> String {
        format!(
            "2 {} {} {} {} {} {} {} {} {} {} {} {}\n",
            self.user,
            self.uid,
            self.token,
            self.pkg,
            self.daemon,
            self.daemon_start,
            self.owner,
            self.owner_start,
            self.dev,
            self.ino,
            self.boot,
            self.layout
        )
    }
    fn decode(text: &str) -> io::Result<Self> {
        let a: Vec<_> = text.split_whitespace().collect();
        let (layout, fields) = match a.as_slice() {
            ["1", fields @ ..] => ("apps", fields),
            ["2", fields @ .., "apps"] => ("apps", fields),
            ["2", fields @ .., "root"] => ("root", fields),
            ["2", fields @ .., "app"] => ("app", fields),
            _ => return Err(invalid()),
        };
        let [user, uid, token, pkg, daemon, ds, owner, os, dev, ino, boot] = fields else {
            return Err(invalid());
        };
        let i = |s: &str| s.parse::<i32>().map_err(|_| invalid());
        let n = |s: &str| s.parse::<u64>().map_err(|_| invalid());
        let out = Self {
            layout,
            user: i(user)?,
            uid: i(uid)?,
            token: i(token)?,
            pkg: pkg.to_string(),
            daemon: i(daemon)?,
            daemon_start: n(ds)?,
            owner: i(owner)?,
            owner_start: n(os)?,
            dev: n(dev)?,
            ino: n(ino)?,
            boot: boot.to_string(),
        };
        if !app_uid(out.user, out.uid)
            || !valid_package(&out.pkg)
            || out.token < 0
            || out.daemon < 2
            || out.owner < 2
            || out.daemon_start == 0
            || out.owner_start == 0
            || out.ino == 0
            || boot.len() != 36
            || !boot.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-')
        {
            return Err(invalid());
        }
        Ok(out)
    }
    fn current(&self, root: &Path) -> io::Result<Option<Self>> {
        match read_lease(&self.journal(root)) {
            Ok(v) => Ok(Some(v)),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e),
        }
    }
    fn persist(&self, root: &Path) -> io::Result<()> {
        let dst = self.intent(root);
        let dir = dst.parent().ok_or_else(invalid)?;
        let _lock = journal_lock(dir)?;
        if self.current(root)?.is_some() {
            return Err(invalid());
        }
        let tmp = dir.join(format!(
            ".uid-{}-{}-{}-{}.tmp",
            self.uid, self.daemon, self.daemon_start, self.token
        ));
        let mut f = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(O_NOFOLLOW_NATIVE)
            .open(&tmp)?;
        f.write_all(self.encode().as_bytes())?;
        f.sync_all()?;
        fs::rename(&tmp, &dst)?;
        sync_dir(dir)
    }
    fn same_inode(&self, f: &File) -> io::Result<bool> {
        let m = f.metadata()?;
        Ok(m.dev() == self.dev && m.ino() == self.ino)
    }
}
fn read_lease(path: &Path) -> io::Result<Lease> {
    let mut f = fs::OpenOptions::new()
        .read(true)
        .custom_flags(O_NOFOLLOW_NATIVE)
        .open(path)?;
    let m = f.metadata()?;
    if !m.is_file() || m.uid() != 0 || m.nlink() != 1 || m.mode() & 0o077 != 0 || m.len() > 1024 {
        return Err(invalid());
    }
    let mut text = String::new();
    f.read_to_string(&mut text)?;
    let r = Lease::decode(&text)?;
    if path.file_name() != r.journal(Path::new("/")).file_name()
        && path.file_name() != r.intent(Path::new("/")).file_name()
    {
        return Err(invalid());
    }
    Ok(r)
}
fn control(group: &Path) -> io::Result<File> {
    if group.canonicalize()? != group {
        return Err(invalid());
    }
    let path = group.join("cgroup.freeze");
    if !valid_thaw_control(path.to_str().ok_or_else(invalid)?, true) {
        return Err(invalid());
    }
    fs::OpenOptions::new()
        .read(true)
        .write(true)
        .custom_flags(O_NOFOLLOW_NATIVE)
        .open(path)
}
fn bit(f: &File) -> io::Result<u8> {
    let mut b = [0u8; 16];
    let n = f.read_at(&mut b, 0)?;
    match &b[..n] {
        b"0" | b"0\n" => Ok(0),
        b"1" | b"1\n" => Ok(1),
        _ => Err(invalid()),
    }
}
fn set_bit(f: &File, value: u8) -> io::Result<()> {
    let text = if value == 1 { b"1\n" } else { b"0\n" };
    if f.write_at(text, 0)? != text.len() || bit(f)? != value {
        return Err(invalid());
    }
    Ok(())
}
fn release(root: &Path, lease: &Lease, pinned: Option<&File>) -> io::Result<()> {
    release_inner(root, lease, pinned, false)
}

fn release_inner(root: &Path, lease: &Lease, pinned: Option<&File>, normal_end: bool) -> io::Result<()> {
    let dir = root.join(".cgroup_leases");
    let _lock = journal_lock(&dir)?;
    if lease.current(root)?.as_ref() != Some(lease) {
        return Ok(());
    }
    if boot_id()? == lease.boot {
        match control(&lease.path()) {
            Ok(current) => {
                // If the original group was removed and recreated, only the
                // replacement survives and it must never receive a thaw.
                if lease.same_inode(&current)? {
                    let f = pinned.unwrap_or(&current);
                    if !lease.same_inode(f)? {
                        return Err(invalid());
                    }
                    if bit(f)? != 0 {
                        set_bit(f, 0)?;
                        if normal_end {
                            // Single-threaded daemon dispatch excludes leaf event
                            // handling here. Only a successful write to our exact
                            // parent disarms leaf watches; failed writes leave them armed.
                            disarm_released_descendants(&dir, lease)?;
                        }
                    }
                }
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound && !lease.path().exists() => {}
            Err(e) => return Err(e),
        }
    }
    fs::remove_file(lease.journal(root))?;
    sync_dir(&dir)
}

fn owns_descendant(lease: &Lease, record: &Record) -> bool {
    let group = lease.path();
    record.uid == lease.uid
        && record.owner == lease.owner && record.owner_start == lease.owner_start
        && record.daemon == lease.daemon && record.daemon_start == lease.daemon_start
        && record.process.split(':').next() == Some(lease.pkg.as_str())
        && Path::new(&record.path).parent().is_some_and(|leaf| leaf != group && leaf.starts_with(&group))
}

// Caller still holds the journal lock across kernel release and journal handoff.
fn disarm_released_descendants(dir: &Path, lease: &Lease) -> io::Result<()> {
    // Invalidate the in-memory watch list even if writing one record fails.
    dirty();
    for file in lease_paths(dir)? {
        let mut record = read_record(&file)?;
        if record.stopping || !owns_descendant(lease, &record) {
            continue;
        }
        // Keep the owning worker identity and the exact control inode. Recovery
        // still restores these endpoints if the normal THAW_BATCH never comes.
        record.stopping = true;
        persist_record(dir, &record)?;
    }
    Ok(())
}

// PM certifies the UID's package mapping. Verify the current process tree
// independently before acquiring it. Isolated/out-of-tree services must not
// silently be included in an exclusive UID guarantee.
fn package_contained(pkg: &str, user: i32, uid: i32, group: &Path) -> io::Result<bool> {
    let mut from_proc = HashSet::new();
    for ent in fs::read_dir("/proc")? {
        let ent = ent?;
        let Some(pid) = ent.file_name().to_str().and_then(|s| s.parse::<i32>().ok()) else {
            continue;
        };
        let actual = parse_status_uid_c(pid);
        if actual == uid + 10000 {
            return Ok(false);
        }
        if actual < 0 || actual / 100000 != user {
            continue;
        }
        let name = read_cmdline_c(pid, 512).unwrap_or_default();
        let target = is_package_process_name(&name, pkg);
        if actual != uid && !target {
            continue;
        }
        let Some(start) = read_proc_start_time(pid) else {
            return Ok(false);
        };
        // PM certified this UID as exclusive. Custom-named services belong to
        // the hold only when both kernel views agree on UID and membership.
        if actual != uid
            || !cg_v2_dir_for_pid(pid).is_some_and(|d| d.starts_with(group))
            || !same_process(pid, start)
        {
            return Ok(false);
        }
        from_proc.insert((pid, start));
    }
    if from_proc.is_empty() {
        return Ok(false);
    }
    let mut dirs = vec![group.to_owned()];
    for entry in fs::read_dir(group)? {
        let e = entry?;
        if !e.file_type()?.is_dir() {
            continue;
        }
        let name = e.file_name();
        let s = name.to_str().ok_or_else(invalid)?;
        if !s
            .strip_prefix("pid_")
            .is_some_and(|n| !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()))
        {
            return Ok(false);
        }
        dirs.push(e.path());
    }
    for d in dirs {
        // Only a removed PID leaf with its parent still mounted is a normal
        // membership race. Missing controls on an existing group stay errors.
        let vanished_leaf = |e: &io::Error| d != group && e.kind() == io::ErrorKind::NotFound
            && matches!(fs::symlink_metadata(&d), Err(m) if m.kind() == io::ErrorKind::NotFound)
            && fs::metadata(group).is_ok_and(|m| m.is_dir());
        if d != group {
            let entries = match fs::read_dir(&d) {
                Err(e) if vanished_leaf(&e) => return Ok(false),
                result => result?,
            };
            for entry in entries {
                if entry?.file_type()?.is_dir() { return Ok(false); }
            }
        }
        let members = match fs::read_to_string(d.join("cgroup.procs")) {
            Err(e) if vanished_leaf(&e) => return Ok(false),
            result => result?,
        };
        for member in members.split_whitespace() {
            let pid = member.parse::<i32>().map_err(|_| invalid())?;
            let Some(start) = read_proc_start_time(pid) else {
                return Ok(false);
            };
            if !from_proc.remove(&(pid, start))
                || parse_status_uid_c(pid) != uid
                || cg_v2_dir_for_pid(pid).as_ref() != Some(&d)
                || !same_process(pid, start)
            {
                return Ok(false);
            }
        }
    }
    // Membership churn (including a PID moving out between the two views)
    // cannot be used to admit a hold or certify an in-flight read.
    Ok(from_proc.is_empty())
}

fn generation_path(root: &Path, user: i32, pkg: &str) -> PathBuf {
    root.join(format!(".cgroup_leases/epoch-{user}-{pkg}"))
}
pub(super) fn note_breach(root: &Path, user: i32, pkg: &str) -> io::Result<()> {
    if !valid_package(pkg) {
        return Err(invalid());
    }
    // One atomic append per observed breach, including events raised by
    // native freeze workers. Read-window cursors use the file length.
    let mut f = fs::OpenOptions::new()
        .append(true)
        .create(true)
        .mode(0o600)
        .custom_flags(O_NOFOLLOW_NATIVE)
        .open(generation_path(root, user, pkg))?;
    f.write_all(b"!")
}
fn generation(root: &Path, user: i32, pkg: &str) -> io::Result<u64> {
    match fs::symlink_metadata(generation_path(root, user, pkg)) {
        Ok(m) if m.is_file() && m.uid() == 0 && m.nlink() == 1 && m.mode() & 0o077 == 0 => {
            Ok(m.len())
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(0),
        _ => Err(invalid()),
    }
}

fn identity_fd(pid: i32, start: u64) -> io::Result<File> {
    let fd = unsafe { File::from_raw_fd(speedbackup_native_rs::pidfd_open(pid)?) };
    if !same_process(pid, start) {
        return Err(invalid());
    }
    Ok(fd)
}
fn job_identity(root: &Path) -> io::Result<(i32, u64)> {
    let pid = fs::read_to_string(root.join("owner.pid"))?
        .trim()
        .parse::<i32>()
        .map_err(|_| invalid())?;
    let raw = fs::read_to_string(root.join("owner.identity"))?;
    let (boot, start) = raw.trim_end().split_once(':').ok_or_else(invalid)?;
    let start = start.parse::<u64>().map_err(|_| invalid())?;
    if boot != boot_id()? || !same_process(pid, start) {
        return Err(invalid());
    }
    Ok((pid, start))
}
fn poll_fd(f: &impl AsRawFd, events: i16) -> DaemonPollFd {
    DaemonPollFd {
        fd: f.as_raw_fd(),
        events,
        revents: 0,
    }
}
fn wait_ready(fds: &mut [DaemonPollFd], ms: i32) -> io::Result<i32> {
    loop {
        let n = unsafe { poll(fds.as_mut_ptr(), fds.len(), ms) };
        if n >= 0 {
            return Ok(n);
        }
        let e = io::Error::last_os_error();
        if e.kind() != io::ErrorKind::Interrupted {
            return Err(e);
        }
    }
}
fn pidfd_exit_event(revents: i16) -> bool {
    // pidfd_open flags=0 reports process exit via POLLIN and may report
    // POLLHUP once reaped. An fd error alone is not proof of process death.
    revents & (1 | 16) != 0
}
fn pidfd_exited(fd: &File, ms: i32) -> io::Result<bool> {
    let mut d = [poll_fd(fd, 1)];
    if wait_ready(&mut d, ms)? == 0 {
        return Ok(false);
    }
    if pidfd_exit_event(d[0].revents) {
        Ok(true)
    } else {
        Err(invalid())
    }
}
fn peer_disconnected(link: &mut UnixStream, revents: i16) -> io::Result<bool> {
    if revents & (1 | 16 | 8) == 0 {
        return Ok(false);
    }
    link.set_nonblocking(true)?;
    match link.read(&mut [0u8]) {
        Ok(0) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::ConnectionReset => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::WouldBlock => Ok(false),
        // No data is permitted from the supervisor after its initial handshake.
        Ok(_) => Ok(false),
        Err(e) => Err(e),
    }
}
// Caller holds the journal flock. A same-name intent after pid reuse still
// must agree on boot, daemon start, token, and cgroup inode.
fn discard_intent(root: &Path, lease: &Lease) -> io::Result<bool> {
    let path = lease.intent(root);
    match read_lease(&path) {
        Ok(record) if &record == lease => {
            fs::remove_file(path)?;
            sync_dir(&root.join(".cgroup_leases"))?;
            Ok(true)
        }
        Ok(_) => Err(invalid()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}
// Invoke only as a child of the cgfreezer daemon. fd 0 is its private
// socketpair, never a path or an address supplied by the app.
pub(crate) fn guardian(args: &[String]) -> io::Result<()> {
    let [root, uid, token] = args else {
        return Err(invalid());
    };
    let root = Path::new(root);
    private_dir(root)?;
    let uid = uid.parse::<i32>().map_err(|_| invalid())?;
    let token = token.parse::<i32>().map_err(|_| invalid())?;
    let mut link = unsafe { UnixStream::from_raw_fd(0) };
    let mut peer = PeerCredentials {
        pid: 0,
        uid: u32::MAX,
        gid: u32::MAX,
    };
    let mut size = std::mem::size_of::<PeerCredentials>() as u32;
    if unsafe {
        getsockopt(
            link.as_raw_fd(),
            1,
            17,
            (&mut peer as *mut PeerCredentials).cast(),
            &mut size,
        )
    } != 0
        || size as usize != std::mem::size_of::<PeerCredentials>()
        || peer.uid != 0
    {
        return Err(invalid());
    }
    let intent = root.join(format!(
        ".cgroup_leases/uid-{uid}-{}-{token}.intent",
        peer.pid
    ));
    let lease = read_lease(&intent)?;
    if lease.uid != uid
        || lease.token != token
        || peer.pid != lease.daemon
        || lease.boot != boot_id()?
    {
        return Err(invalid());
    }
    let daemon_fd = identity_fd(lease.daemon, lease.daemon_start)?;
    let owner_fd = identity_fd(lease.owner, lease.owner_start)?;
    let (job, start) = job_identity(root)?;
    let job_fd = identity_fd(job, start)?;
    let f = control(&lease.path())?;
    if !lease.same_inode(&f)? {
        return Err(invalid());
    }
    link.write_all(b"R")?;
    let mut fds = [
        poll_fd(&link, 1),
        poll_fd(&daemon_fd, 1),
        poll_fd(&owner_fd, 1),
        poll_fd(&job_fd, 1),
    ];
    wait_ready(&mut fds, -1)?;
    // A normal release removes the journal before closing the socket. Only
    // an abnormal expiry of this exact lease may unlock the pinned inode.
    let owned_or_preparing = {
        let _lock = journal_lock(&root.join(".cgroup_leases"))?;
        // If the guardian outlives its job but wakes before activation, revoke
        // the intent under the same lock used for rename + freeze. A later
        // activation can no longer consume it.
        lease.current(root)?.as_ref() == Some(&lease) || discard_intent(root, &lease)?
    };
    if owned_or_preparing {
        let c = Context {
            root: root.to_owned(),
            owner: lease.owner,
            owner_start: lease.owner_start,
            daemon: lease.daemon,
            daemon_start: lease.daemon_start,
        };
        let _ = taint(&c, "uid_guard_owner_lost", None);
        release(root, &lease, Some(&f))?;
        // If the daemon itself was killed, release native-owned PID/Binder
        // leases as well. The process-start lock excludes a replacement.
        let supervisor_exited = fds[1..].iter().any(|d| pidfd_exit_event(d.revents));
        let abandoned = peer_disconnected(&mut link, fds[0].revents)?;
        if supervisor_exited || abandoned {
            // During exit the kernel can close the daemon's sockets before
            // notifying pidfds. An EOF on this private socket with an active
            // exact journal is an abandoned lease, even when all three pidfd
            // revents in the original poll are still zero.
            if !pidfd_exited(&daemon_fd, if abandoned { 150 } else { 0 })? {
                // Ask this run's daemon to reap its workers, release their
                // Binder/leaf leases and exit, even if only the shell died.
                let rc = unsafe {
                    syscall(
                        SYS_PIDFD_SEND_SIGNAL as i64,
                        daemon_fd.as_raw_fd() as i64,
                        15i64,
                        0i64,
                        0i64,
                    )
                };
                if rc != 0 && errno_now() != ESRCH {
                    return Err(io::Error::last_os_error());
                }
                if !pidfd_exited(&daemon_fd, 5000)? {
                    unsafe {
                        syscall(
                            SYS_PIDFD_SEND_SIGNAL as i64,
                            daemon_fd.as_raw_fd() as i64,
                            9i64,
                            0i64,
                            0i64,
                        )
                    };
                    if !pidfd_exited(&daemon_fd, 3000)? {
                        return Err(invalid());
                    }
                }
            }
            let socket = root.join("cg.sock");
            let until = Instant::now() + Duration::from_secs(5);
            let _lock = loop {
                match daemon_owner_lock(socket.to_str().ok_or_else(invalid)?) {
                    Ok(lock) => break lock,
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock && Instant::now() < until => {}
                    Err(e) => return Err(e),
                }
                std::thread::sleep(Duration::from_millis(50));
            };
            CONTEXT.with(|slot| *slot.borrow_mut() = Some(c));
            // In-flight workers may outlive SIGKILL briefly. Their own
            // receipts carry start times and are never replayed live.
            for _ in 0..100 {
                if recover(None, true).is_ok() {
                    return Ok(());
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            recover(None, true)?;
        }
    }
    Ok(())
}

struct Scope {
    user: i32,
    pkg: String,
    uid: i32,
    token: i32,
    hold: Option<Hold>,
    exclusive: bool,
    opaque: bool,
    leaves: Vec<Leaf>,
    renew_parent: bool,
    refresh_pending: bool,
    pending_pids: HashMap<i32, u64>,
    last_death: Option<(i32, Instant)>,
    burst_until: Option<Instant>,
    last_dirty: Option<Instant>,
    ever_armed: bool,
    attempts: HashMap<String, u64>,
}
struct Leaf {
    pid: i32,
    start: u64,
    dev: u64,
    ino: u64,
    path: PathBuf,
    events: File,
    frozen: bool,
}
#[derive(PartialEq, Eq)]
enum Coverage {
    Frozen,
    Exposed,
    Unsupported,
    EmptyLeaf,
}
#[derive(Default)]
struct Ledger {
    active: Vec<Scope>,
    // Final read may have closed before the shell obtains the completion
    // receipt. Only an already-armed nonce can consume such a sealed result.
    sealed: HashSet<(i32, String, String)>,
    managed: Vec<(i32, String, i32)>,
}
thread_local! {static SCOPES:RefCell<Ledger>=RefCell::new(Ledger::default());}
fn observe_leaves(c: &Context, s: &mut Scope) -> io::Result<()> {
    for leaf in &mut s.leaves {
        let mut fds = [poll_fd(&leaf.events, 2 | 8)];
        if wait_ready(&mut fds, 0)? == 0 {
            continue;
        }
        let updated = read_events(&mut leaf.events);
        // A change event only supplies the latest effective state, so two
        // intervening transitions can be coalesced. Never infer continuous
        // suspension solely from a final "1".
        if !s.attempts.is_empty() {
            note_breach(&c.root, s.user, &s.pkg)?;
        }
        leaf.frozen = updated.is_ok_and(|ev| parse_events_value(&ev, "frozen") == '1');
        if !leaf.frozen && !same_process(leaf.pid, leaf.start) {
            // An unlinked kernfs fd stays pollable forever. Drop retired
            // descriptors after the per-package epoch has recorded the loss.
            leaf.start = 0;
        }
    }
    s.leaves.retain(|l| l.start != 0);
    Ok(())
}
fn leaf_cover(c: &Context, s: &mut Scope) -> io::Result<Coverage> {
    observe_leaves(c, s)?;
    let scan = scan_package_checked(&s.pkg, s.user, false, Some(s.uid), s.exclusive);
    if scan.rc == -4 {
        return Ok(Coverage::Unsupported);
    }
    if scan.rc == -3 {
        return Ok(Coverage::Exposed);
    }
    if scan.rc != 0 {
        return Err(invalid());
    }
    if scan.count == 0 {
        return Ok(Coverage::EmptyLeaf);
    }
    let mut seen = Vec::new();
    let mut changed = false;
    for row in scan.csv.split(',') {
        let pid = row
            .split(':')
            .next()
            .and_then(|v| v.parse::<i32>().ok())
            .ok_or_else(invalid)?;
        let start = read_proc_start_time(pid).ok_or_else(invalid)?;
        if cgfb_select_for_pid(pid, false) != CgFreezeBackend::V2 {
            return Ok(Coverage::Unsupported);
        }
        let group = cg_v2_dir_for_pid(pid).ok_or_else(invalid)?;
        let m = fs::metadata(group.join("cgroup.freeze"))?;
        seen.push((pid, start, m.dev(), m.ino()));
        if let Some(l) = s.leaves.iter_mut().find(|l| {
            l.pid == pid
                && l.start == start
                && l.dev == m.dev()
                && l.ino == m.ino()
                && l.path == group
        }) {
            // Also check a freshly opened sysfs snapshot. Do not consume the
            // pinned fd here: it retains notifications for coalesced changes.
            let now =
                parse_events_value(&fs::read_to_string(group.join("cgroup.events"))?, "frozen")
                    == '1';
            if now != l.frozen && !s.attempts.is_empty() {
                note_breach(&c.root, s.user, &s.pkg)?;
            }
            l.frozen = now;
            if !now || !same_process(pid, start) || cg_v2_dir_for_pid(pid).as_ref() != Some(&group)
            {
                return Ok(Coverage::Exposed);
            }
        } else {
            let mut events = File::open(group.join("cgroup.events"))?;
            let frozen = parse_events_value(&read_events(&mut events)?, "frozen") == '1';
            if !same_process(pid, start) || cg_v2_dir_for_pid(pid).as_ref() != Some(&group) {
                return Ok(Coverage::Exposed);
            }
            // These are read-only descriptors, including processes which
            // Android already froze before this scope was started.
            s.leaves.push(Leaf {
                pid,
                start,
                dev: m.dev(),
                ino: m.ino(),
                path: group,
                events,
                frozen,
            });
            changed = true;
            if !frozen {
                return Ok(Coverage::Exposed);
            }
        }
    }
    let old = s.leaves.len();
    s.leaves
        .retain(|l| seen.contains(&(l.pid, l.start, l.dev, l.ino)));
    if (changed || s.leaves.len() != old) && !s.attempts.is_empty() {
        note_breach(&c.root, s.user, &s.pkg)?;
    }
    Ok(Coverage::Frozen)
}
fn covered(c: &Context, s: &mut Scope) -> io::Result<Coverage> {
    let result = sample_coverage(c, s);
    if !s.attempts.is_empty() && !matches!(&result, Ok(Coverage::Frozen)) {
        // All concurrently reading archives for this app shared the exposure.
        note_breach(&c.root, s.user, &s.pkg)?;
    }
    result
}
// A task killer can remove an empty UID hierarchy even while the daemon
// holds its freezer fd. An inode-bound lease cannot protect the replacement.
fn refresh_parent(c: &Context, s: &mut Scope) -> io::Result<bool> {
    let Some(h) = s.hold.as_mut() else { return Ok(false) };
    match h.check(c, !s.attempts.is_empty()) {
        Ok(()) => return Ok(true),
        Err(e) => {
            // Never turn loss of the guardian, journal or filesystem access into
            // a recoverable process restart.
            let mut guardian = [poll_fd(&h.guardian, 1)];
            if wait_ready(&mut guardian, 0)? != 0 { return Err(e); }
            let dir = c.root.join(".cgroup_leases");
            let _lock = journal_lock(&dir)?;
            if h.lease.current(&c.root)?.as_ref() != Some(&h.lease) { return Err(e); }
            match control(&h.lease.path()) {
                Ok(current) if h.lease.same_inode(&current)? => {
                    if e.kind() != io::ErrorKind::WouldBlock { return Err(e); }
                    // A live guardian still owns this same inode. If its
                    // request was cleared, retire only our journal; never
                    // thaw a concurrently refrozen parent.
                    if bit(&current)? != 0 { return Ok(false); }
                }
                Err(lookup) if lookup.kind() != io::ErrorKind::NotFound => return Err(lookup),
                _ => {}
            }
            cgfreezer_stderr(format_args!("CGFREEZER_UID_HOLD_RETIRED package={} uid={} reason={:?}", s.pkg, s.uid, e.kind()));
            note_breach(&c.root, s.user, &s.pkg)?;
            // No write to either freezer. The old guardian checks this exact
            // journal identity before acting on EOF.
            fs::remove_file(h.lease.journal(&c.root))?;
            sync_dir(&dir)?;
        }
    }
    let _ = h.guardian.shutdown(Shutdown::Both);
    s.hold = None;
    s.renew_parent = true;
    Ok(false)
}
fn sample_coverage(c: &Context, s: &mut Scope) -> io::Result<Coverage> {
    if s.opaque {
        return Ok(Coverage::Unsupported);
    }
    if s.hold.is_some() && !refresh_parent(c, s)? && !s.renew_parent {
        return Ok(Coverage::Exposed);
    }
    if s.renew_parent {
        s.hold = Hold::acquire(c, s.user, &s.pkg, s.uid, s.token)?;
        if s.hold.is_none() { return Ok(Coverage::Exposed); }
        s.renew_parent = false;
    }
    if let Some(h) = s.hold.as_ref() {
        // At an attempt boundary also verify no matching isolated/out-of-tree
        // process has appeared while the parent remained frozen.
        let group = h.lease.path();
        // A start callback can precede specialization. Keep that PID as a
        // barrier until it has gone, been reused, or joined the held subtree.
        s.pending_pids.retain(|pid, birth| {
            if matches!(fs::metadata(format!("/proc/{pid}")), Err(e) if e.kind() == io::ErrorKind::NotFound) {
                return false;
            }
            let current = read_proc_start_time(*pid);
            if current.is_some_and(|now| *birth != now) { return false; }
            !(current.is_some() && parse_status_uid_c(*pid) == s.uid
                && cg_v2_dir_for_pid(*pid).is_some_and(|d| d.starts_with(&group))
                && read_proc_start_time(*pid) == current)
        });
        if !s.pending_pids.is_empty() { return Ok(Coverage::Exposed); }
        if package_contained(&s.pkg, s.user, s.uid, &group)? {
            return Ok(Coverage::Frozen);
        }
        // An app killed during capture leaves a still-frozen empty subtree.
        // That is safe only if no target process exists outside it.
        let scan = scan_package_checked(&s.pkg, s.user, false, Some(s.uid), s.exclusive);
        let empty = scan.rc == 0
            && scan.count == 0
            && parse_events_value(
                &fs::read_to_string(group.join("cgroup.events"))?,
                "populated",
            ) == '0';
        return Ok(if empty {
            Coverage::Frozen
        } else {
            Coverage::Exposed
        });
    }
    leaf_cover(c, s)
}
// Only the daemon can renew the parent held by a previously admitted exclusive scope.
pub(crate) fn renew_on_refresh(pkg: &str, user: i32, busy: bool) -> io::Result<()> {
    let Some(c) = context() else { return Ok(()) };
    if blocked() { return Err(invalid()); }
    SCOPES.with(|pool| {
        let mut pool = pool.borrow_mut();
        let Some(s) = pool.active.iter_mut().find(|s| s.exclusive && s.user == user && s.pkg == pkg) else { return Ok(()) };
        s.refresh_pending = busy;
        if busy { Ok(()) } else { renew_parent_for_event(&c, s) }
    })
}
fn renew_parent_for_event(c: &Context, s: &mut Scope) -> io::Result<()> {
    if s.hold.is_some() { refresh_parent(c, s)?; }
    if s.renew_parent && s.hold.is_none() {
        s.hold = Hold::acquire(c, s.user, &s.pkg, s.uid, s.token)?;
        s.renew_parent = s.hold.is_none();
    }
    Ok(())
}

pub(crate) fn invalidate_departure(pkg: &str, user: i32) -> io::Result<()> {
    if let Some(c) = context() { note_breach(&c.root, user, pkg)?; }
    Ok(())
}

pub(crate) fn poll_fds() -> Vec<DaemonPollFd> {
    SCOPES.with(|pool| {
        let p = pool.borrow();
        let mut fds = Vec::new();
        for h in p.active.iter().filter_map(|s| s.hold.as_ref()) {
            fds.push(poll_fd(&h.events, 2 | 8));
            fds.push(poll_fd(&h.guardian, 1));
        }
        for l in p.active.iter().flat_map(|s| s.leaves.iter()) {
            fds.push(poll_fd(&l.events, 2 | 8));
        }
        fds
    })
}
pub(crate) fn service(workers_idle: bool) -> io::Result<()> {
    let Some(c) = context() else { return Ok(()) };
    SCOPES.with(|pool| {
        for s in &mut pool.borrow_mut().active {
            if workers_idle && s.refresh_pending {
                s.refresh_pending = false;
                renew_parent_for_event(&c, s)?;
            }
            if let Some(h) = s.hold.as_mut() {
                let mut fds = [poll_fd(&h.events, 2 | 8), poll_fd(&h.guardian, 1)];
                if wait_ready(&mut fds, 0)? > 0 && !refresh_parent(&c, s)? && s.renew_parent {
                    // A killed app may lose its entire UID subtree. Reacquire
                    // the replacement as soon as ownership can be verified.
                    if workers_idle {
                        renew_parent_for_event(&c, s)?;
                    } else {
                        s.refresh_pending = true;
                    }
                }
            } else {
                observe_leaves(&c, s)?;
            }
        }
        Ok(())
    })
}
pub(crate) fn recover_previous() -> io::Result<()> {
    let Some(c) = context() else { return Ok(()) };
    let dir = c.root.join(".cgroup_leases");
    for f in fs::read_dir(&dir)? {
        let f = f?;
        let path = f.path();
        let intent = path.extension() == Some(std::ffi::OsStr::new("intent"));
        if !intent && path.extension() != Some(std::ffi::OsStr::new("hold")) {
            continue;
        }
        let lease = match read_lease(&path) {
            Ok(v) => v,
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
        };
        if lease.daemon == c.daemon && lease.daemon_start == c.daemon_start {
            continue;
        }
        if mutator_alive(lease.daemon, lease.daemon_start) {
            return Err(invalid());
        }
        if intent {
            // A dead owner's preparation never authorized a kernel write.
            let _lock = journal_lock(&dir)?;
            discard_intent(&c.root, &lease)?;
        } else {
            taint(&c, "uid_guard_restart", None)?;
            release(&c.root, &lease, None)?;
        }
    }
    Ok(())
}
pub(crate) fn active() -> bool {
    SCOPES.with(|p| !p.borrow().active.is_empty())
}
pub(crate) fn release_all() -> io::Result<()> {
    let Some(c) = context() else { return Ok(()) };
    SCOPES.with(|pool| {
        let mut p = pool.borrow_mut();
        for s in &p.active {
            if let Some(h) = &s.hold {
                release(&c.root, &h.lease, Some(&h.ctrl))?;
                let _ = h.guardian.shutdown(Shutdown::Both);
            }
        }
        p.active.clear();
        Ok(())
    })
}
pub(crate) fn inherited(uid: i32, path: &Path) -> bool {
    SCOPES.with(|p| {
        p.borrow()
            .active
            .iter()
            .filter_map(|s| s.hold.as_ref())
            .any(|h| {
                h.lease.uid == uid
                    && path.starts_with(h.lease.path())
                    && bit(&h.ctrl).ok() == Some(1)
            })
    })
}
/// A refresh worker inherits the parent daemon's read-only snapshot at fork.
/// Check the durable owner and current control inode again before attesting it.
pub(crate) fn inherited_receipt(pkg: &str, uid: i32, path: &Path) -> Option<(i32, PathBuf)> {
    let ctx = context()?;
    SCOPES.with(|scopes| {
        let scopes = scopes.borrow();
        let hold = scopes.active.iter().find(|s| s.uid == uid && s.pkg == pkg)?.hold.as_ref()?;
        let lease = &hold.lease;
        let group = lease.path();
        if path.parent()? == group || !path.starts_with(&group)
            || lease.current(&ctx.root).ok()?.as_ref() != Some(lease)
            || !lease.same_inode(&control(&group).ok()?).ok()?
            || bit(&hold.ctrl).ok()? != 1
            || parse_events_value(&fs::read_to_string(group.join("cgroup.events")).ok()?, "frozen") != '1'
        {
            return None;
        }
        Some((lease.token, group))
    })
}
pub(crate) fn restrict_sweep(uid: i32, package: Option<(&str, i32)>) -> bool {
    SCOPES.with(|p| {
        p.borrow()
            .managed
            .iter()
            .any(|(u, p, i)| package.map_or(*i == uid, |(name, user)| name == p && user == *u))
    })
}
pub(crate) fn owns_parent_path(path: &Path) -> bool {
    SCOPES.with(|p| {
        p.borrow()
            .active
            .iter()
            .filter_map(|s| s.hold.as_ref())
            .any(|h| path == h.lease.path().join("cgroup.freeze"))
    })
}
pub(crate) fn conflicts(line: &str) -> bool {
    let fields: Vec<_> = line.split_whitespace().collect();
    SCOPES.with(|p| {
        p.borrow().active.iter().any(|s| match fields.as_slice() {
            ["THAW_UID", uid, ..] => uid
                .parse::<i32>()
                .is_ok_and(|uid| s.uid == uid || (s.uid == -1 && uid / 100000 == s.user)),
            ["THAW_PKG", pkg, user, ..] => {
                *pkg == s.pkg && user.parse::<i32>().ok() == Some(s.user)
            }
            _ => false,
        })
    })
}
pub(crate) fn owns_sweep_member(pid: i32, path: Option<&str>) -> io::Result<bool> {
    let Some(c) = context() else { return Ok(false) };
    let dir = c.root.join(".cgroup_leases");
    for file in lease_paths(&dir)? {
        let r = read_record(&file)?;
        if r.daemon == c.daemon
            && r.daemon_start == c.daemon_start
            && (pid < 0 || (r.pid == pid && same_process(pid, r.start)))
            && path.is_none_or(|v| v == r.path)
            && fs::metadata(&r.path).is_ok_and(|m| m.dev() == r.dev && m.ino() == r.ino)
        {
            return Ok(true);
        }
    }
    Ok(false)
}
fn boundary(
    c: &Context,
    ledger: &mut Ledger,
    args: &[&str],
    busy: bool,
) -> io::Result<&'static str> {
    let [op, user, pkg, tail @ ..] = args else {
        return Err(invalid());
    };
    let user = user.parse::<i32>().map_err(|_| invalid())?;
    if user < 0 || !valid_package(pkg) {
        return Err(invalid());
    }
    let index = ledger
        .active
        .iter()
        .position(|s| s.user == user && &s.pkg == pkg);
    let retry = *op == "ATTEMPT_BEGIN" && matches!(tail, [_, "retry"]);
    let tail = if retry { &tail[..1] } else { tail };
    match (*op, tail) {
        ("SCOPE_BEGIN", [uid, token, mode]) => {
            let uid = uid.parse::<i32>().map_err(|_| invalid())?;
            let token = token.parse::<i32>().map_err(|_| invalid())?;
            if token < 0
                || !matches!(*mode, "exclusive" | "leaf" | "opaque")
                || (uid != -1 && (uid < 0 || uid / 100000 != user))
                || (*mode == "exclusive" && !app_uid(user, uid))
                || busy
                || blocked()
            {
                return Err(invalid());
            }
            if let Some(i) = index {
                let s = &ledger.active[i];
                if s.token == token
                    && s.uid == uid
                    && s.opaque == (*mode == "opaque")
                    && s.exclusive == (*mode == "exclusive")
                {
                    return Ok(if s.hold.is_some() { "PARENT" } else { "LEAF" });
                }
                return Err(invalid());
            }
            if ledger.active.len() >= 128
                || (uid >= 0 && ledger.active.iter().any(|s| s.uid == uid))
            {
                return Err(invalid());
            }
            let hold = if *mode == "exclusive" {
                Hold::acquire(c, user, pkg, uid, token)?
            } else {
                None
            };
            let response = if hold.is_some() { "PARENT" } else { "LEAF" };
            let mut managed_uids = vec![uid];
            if uid == -1 {
                let scan = scan_package_collect(pkg, user, false);
                if scan.rc == 0 {
                    for row in scan.csv.split(',') {
                        if let Some(found) = row.split(':').nth(1).and_then(|v| v.parse().ok()) {
                            if app_uid(user, found) {
                                managed_uids.push(found);
                            }
                        }
                    }
                }
            }
            for managed in managed_uids {
                if !ledger
                    .managed
                    .iter()
                    .any(|(u, p, i)| *u == user && p == *pkg && *i == managed)
                {
                    ledger.managed.push((user, (*pkg).to_owned(), managed));
                }
            }
            ledger.active.push(Scope {
                user,
                pkg: (*pkg).to_owned(),
                uid,
                token,
                hold,
                exclusive: *mode == "exclusive",
                opaque: *mode == "opaque",
                attempts: HashMap::new(),
                leaves: Vec::new(),
                renew_parent: false,
                refresh_pending: false,
                pending_pids: HashMap::new(),
                last_death: None,
                burst_until: None,
                last_dirty: None,
                ever_armed: false,
            });
            Ok(response)
        }
        ("SCOPE_PID_COVERED", [token, pid, birth]) => {
            let token = token.parse::<i32>().map_err(|_| invalid())?;
            let pid = pid.parse::<i32>().map_err(|_| invalid())?;
            let birth = birth.parse::<u64>().map_err(|_| invalid())?;
            let s = &ledger.active[index.ok_or_else(invalid)?];
            let Some(h) = &s.hold else { return Ok("RESCAN") };
            if blocked() || !s.exclusive || s.token != token || birth == 0 || pid <= 0
                || !same_process(pid, birth) || parse_status_uid_c(pid) != s.uid {
                return Ok("RESCAN");
            }
            let group = h.lease.path();
            let Some(leaf) = cg_v2_dir_for_pid(pid) else { return Ok("RESCAN") };
            let mut guardian = [poll_fd(&h.guardian, 1)];
            if leaf == group || !leaf.starts_with(&group)
                || wait_ready(&mut guardian, 0)? != 0
                || h.lease.current(&c.root)?.as_ref() != Some(&h.lease)
                || !h.lease.same_inode(&control(&group)?)? || bit(&h.ctrl)? != 1
                || parse_events_value(&fs::read_to_string(group.join("cgroup.events"))?, "frozen") != '1'
                || parse_events_value(&fs::read_to_string(leaf.join("cgroup.events"))?, "frozen") != '1'
                || cg_v2_dir_for_pid(pid).as_ref() != Some(&leaf) || !same_process(pid, birth) {
                return Ok("RESCAN");
            }
            // Read-only effective suspension, never authority to thaw the leaf.
            Ok("COVERED")
        }
        ("SCOPE_OBSERVER_EVENT", [uid, token, pid, event]) => {
            let uid = uid.parse::<i32>().map_err(|_| invalid())?;
            let token = token.parse::<i32>().map_err(|_| invalid())?;
            let pid = pid.parse::<i32>().map_err(|_| invalid())?;
            let s = &mut ledger.active[index.ok_or_else(invalid)?];
            if blocked() || uid != s.uid || token != s.token || !matches!(*event, "death" | "refresh")
                || (pid <= 0 && (pid != -1 || *event == "death")) { return Err(invalid()); }
            if !s.exclusive || (s.hold.is_none() && !s.renew_parent) { return Ok("RESCAN"); }
            if *event == "death" && s.last_death.is_none_or(|(last, _)| last != pid) {
                let now = Instant::now();
                if s.last_death.is_some_and(|(_, when)| now.duration_since(when) < Duration::from_secs(1)) {
                    s.burst_until = Some(now + Duration::from_millis(750));
                }
                s.last_death = Some((pid, now));
            }
            if pid > 0 && *event != "death" {
                if !s.pending_pids.contains_key(&pid) && s.pending_pids.len() >= 256 { return Err(invalid()); }
                if let Some(birth) = read_proc_start_time(pid) {
                    s.pending_pids.insert(pid, birth);
                } else if matches!(fs::symlink_metadata(format!("/proc/{pid}")), Err(e) if e.kind() == io::ErrorKind::NotFound) {
                    if !busy && !s.attempts.is_empty() { note_breach(&c.root, user, pkg)?; }
                } else { return Err(invalid()); }
            }
            if (*event == "death" || busy) && !s.attempts.is_empty() {
                note_breach(&c.root, user, pkg)?;
            }
            if busy { s.refresh_pending = true; return Ok("INVALIDATED"); }
            // The native hold owns all verified descendants, including newly
            // specialized processes. This reply does not seal any archive.
            let state = if *event == "death" { sample_coverage(c, s)? } else { covered(c, s)? };
            match state {
                Coverage::Frozen => Ok("COVERED"),
                Coverage::Exposed if *event == "refresh" => Ok("RESCAN"),
                Coverage::Exposed => Ok("INVALIDATED"),
                Coverage::Unsupported | Coverage::EmptyLeaf => Ok("RESCAN"),
            }
        }
        ("SCOPE_PROCESS_DIED", [uid, token, pid]) => {
            let uid = uid.parse::<i32>().map_err(|_| invalid())?;
            let token = token.parse::<i32>().map_err(|_| invalid())?;
            let pid = pid.parse::<i32>().map_err(|_| invalid())?;
            let s = &mut ledger.active[index.ok_or_else(invalid)?];
            if busy || blocked() || !s.exclusive || s.hold.is_none() || s.uid != uid
                || s.token != token || pid <= 0 {
                return Err(invalid());
            }
            if !s.attempts.is_empty() {
                note_breach(&c.root, user, pkg)?;
            }
            // This is an invalidation receipt, not a freeze receipt. A dying
            // PID can still exist in procfs. Never signal it or attribute its
            // number to the next process. Birth events cover its replacement.
            match sample_coverage(c, s)? {
                Coverage::Frozen => Ok("COVERED"),
                Coverage::Exposed => Ok("INVALIDATED"),
                Coverage::Unsupported | Coverage::EmptyLeaf => Ok("RESCAN"),
            }
        }
        ("SCOPE_END", [uid, token]) => {
            let uid = uid.parse::<i32>().map_err(|_| invalid())?;
            let token = token.parse::<i32>().map_err(|_| invalid())?;
            let Some(i) = index else {
                return Ok("RELEASED");
            };
            let s = &mut ledger.active[i];
            if token != s.token || (uid != -1 && s.uid != uid) {
                return Err(invalid());
            }
            if let Some(h) = &s.hold {
                if release_inner(&c.root, &h.lease, Some(&h.ctrl), true).is_err() {
                    block("scope_release_watch_cleanup_failed");
                    return Err(invalid());
                }
                // Descendant socket workers may briefly inherit the daemon's
                // fd. Explicit shutdown also wakes its guardian in that case.
                let _ = h.guardian.shutdown(Shutdown::Both);
            }
            let s = ledger.active.remove(i);
            for (nonce, _) in s.attempts {
                // Only FINISH proves the producer has closed its reads. Never
                // pre-authorize a still-open producer across the normal thaw.
                ledger.sealed.insert((user, s.pkg.clone(), nonce));
            }
            Ok("RELEASED")
        }
        ("ATTEMPT_STATUS", [nonce]) if valid_nonce(nonce) => {
            let key = (user, (*pkg).to_owned(), (*nonce).to_owned());
            if ledger.sealed.contains(&key) { return Ok("DIRTY"); }
            let Some(start) = index.and_then(|i| ledger.active[i].attempts.get(*nonce)) else {
                return Ok("DONE");
            };
            Ok(if generation(&c.root, user, pkg)? == *start { "ARMED" } else { "DIRTY" })
        }
        ("ATTEMPT_BEGIN" | "ATTEMPT_FINISH" | "ATTEMPT_ABORT", [nonce]) if valid_nonce(nonce) => {
            let key = (user, (*pkg).to_owned(), (*nonce).to_owned());
            if *op != "ATTEMPT_BEGIN" {
                if ledger.sealed.remove(&key) {
                    return Ok(if *op == "ATTEMPT_ABORT" {
                        "CLEAN"
                    } else {
                        "DIRTY"
                    });
                }
            }
            let Some(i) = index else {
                return if *op == "ATTEMPT_ABORT" {
                    Ok("CLEAN")
                } else if *op == "ATTEMPT_BEGIN" {
                    Ok("UNGUARDED")
                } else {
                    Err(invalid())
                };
            };
            let s = &mut ledger.active[i];
            if *op == "ATTEMPT_ABORT" {
                s.attempts.remove(*nonce);
                return Ok("CLEAN");
            }
            if blocked() {
                return Err(invalid());
            }
            if *op == "ATTEMPT_BEGIN" {
                if s.attempts.contains_key(*nonce)
                    || ledger.sealed.contains(&key)
                    || s.attempts.len() + ledger.sealed.len() >= 256
                {
                    return Err(invalid());
                }
                // A refresh worker may still be reconciling a new PID when the
                // producer retries a dirty read. No nonce has been armed yet.
                let verified_scope = s.ever_armed || (s.exclusive && (s.hold.is_some() || s.renew_parent));
                // Delay this item's reread only during an observed burst. An
                // ordinary first read, or another entry, pays no quiet period.
                // Periodically re-probe even under continuous lifecycle noise.
                if retry && s.burst_until.is_some_and(|until| Instant::now() < until)
                    && s.last_dirty.is_some_and(|dirty| dirty.elapsed() < Duration::from_secs(30)) {
                    return Ok("UNSTABLE");
                }
                if busy {
                    return if verified_scope { Ok("UNSTABLE") } else { Err(invalid()) };
                }
                match covered(c, s)? {
                    Coverage::Frozen => {}
                    Coverage::EmptyLeaf if s.ever_armed => return Ok("NO_PIDS"),
                    Coverage::Unsupported | Coverage::EmptyLeaf => return Ok("UNSUPPORTED"),
                    Coverage::Exposed if verified_scope => return Ok("UNSTABLE"),
                    _ => return Err(invalid()),
                }
                s.ever_armed = true;
                s.attempts
                    .insert((*nonce).to_owned(), generation(&c.root, user, pkg)?);
                Ok("ARMED")
            } else {
                let clean = if busy {
                    if !s.attempts.is_empty() {
                        note_breach(&c.root, user, pkg)?;
                    }
                    false
                } else {
                    covered(c, s)? == Coverage::Frozen
                };
                let start = s.attempts.remove(*nonce).ok_or_else(invalid)?;
                Ok(if clean && generation(&c.root, user, pkg)? == start {
                    "CLEAN"
                } else {
                    s.last_dirty = Some(Instant::now());
                    "DIRTY"
                })
            }
        }
        _ => Err(invalid()),
    }
}
pub(crate) fn request(line: &str, busy: bool) -> String {
    let args: Vec<_> = line.split_whitespace().collect();
    let r = context()
        .ok_or_else(invalid)
        .and_then(|c| SCOPES.with(|p| boundary(&c, &mut p.borrow_mut(), &args, busy)));
    let kind = if line.starts_with("SCOPE_") {
        "SCOPE"
    } else {
        "ATTEMPT"
    };
    format!("CGFREEZER_{kind} result={}\n", r.unwrap_or("HARD"))
}
fn start_guardian(root: &Path, lease: &Lease) -> io::Result<UnixStream> {
    let (mut ours, theirs) = UnixStream::pair()?;
    ours.set_read_timeout(Some(Duration::from_secs(3)))?;
    let fd: OwnedFd = theirs.into();
    let mut child = Command::new(std::env::current_exe()?)
        .arg0("cgfreezer")
        .arg("backup-uid-watch")
        .arg(root)
        .arg(lease.uid.to_string())
        .arg(lease.token.to_string())
        .stdin(Stdio::from(fd))
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .process_group(0)
        .spawn()?;
    let mut reply = [0];
    let result = ours.read_exact(&mut reply);
    if result.is_err() || reply != *b"R" {
        let _ = child.kill();
        let _ = child.wait();
        return Err(invalid());
    }
    Ok(ours)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn context_fixture() -> Context {
        Context {
            root: PathBuf::from("/invalid-unused-test-scope"),
            owner: 12,
            owner_start: 23,
            daemon: 34,
            daemon_start: 45,
        }
    }

    fn lease_fixture() -> Lease {
        Lease {
            layout: "apps",
            user: 0,
            uid: 10241,
            token: 12,
            pkg: "com.example.test".into(),
            daemon: 34,
            daemon_start: 45,
            owner: 12,
            owner_start: 23,
            dev: 1,
            ino: 22,
            boot: "01234567-89ab-cdef-0123-456789abcdef".into(),
        }
    }
    #[test]
    fn journal_rejects_shared_system_isolated_and_cross_user_identities() {
        let r = lease_fixture();
        assert_eq!(Lease::decode(&r.encode()).unwrap(), r);
        for uid in [999, 20000, 99001, 110241] {
            assert!(Lease::decode(&Lease { uid, ..r.clone() }.encode()).is_err());
        }
        assert!(Lease::decode(
            &Lease {
                pkg: "../example".into(),
                ..r.clone()
            }
            .encode()
        )
        .is_err());
        assert_ne!(r.intent(Path::new("/run")), r.journal(Path::new("/run")));
        assert!(app_uid(1, 110241));
    }

    #[test]
    fn pidfd_error_alone_is_not_process_death() {
        for flags in [0, 2, 8, 32, 8 | 32] {
            assert!(!pidfd_exit_event(flags));
        }
        for flags in [1, 16, 1 | 16] {
            assert!(pidfd_exit_event(flags));
        }
    }

    #[test]
    fn parent_release_disarms_only_owned_descendant_records() {
        let lease = lease_fixture();
        let r = Record {
            pid: 555, uid: lease.uid, start: 11, dev: 12, ino: 13,
            owner: lease.owner, owner_start: lease.owner_start, daemon: lease.daemon,
            daemon_start: lease.daemon_start, worker: 44, worker_start: 32,
            path: lease.path().join("pid_555/cgroup.freeze").to_str().unwrap().to_owned(),
            process: format!("{}:worker", lease.pkg), stopping: false,
        };
        assert!(owns_descendant(&lease, &r));
        for foreign in [
            Record { process: format!("{}.sibling", lease.pkg), ..r.clone() },
            Record { uid: lease.uid + 1, ..r.clone() },
            Record { owner_start: r.owner_start + 1, ..r.clone() },
            Record { daemon_start: r.daemon_start + 1, ..r.clone() },
            Record { path: format!("/sys/fs/cgroup/apps/uid_{}0/pid_555/cgroup.freeze", lease.uid), ..r.clone() },
            Record { path: lease.path().join("cgroup.freeze").to_str().unwrap().to_owned(), ..r.clone() },
        ] {
            assert!(!owns_descendant(&lease, &foreign));
        }
    }
    #[test]
    fn private_socket_eof_is_evidence_before_any_pidfd_event() {
        let (mut monitor, mut daemon) = UnixStream::pair().unwrap();
        assert!(!peer_disconnected(&mut monitor, 8).unwrap());
        daemon.write_all(b"x").unwrap();
        assert!(!peer_disconnected(&mut monitor, 1).unwrap());
        drop(daemon);
        assert!(peer_disconnected(&mut monitor, 1).unwrap());
        assert!(!pidfd_exit_event(0));
    }

    #[test]
    fn guardian_cancels_only_its_own_uncommitted_intent() {
        // Live journals require UID 0, the same privilege as this Android test.
        if parse_status_uid_c(std::process::id() as i32) != 0 {
            return;
        }
        let nonce = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let root =
            std::env::temp_dir().join(format!("speedbackup-intent-{}-{nonce}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = root.join(".cgroup_leases");
        fs::create_dir(&dir).unwrap();
        let r = lease_fixture();
        r.persist(&root).unwrap();
        let old = Lease {
            daemon_start: r.daemon_start + 1,
            ..r.clone()
        };
        {
            let _lock = journal_lock(&dir).unwrap();
            assert!(discard_intent(&root, &old).is_err());
            assert!(discard_intent(&root, &r).unwrap());
            assert!(!discard_intent(&root, &r).unwrap());
            assert_eq!(
                fs::rename(r.intent(&root), r.journal(&root))
                    .unwrap_err()
                    .kind(),
                io::ErrorKind::NotFound
            );
        }
        fs::remove_file(dir.join(".lock")).unwrap();
        fs::remove_dir(dir).unwrap();
        fs::remove_dir(root).unwrap();
    }

    #[test]
    fn unfinished_read_is_never_sealed_clean_by_release() {
        let c = context_fixture();
        let mut l = Ledger::default();
        assert_eq!(
            boundary(
                &c,
                &mut l,
                &[
                    "SCOPE_BEGIN",
                    "0",
                    "com.example.test",
                    "10241",
                    "12",
                    "leaf"
                ],
                false
            )
            .unwrap(),
            "LEAF"
        );
        let s = &mut l.active[0];
        s.attempts.insert("tar-one".into(), 0);
        s.attempts.insert("tar-two".into(), 0);
        assert!(boundary(
            &c,
            &mut l,
            &["SCOPE_END", "0", "com.example.test", "-1", "13"],
            false
        )
        .is_err());
        assert_eq!(
            boundary(
                &c,
                &mut l,
                &["SCOPE_END", "0", "com.example.test", "-1", "12"],
                false
            )
            .unwrap(),
            "RELEASED"
        );
        assert!(boundary(
            &c,
            &mut l,
            &["ATTEMPT_FINISH", "1", "com.example.test", "tar-one"],
            false
        )
        .is_err());
        assert_eq!(
            boundary(
                &c,
                &mut l,
                &["ATTEMPT_FINISH", "0", "com.example.test", "tar-one"],
                false
            )
            .unwrap(),
            "DIRTY"
        );
        assert_eq!(
            boundary(
                &c,
                &mut l,
                &["ATTEMPT_ABORT", "0", "com.example.test", "tar-two"],
                false
            )
            .unwrap(),
            "CLEAN"
        );
        assert!(boundary(
            &c,
            &mut l,
            &["ATTEMPT_FINISH", "0", "com.example.test", "tar-two"],
            false
        )
        .is_err());
    }

    #[test]
    fn opaque_package_scope_cannot_certify_any_archive() {
        let c = context_fixture();
        let mut l = Ledger::default();
        let begin = [
            "SCOPE_BEGIN",
            "0",
            "com.example.test",
            "10241",
            "12",
            "opaque",
        ];
        assert_eq!(boundary(&c, &mut l, &begin, false).unwrap(), "LEAF");
        assert_eq!(boundary(&c, &mut l, &begin, false).unwrap(), "LEAF");
        assert_eq!(
            boundary(
                &c,
                &mut l,
                &["ATTEMPT_BEGIN", "0", "com.example.test", "archive"],
                false
            )
            .unwrap(),
            "UNSUPPORTED"
        );
        assert!(l.active[0].attempts.is_empty());
        assert!(boundary(
            &c,
            &mut l,
            &[
                "SCOPE_BEGIN",
                "0",
                "com.example.test",
                "10241",
                "12",
                "leaf"
            ],
            false
        )
        .is_err());
        assert!(boundary(
            &c,
            &mut l,
            &["ATTEMPT_FINISH", "0", "com.example.test", "archive"],
            false
        )
        .is_err());
    }
    #[test]
    fn no_registered_scope_does_not_authorize_a_read_window() {
        let c = context_fixture();
        let mut l = Ledger::default();
        assert_eq!(
            boundary(
                &c,
                &mut l,
                &["ATTEMPT_BEGIN", "0", "com.example.test", "n"],
                false
            )
            .unwrap(),
            "UNGUARDED"
        );
        assert!(boundary(
            &c,
            &mut l,
            &["ATTEMPT_FINISH", "0", "com.example.test", "n"],
            false
        )
        .is_err());
        for invalid in ["", "../a", "a b", &"a".repeat(65)] {
            assert!(!valid_nonce(invalid));
        }
    }
}

struct Hold {
    lease: Lease,
    ctrl: File,
    events: File,
    guardian: UnixStream,
}
impl Hold {
    fn acquire(
        c: &Context,
        user: i32,
        pkg: &str,
        uid: i32,
        token: i32,
    ) -> io::Result<Option<Self>> {
        if !app_uid(user, uid) {
            return Ok(None);
        }
        let mut chosen = None;
        for layout in ["apps", "root", "app"] {
            let group = uid_path(layout, uid);
            let Ok(ctrl) = control(&group) else { continue };
            if !package_contained(pkg, user, uid, &group).unwrap_or(false) {
                continue;
            }
            if bit(&ctrl)? != 0 {
                return Ok(None);
            }
            chosen = Some((layout, group, ctrl));
            break;
        }
        let Some((layout, group, ctrl)) = chosen else {
            return Ok(None);
        };
        let Ok((job, start)) = job_identity(&c.root) else {
            return Ok(None);
        };
        if identity_fd(job, start).is_err() {
            return Ok(None);
        }
        let meta = ctrl.metadata()?;
        let lease = Lease {
            user,
            layout,
            pkg: pkg.to_owned(),
            uid,
            token,
            owner: c.owner,
            owner_start: c.owner_start,
            daemon: c.daemon,
            daemon_start: c.daemon_start,
            dev: meta.dev(),
            ino: meta.ino(),
            boot: boot_id()?,
        };
        let mut events = File::open(group.join("cgroup.events"))?;
        let _ = read_events(&mut events)?;
        lease.persist(&c.root)?;
        let guardian = match start_guardian(&c.root, &lease) {
            Ok(g) => g,
            Err(_) => {
                // No write has been attempted: remove only the intent, never
                // thaw a concurrent pre-existing holder on admission failure.
                let dir = c.root.join(".cgroup_leases");
                let _lock = journal_lock(&dir)?;
                discard_intent(&c.root, &lease)?;
                return Ok(None);
            }
        };
        let mut hold = Self {
            ctrl,
            events,
            guardian,
            lease,
        };
        let result = (|| {
            let dir = c.root.join(".cgroup_leases");
            let _lock = journal_lock(&dir)?;
            if hold.lease.current(&c.root)?.is_some()
                || !hold.lease.same_inode(&control(&group)?)?
                || !package_contained(pkg, user, uid, &group)?
                || bit(&hold.ctrl)? != 0
            {
                // Still pre-write. Remove only this intent while holding the
                // same lock the crash guardian uses.
                discard_intent(&c.root, &hold.lease)?;
                return Ok(false);
            }
            fs::rename(hold.lease.intent(&c.root), hold.lease.journal(&c.root))?;
            sync_dir(&dir)?;
            set_bit(&hold.ctrl, 1)?;
            if !package_contained(pkg, user, uid, &group)? {
                return Err(io::ErrorKind::WouldBlock.into());
            }
            if !wait_frozen(&group.join("cgroup.freeze"), '1', 1000).0
                || parse_events_value(&read_events(&mut hold.events)?, "frozen") != '1'
            {
                return Err(invalid());
            }
            if !package_contained(pkg, user, uid, &group)? {
                return Err(io::ErrorKind::WouldBlock.into());
            }
            Ok(true)
        })();
        match result {
            Ok(true) => Ok(Some(hold)),
            Ok(false) => Ok(None),
            Err(e) => {
                release(&c.root, &hold.lease, Some(&hold.ctrl))?;
                if e.kind() == io::ErrorKind::WouldBlock { Ok(None) } else { Err(e) }
            }
        }
    }
    fn check(&mut self, c: &Context, armed: bool) -> io::Result<()> {
        let mut p = [poll_fd(&self.guardian, 1)];
        if wait_ready(&mut p, 0)? != 0 {
            release(&c.root, &self.lease, Some(&self.ctrl))?;
            return Err(invalid());
        }
        let group = self.lease.path();
        if !self.lease.same_inode(&control(&group)?)? {
            return Err(invalid());
        }
        let mut pending = [poll_fd(&self.events, 2 | 8)];
        let signaled = wait_ready(&mut pending, 0)? > 0;
        let events = if signaled {
            read_events(&mut self.events)?
        } else {
            fs::read_to_string(group.join("cgroup.events"))?
        };
        if bit(&self.ctrl)? == 1 && parse_events_value(&events, "frozen") == '1' {
            // cgroup.events does not retain every intermediate state. A
            // notification on the UID parent (not on a PID leaf) can include
            // both thaw and refreeze before the daemon gets CPU time.
            if signaled && armed {
                note_breach(&c.root, self.lease.user, &self.lease.pkg)?;
            }
            return Ok(());
        }
        note_breach(&c.root, self.lease.user, &self.lease.pkg)?;
        if !package_contained(&self.lease.pkg, self.lease.user, self.lease.uid, &group)? {
            return Err(io::Error::from(io::ErrorKind::WouldBlock));
        }
        // Never re-arm after the crash guardian has retired this ownership.
        let dir = c.root.join(".cgroup_leases");
        let _lock = journal_lock(&dir)?;
        if self.lease.current(&c.root)?.as_ref() != Some(&self.lease) {
            return Err(invalid());
        }
        set_bit(&self.ctrl, 1)?;
        if !wait_frozen(&group.join("cgroup.freeze"), '1', 1000).0 {
            return Err(invalid());
        }
        if parse_events_value(&read_events(&mut self.events)?, "frozen") != '1' {
            return Err(invalid());
        }
        cgfreezer_stderr(format_args!(
            "CGFREEZER_UID_BREACH package={} uid={} refrozen=true",
            self.lease.pkg, self.lease.uid
        ));
        Ok(())
    }
}
