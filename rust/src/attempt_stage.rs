use std::{
    ffi::CString,
    fs::{File, OpenOptions},
    io::{self, Read, Write},
    net::Shutdown,
    os::unix::{
        ffi::OsStrExt,
        fs::OpenOptionsExt,
        io::{AsRawFd, FromRawFd},
        net::UnixStream,
        process::{CommandExt, ExitStatusExt},
    },
    path::Path,
    process::{Child, Command, ExitStatus},
    time::Duration,
};

#[repr(C)]
struct PollFd {
    fd: i32,
    events: i16,
    revents: i16,
}
extern "C" {
    fn inotify_init1(flags: i32) -> i32;
    fn inotify_add_watch(fd: i32, path: *const std::os::raw::c_char, mask: u32) -> i32;
    fn poll(fds: *mut PollFd, count: usize, timeout: i32) -> i32;
    fn prctl(
        option: i32,
        arg: std::os::raw::c_ulong,
        a: std::os::raw::c_ulong,
        b: std::os::raw::c_ulong,
        c: std::os::raw::c_ulong,
    ) -> i32;
    fn getppid() -> i32;
}
const CLOEXEC: i32 = 0x80000;
fn watch(dir: &Path) -> io::Result<File> {
    let path = CString::new(dir.as_os_str().as_bytes())?;
    let raw = unsafe { inotify_init1(CLOEXEC) };
    if raw < 0 {
        return Err(io::Error::last_os_error());
    }
    let fd = unsafe { File::from_raw_fd(raw) };
    if unsafe { inotify_add_watch(raw, path.as_ptr(), 0x102 | 0x2c0 | 0xc00) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(fd)
}
fn attempt_reply(socket: &str, request: &[u8]) -> io::Result<String> {
    let mut stream = UnixStream::connect(socket)?;
    let timeout = Some(Duration::from_secs(2));
    stream.set_read_timeout(timeout)?;
    stream.set_write_timeout(timeout)?;
    stream.write_all(request)?;
    stream.shutdown(Shutdown::Write)?;
    let mut reply = String::new();
    stream.take(128).read_to_string(&mut reply)?;
    Ok(reply)
}
fn status(socket: &str, request: &[u8]) -> io::Result<bool> {
    Ok(attempt_reply(socket, request)? == "CGFREEZER_ATTEMPT result=DIRTY\n")
}

// Observe before checking the nonce, so a breach between BEGIN and watch
// registration is caught. The epoch is append-only; coalescing is harmless.
pub(super) fn wait_quiet(args: &[String]) -> i32 {
    let [socket, user, pkg, nonce, ms] = args else { return 64 };
    let Ok(ms) = ms.parse::<u64>() else { return 64 };
    if !(1..=24000).contains(&ms) || user.parse::<u32>().is_err()
        || pkg.is_empty() || !pkg.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_')
        || nonce.len() != 36 || !nonce.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
        return 64;
    }
    let Some(root) = Path::new(socket).parent() else { return 64 };
    let Ok(mut watcher) = watch(&root.join(".cgroup_leases")) else { return 74 };
    let name = format!("epoch-{user}-{pkg}");
    let request = format!("ATTEMPT_STATUS {user} {pkg} {nonce}\n");
    let state = || match attempt_reply(socket, request.as_bytes()).as_deref() {
        Ok("CGFREEZER_ATTEMPT result=ARMED\n") => 0,
        Ok("CGFREEZER_ATTEMPT result=DIRTY\n") => 76,
        _ => 74,
    };
    let deadline = std::time::Instant::now() + Duration::from_millis(ms);
    let initial = state();
    if initial != 0 { return initial; }
    let mut fd = PollFd { fd: watcher.as_raw_fd(), events: 1, revents: 0 };
    let mut buf = [0; 8192];
    loop {
        let remaining = deadline.saturating_duration_since(std::time::Instant::now());
        if remaining.is_zero() { return state(); }
        let timeout_ms = remaining.as_nanos().div_ceil(1_000_000) as i32;
        let rc = unsafe { poll(&mut fd, 1, timeout_ms) };
        if rc < 0 && io::Error::last_os_error().kind() == io::ErrorKind::Interrupted { continue; }
        if rc == 0 { continue; }
        if rc < 0 || fd.revents != 1 { return 74; }
        let Ok(n) = watcher.read(&mut buf) else { return 74 };
        if n == 0 { return 74; }
        if relevant(&buf[..n], name.as_bytes()) {
            let observed = state();
            if observed != 0 { return observed; }
        }
    }
}
fn relevant(events: &[u8], name: &[u8]) -> bool {
    let mut pos = 0;
    while let Some(header) = events.get(pos..pos + 16) {
        let flags = u32::from_ne_bytes(header[4..8].try_into().unwrap());
        let len = u32::from_ne_bytes(header[12..16].try_into().unwrap()) as usize;
        pos += 16;
        let Some(bytes) = events.get(pos..pos + len) else {
            return true;
        };
        if flags & 0xcc00 != 0 || bytes.split(|&v| v == 0).next() == Some(name) {
            return true;
        }
        pos += len;
    }
    false
}
fn record_cut(path: &Path) -> bool {
    match OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(path)
    {
        Ok(_) => true,
        Err(e) => e.kind() == io::ErrorKind::AlreadyExists && path.is_file(),
    }
}
fn code(s: ExitStatus) -> i32 {
    s.code().unwrap_or_else(|| 128 + s.signal().unwrap_or(1))
}
fn wait(child: &mut Child) -> i32 {
    child.wait().map(code).unwrap_or(74)
}
pub(super) fn run(args: &[String]) -> i32 {
    let [socket, user, pkg, nonce, stage, program, rest @ ..] = args else {
        return 64;
    };
    if nonce.len() != 36
        || !nonce.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-')
        || !pkg
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_')
        || user.parse::<u32>().is_err()
    {
        return 64;
    }
    let Some(root) = Path::new(socket).parent() else {
        return 64;
    };
    let lease_dir = root.join(".cgroup_leases");
    let cut_name = format!("cut-{nonce}");
    let marker = lease_dir.join(&cut_name);
    let tar = match stage.as_str() {
        "tar" => true,
        "zstd" => false,
        _ => return 64,
    };
    let name = if tar {
        format!("epoch-{user}-{pkg}")
    } else {
        cut_name
    };
    let request = format!("ATTEMPT_STATUS {user} {pkg} {nonce}\n");
    // Subscribe before the initial snapshot so an epoch change during startup is seen.
    let watcher = watch(&lease_dir);
    let dirty = || {
        if tar {
            status(socket, request.as_bytes()).unwrap_or(false)
        } else {
            marker.is_file()
        }
    };

    if watcher.is_ok() && dirty() && (!tar || record_cut(&marker)) {
        return 76;
    }
    let parent = std::process::id() as i32;
    let mut cmd = Command::new(program);
    cmd.args(rest);
    unsafe {
        cmd.pre_exec(move || {
            if prctl(1, 9, 0, 0, 0) != 0 || getppid() != parent {
                return Err(io::Error::from_raw_os_error(3));
            }
            Ok(())
        });
    }
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(_) => return 126,
    };
    let Ok(mut watcher) = watcher else {
        return wait(&mut child);
    };
    let Ok(pidfd) = speedbackup_native_rs::pidfd_open(child.id() as i32) else {
        return wait(&mut child);
    };
    let pidfd = unsafe { File::from_raw_fd(pidfd) };
    let mut fds = [
        PollFd {
            fd: pidfd.as_raw_fd(),
            events: 1,
            revents: 0,
        },
        PollFd {
            fd: watcher.as_raw_fd(),
            events: 1,
            revents: 0,
        },
    ];
    let mut buf = [0; 8192];
    loop {
        if unsafe { poll(fds.as_mut_ptr(), 2, -1) } < 0 {
            if io::Error::last_os_error().kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return wait(&mut child);
        }
        if fds[0].revents != 0 || fds[1].revents != 1 {
            return wait(&mut child);
        }
        let Ok(n) = watcher.read(&mut buf) else {
            return wait(&mut child);
        };
        if relevant(&buf[..n], name.as_bytes()) && dirty() {
            // Only our unreaped child can own this PID. tar-progress also couples
            // the real tar's lifetime to its parent with PR_SET_PDEATHSIG.
            if child.kill().is_ok() {
                let result = wait(&mut child);
                return if result == 137 {
                    if !tar || record_cut(&marker) {
                        76
                    } else {
                        74
                    }
                } else {
                    result
                };
            }
            return wait(&mut child);
        }
    }
}
