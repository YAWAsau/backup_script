//! Native UI streaming remote & local UFS speed test (no terminal required).
use super::*;
use std::collections::VecDeque;
use std::io::{Read, Write};
use std::os::fd::AsRawFd;
use std::process::{Child, Command, Stdio};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};

// Match tar_progress.rs: 33ms (~30 FPS) refresh + 500ms sliding window for silky live speed.
const REFRESH_INTERVAL: Duration = Duration::from_millis(33);
const SPEED_WINDOW: Duration = Duration::from_millis(500);
const POSIX_FADV_DONTNEED: i32 = 4;

unsafe extern "C" {
    fn posix_fadvise(fd: i32, offset: i64, len: i64, advice: i32) -> i32;
}

struct RateTracker {
    start: Instant,
    samples: VecDeque<(Instant, u64)>,
}

impl RateTracker {
    fn new(start: Instant) -> Self {
        let mut samples = VecDeque::with_capacity(32);
        samples.push_back((start, 0));
        Self { start, samples }
    }
    fn record(&mut self, now: Instant, bytes: u64) -> f64 {
        self.samples.push_back((now, bytes));
        while self.samples.len() > 2
            && now.duration_since(self.samples[1].0) >= SPEED_WINDOW
        {
            self.samples.pop_front();
        }
        if let Some(&(t0, b0)) = self.samples.front() {
            let dt = now.duration_since(t0).as_secs_f64();
            if dt >= 0.05 && bytes >= b0 {
                return (bytes - b0) as f64 / 1048576.0 / dt;
            }
        }
        bytes as f64 / 1048576.0 / now.duration_since(self.start).as_secs_f64().max(0.001)
    }
}

fn fill_incompressible_buf(len: usize) -> io::Result<Vec<u8>> {
    let mut buf = vec![0u8; len];
    let mut urandom = File::open("/dev/urandom")?;
    urandom.read_exact(&mut buf)?;
    Ok(buf)
}

#[derive(Clone, Default)]
struct BenchState {
    mode: String,
    phase: String,
    direction: String,
    size_mb: u64,
    percent: f64,
    bytes_done: u64,
    bytes_total: u64,
    speed_mibs: f64,
    speed_mbps: f64,
    elapsed_ms: u64,
    up_mibs: Option<f64>,
    up_mbps: Option<f64>,
    down_mibs: Option<f64>,
    down_mbps: Option<f64>,
    grade: String,
    error: String,
    cleanup_warning: String,
}

fn display_rate(mibs: f64) -> String {
    speedbackup_native_rs::display_size::binary(mibs * 1048576.0)
}

impl BenchState {
    fn idle() -> Self {
        Self {
            mode: "remote".into(),
            phase: "idle".into(),
            direction: "both".into(),
            size_mb: 5120,
            ..Self::default()
        }
    }
    fn running(&self) -> bool {
        matches!(
            self.phase.as_str(),
            "preparing" | "uploading" | "downloading" | "cleaning"
        )
    }
    fn to_json(&self, target: &serde_json::Value) -> serde_json::Value {
        serde_json::json!({
            "mode": if self.mode.is_empty() { "remote" } else { self.mode.as_str() },
            "target": target,
            "phase": self.phase,
            "direction": self.direction,
            "sizeMb": self.size_mb,
            "percent": (self.percent * 10.0).round() / 10.0,
            "doneDisplay": speedbackup_native_rs::display_size::binary(self.bytes_done as f64),
            "totalDisplay": speedbackup_native_rs::display_size::binary(self.bytes_total as f64),
            "speedDisplay": display_rate(self.speed_mibs),
            "upDisplay": self.up_mibs.map(display_rate),
            "downDisplay": self.down_mibs.map(display_rate),
            "bytesDone": self.bytes_done,
            "bytesTotal": self.bytes_total,
            "speedMiBs": (self.speed_mibs * 100.0).round() / 100.0,
            "speedMbps": (self.speed_mbps * 10.0).round() / 10.0,
            "elapsedMs": self.elapsed_ms,
            "upMiBs": self.up_mibs.map(|v| (v * 100.0).round() / 100.0),
            "upMbps": self.up_mbps.map(|v| (v * 10.0).round() / 10.0),
            "downMiBs": self.down_mibs.map(|v| (v * 100.0).round() / 100.0),
            "downMbps": self.down_mbps.map(|v| (v * 10.0).round() / 10.0),
            "grade": self.grade,
            "error": self.error,
            "cleanupWarning": self.cleanup_warning,
        })
    }
}

struct TargetCfg {
    protocol: String,
    url: String,
    user: String,
    pass: String,
    ready: bool,
    reason: String,
}

fn read_target(conf_path: &Path) -> TargetCfg {
    let raw = match super::super::runtime_conf::read(conf_path) {
        Ok(s) => s,
        Err(_) => {
            return TargetCfg {
                protocol: String::new(),
                url: String::new(),
                user: String::new(),
                pass: String::new(),
                ready: false,
                reason: "無法讀取設定檔".into(),
            };
        }
    };
    let fields = match super::super::web_settings::parse(&raw) {
        Ok(f) => f,
        Err(_) => {
            return TargetCfg {
                protocol: String::new(),
                url: String::new(),
                user: String::new(),
                pass: String::new(),
                ready: false,
                reason: "設定檔格式無效".into(),
            };
        }
    };
    let get = |k: &str| -> String {
        fields
            .iter()
            .find(|f| f.key == k)
            .map(|f| f.value.clone())
            .unwrap_or_default()
    };
    let loc = super::super::web_settings::backup_location(&raw).unwrap_or_else(|_| "local".into());
    if loc != "remote" {
        return TargetCfg {
            protocol: "local".into(),
            url: String::new(),
            user: String::new(),
            pass: String::new(),
            ready: false,
            reason: "目前為本機備份模式，請先切換至 SMB 或 WebDAV".into(),
        };
    }
    let proto = get("remote_type");
    let (url, user, pass) = match proto.as_str() {
        "smb" => (get("smb_url"), get("smb_remote_user"), get("smb_remote_pass")),
        "webdav" => (
            get("webdav_url"),
            get("webdav_remote_user"),
            get("webdav_remote_pass"),
        ),
        _ => {
            return TargetCfg {
                protocol: proto,
                url: String::new(),
                user: String::new(),
                pass: String::new(),
                ready: false,
                reason: "請先在連線設定選擇 SMB 或 WebDAV".into(),
            };
        }
    };
    if url.is_empty() {
        return TargetCfg {
            protocol: proto,
            url,
            user,
            pass,
            ready: false,
            reason: "遠端位址尚未設定".into(),
        };
    }
    if let Ok(dir) = std::env::var("SPEEDBACKUP_REMOTE_HEALTH_DIR") {
        let snap = super::super::remote_health::snapshot(conf_path, Path::new(&dir));
        let status = snap["status"].as_str().unwrap_or("offline");
        let lan = snap["lanAvailable"].as_bool().unwrap_or(false);
        if status != "ready" || !lan {
            let reason = match snap["reason"].as_str().unwrap_or("") {
                "no_lan" | "no_lan_cellular" => "未連接區域網路，無法進行遠端測速",
                _ if status == "checking" => "正在驗證遠端連線，請稍候",
                _ => "遠端尚未連線，請先確認連線狀態",
            };
            return TargetCfg {
                protocol: proto,
                url,
                user,
                pass,
                ready: false,
                reason: reason.into(),
            };
        }
    }
    TargetCfg {
        protocol: proto,
        url,
        user,
        pass,
        ready: true,
        reason: String::new(),
    }
}

fn grade_for(mibs: f64) -> &'static str {
    if mibs < 5.0 {
        "低速"
    } else if mibs < 25.0 {
        "普通"
    } else if mibs < 80.0 {
        "高速"
    } else {
        "極高速"
    }
}

fn grade_for_local(mibs: f64) -> &'static str {
    if mibs < 300.0 {
        "入門儲存"
    } else if mibs < 900.0 {
        "UFS 2.x"
    } else if mibs < 1800.0 {
        "UFS 3.x"
    } else {
        "UFS 4.x 極速"
    }
}

fn local_bench_file(bytes: u64) -> io::Result<File> {
    const RESERVE: u64 = 512 * 1024 * 1024;
    let mut fsinfo = super::super::StatVfs::default();
    if unsafe { super::super::statvfs(c"/data/local/tmp".as_ptr(), &mut fsinfo) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let block = if fsinfo.f_frsize > 0 { fsinfo.f_frsize } else { fsinfo.f_bsize };
    if fsinfo.f_bavail.saturating_mul(block).saturating_sub(RESERVE) < bytes {
        return Err(io::Error::other("本機測速空間不足，須保留至少 512 MiB"));
    }
    let path = PathBuf::from(format!("/data/local/tmp/.speedbackup_ufs_bench_{}.bin", random_hex()?));
    let file = OpenOptions::new().create_new(true).read(true).write(true).mode(0o600).open(&path)?;
    fs::remove_file(path)?;
    Ok(file)
}

fn run_local_ufs_worker(
    size_mb: u64,
    direction: String,
    state: Arc<Mutex<BenchState>>,
    cancel: Arc<AtomicBool>,
) {
    let bytes_total = size_mb.saturating_mul(1024 * 1024);
    let mut file = match local_bench_file(bytes_total) {
        Ok(file) => file,
        Err(e) => {
            let mut s = state.lock().unwrap();
            s.phase = "error".into();
            s.error = e.to_string();
            return;
        }
    };
    let mut buf = match fill_incompressible_buf(1024 * 1024) {
        Ok(b) => b,
        Err(e) => {
            let mut s = state.lock().unwrap();
            s.phase = "error".into();
            s.error = format!("無法建立隨機資料緩衝：{e}");
            return;
        }
    };
    let do_write = direction == "both" || direction == "up" || direction == "down";
    let measure_write = direction == "both" || direction == "up";
    let do_read = direction == "both" || direction == "down";
    let mut write_mibs: Option<f64> = None;
    let mut read_mibs: Option<f64> = None;
    let mut err_msg = String::new();

    if do_write && !cancel.load(Ordering::Relaxed) {
        {
            let mut s = state.lock().unwrap();
            s.phase = if measure_write { "uploading" } else { "preparing" }.into();
            s.bytes_done = 0;
            s.bytes_total = bytes_total;
            s.percent = 0.0;
            s.speed_mibs = 0.0;
            s.speed_mbps = 0.0;
            s.elapsed_ms = 0;
        }
        let start = Instant::now();
        let mut last_tick = start;
        let mut tracker = RateTracker::new(start);
        let mut done = 0u64;
        let mut seq = 0u64;
        let mut write_err = false;
        while done < bytes_total && !cancel.load(Ordering::Relaxed) {
            let want = ((bytes_total - done) as usize).min(buf.len());
            seq = seq.wrapping_add(1);
            let tag = seq.to_le_bytes();
            for i in 0..8.min(want) {
                buf[i] ^= tag[i];
            }
            if file.write_all(&buf[..want]).is_err() {
                write_err = true;
                break;
            }
            done += want as u64;
            if last_tick.elapsed() >= REFRESH_INTERVAL {
                let now = Instant::now();
                let rate = tracker.record(now, done);
                let mut s = state.lock().unwrap();
                s.bytes_done = done;
                s.percent = done as f64 * 100.0 / bytes_total as f64;
                s.speed_mibs = rate;
                s.speed_mbps = rate * 8.388608;
                s.elapsed_ms = now.duration_since(start).as_millis() as u64;
                last_tick = now;
            }
        }
        // Include sync_all() flush latency in final write throughput so UFS flash commit is measured honestly.
        if !write_err && !cancel.load(Ordering::Relaxed) {
            if file.sync_all().is_err() {
                write_err = true;
            } else {
                let _ = unsafe { posix_fadvise(file.as_raw_fd(), 0, 0, POSIX_FADV_DONTNEED) };
            }
        }

        let elapsed = start.elapsed().as_secs_f64().max(0.001);
        if cancel.load(Ordering::Relaxed) {
            // handled below
        } else if write_err || done != bytes_total {
            err_msg = "本機 UFS 寫入測速失敗，請檢查 /data 剩餘空間".into();
        } else if measure_write {
            let rate = bytes_total as f64 / 1048576.0 / elapsed;
            write_mibs = Some(rate);
            let mut s = state.lock().unwrap();
            s.up_mibs = Some(rate);
            s.up_mbps = Some(rate * 8.388608);
            s.bytes_done = bytes_total;
            s.percent = 100.0;
            s.elapsed_ms = start.elapsed().as_millis() as u64;
        }
    }

    if err_msg.is_empty() && do_read && !cancel.load(Ordering::Relaxed) {
        {
            let mut s = state.lock().unwrap();
            s.phase = "downloading".into();
            s.bytes_done = 0;
            s.bytes_total = bytes_total;
            s.percent = 0.0;
            s.speed_mibs = 0.0;
            s.speed_mbps = 0.0;
            s.elapsed_ms = 0;
        }
        match std::io::Seek::rewind(&mut file) {
            Ok(()) => {
                // Evict page cache before sequential read so we measure real UFS flash throughput.
                unsafe { posix_fadvise(file.as_raw_fd(), 0, 0, POSIX_FADV_DONTNEED); }
                let start = Instant::now();
                let mut last_tick = start;
                let mut tracker = RateTracker::new(start);
                let mut done = 0u64;
                let mut read_err = false;
                while !cancel.load(Ordering::Relaxed) {
                    match file.read(&mut buf) {
                        Ok(0) => break,
                        Ok(n) => {
                            done += n as u64;
                            if last_tick.elapsed() >= REFRESH_INTERVAL {
                                let now = Instant::now();
                                let rate = tracker.record(now, done);
                                let mut s = state.lock().unwrap();
                                s.bytes_done = done;
                                s.percent = (done as f64 * 100.0 / bytes_total as f64).min(100.0);
                                s.speed_mibs = rate;
                                s.speed_mbps = rate * 8.388608;
                                s.elapsed_ms = now.duration_since(start).as_millis() as u64;
                                last_tick = now;
                            }
                        }
                        Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                        Err(_) => {
                            read_err = true;
                            break;
                        }
                    }
                }

                let elapsed = start.elapsed().as_secs_f64().max(0.001);
                if cancel.load(Ordering::Relaxed) {
                    // handled below
                } else if read_err || done != bytes_total {
                    err_msg = "本機 UFS 讀取測速失敗或中斷".into();
                } else {
                    let rate = bytes_total as f64 / 1048576.0 / elapsed;
                    read_mibs = Some(rate);
                    let mut s = state.lock().unwrap();
                    s.down_mibs = Some(rate);
                    s.down_mbps = Some(rate * 8.388608);
                    s.bytes_done = bytes_total;
                    s.percent = 100.0;
                    s.elapsed_ms = start.elapsed().as_millis() as u64;
                }
            }
            Err(e) => err_msg = format!("無法開啟本機暫存檔：{e}"),
        }
    }

    let was_cancelled = cancel.load(Ordering::Relaxed);
    {
        let mut s = state.lock().unwrap();
        s.phase = "cleaning".into();
    }
    drop(file);
    let mut s = state.lock().unwrap();
    if was_cancelled {
        s.phase = "cancelled".into();
    } else if !err_msg.is_empty() {
        s.phase = "error".into();
        s.error = err_msg;
    } else {
        let ref_speed = match (write_mibs, read_mibs) {
            (Some(u), Some(d)) => u.max(d),
            (Some(u), None) => u,
            (None, Some(d)) => d,
            (None, None) => 0.0,
        };
        s.grade = grade_for_local(ref_speed).into();
        s.phase = "done".into();
    }
}

fn valid_cred(s: &str) -> bool {
    !s.contains('\0') && !s.contains('\n') && !s.contains('\r')
}

fn parse_smb_parts(url: &str) -> io::Result<(String, u16, String, String)> {
    let (host, port) = super::super::remote_control::endpoint("smb", url)?;
    let rest = url
        .strip_prefix("smb://")
        .ok_or_else(|| err("SMB 位址無效"))?;
    let (_, path_part) = rest.split_once('/').ok_or_else(|| err("SMB 缺少共享名稱"))?;
    let (share, sub) = match path_part.split_once('/') {
        Some((s, r)) => (s.to_string(), r.trim_matches('/').to_string()),
        None => (path_part.to_string(), String::new()),
    };
    let bad = |s: &str| {
        s.contains("..")
            || s.contains('"')
            || s.contains(';')
            || s.contains('\\')
            || s.chars().any(char::is_control)
    };
    if share.is_empty() || share.chars().any(char::is_whitespace) || bad(&share) || bad(&sub) {
        return Err(err("SMB 路徑無效"));
    }
    Ok((host, port, share, sub))
}

struct SmbBench {
    program: PathBuf,
    args: Vec<std::ffi::OsString>,
}

impl SmbBench {
    fn prepare(tools: &Path, scratch: &super::super::remote_probe::Scratch, cfg: &TargetCfg) -> io::Result<Self> {
        if !valid_cred(&cfg.user) || !valid_cred(&cfg.pass) {
            return Err(err("遠端憑證無效"));
        }
        let (host, port, share, sub) = parse_smb_parts(&cfg.url)?;
        let base = super::super::remote_probe::smb_command(tools, scratch, &host, port, &cfg.user, &cfg.pass, &share)?;
        let mut args: Vec<_> = base.get_args().map(|a| a.to_owned()).collect();
        if args.len() < 4 || args[0] != "-t" || args[args.len() - 2] != "-c" {
            return Err(err("SMB 命令格式無效"));
        }
        args.truncate(args.len() - 2);
        args.drain(..2);
        if !sub.is_empty() {
            args.push("-D".into());
            args.push(sub.replace('/', "\\").into());
        }
        Ok(Self { program: base.get_program().into(), args })
    }

    fn command(&self, action: &str, timeout: &str) -> Command {
        let mut cmd = Command::new(&self.program);
        cmd.args(["-t", timeout]).args(&self.args).args(["-c", action]);
        cmd
    }
    fn stream(&self, action: &str, upload: bool) -> io::Result<Child> {
        let mut cmd = self.command(action, "300");
        if upload {
            cmd.stdin(Stdio::piped()).stdout(Stdio::null());
        } else {
            cmd.stdin(Stdio::null()).stdout(Stdio::piped());
        }
        cmd.stderr(Stdio::null()).spawn()
    }
}

fn webdav_cmd(tools: &Path, action: &str, user: &str, pass: &str, extra: &[&str]) -> Command {
    let mut cmd = Command::new("/system/bin/app_process");
    cmd.current_dir("/")
        .env("CLASSPATH", tools.join("classes.dex"))
        .env("SPEEDBACKUP_WEBDAV_USER", user)
        .env("SPEEDBACKUP_WEBDAV_PASS", pass)
        .args(["/system/bin", "com.xayah.dex.WebDavUtil", action, "--env", "--env"])
        .args(extra);
    cmd
}

fn run_bench_worker(
    cfg: TargetCfg,
    size_mb: u64,
    direction: String,
    state: Arc<Mutex<BenchState>>,
    cancel: Arc<AtomicBool>,
    active_pid: Arc<Mutex<Option<u32>>>,
) {
    let bytes_total = size_mb.saturating_mul(1024 * 1024);
    let tools = match std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.to_path_buf()))
    {
        Some(t) => t,
        None => {
            let mut s = state.lock().unwrap();
            s.phase = "error".into();
            s.error = "找不到工具目錄".into();
            return;
        }
    };
    let scratch = match super::super::remote_probe::Scratch::new() {
        Ok(s) => s,
        Err(e) => {
            let mut s = state.lock().unwrap();
            s.phase = "error".into();
            s.error = format!("無法建立暫存環境：{e}");
            return;
        }
    };
    let uuid = random_hex().unwrap_or_else(|_| "0000000000000000".into());
    let remote_dir = format!(".speedbackup_speedtest_{}", &uuid[..16.min(uuid.len())]);
    let base_url = cfg.url.trim_end_matches('/').to_string();

    let smb_info = if cfg.protocol == "smb" {
        match SmbBench::prepare(&tools, &scratch, &cfg) {
            Ok(v) => Some(v),
            Err(e) => {
                let mut s = state.lock().unwrap();
                s.phase = "error".into();
                s.error = e.to_string();
                return;
            }
        }
    } else {
        None
    };

    // 1. Create remote test dir
    let mk_ok = if let Some(smb) = &smb_info {
        smb.command(&format!("mkdir \"{remote_dir}\""), "60").output()
        .is_ok_and(|o| o.status.success())
    } else {
        webdav_cmd(&tools, "mkdirrel", &cfg.user, &cfg.pass, &[&base_url, &remote_dir])
            .output()
            .is_ok_and(|o| o.status.success())
    };
    if !mk_ok {
        let mut s = state.lock().unwrap();
        s.phase = "error".into();
        s.error = format!("無法建立遠端測速目錄，請檢查權限與路徑（{remote_dir}）");
        return;
    }

    let do_upload = direction == "both" || direction == "up" || direction == "down";
    let measure_upload = direction == "both" || direction == "up";
    let do_download = direction == "both" || direction == "down";

    let mut up_mibs: Option<f64> = None;
    let mut down_mibs: Option<f64> = None;
    let mut err_msg = String::new();

    // 2. Upload (also stages remote payload for download-only mode)
    if do_upload && !cancel.load(Ordering::Relaxed) {
        {
            let mut s = state.lock().unwrap();
            s.phase = if measure_upload { "uploading" } else { "preparing" }.into();
            s.bytes_done = 0;
            s.bytes_total = bytes_total;
            s.percent = 0.0;
            s.speed_mibs = 0.0;
            s.speed_mbps = 0.0;
            s.elapsed_ms = 0;
        }
        let child_res = if let Some(smb) = &smb_info {
            smb.stream(&format!("put - \"{remote_dir}\\payload.bin\""), true)
        } else {
            let rel = format!("{remote_dir}/payload.bin");
            webdav_cmd(&tools, "putstdinchunkedrel", &cfg.user, &cfg.pass, &[&base_url, &rel])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
        };
        match child_res {
            Ok(mut child) => {
                *active_pid.lock().unwrap() = Some(child.id());
                let mut stdin = child.stdin.take().unwrap();
                let mut buf = match fill_incompressible_buf(256 * 1024) {
                    Ok(b) => b,
                    Err(e) => {
                        let _ = child.kill();
                        let _ = child.wait();
                        *active_pid.lock().unwrap() = None;
                        err_msg = format!("無法讀取隨機源：{e}");
                        let mut s = state.lock().unwrap();
                        s.phase = "cleaning".into();
                        drop(s);
                        cleanup_remote(&tools, &cfg, &smb_info, &base_url, &remote_dir, &state, &err_msg, false);
                        return;
                    }
                };
                let start = Instant::now();
                let mut last_tick = start;
                let mut tracker = RateTracker::new(start);
                let mut done = 0u64;
                let mut seq = 0u64;
                let mut write_err = false;
                while done < bytes_total && !cancel.load(Ordering::Relaxed) {
                    let want = ((bytes_total - done) as usize).min(buf.len());
                    seq = seq.wrapping_add(1);
                    let tag = seq.to_le_bytes();
                    for i in 0..8.min(want) {
                        buf[i] ^= tag[i];
                    }
                    if stdin.write_all(&buf[..want]).is_err() {
                        write_err = true;
                        break;
                    }
                    done += want as u64;
                    if last_tick.elapsed() >= REFRESH_INTERVAL {
                        let now = Instant::now();
                        let rate = tracker.record(now, done);
                        let mut s = state.lock().unwrap();
                        s.bytes_done = done;
                        s.percent = done as f64 * 100.0 / bytes_total as f64;
                        s.speed_mibs = rate;
                        s.speed_mbps = rate * 8.388608;
                        s.elapsed_ms = now.duration_since(start).as_millis() as u64;
                        last_tick = now;
                    }
                }
                drop(stdin);
                if cancel.load(Ordering::Relaxed) {
                    let _ = child.kill();
                }
                let status = child.wait();
                *active_pid.lock().unwrap() = None;
                let elapsed = start.elapsed().as_secs_f64().max(0.001);
                if cancel.load(Ordering::Relaxed) {
                    // handled below
                } else if write_err || done != bytes_total || !status.is_ok_and(|st| st.success()) {
                    err_msg = "上傳測速失敗或中斷，請檢查連線與遠端空間".into();
                } else if measure_upload {
                    let rate = bytes_total as f64 / 1048576.0 / elapsed;
                    up_mibs = Some(rate);
                    let mut s = state.lock().unwrap();
                    s.up_mibs = Some(rate);
                    s.up_mbps = Some(rate * 8.388608);
                    s.bytes_done = bytes_total;
                    s.percent = 100.0;
                }
            }
            Err(e) => err_msg = format!("無法啟動上傳程序：{e}"),
        }
    }

    // 3. Download
    if err_msg.is_empty() && do_download && !cancel.load(Ordering::Relaxed) {
        {
            let mut s = state.lock().unwrap();
            s.phase = "downloading".into();
            s.bytes_done = 0;
            s.bytes_total = bytes_total;
            s.percent = 0.0;
            s.speed_mibs = 0.0;
            s.speed_mbps = 0.0;
            s.elapsed_ms = 0;
        }
        let child_res = if let Some(smb) = &smb_info {
            smb.stream(&format!("get \"{remote_dir}\\payload.bin\" -"), false)
        } else {
            let rel = format!("{remote_dir}/payload.bin");
            webdav_cmd(&tools, "getstdoutrel", &cfg.user, &cfg.pass, &[&base_url, &rel])
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .spawn()
        };
        match child_res {
            Ok(mut child) => {
                *active_pid.lock().unwrap() = Some(child.id());
                let mut stdout = child.stdout.take().unwrap();
                let mut buf = vec![0u8; 256 * 1024];
                let start = Instant::now();
                let mut last_tick = start;
                let mut tracker = RateTracker::new(start);
                let mut done = 0u64;
                let mut read_err = false;
                while !cancel.load(Ordering::Relaxed) {
                    match stdout.read(&mut buf) {
                        Ok(0) => break,
                        Ok(n) => {
                            done += n as u64;
                            if last_tick.elapsed() >= REFRESH_INTERVAL {
                                let now = Instant::now();
                                let rate = tracker.record(now, done);
                                let mut s = state.lock().unwrap();
                                s.bytes_done = done;
                                s.percent = (done as f64 * 100.0 / bytes_total as f64).min(100.0);
                                s.speed_mibs = rate;
                                s.speed_mbps = rate * 8.388608;
                                s.elapsed_ms = now.duration_since(start).as_millis() as u64;
                                last_tick = now;
                            }
                        }
                        Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                        Err(_) => {
                            read_err = true;
                            break;
                        }
                    }
                }
                drop(stdout);
                if cancel.load(Ordering::Relaxed) {
                    let _ = child.kill();
                }
                let status = child.wait();
                *active_pid.lock().unwrap() = None;
                let elapsed = start.elapsed().as_secs_f64().max(0.001);
                if cancel.load(Ordering::Relaxed) {
                    // handled below
                } else if read_err || done != bytes_total || !status.is_ok_and(|st| st.success()) {
                    err_msg = "下載測速失敗或中斷，請檢查連線狀態".into();
                } else {
                    let rate = bytes_total as f64 / 1048576.0 / elapsed;
                    down_mibs = Some(rate);
                    let mut s = state.lock().unwrap();
                    s.down_mibs = Some(rate);
                    s.down_mbps = Some(rate * 8.388608);
                    s.bytes_done = bytes_total;
                    s.percent = 100.0;
                }
            }
            Err(e) => err_msg = format!("無法啟動下載程序：{e}"),
        }
    }

    // 4. Cleanup remote temp directory
    let was_cancelled = cancel.load(Ordering::Relaxed);
    {
        let mut s = state.lock().unwrap();
        s.phase = "cleaning".into();
    }
    cleanup_remote(&tools, &cfg, &smb_info, &base_url, &remote_dir, &state, &err_msg, was_cancelled);
    if err_msg.is_empty() && !was_cancelled {
        let mut s = state.lock().unwrap();
        let ref_speed = match (up_mibs, down_mibs) {
            (Some(u), Some(d)) => u.min(d),
            (Some(u), None) => u,
            (None, Some(d)) => d,
            (None, None) => 0.0,
        };
        s.grade = grade_for(ref_speed).into();
        s.phase = "done".into();
    }
}

fn cleanup_remote(
    tools: &Path,
    cfg: &TargetCfg,
    smb_info: &Option<SmbBench>,
    base_url: &str,
    remote_dir: &str,
    state: &Arc<Mutex<BenchState>>,
    err_msg: &str,
    was_cancelled: bool,
) {
    let ok = if let Some(smb) = smb_info {
        let _ = smb.command(&format!("del \"{remote_dir}\\payload.bin\""), "60").output();
        smb.command(&format!("rmdir \"{remote_dir}\""), "60").output()
        .is_ok_and(|o| o.status.success())
    } else {
        webdav_cmd(tools, "deleterel", &cfg.user, &cfg.pass, &[base_url, remote_dir])
            .output()
            .is_ok_and(|o| o.status.success())
    };
    let mut s = state.lock().unwrap();
    if !ok {
        s.cleanup_warning = format!("遠端暫存清理失敗，請手動刪除目錄：{remote_dir}");
    }
    if was_cancelled {
        s.phase = "cancelled".into();
    } else if !err_msg.is_empty() {
        s.phase = "error".into();
        s.error = err_msg.to_string();
    }
}

pub fn run(args: &[String]) -> i32 {
    let conf_path = match args.first() {
        Some(p) => PathBuf::from(p),
        None => return 64,
    };
    let result = (|| -> io::Result<i32> {
        let token = random_hex()?;
        let (listener, host) = ui_bind()?;
        listener.set_nonblocking(true)?;
        let url = format!("unix://{host}/#{token}");
        let mut _console_page = web_console::Page::register(&url, true)?;
        let state = Arc::new(Mutex::new(BenchState::idle()));
        let cancel = Arc::new(AtomicBool::new(false));
        let stream_shutdown = Arc::new(AtomicBool::new(false));
        let active_pid: Arc<Mutex<Option<u32>>> = Arc::new(Mutex::new(None));
        let mut worker: Option<std::thread::JoinHandle<()>> = None;
        let owner_ppid = std::os::unix::process::parent_id();

        loop {
            if std::os::unix::process::parent_id() != owner_ppid {
                cancel.store(true, Ordering::SeqCst);
                stream_shutdown.store(true, Ordering::SeqCst);
                if let Some(pid) = *active_pid.lock().unwrap() {
                    let _ = Command::new("kill").args(["-TERM", &pid.to_string()]).status();
                }
                if let Some(handle) = worker.take() {
                    let _ = handle.join();
                }
                return Ok(0);
            }
            match listener.accept() {
                Ok((mut stream, _)) => {
                    let req = match request(&mut stream) {
                        Ok(r) => r,
                        Err(_) => continue,
                    };
                    if req.headers.get("x-speedbackup-token").map(String::as_str) != Some(token.as_str()) {
                        let _ = respond(&mut stream, "403 Forbidden", "text/plain", "forbidden");
                        continue;
                    }
                    if req.method == "GET" && req.path == "/api/session" {
                        let _ = respond(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            "{\"protocol\":1,\"native\":true,\"kind\":\"speedtest\"}",
                        );
                        continue;
                    }
                    if appearance_request(&mut stream, &req) {
                        continue;
                    }
                    if req.method == "GET" && req.path == "/api/speedtest" {
                        let t = read_target(&conf_path);
                        let target_json = serde_json::json!({
                            "protocol": t.protocol,
                            "url": t.url,
                            "ready": t.ready,
                            "reason": t.reason,
                        });
                        let body = state.lock().unwrap().to_json(&target_json).to_string();
                        let _ = respond(&mut stream, "200 OK", "application/json", &body);
                        continue;
                    }
                    if req.method == "GET" && req.path == "/api/speedtest-stream" {
                        let st = Arc::clone(&state);
                        let shutdown = Arc::clone(&stream_shutdown);
                        let conf_clone = conf_path.clone();
                        std::thread::spawn(move || {
                            let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
                            let header = "HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson; charset=utf-8\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
                            if stream.write_all(header.as_bytes()).is_err() {
                                return;
                            }
                            let mut last_line = String::new();
                            let mut last_target_check = Instant::now() - Duration::from_secs(10);
                            let mut cached_target = serde_json::Value::Null;
                            while !shutdown.load(Ordering::SeqCst) {
                                let (running, snapshot) = {
                                    let guard = st.lock().unwrap();
                                    let run = guard.running();
                                    if (!run && last_target_check.elapsed() >= Duration::from_millis(800)) || cached_target.is_null() {
                                        let t = read_target(&conf_clone);
                                        cached_target = serde_json::json!({
                                            "protocol": t.protocol,
                                            "url": t.url,
                                            "ready": t.ready,
                                            "reason": t.reason,
                                        });
                                        last_target_check = Instant::now();
                                    }
                                    (run, guard.to_json(&cached_target).to_string())
                                };
                                if snapshot != last_line {
                                    let mut payload = snapshot.clone();
                                    payload.push('\n');
                                    if stream.write_all(payload.as_bytes()).is_err() || stream.flush().is_err() {
                                        break;
                                    }
                                    last_line = snapshot;
                                }
                                std::thread::sleep(if running {
                                    REFRESH_INTERVAL
                                } else {
                                    Duration::from_millis(250)
                                });
                            }
                        });
                        continue;
                    }
                    if req.method == "POST" && req.path == "/api/start" {
                        if state.lock().unwrap().running() {
                            let _ = respond(&mut stream, "400 Bad Request", "text/plain", "測速進行中");
                            continue;
                        }
                        let parsed: serde_json::Value = match serde_json::from_str(&req.body) {
                            Ok(v) => v,
                            Err(_) => {
                                let _ = respond(&mut stream, "400 Bad Request", "text/plain", "參數無效");
                                continue;
                            }
                        };
                        let mode = parsed["mode"].as_str().unwrap_or("remote").to_string();
                        let size_mb = parsed["sizeMb"].as_u64().unwrap_or(5120);
                        let direction = parsed["direction"].as_str().unwrap_or("both").to_string();
                        if !matches!(mode.as_str(), "remote" | "local")
                            || !(16..=65536).contains(&size_mb)
                            || !matches!(direction.as_str(), "both" | "up" | "down")
                        {
                            let _ = respond(&mut stream, "400 Bad Request", "text/plain", "測速模式、大小或方向無效（需 16–65536 MiB）");
                            continue;
                        }
                        let cfg = if mode == "remote" {
                            let c = read_target(&conf_path);
                            if !c.ready {
                                let _ = respond(&mut stream, "400 Bad Request", "text/plain", &c.reason);
                                continue;
                            }
                            Some(c)
                        } else {
                            None
                        };
                        if let Some(prev) = worker.take() {
                            let _ = prev.join();
                        }
                        cancel.store(false, Ordering::SeqCst);
                        {
                            let mut s = state.lock().unwrap();
                            *s = BenchState {
                                mode: mode.clone(),
                                phase: "preparing".into(),
                                direction: direction.clone(),
                                size_mb,
                                bytes_total: size_mb.saturating_mul(1024 * 1024),
                                ..BenchState::default()
                            };
                        }
                        let st = Arc::clone(&state);
                        let cn = Arc::clone(&cancel);
                        let pid = Arc::clone(&active_pid);
                        worker = Some(std::thread::spawn(move || {
                            if let Some(c) = cfg {
                                run_bench_worker(c, size_mb, direction, st, cn, pid);
                            } else {
                                run_local_ufs_worker(size_mb, direction, st, cn);
                            }
                        }));
                        let _ = respond(&mut stream, "200 OK", "text/plain", "started");
                        continue;
                    }
                    if req.method == "POST" && req.path == "/api/stop" {
                        cancel.store(true, Ordering::SeqCst);
                        if let Some(pid) = *active_pid.lock().unwrap() {
                            let _ = Command::new("kill").args(["-TERM", &pid.to_string()]).status();
                        }
                        let _ = respond(&mut stream, "200 OK", "text/plain", "stopping");
                        continue;
                    }
                    if req.method == "POST" && (req.path == "/api/cancel" || req.path == "/api/close") {
                        cancel.store(true, Ordering::SeqCst);
                        stream_shutdown.store(true, Ordering::SeqCst);
                        if let Some(pid) = *active_pid.lock().unwrap() {
                            let _ = Command::new("kill").args(["-TERM", &pid.to_string()]).status();
                        }
                        if let Some(handle) = worker.take() {
                            let _ = handle.join();
                        }
                        if let Some(page) = _console_page.as_mut() {
                            let _ = page.return_to_menu();
                        }
                        let _ = respond(&mut stream, "200 OK", "text/plain", "closed");
                        return Ok(0);
                    }
                    let _ = respond(&mut stream, "404 Not Found", "text/plain", "not found");
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(10));
                }
                Err(e) => return Err(e),
            }
        }
    })();
    match result {
        Ok(code) => code,
        Err(e) => {
            ui_error("speedtest-web", &e.to_string());
            65
        }
    }
}

#[cfg(test)]
mod display_tests {
    use super::*;

    #[test]
    #[cfg(target_os = "android")]
    fn local_bench_rejects_oversize_and_uses_unlinked_storage() {
        use std::os::unix::fs::MetadataExt;
        assert!(local_bench_file(u64::MAX).unwrap_err().to_string().contains("512 MiB"));
        let file = local_bench_file(16 * 1024 * 1024).unwrap();
        assert_eq!(file.metadata().unwrap().nlink(), 0);
        drop(file);
        let state = Arc::new(Mutex::new(BenchState::idle()));
        run_local_ufs_worker(16, "both".into(), state.clone(), Arc::new(AtomicBool::new(false)));
        let result = state.lock().unwrap();
        assert_eq!(result.phase, "done", "{}", result.error);
        assert!(result.up_mibs.is_some() && result.down_mibs.is_some());
    }

    #[test]
    fn speedtest_displays_unrounded_rates_in_tar_units() {
        let state = BenchState {
            bytes_done: 1023,
            bytes_total: 1 << 30,
            speed_mibs: 1.0 / 1024.0,
            up_mibs: Some(0.5),
            down_mibs: Some(1024.0),
            ..BenchState::default()
        };
        let info = state.to_json(&serde_json::Value::Null);
        assert_eq!(info["speedDisplay"], "1.00 KB");
        assert_eq!(info["upDisplay"], "512.00 KB");
        assert_eq!(info["downDisplay"], "1.00 GB");
        assert_eq!(info["doneDisplay"], "1023.00 B");
        assert_eq!(info["totalDisplay"], "1.00 GB");
        assert_eq!(display_rate(1.0), "1.00 MB");
        assert_eq!(display_rate(1.0 / 1048576.0), "1.00 B");
        assert!(BenchState::idle().to_json(&serde_json::Value::Null)["upDisplay"].is_null());
    }

    #[test]
    fn rate_tracker_sliding_window_and_local_grades() {
        let t0 = Instant::now();
        let mut tr = RateTracker::new(t0);
        let r1 = tr.record(t0 + Duration::from_millis(250), 25 * 1048576);
        assert!((r1 - 100.0).abs() < 1.0, "got {r1}");
        let r2 = tr.record(t0 + Duration::from_millis(750), 125 * 1048576);
        assert!((r2 - 200.0).abs() < 1.0, "got {r2}");
        assert_eq!(grade_for_local(250.0), "入門儲存");
        assert_eq!(grade_for_local(700.0), "UFS 2.x");
        assert_eq!(grade_for_local(1500.0), "UFS 3.x");
        assert_eq!(grade_for_local(3200.0), "UFS 4.x 極速");
    }
}
