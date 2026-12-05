//! One-session Unix-socket list editor. No shell execution from HTTP input.
#[path = "lan_discovery.rs"]
pub(crate) mod lan_discovery;
#[path = "selection_flow.rs"]
mod selection_flow;
#[path = "selection_plan.rs"]
mod selection_plan;
#[path = "timeline_options.rs"]
mod timeline_options;
#[path = "process_monitor.rs"]
mod process_monitor;
#[path = "ui_socket_label.rs"]
mod ui_socket_label;
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File, Metadata, OpenOptions},
    io::{self, Read, Write},
    os::unix::net::{UnixListener as UiListener, UnixStream as UiStream},
    os::{
        fd::AsRawFd,
        unix::fs::{MetadataExt, OpenOptionsExt},
    },
    path::{Path, PathBuf},
    process::{Command, Stdio},
    time::{Duration, Instant},
};
#[cfg(target_os="android")] use std::os::android::net::SocketAddrExt;
#[cfg(target_os="linux")] use std::os::linux::net::SocketAddrExt;
fn needs_ui_socket_label(context:&str)->bool {
    // Root managers also ship kernels using the older `su` domain. The APK
    // must reach its authenticated UI socket regardless of that domain name.
    matches!(context.trim_end_matches(['\n','\0']),"u:r:magisk:s0"|"u:r:ksu:s0"|"u:r:su:s0")
}
fn ui_bind()->io::Result<(UiListener,String)> {
    ui_bind_with_owner().map(|(listener,name,_)|(listener,name))
}
fn ui_bind_with_owner()->io::Result<(UiListener,String,Option<u32>)> {
    let name=format!("sb-ui-{}",random_hex()?);
    let address=std::os::unix::net::SocketAddr::from_abstract_name(&name)?;
    #[cfg(target_os="android")]
    let (listener,owner)={
        if !cfg!(test)&&needs_ui_socket_label(&fs::read_to_string("/proc/thread-self/attr/current")?) {
            let (context,uid)=ui_context()?;
            (ui_socket_label::bind_abstract(&context,&name)?,Some(uid))
        } else {(UiListener::bind_addr(&address)?,None)}
    };
    #[cfg(not(target_os="android"))]
    let (listener,owner)=(UiListener::bind_addr(&address)?,None);
    Ok((listener,name,owner))
}
#[cfg(target_os="android")]
fn ui_context()->io::Result<(String,u32)> {
    let exe=std::env::current_exe()?;
    let dex=exe.parent().ok_or_else(||err("native parent"))?.join("classes.dex");
    let metadata=||->io::Result<String>{
        // The path is only a rendezvous hint, never authoritative metadata.
        // Authenticate the kernel peer before accepting a daemon response.
        if let Ok(path)=std::env::var("SPEEDBACKUP_DEX_HEALTH_SOCKET") {
            if let Ok(mut s)=UiStream::connect(path) {
                unsafe extern "C"{fn getsockopt(fd:i32,l:i32,o:i32,v:*mut std::ffi::c_void,n:*mut u32)->i32;}
                let mut cred=[0u32;3];let mut size=12u32;
                if unsafe{getsockopt(s.as_raw_fd(),1,17,cred.as_mut_ptr().cast(),&mut size)}!=0||size!=12||cred[1]!=0{return Err(err("metadata peer"));}
                s.set_read_timeout(Some(Duration::from_secs(8)))?;s.set_write_timeout(Some(Duration::from_secs(2)))?;
                s.write_all(b"ui-socket-metadata\n")?;s.shutdown(std::net::Shutdown::Write)?;
                let mut text=String::new();s.take(8193).read_to_string(&mut text)?;
                if text.len()>8192{return Err(err("metadata length"));}
                if text.starts_with("RESULT 0 OK\n") {
                    if let Some(line)=text.lines().last(){return Ok(line.into());}
                }
            }
        }
        let (status,text)=bounded_output(Command::new("/system/bin/app_process").current_dir("/").env("CLASSPATH",&dex).args(["/system/bin","com.xayah.dex.AppListReturn","--socket-metadata"]),10)?;
        if !status.success(){return Err(err("host metadata unavailable"));}Ok(text.trim_end_matches('\n').into())
    };
    let line=metadata()?;
    let fields:Vec<_>=line.split('\t').collect();
    if fields.len()!=3||fields[0]!="UI_META"{return Err(err("host metadata invalid"));}
    let (status,label)=bounded_output(Command::new(&exe).args(["--resolve-ui-context",fields[1],fields[2],"io.github.yawasau.speedbackup.webview"]),8)?;
    if !status.success(){return Err(err("platform socket context unavailable"));}
    let label=label.trim_end_matches('\n');
    if label.is_empty()||label.len()>4096||label.bytes().any(|b|b<=32||b>=127){return Err(err("platform socket context invalid"));}
    Ok((label.into(),fields[1].parse().map_err(|_|err("host uid invalid"))?))
}
fn ui_name(name:&str)->bool {name.strip_prefix("sb-ui-").is_some_and(|s|s.len()==64&&s.bytes().all(|b|b.is_ascii_digit()||(b'a'..=b'f').contains(&b)))}
fn ui_connect(name:&str)->io::Result<UiStream> {
    if !ui_name(name){return Err(err("invalid Unix endpoint"));}
    UiStream::connect_addr(&std::os::unix::net::SocketAddr::from_abstract_name(name)?)
}
// Wake on either a new connection or a parsed request, rather than adding a
// 10 ms accept-poll delay to every sequential startup API call. The socket pair
// is owned by the session; request workers keep only their notification end.
struct RequestWake {
    reader: std::os::unix::net::UnixDatagram,
    writer: std::sync::Arc<std::os::unix::net::UnixDatagram>,
}
impl RequestWake {
    fn new() -> io::Result<Self> {
        let (reader,writer)=std::os::unix::net::UnixDatagram::pair()?;
        reader.set_nonblocking(true)?;writer.set_nonblocking(true)?;
        Ok(Self{reader,writer:std::sync::Arc::new(writer)})
    }
    fn wait(&self,listener:&UiListener)->io::Result<()> {
        self.wait_with(listener,None)
    }
    fn wait_with(&self,listener:&UiListener,external:Option<i32>)->io::Result<()> {
        let mut fds=[speedbackup_native_rs::PollFd{fd:listener.as_raw_fd(),events:1,revents:0},
            speedbackup_native_rs::PollFd{fd:self.reader.as_raw_fd(),events:1,revents:0},
            speedbackup_native_rs::PollFd{fd:external.unwrap_or(-1),events:1,revents:0}];
        let result=unsafe{speedbackup_native_rs::poll(fds.as_mut_ptr(),3,100)};
        if result<0 {let e=io::Error::last_os_error();if e.kind()!=io::ErrorKind::Interrupted{return Err(e);}}
        let mut byte=[0u8;64];while self.reader.recv(&mut byte).is_ok(){}
        Ok(())
    }
}
pub(super) fn terminal_text(text: &str) -> String {
    let lang = std::env::var("SPEEDBACKUP_UI_LANGUAGE").ok().filter(|v| matches!(v.as_str(),"zh-Hans"|"zh-Hant")).unwrap_or_else(||std::env::var("SCRIPT_LANG").unwrap_or_default());
    let simplified = match lang.as_str() {
        "CN" | "cn" | "zh-Hans" => true,
        "TW" | "tw" | "zh-Hant" => false,
        _ => matches!(web_language(None).as_deref(), Ok("zh-Hans")),
    };
    if simplified { super::opencc::t2s(text) } else { text.to_owned() }
}
// Human-facing notices must not abort a successfully detached worker when its
// terminal/pipe disappears. Machine-readable command output keeps its contract.
fn terminal_notice(text:&str) { terminal_notice_to(&mut io::stdout().lock(),text); }
fn terminal_notice_to(output:&mut impl Write,text:&str) {
    if let Err(error)=writeln!(output,"{}",terminal_text(text)) {
        ui_error("terminal-output",&format!("kind={:?} errno={:?} notice-only=true",error.kind(),error.raw_os_error()));
    }
}
macro_rules! terminal_println { ($($arg:tt)*) => { terminal_notice(&format!($($arg)*)) }; }
macro_rules! terminal_eprintln { ($($arg:tt)*) => { eprintln!("{}", terminal_text(&format!($($arg)*))) }; }
const LIMIT: usize = 4 * 1024 * 1024;
// Read-only, token-authenticated picker. Never execute a path as a command.
fn picker_directory(base: &Path, value: &str) -> io::Result<PathBuf> {
    if value.len() > 4096 || value.chars().any(|c| c.is_control()) {
        return Err(err("路徑含不支援的字元或過長"));
    }
    let user = speedbackup_native_rs::host_user();
    let storage = if user == 0 {
        PathBuf::from("/storage/emulated/0")
    } else {
        let fuse = PathBuf::from(format!("/mnt/user/{user}/emulated/{user}"));
        if fuse.is_dir() { fuse } else { PathBuf::from(format!("/storage/emulated/{user}")) }
    };
    let alias = Path::new("/sdcard");
    let p = if let Ok(relative) = Path::new(value).strip_prefix(alias) {
        Path::new(&storage).join(relative)
    } else if value.is_empty() && base == alias {
        PathBuf::from(&storage)
    } else if value.is_empty() { base.to_path_buf() } else if Path::new(value).is_absolute() {
        PathBuf::from(value)
    } else { base.join(value) };
    let mut p = fs::canonicalize(p)?;
    if ["/proc", "/sys", "/dev"].iter().any(|root| p.starts_with(root)) {
        return Err(err("此系統虛擬目錄不提供瀏覽"));
    }
    if p.is_file() { p.pop(); }
    if !p.is_dir() { return Err(err("不是可瀏覽的資料夾")); }
    Ok(p)
}
fn is_archive_file_name(name: &str) -> bool {
    let l = name.to_ascii_lowercase();
    l.ends_with(".tar") || l.ends_with(".tar.zst") || l.ends_with(".tar.lz4") || l.ends_with(".zst") || l.ends_with(".lz4") || l.ends_with(".gz") || l.ends_with(".xz") || l.ends_with(".tgz")
}

fn dir_has_speedbackup_app_pair(dir: &Path) -> bool {
    if !fs::symlink_metadata(dir.join("app_details.json")).is_ok_and(|m| m.is_file() && m.len() > 2) {
        return false;
    }
    let Ok(rd) = fs::read_dir(dir) else { return false; };
    for e in rd.take(16).flatten() {
        if !e.file_type().is_ok_and(|t| t.is_file()) { continue; }
        let n = e.file_name();
        let l = n.to_string_lossy().to_ascii_lowercase();
        if l.starts_with("apk.") || l.starts_with("user.") || l.starts_with("user_de.") || l.starts_with("data.") || l.starts_with("obb.") || l.ends_with(".apk") {
            return true;
        }
    }
    false
}

fn quick_is_backup_set(dir: &Path) -> bool {
    if let Some(name) = dir.file_name().and_then(|n| n.to_str()) {
        if matches!(
            name,
            "Android" | "DCIM" | "Pictures" | "Movies" | "Music" | "Download" | "Documents"
                | "Notifications" | "Ringtones" | "Alarms" | "Podcasts" | "Audiobooks" | "LOST.DIR"
        ) {
            return false;
        }
    }
    if fs::symlink_metadata(dir.join("wifi").join("wifi.json")).is_ok_and(|m| m.is_file())
        || fs::symlink_metadata(dir.join("communications").join("messages.current")).is_ok_and(|m| m.is_file())
        || fs::symlink_metadata(dir.join("communications").join("calls.current")).is_ok_and(|m| m.is_file())
    {
        return true;
    }
    let Ok(rd) = fs::read_dir(dir) else { return false; };
    for entry in rd.take(24).flatten() {
        if !entry.file_type().is_ok_and(|t| t.is_dir()) { continue; }
        let fname = entry.file_name();
        let Some(name) = fname.to_str() else { continue; };
        if name.starts_with('.') { continue; }
        if name == "Media" {
            if let Ok(mrd) = fs::read_dir(entry.path()) {
                for me in mrd.take(16).flatten() {
                    if me.file_type().is_ok_and(|t| t.is_file()) && is_archive_file_name(&me.file_name().to_string_lossy()) {
                        return true;
                    }
                }
            }
        } else if !matches!(name, "tools" | "wifi" | "telephony" | "communications" | "log" | "contacts" | "sms" | "calllog" | "Android")
            && dir_has_speedbackup_app_pair(&entry.path())
        {
            return true;
        }
    }
    false
}

fn picker_shortcuts() -> String {
    let user = speedbackup_native_rs::host_user();
    let internal = if user == 0 {
        PathBuf::from("/storage/emulated/0")
    } else {
        let fuse = PathBuf::from(format!("/mnt/user/{user}/emulated/{user}"));
        if fuse.is_dir() { fuse } else { PathBuf::from(format!("/storage/emulated/{user}")) }
    };
    let mut items: Vec<(String, String)> = Vec::new();
    if let Some(s) = internal.to_str() {
        items.push(("內部儲存".into(), s.to_owned()));
        for (lbl, sub) in [("下載", "Download"), ("文件", "Documents")] {
            let p = internal.join(sub);
            if p.is_dir() {
                if let Some(ps) = p.to_str() {
                    items.push((lbl.into(), ps.to_owned()));
                }
            }
        }
    }
    if let Ok(rd) = fs::read_dir("/storage") {
        let mut ext = Vec::new();
        for e in rd.flatten() {
            let name = e.file_name();
            let Some(ns) = name.to_str() else { continue; };
            if matches!(ns, "emulated" | "self") || ns.starts_with('.') || ns.chars().any(char::is_control) {
                continue;
            }
            let p = e.path();
            if fs::symlink_metadata(&p).is_ok_and(|m| m.is_dir()) {
                if let Some(ps) = p.to_str() {
                    ext.push((format!("外置 · {ns}"), ps.to_owned()));
                }
            }
        }
        ext.sort();
        items.extend(ext);
    }
    items
        .into_iter()
        .map(|(l, p)| format!("{{\"label\":{},\"path\":{}}}", json(&l), json(&p)))
        .collect::<Vec<_>>()
        .join(",")
}

pub(super) fn picker_listing(
    base: &Path,
    value: &str,
    offset: usize,
    include_files: bool,
    show_hidden: bool,
    sort_by: &str,
    sort_desc: bool,
) -> io::Result<String> {
    if offset > 100_000 { return Err(err("目錄項目過多，請輸入更精確的路徑")); }
    let dir = picker_directory(base, value)?;
    let mut rows = Vec::new();
    // Stable filtered ordering before pagination. Bound enumeration and response;
    // read_dir order is not stable across requests and must not define cursors.
    for (index, entry) in fs::read_dir(&dir)?.enumerate() {
        if index >= 100_000 { return Err(err("目錄項目過多，請輸入更精確的路徑")); }
        let entry = entry?;
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue; };
        let hidden = name.starts_with('.');
        if (!show_hidden && hidden) || name.chars().any(|c| c.is_control()) { continue; }
        let kind = entry.file_type()?;
        // Do not follow arbitrary symlinks or device nodes while enumerating.
        if !kind.is_dir() && !(include_files && kind.is_file()) { continue; }
        let path = entry.path();
        let Some(path_str) = path.to_str() else { continue; };
        let meta = fs::symlink_metadata(&path).ok();
        let size = if kind.is_file() { meta.as_ref().map(|m| m.len()).unwrap_or(0) } else { 0 };
        let mtime = meta.as_ref().map(|m| m.mtime()).unwrap_or(0);
        let backup_set = kind.is_dir() && !hidden && quick_is_backup_set(&path);
        let row_json = format!(
            "{{\"name\":{},\"path\":{},\"directory\":{},\"size\":{},\"mtime\":{},\"hidden\":{},\"backupSet\":{}}}",
            json(name), json(path_str), kind.is_dir(), size, mtime, hidden, backup_set
        );
        rows.push((!kind.is_dir(), name.to_ascii_lowercase(), name.to_owned(), mtime, size, row_json));
    }
    rows.sort_by(|a, b| {
        let dir_ord = a.0.cmp(&b.0);
        if dir_ord != std::cmp::Ordering::Equal { return dir_ord; }
        let ord = match sort_by {
            "mtime" => a.3.cmp(&b.3).then_with(|| a.1.cmp(&b.1)),
            "size" => a.4.cmp(&b.4).then_with(|| a.1.cmp(&b.1)),
            _ => a.1.cmp(&b.1).then_with(|| a.2.cmp(&b.2)),
        };
        if sort_desc { ord.reverse() } else { ord }
    });
    let more = rows.len() > offset.saturating_add(200);
    let path = dir.to_str().ok_or_else(|| err("路徑編碼不支援"))?;
    let parent = dir.parent().and_then(Path::to_str).unwrap_or(path);
    Ok(format!(
        "{{\"path\":{},\"parent\":{},\"next\":{},\"shortcuts\":[{}],\"entries\":[{}]}}",
        json(path),
        json(parent),
        if more { (offset + 200).to_string() } else { "null".into() },
        picker_shortcuts(),
        rows.into_iter().skip(offset).take(200).map(|v| v.5).collect::<Vec<_>>().join(",")
    ))
}

fn valid_single_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 255
        && name != "."
        && name != ".."
        && !name.contains('/')
        && !name.contains('\\')
        && !name.chars().any(char::is_control)
}

fn is_protected_dir(p: &Path) -> bool {
    if matches!(
        p.to_str(),
        Some("/" | "/storage" | "/storage/emulated" | "/storage/emulated/0" | "/sdcard" | "/data" | "/system" | "/vendor" | "/product" | "/proc" | "/sys" | "/dev")
    ) {
        return true;
    }
    ["/proc", "/sys", "/dev", "/system", "/vendor", "/product"].iter().any(|r| p.starts_with(r))
}

pub(super) fn picker_manage(op: &str, raw_path: &str, arg: &str) -> io::Result<String> {
    if raw_path.is_empty() || raw_path.len() > 4096 || raw_path.chars().any(char::is_control) {
        return Err(err("路徑無效"));
    }
    match op {
        "mkdir" => {
            let name = arg.trim();
            if !valid_single_name(name) { return Err(err("資料夾名稱無效")); }
            let parent = picker_directory(Path::new("/sdcard"), raw_path)?;
            if ["/proc", "/sys", "/dev", "/system", "/vendor"].iter().any(|r| parent.starts_with(r)) {
                return Err(err("不允許在系統目錄建立資料夾"));
            }
            let target = parent.join(name);
            if fs::symlink_metadata(&target).is_ok() {
                return Err(err("同名檔案或資料夾已存在"));
            }
            fs::create_dir(&target)?;
            Ok(target.to_str().unwrap_or("").to_owned())
        }
        "rename" => {
            let name = arg.trim();
            if !valid_single_name(name) { return Err(err("新名稱無效")); }
            let target = fs::canonicalize(Path::new(raw_path))?;
            if is_protected_dir(&target) { return Err(err("不允許重新命名受保護目錄")); }
            let parent = target.parent().ok_or_else(|| err("找不到上層目錄"))?;
            let dest = parent.join(name);
            if fs::symlink_metadata(&dest).is_ok() {
                return Err(err("目標名稱已存在"));
            }
            fs::rename(&target, &dest)?;
            Ok(dest.to_str().unwrap_or("").to_owned())
        }
        "rmdir" => {
            let target = fs::canonicalize(Path::new(raw_path))?;
            if is_protected_dir(&target) { return Err(err("不允許刪除受保護目錄")); }
            let meta = fs::symlink_metadata(&target)?;
            if !meta.is_dir() { return Err(err("目標不是資料夾")); }
            fs::remove_dir(&target).map_err(|e| {
                if e.kind() == io::ErrorKind::DirectoryNotEmpty || e.raw_os_error() == Some(39) {
                    err("資料夾非空，僅支援刪除空資料夾（刪除備份請使用「備份管理」）")
                } else {
                    e
                }
            })?;
            Ok("OK".into())
        }
        _ => Err(err("不支援的目錄操作")),
    }
}
pub(super) fn err(s: &str) -> io::Error {
    io::Error::other(s)
}
fn random_hex() -> io::Result<String> {
    let mut bytes = [0u8; 32];
    File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}
fn stamp(m: &Metadata) -> (u64, u64, u64, i64, i64, i64, i64) {
    (
        m.dev(),
        m.ino(),
        m.len(),
        m.mtime(),
        m.mtime_nsec(),
        m.ctime(),
        m.ctime_nsec(),
    )
}
fn open(p: &Path) -> io::Result<File> {
    let f = OpenOptions::new()
        .read(true)
        .custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE | speedbackup_native_rs::O_NONBLOCK)
        .open(p)?;
    if !f.metadata()?.is_file() {
        return Err(err("需要一般檔案"));
    }
    Ok(f)
}
pub(super) fn open_icon_file(p:&Path)->io::Result<File>{open(p)}
fn read(p: &Path) -> io::Result<(String, Metadata)> {
    // Shared-storage metadata can settle just after creation. Retry bounded
    // read-only snapshots; never relax the final saved snapshot comparison.
    for _ in 0..5 {
        let mut f = open(p)?;
        let before = f.metadata()?;
        if before.len() > LIMIT as u64 {
            return Err(err("清單過大"));
        }
        let mut bytes = Vec::new();
        Read::by_ref(&mut f)
            .take((LIMIT + 1) as u64)
            .read_to_end(&mut bytes)?;
        if bytes.len() > LIMIT || bytes.contains(&0) {
            return Err(err("清單格式不支援"));
        }
        let after = f.metadata()?;
        let visible = fs::symlink_metadata(p)?;
        if visible.is_file()
            && stamp(&before) == stamp(&after)
            && stamp(&after) == stamp(&visible)
            && bytes.len() as u64 == after.len()
        {
            return Ok((
                String::from_utf8(bytes).map_err(|_| err("清單必須是 UTF-8"))?,
                after,
            ));
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    Err(err("清單仍在變更，請稍後重試"))
}

fn package(s: &str) -> bool {
    s.len() <= 255
        && s.contains('.')
        && s.as_bytes().first().is_some_and(u8::is_ascii_alphabetic)
        && s.split('.')
            .all(|v| !v.is_empty() && v.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_'))
}
struct Row {
    line: usize,
    pkg: String,
    label: String,
    enabled: bool,
    data_only: bool,
    prefix: usize,
    marker: usize,
    apk_start: usize,
}
pub(super) const LIST_SCHEMA: &str = "speedbackup.list.v1";

pub(super) fn is_json_list(text: &str) -> bool {
    text.trim_start().starts_with('{')
}

fn parse_json_rows(text: &str, kind: &str) -> io::Result<Vec<Row>> {
    if text.starts_with('\u{feff}') || text.contains('\0') {
        return Err(err("清單格式不支援"));
    }
    let val: serde_json::Value = serde_json::from_str(text).map_err(|_| err("JSON 清單格式錯誤"))?;
    let root = val.as_object().ok_or_else(|| err("JSON 清單根節點無效"))?;
    if root.get("schema").and_then(|v| v.as_str()) != Some(LIST_SCHEMA) {
        return Err(err("不支援的 JSON 清單版本"));
    }
    if root.get("kind").and_then(|v| v.as_str()) != Some(kind) {
        return Err(err("JSON 清單類型不符"));
    }
    let items = root.get("items").and_then(|v| v.as_array()).ok_or_else(|| err("JSON 清單缺少 items"))?;
    let mut out = Vec::with_capacity(items.len());
    let mut seen = BTreeSet::new();
    for (idx, item) in items.iter().enumerate() {
        let obj = item.as_object().ok_or_else(|| err("JSON 清單項目無效"))?;
        let label = obj.get("label").and_then(|v| v.as_str()).ok_or_else(|| err("JSON 清單缺少 label"))?;
        let enabled = obj.get("enabled").and_then(|v| v.as_bool()).ok_or_else(|| err("JSON 清單缺少 enabled"))?;
        let data_only = obj.get("dataOnly").and_then(|v| v.as_bool()).unwrap_or(false);
        if label.is_empty() || label.len() > 1024 || label.chars().any(char::is_control) {
            return Err(err("JSON 清單名稱無效"));
        }
        if kind == "apps" {
            let pkg = obj.get("pkg").and_then(|v| v.as_str()).ok_or_else(|| err("JSON 清單缺少 pkg"))?;
            if !package(pkg) || label.starts_with(['#', '＃', '!', '！']) {
                return Err(err("JSON 應用清單項目無效"));
            }
            if pkg == crate::applist::HOST_PACKAGE { continue; }
            if !seen.insert(pkg.to_string()) {
                return Err(err("JSON 應用清單有重複套件"));
            }
            out.push(Row { line: idx, pkg: pkg.into(), label: label.into(), enabled, data_only, prefix: 0, marker: 0, apk_start: 0 });
        } else if kind == "remote-delete" {
            let prefix = format!("{}. ", idx + 1);
            if !label.starts_with(&prefix) || label.len() <= prefix.len() {
                return Err(err("刪除清單格式無效，未刪除任何備份"));
            }
            out.push(Row { line: idx, pkg: format!("row-{idx}"), label: label.into(), enabled, data_only: false, prefix: 0, marker: 0, apk_start: 0 });
        } else {
            if data_only && (kind != "remote" || !remote_apk_supported(label)) {
                return Err(err("此項目不支援僅 APK"));
            }
            let telephony = matches!(label, "@telephony:messages" | "@telephony:calls");
            let safe = !label.chars().any(|c| c.is_control() || matches!(c, '/' | '\\' | '#' | '＃')) && !matches!(label, "." | "..");
            let archive = [".tar", ".tar.zst", ".tar.gz", ".tar.bz2", ".tar.xz", ".tar.lz4", ".tar.lzma", ".tar.lzo"].iter().any(|ext| label.ends_with(ext));
            let valid = safe && if kind == "media" { archive } else { telephony || (!label.contains(':') && !label.starts_with('@')) };
            if !valid {
                return Err(err("清單包含不支援的有效項目，未修改原檔"));
            }
            if !seen.insert(label.to_string()) {
                return Err(err("清單有重複項目，請先確認原檔"));
            }
            out.push(Row { line: idx, pkg: format!("row-{idx}"), label: label.into(), enabled, data_only, prefix: 0, marker: 0, apk_start: 0 });
        }
    }
    Ok(out)
}

fn serialize_json_rows(rows: &[Row], kind: &str) -> io::Result<String> {
    let mut out = String::with_capacity(rows.len() * 64 + 64);
    out.push_str("{\"schema\":\"");
    out.push_str(LIST_SCHEMA);
    out.push_str("\",\"kind\":");
    out.push_str(&serde_json::to_string(kind).map_err(|_| err("JSON 編碼失敗"))?);
    out.push_str(",\"items\":[");
    if !rows.is_empty() {
        out.push('\n');
        for (idx, r) in rows.iter().enumerate() {
            out.push_str("{\"label\":");
            out.push_str(&serde_json::to_string(&r.label).map_err(|_| err("JSON 編碼失敗"))?);
            if kind == "apps" {
                out.push_str(",\"pkg\":");
                out.push_str(&serde_json::to_string(&r.pkg).map_err(|_| err("JSON 編碼失敗"))?);
            }
            out.push_str(",\"enabled\":");
            out.push_str(if r.enabled { "true" } else { "false" });
            out.push_str(",\"dataOnly\":");
            out.push_str(if r.data_only { "true" } else { "false" });
            out.push('}');
            if idx + 1 < rows.len() { out.push(','); }
            out.push('\n');
        }
    }
    out.push_str("]}\n");
    let verified = parse_json_rows(&out, kind)?;
    if verified.len() != rows.len()
        || verified.iter().zip(rows).any(|(a, b)| a.label != b.label || (kind == "apps" && a.pkg != b.pkg) || a.enabled != b.enabled || a.data_only != b.data_only)
    {
        return Err(err("JSON 清單寫回驗證不符"));
    }
    Ok(out)
}

fn export_lines(rows: &[Row], kind: &str, active_only: bool) -> String {
    let mut out = String::with_capacity(rows.len() * 40);
    for r in rows {
        if active_only && !r.enabled { continue; }
        if !r.enabled { out.push('#'); }
        if r.data_only { out.push('!'); }
        out.push_str(&r.label);
        if kind == "apps" {
            out.push(' ');
            out.push_str(&r.pkg);
        }
        out.push('\n');
    }
    out
}

fn raw_rows(text: &str) -> io::Result<Vec<Row>> {
    if is_json_list(text) {
        return parse_json_rows(text, "apps");
    }
    if text.starts_with('\u{feff}') {
        return Err(err("清單含 UTF-8 BOM，請先以無 BOM 的 UTF-8 儲存"));
    }
    let mut rows = Vec::new();
    for (line, raw) in text.split_inclusive('\n').enumerate() {
        let trimmed = raw.trim_start_matches([' ', '\t']);
        let prefix = raw.len() - trimmed.len();
        let disabled = trimmed.starts_with(['#', '＃']);
        let marker = if disabled {
            trimmed.chars().next().unwrap().len_utf8()
        } else {
            0
        };
        let body = trimmed[marker..].trim_start_matches([' ', '\t']);
        let apk = body.starts_with(['!', '！']);
        let labelbody = if apk {
            &body[body.chars().next().unwrap().len_utf8()..]
        } else {
            body
        };
        let fields: Vec<_> = labelbody
            .trim_end_matches(['\r', '\n'])
            .split([' ', '\t'])
            .filter(|s| !s.is_empty())
            .collect();
        if fields.len() != 2 || !package(fields[1]) || fields[0].starts_with(['#', '＃', '!', '！'])
        {
            if !disabled && !trimmed.trim().is_empty() {
                return Err(err("有無法辨識的有效行，請先用文字編輯修正"));
            }
            continue;
        }
        if fields[1] == crate::applist::HOST_PACKAGE { continue; }
        // The production backup loop separates fields on one ASCII space.
        // Leading/trailing whitespace is stripped by its installed-list filter;
        // ! and full-width ! must remain attached to the label token.
        let canonical = format!(
            "{}{} {}",
            if apk {
                &body[..body.chars().next().unwrap().len_utf8()]
            } else {
                ""
            },
            fields[0],
            fields[1]
        );
        if body.trim_end_matches([' ', '\t', '\r', '\n']) != canonical {
            return Err(err(&format!(
                "第 {} 行不是標準「名稱 包名」格式，請先用文字編輯修正",
                line + 1
            )));
        }
        rows.push(Row {
            line,
            pkg: fields[1].into(),
            label: fields[0].into(),
            enabled: !disabled,
            data_only: apk,
            prefix,
            marker,
            apk_start: prefix + marker + trimmed[marker..].len() - body.len(),
        });
    }
    Ok(rows)
}
// Legacy lists can contain one disabled historical row plus the identical
// active row. Backup already uses the active row; preserve that effective state.
fn rows(text:&str)->io::Result<Vec<Row>> {
    let mut unique:BTreeMap<String,Row>=BTreeMap::new();
    for row in raw_rows(text)? {
        if let Some(old)=unique.get(&row.pkg) {
            if old.enabled==row.enabled || old.label!=row.label || old.data_only!=row.data_only {
                return Err(err("有衝突的重複套件，請先用文字編輯確認"));
            }
            if !row.enabled {continue;}
        }
        unique.insert(row.pkg.clone(),row);
    }
    let mut result:Vec<_>=unique.into_values().collect();
    result.sort_by_key(|row|row.line);
    Ok(result)
}
use super::restore_item::{remote_item_kind,remote_apk_supported,RemoteItemKind};
fn selection_rows(text:&str,kind:&str)->io::Result<Vec<Row>> {
    if is_json_list(text) {
        return parse_json_rows(text, kind);
    }
    if kind=="remote-delete" {
        let mut out=Vec::new();
        for (line,raw) in text.split_inclusive('\n').enumerate() {
            let raw=raw.strip_suffix('\n').unwrap_or(raw);
            let disabled=raw.starts_with('#');
            let label=if disabled {&raw[1..]} else {raw};
            let prefix=format!("{}. ",line+1);
            if !label.starts_with(&prefix) || label.len()<=prefix.len() || label.chars().any(char::is_control) {
                return Err(err("刪除清單格式無效，未刪除任何備份"));
            }
            out.push(Row{line,pkg:format!("row-{line}"),label:label.into(),enabled:!disabled,data_only:false,prefix:0,marker:usize::from(disabled),apk_start:0});
        }
        return Ok(out);
    }

    if text.starts_with('\u{feff}') {return Err(err("清單含 BOM，請先轉為 UTF-8 無 BOM"));}
    let mut out=Vec::new();let mut seen=BTreeSet::new();
    for (line,raw) in text.split_inclusive('\n').enumerate(){
        let trimmed=raw.trim_start_matches([' ','\t']);let prefix=raw.len()-trimmed.len();
        let disabled=trimmed.starts_with(['#','＃']);let marker=if disabled {trimmed.chars().next().unwrap().len_utf8()} else {0};
        let rest=&trimmed[marker..];let body=rest.trim();
        if body.is_empty(){continue;}
        let entry=body.split(" #").next().unwrap().trim_end();
        let apk=kind=="remote"&&entry.starts_with(['!','！']);
        let name=if apk {&entry[entry.chars().next().unwrap().len_utf8()..]}else{entry};
        if apk&&!remote_apk_supported(name){return Err(err("此項目不支援僅 APK"));}
        let telephony=matches!(name,"@telephony:messages"|"@telephony:calls");
        // Generated prose begins '# '; uncommented records and '#record' remain selectable.
        if disabled && rest.starts_with([' ','\t']) && !telephony {continue;}
        let safe=!name.is_empty() && name.len()<=1024 && !name.chars().any(|c|c.is_control()||matches!(c,'/'|'\\'|'#'|'＃')) && !matches!(name,"."|"..");
        let archive=[".tar",".tar.zst",".tar.gz",".tar.bz2",".tar.xz",".tar.lz4",".tar.lzma",".tar.lzo"].iter().any(|ext|name.ends_with(ext));
        let valid=safe && if kind=="media" {archive} else {telephony||(!name.contains(':')&&!name.starts_with('@'))};
        if !valid {if disabled {continue;}return Err(err("清單包含不支援的有效項目，未修改原檔"));}
        if !seen.insert(name.to_string()){return Err(err("清單有重複項目，請先確認原檔"));}
        out.push(Row{line,pkg:format!("row-{line}"),label:name.into(),enabled:!disabled,data_only:apk,prefix,marker,apk_start:prefix+marker+rest.len()-rest.trim_start().len()});
    }
    Ok(out)
}

pub(super) fn json(s: &str) -> String {
    let mut out = String::from("\"");
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if c < ' ' => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn edit(original: &str, rows: &[Row], body: &str, selection: Option<&str>) -> io::Result<String> {
    let mut states = BTreeMap::new();
    for line in body.lines() {
        let fields: Vec<_> = line.split('\t').collect();
        if fields.len() != 3 || !matches!(fields[1], "0" | "1") || !matches!(fields[2], "0" | "1") {
            return Err(err("選擇格式錯誤"));
        }
        let pkg = fields[0];
        if states
            .insert(pkg, (fields[1] == "1", fields[2] == "1"))
            .is_some()
        {
            return Err(err("選擇重複或無效"));
        }
    }
    if states.len() != rows.len() || rows.iter().any(|r| !states.contains_key(r.pkg.as_str())) {
        return Err(err("選擇清單不完整或套件不符"));
    }
    if is_json_list(original) {
        let kind = selection.unwrap_or("apps");
        let mut updated = Vec::with_capacity(rows.len());
        for (idx, r) in rows.iter().enumerate() {
            let (selected, apk) = states[r.pkg.as_str()];
            if apk && selection.is_some_and(|k| k != "remote" || !remote_apk_supported(&r.label)) {
                return Err(err("此項目不支援僅 APK"));
            }
            updated.push(Row {
                line: idx,
                pkg: r.pkg.clone(),
                label: r.label.clone(),
                enabled: selected,
                data_only: apk,
                prefix: 0,
                marker: 0,
                apk_start: 0,
            });
        }
        return serialize_json_rows(&updated, kind);
    }
    let changes: BTreeMap<_, _> = rows.iter().map(|r| (r.line, r)).collect();
    let mut output = String::new();
    let mut removed_host_lines = Vec::new();
    let redundant:BTreeSet<usize>=if selection.is_none() {
        let kept:BTreeSet<_>=rows.iter().map(|r|r.line).collect();
        raw_rows(original)?.into_iter().filter(|r|!kept.contains(&r.line)).map(|r|r.line).collect()
    } else {BTreeSet::new()};
    for (i, line) in original.split_inclusive('\n').enumerate() {
        if redundant.contains(&i) || (selection.is_none() && line.split_whitespace().last() == Some(crate::applist::HOST_PACKAGE)) { removed_host_lines.push(i); continue; }
        if let Some(r) = changes.get(&i) {
            let (selected, apk) = states[r.pkg.as_str()];
            if apk&&selection.is_some_and(|kind|kind!="remote"||!remote_apk_supported(&r.label)) {
                return Err(err("此項目不支援僅 APK"));
            }
            if selected != r.enabled || apk != r.data_only {
                let mut changed = line.to_string();
                // Edit the later APK marker first, so the earlier comment offset remains valid.
                if apk != r.data_only {
                    if apk {
                        changed.insert(r.apk_start, '!');
                    } else {
                        let width = changed[r.apk_start..].chars().next().unwrap().len_utf8();
                        changed.replace_range(r.apk_start..r.apk_start + width, "");
                    }
                }
                if selected != r.enabled {
                    if selected {
                        changed.replace_range(r.prefix..r.prefix + r.marker, "");
                    } else {
                        changed.insert(r.prefix, '#');
                    }
                }
                output.push_str(&changed);
            } else {
                output.push_str(line);
            }
        } else {
            output.push_str(line);
        }
    }

    let verified = match selection { Some(kind)=>selection_rows(&output,kind)?,None=>self::rows(&output)? };
    if verified.len() != rows.len()
        || verified.iter().zip(rows).any(|(a, b)| {
            a.pkg != b.pkg
                || a.label != b.label
                || a.data_only != states[b.pkg.as_str()].1
                || a.line != b.line - removed_host_lines.iter().filter(|&&line| line < b.line).count()
                || a.enabled != states[b.pkg.as_str()].0
        })
    {
        return Err(err("輸出清單驗證不符，未儲存"));
    }
    Ok(output)
}
struct Request {
    method: String,
    path: String,
    headers: BTreeMap<String, String>,
    body: String,
}
fn request(stream: &mut UiStream) -> io::Result<Request> {
    let mut progress=("headers",0usize,0usize);
    let result=request_inner(stream,&mut progress);
    if let Err(e)=&result {ui_transport_error("http-read", &format!("kind={:?} errno={:?} phase={} received={} expected={} transport=unix",e.kind(),e.raw_os_error(),progress.0,progress.1,progress.2));}
    result
}
fn request_inner(stream: &mut UiStream, progress:&mut (&'static str,usize,usize)) -> io::Result<Request> {
    stream.set_read_timeout(Some(Duration::from_secs(2)))?;
    stream.set_write_timeout(Some(Duration::from_secs(2)))?;
    let deadline = Instant::now() + Duration::from_secs(3);
    let mut raw = Vec::new();
    let mut one = [0u8; 1];
    while !raw.ends_with(b"\r\n\r\n") {
        if raw.len() >= 8192 || Instant::now() > deadline {
            return Err(err("header limit"));
        }
        stream.read_exact(&mut one)?;
        raw.push(one[0]);
        progress.1=raw.len();
    }
    let header = std::str::from_utf8(&raw).map_err(|_| err("header encoding"))?;
    let mut lines = header.split("\r\n");
    let parts: Vec<_> = lines.next().unwrap_or("").split(' ').collect();
    if parts.len() != 3 || parts[2] != "HTTP/1.1" {
        return Err(err("HTTP/1.1 required"));
    }
    let mut headers = BTreeMap::new();
    for line in lines.filter(|l| !l.is_empty()) {
        let Some((k, v)) = line.split_once(':') else {
            return Err(err("header"));
        };
        if v.bytes().any(|c| c < 32 && c != b'\t' || c == 127)
            || k.is_empty()
            || !k.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
            || headers
                .insert(k.to_ascii_lowercase(), v.trim().to_owned())
                .is_some()
        {
            return Err(err("duplicate header"));
        }
    }
    if headers.contains_key("transfer-encoding") {
        return Err(err("chunked not supported"));
    }
    let n = match headers.get("content-length") {
        Some(v) => {
            if v.is_empty() || !v.bytes().all(|c| c.is_ascii_digit()) {
                return Err(err("length"));
            }
            v.parse::<usize>().map_err(|_| err("length"))?
        }
        None => 0,
    };
    if n > LIMIT {
        return Err(err("body limit"));
    }
    *progress=("body",0,n);
    let mut body = vec![0u8; n];
    let mut got = 0;
    while got < n {
        if Instant::now() > deadline {
            return Err(err("body timeout"));
        }
        let count = stream.read(&mut body[got..])?;
        if count == 0 {
            return Err(err("short body"));
        }
        got += count;
        progress.1=got;
    }
    Ok(Request {
        method: parts[0].into(),
        path: parts[1].into(),
        headers,
        body: String::from_utf8(body).map_err(|_| err("body encoding"))?,
    })
}
// Never log request bodies, tokens, URLs, application names or account identities.
fn ui_record(kind: &str, stage: &str, reason: &str) {
    let reason: String = reason.chars().take(1024).map(|c| if c.is_control() {' '} else {c}).collect();
    let line = format!("{kind} stage={stage} pid={} reason={reason}",std::process::id());
    // Normal lifecycle events belong only in the private diagnostic sink.
    if kind!="WEBUI_EVENT" { let _=writeln!(io::stderr().lock(),"{line}"); }
    let result=(|| -> io::Result<()> {
        let path=match std::env::var_os("SPEEDBACKUP_UI_ERROR_LOG") {
            Some(path) if !path.is_empty()=>std::path::PathBuf::from(path),
            _=>return Ok(()),
        };
        let mut file=OpenOptions::new().append(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE | speedbackup_native_rs::O_NONBLOCK).open(path).map_err(|_|err("sink_open_failed"))?;
        let meta=file.metadata().map_err(|_|err("sink_stat_failed"))?;
        if !meta.is_file()||meta.uid()!=0||meta.nlink()!=1||meta.mode()&0o077!=0{return Err(err("sink_identity_rejected"));}
        if meta.len()>=if kind=="WEBUI_EVENT"{512*1024}else{1024*1024}{return Err(err("sink_limit"));}
        writeln!(file,"{line}").map_err(|_|err("sink_write_failed"))
    })();
    if let Err(e)=result {
        static WARNED:std::sync::atomic::AtomicBool=std::sync::atomic::AtomicBool::new(false);
        if !WARNED.swap(true,std::sync::atomic::Ordering::Relaxed){let _=writeln!(io::stderr().lock(),"WEBUI_LOG_UNAVAILABLE reason={e}");}
    }
}
fn ui_error(stage:&str,reason:&str){ui_record("WEBUI_ERROR",stage,reason);}
fn ui_event(stage:&str,reason:&str){ui_record("WEBUI_EVENT",stage,reason);}

// Transport diagnostics are bounded and contain no request or response content.
fn ui_transport_error(stage:&str,reason:&str) {
    static LAST:std::sync::Mutex<Option<BTreeMap<String,(Instant,u64)>>>=std::sync::Mutex::new(None);
    let key=format!("{stage}:{reason}");
    if let Ok(mut store)=LAST.lock(){
        let map=store.get_or_insert_with(BTreeMap::new);
        if let Some((last,suppressed))=map.get_mut(&key){
            if last.elapsed()<Duration::from_secs(1){*suppressed+=1;return;}
            if *suppressed>0{ui_event("diagnostic-suppressed",&format!("stage={stage} count={suppressed}"));}
            *last=Instant::now();*suppressed=0;
        }else if map.len()<64{map.insert(key,(Instant::now(),0));}
    }
    if stage=="browser-lifecycle"{ui_event(stage,reason);}else{ui_error(stage,reason);}
}
fn respond(s: &mut UiStream, status: &str, kind: &str, body: &str) -> io::Result<()> {
    if !status.starts_with('2'){ui_transport_error("http-status",status);}
    let result=respond_inner(s,status,kind,body);
    if let Err(e)=&result{ui_transport_error("http-write",&format!("kind={:?} errno={:?}",e.kind(),e.raw_os_error()));}
    result
}
fn respond_inner(s: &mut UiStream, status: &str, kind: &str, body: &str) -> io::Result<()> {
    write!(s,"HTTP/1.1 {status}\r\nContent-Type: {kind}; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nContent-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src data:; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'\r\n\r\n{body}",body.len())
}
// Track replacement as well as content: copying identical JSON is an explicit reset.
fn selection_revision(path: &Path) -> io::Result<String> {
    let (text, m) = read(path)?;
    selection_revision_parts(&text, &m)
}
fn selection_revision_parts(text: &str, m: &Metadata) -> io::Result<String> {
    super::sha256_reader_hex(format!("{}:{}:{}:{}:{}:{}:{}:{}\0{}",
        m.dev(), m.ino(), m.len(), m.mtime(), m.mtime_nsec(), m.ctime(), m.ctime_nsec(),
        m.mode(), text).as_bytes())
}
struct Session {
    parent: PathBuf,
    path: PathBuf,
    original: String,
    metadata: Metadata,
    rows: Vec<Row>,
    _dir: File,
    selection: bool,
    selection_kind: Option<String>,
    ssaid_packages:Option<BTreeSet<String>>,
}
impl Session {
    fn new(path: &Path, app_list: bool) -> io::Result<Self> {Self::new_kind(path,if app_list {Some("apps")} else {None})}
    fn new_kind(path:&Path,kind:Option<&str>)->io::Result<Self> {
        let parent = path.parent().ok_or_else(|| err("path"))?.canonicalize()?;
        let dir = OpenOptions::new()
            .read(true)
            .custom_flags(
                speedbackup_native_rs::O_NOFOLLOW_NATIVE
                    | speedbackup_native_rs::O_DIRECTORY_NATIVE,
            )
            .open(&parent)?;
        let visible = fs::symlink_metadata(&parent)?;
        let held = dir.metadata()?;
        if !visible.is_dir() || (visible.dev(), visible.ino()) != (held.dev(), held.ino()) {
            return Err(err("清單目錄已變更"));
        }
        if !dir.metadata()?.is_dir() {
            return Err(err("parent"));
        }
        let path = PathBuf::from(format!("/proc/self/fd/{}", dir.as_raw_fd()))
            .join(path.file_name().ok_or_else(|| err("filename"))?);
        let (original, metadata) = read(&path)?;
        let after = fs::symlink_metadata(&path)?;
        if stamp(&after) != stamp(&metadata) {
            return Err(err(&format!(
                "清單已變更 {:?} {:?}",
                stamp(&metadata),
                stamp(&after)
            )));
        }
        let rows=match kind {Some("apps")=>rows(&original)?,Some(k)=>selection_rows(&original,k)?,None=>{super::web_settings::parse(&original)?;Vec::new()}};
        Ok(Self {
            parent,
            path,
            original,
            metadata,
            rows,
            _dir: dir,ssaid_packages:None,
            selection:matches!(kind,Some("remote"|"media"|"remote-delete")),
            selection_kind:kind.filter(|k| matches!(*k,"remote"|"media"|"remote-delete")).map(str::to_owned),
        })
    }
    fn unchanged(&self) -> io::Result<()> {
        let parent = fs::symlink_metadata(&self.parent)?;
        let held = self._dir.metadata()?;
        if !parent.is_dir() || (parent.dev(), parent.ino()) != (held.dev(), held.ino()) {
            return Err(err("清單目錄已變更"));
        }
        let (text, m) = read(&self.path)?;
        // ctime alone is not an edit: Android shared-storage metadata can be
        // refreshed on resume. Keep full-content, identity, mtime and access checks.
        let before=&self.metadata;
        let access=(m.mode(),m.uid(),m.gid(),m.nlink())!=(before.mode(),before.uid(),before.gid(),before.nlink());
        let changed=text!=self.original || (m.dev(),m.ino(),m.len(),m.mtime(),m.mtime_nsec())
            !=(before.dev(),before.ino(),before.len(),before.mtime(),before.mtime_nsec()) || access;
        if changed {
            let before=&self.metadata;
            // Log only change categories; never list contents or app/account identifiers.
            let detail=format!("content={} identity={} size={} mtime={} ctime={} access={}",
                text!=self.original, (m.dev(),m.ino())!=(before.dev(),before.ino()),
                m.len()!=before.len(), (m.mtime(),m.mtime_nsec())!=(before.mtime(),before.mtime_nsec()),
                (m.ctime(),m.ctime_nsec())!=(before.ctime(),before.ctime_nsec()),access);
            ui_error("selection-conflict",&detail);
            let reason=if text!=self.original {"清單內容已被修改"}
                else if (m.dev(),m.ino())!=(before.dev(),before.ino()) {"清單檔案已被替換"}
                else {"清單檔案屬性已變更"};
            return Err(err(&format!("{reason}；未儲存，請關閉後重新開啟。")));
        }
        Ok(())
    }
    fn save(&self, body: &str) -> io::Result<()> {
        let output = edit(&self.original, &self.rows, body,self.selection_kind.as_deref())?;
        self.save_text(&output)
    }
    fn save_text(&self, output: &str) -> io::Result<()> {
        self.unchanged()?;
        if output == self.original {
            return Ok(());
        }
        let preserve = super::publish_file::auto_preserve(&self.path)?;
        super::publish_file::publish_bytes_guarded(
            output.as_bytes(),
            &self.path,
            Some(self.metadata.mode() & 0o777),
            preserve,
            &mut || self.unchanged(),
        )?;
        Ok(())
    }
}
// Persistent lists keep only selection text beside the script. Their icon map is run-local.
fn icon_map_path(list:&Path)->io::Result<PathBuf> {
    let name=list.file_name().ok_or_else(||err("icon list name"))?;
    let tmp=PathBuf::from(std::env::var_os("TMPDIR").ok_or_else(||err("icon TMPDIR missing"))?);
    let meta=fs::symlink_metadata(&tmp)?;
    if !tmp.is_absolute()||!meta.is_dir()||meta.uid()!=0||meta.mode()&0o077!=0||tmp.canonicalize()?!=tmp{return Err(err("icon TMPDIR must be private"));}
    use std::hash::{Hash,Hasher};
    let mut key=std::collections::hash_map::DefaultHasher::new();
    list.parent().ok_or_else(||err("icon parent"))?.canonicalize()?.hash(&mut key);
    name.hash(&mut key);
    Ok(tmp.join(format!(".remote-icons-{:016x}.tsv",key.finish())))
}
fn copy_remote_delete_icon_map(from: &Path, to: &Path) -> io::Result<String> {
    let tmp = PathBuf::from(std::env::var_os("TMPDIR").ok_or_else(|| err("icon TMPDIR missing"))?);
    for list in [from, to] {
        if list.file_name().and_then(|name| name.to_str()) != Some("remote_delete.json")
            || !list.canonicalize()?.starts_with(&tmp)
        {
            return Err(err("invalid remote picker list"));
        }
    }
    if read(from)?.0 != read(to)?.0 {
        return Err(err("remote picker rows changed"));
    }
    let dest = icon_map_path(to)?;
    super::publish_file::publish(&icon_map_path(from)?, &dest, Some(0o600), false, None)?;
    super::sha256_reader_hex(open(&dest)?)
}

fn clear_icon_map(list:&Path)->io::Result<()> {
    let path=icon_map_path(list)?;
    match fs::remove_file(path){Ok(())=>{},Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>return Err(e)}
    // Remove only the known legacy sidecar, never the list or JSON backup.
    if list.file_name().is_some_and(|n|n=="appList_network.txt"||n=="appList_network.json") {
        let _=fs::remove_file(list.with_file_name("appList_network.txt.icons.tsv"));
    }
    Ok(())
}
// Display-only metadata. Selection IDs and destructive-operation snapshots never change.
fn icon_package_names(session:&Session)->BTreeMap<String,String>{
    icon_metadata_maps(session,false,false).0
}
fn icon_packages(session:&Session,restore:bool)->(BTreeMap<String,String>,BTreeMap<String,String>){
    icon_metadata_maps(session,restore,true)
}
// Names-only consumers never expose icon bytes. Keep all icon validation on the
// rendering path, without decoding PNGs only to discard them during list setup.
fn icon_metadata_maps(session:&Session,restore:bool,include_icons:bool)->(BTreeMap<String,String>,BTreeMap<String,String>){
    if !session.selection {
        let packages=session.rows.iter().map(|r|(r.pkg.clone(),r.pkg.clone())).collect();let mut values=BTreeMap::new();let mut budget=0;
        if restore {for r in &session.rows {
            if r.label.contains(['/', '\\'])||matches!(r.label.as_str(),"."|"..") {continue;}
            let dir=session.parent.join(&r.label);
            if !fs::symlink_metadata(&dir).is_ok_and(|m|m.is_dir()){continue;}
            if let Ok((body,_))=read(&dir.join("app_details.json")){
                if let Some((pkg,icon))=super::profile::icon_metadata(&body){
                    if pkg==r.pkg&&!icon.is_empty()&&budget+icon.len()<=16*1024*1024{budget+=icon.len();values.insert(r.pkg.clone(),icon);}
                }
            }
        }}
        return (packages,values);
    }
    let Ok(path)=icon_map_path(&session.path) else{return (BTreeMap::new(),BTreeMap::new());};
    let text=(||->io::Result<String>{let mut f=open(&path)?;if f.metadata()?.len()>20*1024*1024{return Err(err("icon map limit"));}let mut text=String::new();Read::by_ref(&mut f).take(20*1024*1024+1).read_to_string(&mut text)?;if text.len()>20*1024*1024{return Err(err("icon map limit"));}Ok(text)})();
    let names=text.as_deref().map(|text|parse_icon_map(text,include_icons)).unwrap_or_default();
    let packages=session.rows.iter().filter_map(|r|names.get(&r.label).map(|(p,_)|(r.pkg.clone(),p.clone()))).collect();
    let mut budget=0;let values=session.rows.iter().filter_map(|r|names.get(&r.label).and_then(|(_,v)|{if !v.is_empty()&&budget+v.len()<=16*1024*1024{budget+=v.len();Some((r.pkg.clone(),v.clone()))}else{None}})).collect();
    (packages,values)
}
fn is_manage_extra_pkg(pkg:&str)->bool{
    matches!(pkg,"@manage:calls"|"@manage:messages"|"@manage:wifi")
        || pkg.strip_prefix("@manage:media:").is_some_and(|f|!f.is_empty()&&!f.contains(['/','\\'])&&!f.chars().any(char::is_control))
}
fn parse_icon_map(text:&str,include_icons:bool)->BTreeMap<String,(String,String)>{
    let mut names=BTreeMap::new();
    for line in text.lines(){if let Some((name,rest))=line.split_once('\t'){
        let (pkg,extra)=rest.split_once('\t').unwrap_or((rest,""));
        let icon=extra.split('\t').next().unwrap_or("");
        if package(pkg)||is_manage_extra_pkg(pkg){names.insert(name.to_owned(),(pkg.to_owned(),if include_icons&&super::profile::valid_icon(icon){icon.to_owned()}else{String::new()}));}
    }}
    names
}
fn build_icon_map(args:&[String])->io::Result<()> {
    // Internal CLI: selection-web --icon-map LIST METADATA_ROOT. No HTTP file paths.
    let list=Path::new(&args[1]);let root=Path::new(&args[2]);
    if !root.is_absolute() || !fs::symlink_metadata(root)?.is_dir(){return Err(err("icon metadata root"));}
    let session=Session::new_kind(list,Some(if args.get(3).is_some_and(|v|v=="remote-delete"){"remote-delete"}else{"remote"}))?;let mut out=String::new();
    let mut fallback = icon_package_names(&session);
    if session.selection_kind.as_deref()==Some("remote-delete") {
        let mut sidecar = list.as_os_str().to_os_string();
        sidecar.push(".icons.tsv");
        if let Ok((text, _)) = read(Path::new(&sidecar)) {
            let by_label = parse_icon_map(&text, false);
            for row in &session.rows {
                if !fallback.contains_key(&row.pkg) {
                    if let Some((pkg, _)) = by_label.get(&row.label) {
                        fallback.insert(row.pkg.clone(), pkg.clone());
                    }
                }
            }
        }
    }
    for row in &session.rows {
        let name=if session.selection_kind.as_deref()==Some("remote-delete"){row.label.strip_prefix(&format!("{}. ",row.line+1)).unwrap_or(&row.label)}else{&row.label};
        if name.contains(['/', '\\']) || matches!(name,"."|".."){continue;}
        let directory=root.join(name);
        let before=out.len();
        if fs::symlink_metadata(&directory).is_ok_and(|m|m.is_dir()) { if let Ok((body,_))=read(&directory.join("app_details.json")){
            if let Some((pkg,icon))=super::profile::icon_metadata(&body).filter(|(p,_)|package(p)){
                let icon=if out.len()+icon.len()<16*1024*1024{icon.as_str()}else{""};
                let module=super::profile::module_metadata(&body,&pkg);
                out.push_str(&format!("{}\t{pkg}\t{icon}\t{}\n",row.label,u8::from(module)));
            }
        }}
        if out.len()==before {if let Some(pkg)=fallback.get(&row.pkg){out.push_str(&format!("{}\t{pkg}\n",row.label));}}
    }
    let dest=icon_map_path(list)?;
    session.unchanged()?;
    super::publish_file::publish_bytes_guarded(out.as_bytes(),&dest,Some(0o600),false,&mut ||session.unchanged())?;
    if list.file_name().is_some_and(|n|n=="appList_network.txt"||n=="appList_network.json") {let _=fs::remove_file(list.with_file_name("appList_network.txt.icons.tsv"));}
    Ok(())
}
struct Icons {
    values: BTreeMap<String, String>,
    bytes: usize,
    user: String,
    packages:BTreeMap<String,String>,
    attempted:BTreeSet<String>,
}
impl Icons {
    fn get(&mut self, body: &str, rows: &[Row], task: Option<&mut ReturnTask>) -> io::Result<String> {
        let wanted: Vec<_> = body.lines().collect();
        let allowed: BTreeSet<_> = rows.iter().map(|r| r.pkg.as_str()).collect();
        if wanted.is_empty()
            || wanted.len() > 100
            || wanted.iter().any(|p| !allowed.contains(p))
            || wanted.iter().collect::<BTreeSet<_>>().len() != wanted.len()
        {
            return Err(err("圖示請求不符清單"));
        }
        let missing: Vec<_> = wanted
            .iter()
            .filter(|p| !self.attempted.contains(**p) && self.values.get(**p).is_none_or(|v| v.is_empty() || super::profile::legacy_icon(v)))
            .copied()
            .collect();
        if !missing.is_empty() {
            for p in &missing {
                self.values.entry((*p).into()).or_default();
            }
            let packages:Vec<&str>=missing.iter().filter_map(|id|self.packages.get(*id).map(String::as_str)).collect::<BTreeSet<_>>().into_iter().collect();
            let batch=if packages.is_empty(){Ok(String::new())}else if web_console::managed(){web_console::icons(&self.user,&packages)}else{task.ok_or_else(||err("APK icon session unavailable"))
                .and_then(|t|t.icons(&self.user,&packages))};
            if let Ok(output) = batch {
                for p in &missing {self.attempted.insert((*p).into());}
                for line in output.lines() {
                    if let Some((pkg, value)) = line.split_once('\t') {
                        if packages.contains(&pkg)
                            && value.len() <= 43692
                            && value.starts_with("iVBORw0KGgo")
                            && value
                                .bytes()
                                .all(|b| b.is_ascii_alphanumeric() || b"+/=".contains(&b))
                            && super::profile::valid_icon(value)
                        {
                            for id in &missing {
                                if self.packages.get(*id).is_some_and(|p|p==pkg) && (self.values[*id].is_empty() || (super::profile::legacy_icon(&self.values[*id]) && !super::profile::legacy_icon(value))) && self.bytes-self.values[*id].len()+value.len()<=16*1024*1024 {
                                    self.bytes=self.bytes-self.values[*id].len()+value.len();self.values.insert((*id).into(),value.into());
                                }
                            }
                        }
                    }
                }
            }
        }
        Ok(format!(
            "{{{}}}",
            wanted
                .iter()
                .map(|p| format!("{}:{}", json(p), json(&self.values[*p])))
                .collect::<Vec<_>>()
                .join(",")
        ))
    }
}
// A bounded, read-only helper; only a fixed palette vocabulary crosses into HTTP.
fn read_theme() -> io::Result<String> {
    let dex = std::env::current_exe()?
        .parent()
        .ok_or_else(|| err("theme path"))?
        .join("classes.dex");
    let mut child = Command::new("/system/bin/app_process").current_dir("/")
        .env("CLASSPATH", dex)
        .args(["/system/bin", "com.xayah.dex.AppListTheme"])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let stdout = child.stdout.take().expect("piped stdout");
    let (tx, rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let mut bytes = Vec::new();
        let result = stdout.take(4097).read_to_end(&mut bytes);
        let _ = tx.send((result, bytes));
    });
    let result = rx.recv_timeout(Duration::from_secs(5));
    let _ = child.kill();
    let _ = child.wait();
    let (read, bytes) = result.map_err(|_| err("theme timeout"))?;
    read?;
    if bytes.len() > 4096 {
        return Err(err("theme limit"));
    }
    let text = String::from_utf8(bytes).map_err(|_| err("theme encoding"))?;
    let mut lines = text.lines();
    let source = match lines.next() {
        Some("source=system") => "system",
        Some("source=fallback") => "fallback",
        _ => return Err(err("theme source")),
    };
    let names = [
        "seed",
        "bg",
        "card",
        "field",
        "text",
        "muted",
        "line",
        "primary",
        "pressed",
        "footer",
        "danger",
        "selected",
        "on-primary",
        "accent",
    ];
    let mut modes = Vec::new();
    for mode in ["light", "dark"] {
        let mut colors = Vec::new();
        for name in names {
            let expected = format!("{mode}.{name}=");
            let value = lines
                .next()
                .and_then(|l| l.strip_prefix(&expected))
                .ok_or_else(|| err("theme role"))?;
            if value.len() != 7
                || !value.starts_with('#')
                || !value[1..].bytes().all(|b| b.is_ascii_hexdigit())
            {
                return Err(err("theme color"));
            }
            colors.push(format!("{}:{}", json(name), json(value)));
        }
        modes.push(format!("{}:{{{}}}", json(mode), colors.join(",")));
    }
    if lines.next().is_some() {
        return Err(err("theme extra output"));
    }
    Ok(format!(
        "{{\"source\":{},{} }}",
        json(source),
        modes.join(",")
    ))
}

fn device_users() -> io::Result<String> {
    let (status, text) = bounded_output(Command::new("/system/bin/pm").args(["list", "users"]), 3)?;
    if !status.success() { return Err(err("無法列出手機使用者")); }
    let mut users = std::collections::BTreeSet::new();
    for line in text.lines().map(str::trim) {
        if line.is_empty() || line == "Users:" { continue; }
        let id = line.strip_prefix("UserInfo{").and_then(|s| s.split_once(':')).map(|(id, _)| id)
            .filter(|s| !s.is_empty() && s.len() <= 5 && s.bytes().all(|b| b.is_ascii_digit()))
            .ok_or_else(|| err("無法辨識手機使用者清單"))?;
        users.insert(id.parse::<u32>().map_err(|_| err("使用者編號無效"))?);
    }
    if users.is_empty() { return Err(err("手機未回傳使用者清單")); }
    Ok(format!("[{}]", users.iter().map(u32::to_string).collect::<Vec<_>>().join(",")))
}

fn bounded_output(command: &mut Command, seconds: u64) -> io::Result<(std::process::ExitStatus, String)> {
    let deadline = Instant::now() + Duration::from_secs(seconds);
    let rebind=command.get_args().any(|a|a=="--rebind-origin"||a=="--prepare-origin"||a=="--grant-overlay");
    let mut child = super::command_lifecycle::OwnedChild::spawn(command.stdin(Stdio::null()).stdout(Stdio::piped()).stderr(if rebind{Stdio::inherit()}else{Stdio::null()}))?;
    let result = (|| {
        let stdout = child.stdout.take().ok_or_else(|| err("helper stdout"))?;
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let mut out = Vec::new();
            let result = stdout.take(4097).read_to_end(&mut out);
            let _ = tx.send((result, out));
        });
        let (read, bytes) = rx.recv_timeout(deadline.saturating_duration_since(Instant::now()))
            .map_err(|_| err("helper timeout"))?;
        read?;
        if bytes.len() > 4096 { return Err(err("helper output limit")); }
        let text = String::from_utf8(bytes).map_err(|_| err("helper encoding"))?;
        let status=super::command_lifecycle::wait_checked(&mut child,deadline.saturating_duration_since(Instant::now()),||Ok(()))?;
        if let Some(signal)=std::os::unix::process::ExitStatusExt::signal(&status) {
            eprintln!("NATIVE_HELPER_CRASH pid={} signal={signal}",child.id());
            super::crash_diagnostics::capture_process(Some(child.id()));
        }
        Ok((status,text))
    })();
    result
}
// Only the verified Dex handshake supplies user/SDK; no HTTP policy commands.
fn prepare_host_access(user:u32,sdk:u32) {
    const PACKAGE:&str="io.github.yawasau.speedbackup.webview";
    let user=user.to_string();
    let mut requests:Vec<(&str,Vec<&str>)>=Vec::new();
    if sdk>=33 {requests.push(("/system/bin/pm",vec!["grant","--user",&user,PACKAGE,"android.permission.POST_NOTIFICATIONS"]));}
    for op in ["REQUEST_INSTALL_PACKAGES","SYSTEM_ALERT_WINDOW"] {
        requests.push(("/system/bin/cmd",vec!["appops","set","--user",&user,PACKAGE,op,"allow"]));
    }
    let whitelist=format!("+{PACKAGE}");
    requests.push(("/system/bin/cmd",vec!["deviceidle","whitelist",&whitelist]));
    requests.push(("/system/bin/cmd",vec!["appops","set","--user",&user,PACKAGE,"RUN_IN_BACKGROUND","allow"]));
    requests.push(("/system/bin/cmd",vec!["appops","set","--user",&user,PACKAGE,"RUN_ANY_IN_BACKGROUND","allow"]));
    // Separate bounded children: a rejected operation cannot mask an earlier failure.
    std::thread::scope(|scope| {for (program,args) in requests {scope.spawn(move || {
        if !bounded_output(Command::new(program).args(&args),4).is_ok_and(|(s,_)|s.success()) {
            terminal_eprintln!("HOST_ACCESS_SETUP unavailable operation={}",args.join(" "));
        }
    });}});
}
// This helper holds a Binder task token in memory for one editor session.
// HTTP clients cannot choose a package/task or request an arbitrary launch.
#[derive(PartialEq)]
enum Navigation { Ready, Retry, Closed }
struct ReturnTask {
    child: std::process::Child,
    lines: std::sync::mpsc::Receiver<String>,
    held: bool,
    icon_lines: std::sync::mpsc::Receiver<String>,
    icons_disabled: bool,
}
impl Drop for ReturnTask {
    fn drop(&mut self) {
        drop(self.child.stdin.take());
        if self.held { return; }
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}
impl ReturnTask {
    fn capture(url: Option<&str>) -> Option<Self> { Self::capture_once(url, web_console::managed(),None,true) }
    fn capture_managed(url: &str,events:std::sync::mpsc::SyncSender<()>) -> Option<Self> {Self::capture_once(Some(url), true,Some(events),false)}
    fn capture_once(url: Option<&str>, managed:bool,events:Option<std::sync::mpsc::SyncSender<()>>,defer_ready:bool) -> Option<Self> {
        let url=Some(url?); // no installation or helper for legacy return-only mode
        let dex = std::env::current_exe().ok()?.parent()?.join("classes.dex");
        let mut command = Command::new("/system/bin/app_process");
        command.current_dir("/");
        command
            .env("CLASSPATH", &dex)
            .env("SPEEDBACKUP_UI_DEFER_READY",if defer_ready {"1"}else{"0"})
            .env("SPEEDBACKUP_UI_LANGUAGE",web_language(None).unwrap_or_else(|_|"zh-Hant".into()))
            .args(["/system/bin", "com.xayah.dex.AppListReturn"]);
        if let Some(url) = url {
            command.arg(url);
        }
        // Do not retain shell relay/lock descriptors in the handoff controller.
        // Mark inherited descriptors CLOEXEC rather than closing Rust's exec-error pipe.
        let inherited: Vec<i32> = fs::read_dir("/proc/self/fd").ok()?.filter_map(|e|
            e.ok()?.file_name().to_str()?.parse::<i32>().ok().filter(|fd| *fd >= 3)).collect();
        use std::os::unix::process::CommandExt;
        unsafe {
            command.pre_exec(move || {
                unsafe extern "C" { fn fcntl(fd:i32,cmd:i32,...)->i32; fn setsid()->i32; }
                for &fd in &inherited { let flags=fcntl(fd,1); if flags>=0 && fcntl(fd,2,flags|1)<0 {return Err(io::Error::last_os_error());} }
                if setsid()<0 {return Err(io::Error::last_os_error());}
                Ok(())
            });
        }
        let child = command
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .spawn()
            .ok()?;
        let (tx, lines) = std::sync::mpsc::sync_channel(3);
        let (icon_tx, icon_lines)=std::sync::mpsc::sync_channel(1);
        let mut state = Self { child, lines, held: false, icon_lines, icons_disabled:false };
        let mut stdout = io::BufReader::new(state.child.stdout.take()?);
        let reader_events=events.clone();
        std::thread::spawn(move || {
            (||{loop {
                let mut line = Vec::new();
                loop {
                    let mut byte = [0];
                    if stdout.read_exact(&mut byte).is_err() {
                        return;
                    }
                    if byte[0] == b'\n' {
                        break;
                    }
                    if line.len() == 6*1024*1024 {
                        return;
                    }
                    line.push(byte[0]);
                }
                if line.starts_with(b"ICONS\t") {
                    let _=icon_tx.try_send(String::from_utf8_lossy(&line[6..]).into_owned());
                    if let Some(events)=&reader_events{let _=events.try_send(());}
                    continue;
                }
                if tx
                    .send(String::from_utf8_lossy(&line).into_owned())
                    .is_err()
                {
                    return;
                }
                if let Some(events)=&reader_events{let _=events.try_send(());}
            }})();
            // Disconnect channels before waking the consumer, avoiding an EOF race.
            drop(tx);drop(icon_tx);
            if let Some(events)=reader_events{let _=events.try_send(());}
        });
        let mut ready = state.lines.recv_timeout(Duration::from_secs(20)).ok()?;
        if ready.trim()=="WAIT_FOREGROUND" {
            terminal_println!("等待回到原終端或 SpeedBackup 卡片；不會搶走其他應用程式的前景。");
            ready=state.lines.recv_timeout(Duration::from_secs(if managed{2}else{920})).ok()?;
        }
        if let Some(access)=ready.strip_prefix("HOST_ACCESS\t") {
            let fields=access.trim().split('\t').collect::<Vec<_>>();
            if fields.len()!=2{return None;}
            let user=fields[0].parse::<u32>().ok()?;let sdk=fields[1].parse::<u32>().ok()?;
            prepare_host_access(user,sdk);
            state.child.stdin.as_mut()?.write_all(b"HOST_ACCESS_DONE\n").ok()?;
            ready=state.lines.recv_timeout(Duration::from_secs(20)).ok()?;
        }
        if ready.trim()=="WAIT_HOST_SETUP" {ready=state.lines.recv_timeout(Duration::from_secs(125)).ok()?;}
        // Standalone menu/editor dispatch starts after this function returns.
        // BOUND only releases that bootstrap dependency; it is never view success.
        if defer_ready && ready.trim()=="BOUND" {
            return Some(state);
        }
        match ready.trim() {
            "READY" | "READY_CUSTOM" => {
                Some(state)
            },
            _ => None,
        }
    }

    fn navigate(&mut self,url:&str)->Navigation {
        let Ok(id)=random_hex()else{return Navigation::Retry;};
        if self.child.stdin.as_mut().is_none_or(|s|s.write_all(format!("NAV\t{id}\t{url}\n").as_bytes()).is_err()){return Navigation::Closed;}
        let deadline=Instant::now()+Duration::from_millis(10300);
        loop{
            if self.controller_exited(){return Navigation::Closed;}
            match self.lines.recv_timeout(deadline.saturating_duration_since(Instant::now())){
                Ok(line)if line.trim()=="WINDOW_CLOSED"=>return Navigation::Closed,
                Ok(line)if line.trim()==format!("NAV_OK\t{id}")=>return Navigation::Ready,
                Ok(line)if line.trim()==format!("NAV_CLOSED\t{id}")=>return Navigation::Closed,
                Ok(line)if line.trim()==format!("NAV_FALLBACK\t{id}")=>return Navigation::Retry,
                Ok(_)=>{if Instant::now()>=deadline{return Navigation::Retry;}},
                Err(std::sync::mpsc::RecvTimeoutError::Disconnected)=>return Navigation::Closed,
                Err(_)=>return if self.controller_exited(){Navigation::Closed}else{Navigation::Retry},
            }
        }
    }
    fn begin_icons(&mut self,user:&str,packages:&[&str])->io::Result<()> {
        if self.icons_disabled || user.is_empty() || user.len()>5 || !user.bytes().all(|b|b.is_ascii_digit()){return Err(err("APK icon session unavailable"));}
        self.child.stdin.as_mut().ok_or_else(||err("icon channel"))?.write_all(format!("ICONS\t{}\t{}\n",user,packages.join("\t")).as_bytes())
    }
    fn poll_icons(&mut self)->io::Result<Option<String>> {
        match self.icon_lines.try_recv(){
            Ok(line)=>Ok(Some(line.split(';').filter_map(|row|row.split_once(':')).map(|(p,v)|format!("{p}\t{v}\n")).collect())),
            Err(std::sync::mpsc::TryRecvError::Empty)=>Ok(None),
            Err(_)=>{self.icons_disabled=true;Err(err("APK icon disconnected"))}
        }
    }
    fn icons(&mut self,user:&str,packages:&[&str])->io::Result<String>{
        if self.icons_disabled || user.is_empty() || user.len()>5 || !user.bytes().all(|b|b.is_ascii_digit()){
            return Err(err("APK icon session unavailable"));
        }
        let request=format!("ICONS\t{}\t{}\n",user,packages.join("\t"));
        let result=(||{
            self.child.stdin.as_mut().ok_or_else(||err("icon channel"))?.write_all(request.as_bytes())?;
            let line=self.icon_lines.recv_timeout(Duration::from_secs(8)).map_err(|_|err("APK icon timeout"))?;
            Ok(line.split(';').filter_map(|row|row.split_once(':')).map(|(p,v)|format!("{p}\t{v}\n")).collect())
        })();
        if result.is_err(){self.icons_disabled=true;}
        result
    }

    fn externally_closed(&mut self) -> bool {
        let reported=controller_closed(&self.lines);
        let exited=self.controller_exited();
        reported||exited
    }
    fn controller_exited(&mut self)->bool {
        use std::os::unix::process::ExitStatusExt;
        match self.child.try_wait() {
            Ok(None)=>false,
            Ok(Some(status))=>{
                terminal_eprintln!("WEBVIEW_CONTROLLER_EXITED pid={} exit={:?} signal={:?}",self.child.id(),status.code(),status.signal());
                if !status.success(){super::crash_diagnostics::capture_process(Some(self.child.id()));}
                true
            },
            Err(error)=>{terminal_eprintln!("WEBVIEW_CONTROLLER_STATUS_FAILED {error}");true}
        }
    }

    fn finish(mut self, handoff: bool, background: bool) -> bool {
        let result = (|| {
            let request: &[u8] = if handoff && std::env::var("SPEEDBACKUP_WEB_OWNER_PID").is_ok_and(|v| !v.is_empty() && v.bytes().all(|b|b.is_ascii_digit())) {
                if background { b"BACKGROUND\n" } else { b"HOLD\n" }
            } else { b"RETURN\n" };
            self.child.stdin.as_mut()?.write_all(request).ok()?;
            let deadline=Instant::now()+Duration::from_secs(10);
            loop {
                let line=self.lines.recv_timeout(deadline.saturating_duration_since(Instant::now())).ok()?;
                if line.trim()!="READY" {break Some(line);}
            }
        })();
        if result.as_deref() == Some("HELD") {
            self.held = true;
            return true;
        }
        let text = match result.as_deref() {
            Some("FOCUS_FAILED") => "無法確認原終端已在前景；這次操作未執行。",
            Some("WINDOW_CLOSED") => "獨立編輯視窗已關閉。",
            Some("CLOSED_RETURNED") => "已關閉本次獨立編輯視窗並返回原終端。",
            Some("CLOSED_RETURN_UNCONFIRMED") => "已關閉本次編輯視窗；請手動返回原終端。",
            Some("SKIP_CLOSE_FAILED") => "未能關閉本次視窗；未操作其他分頁。",
            Some("RETURNED") => "已切回原終端任務。",
            Some("ALREADY_ORIGIN") => "目前已在原終端任務。",
            Some("SKIP_LOCKED") => "畫面已鎖定，未切回終端。",
            Some("SKIP_FOREGROUND_CHANGED") => "前景已變更，未切回終端。",
            Some("SKIP_ORIGIN_CHANGED") => "原終端任務已變更，未切換畫面。",
            Some("RETURN_UNCONFIRMED") => "已要求切回終端，尚未確認畫面。",
            Some("SKIP_UNAVAILABLE") => "系統不支援此切回操作，請手動返回終端。",
            _ => "未切換畫面；請手動返回終端。",
        };
        let _ = writeln!(io::stdout(), "{}", terminal_text(text));
        matches!(result.as_deref(),Some("CLOSED_RETURNED"|"RETURNED"|"ALREADY_ORIGIN"))
            || (!handoff && result.as_deref()==Some("WINDOW_CLOSED"))
    }
}
fn controller_closed(lines:&std::sync::mpsc::Receiver<String>)->bool{
    loop {match lines.try_recv(){
        Ok(line) if line.trim()=="WINDOW_CLOSED"=>return true,
        Ok(_)=>continue,
        Err(std::sync::mpsc::TryRecvError::Disconnected)=>return true,
        Err(std::sync::mpsc::TryRecvError::Empty)=>return false,
    }}
}
fn finish_return(task: &mut Option<ReturnTask>) -> bool {
    if let Some(task) = task.take() {return task.finish(true, std::env::var("SPEEDBACKUP_WEB_UI_ONLY").as_deref()!=Ok("1"));}
    true
}

fn editor_lock() -> io::Result<File> {
    // Shared-storage FUSE may not implement flock. Serialize editor sessions on
    // a root-owned regular file on /data, without truncating or chmodding an existing inode.
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .mode(0o600)
        .custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE | speedbackup_native_rs::O_NONBLOCK)
        .open(speedbackup_native_rs::host_path!("/.speedbackup/editor.lock"))?;
    let lock_meta = file.metadata()?;
    if !lock_meta.is_file()
        || lock_meta.uid() != 0
        || lock_meta.nlink() != 1
        || lock_meta.mode() & 0o777 != 0o600
    {
        return Err(err("編輯器鎖檔身分不符"));
    }
    unsafe extern "C" {
        fn flock(fd: i32, op: i32) -> i32;
    }
    if unsafe { flock(file.as_raw_fd(), 2 | 4) } != 0 {
        return Err(err("清單正在另一個編輯器使用中"));
    }
    Ok(file)
}

fn serve_kind(args: &[String], selection:Option<&str>) -> io::Result<i32> {
    unsafe extern "C" {
        fn getppid() -> i32;
    }
    let owner = unsafe { getppid() };
    if args.is_empty()
        || args.len() == 2
        || args.len() == 4
        || args.len() > 6
        || args.get(5).is_some_and(|s| !matches!(s.as_str(),"apps"|"settings"|"manager"))
        || args
            .get(4)
            .is_some_and(|s| !matches!(s.as_str(), "backup" | "restore"))
        || args
            .get(1)
            .is_some_and(|s| !matches!(s.as_str(), "--open" | "--return"))
        || args
            .get(2)
            .is_some_and(|s| s.is_empty() || s.len() > 5 || !s.bytes().all(|b| b.is_ascii_digit()))
    {
        return Err(err("Usage: applist-web ABSOLUTE_LIST [--open|--return USER_ID [CONFIG_DIR backup|restore]]"));
    }
    let path = Path::new(&args[0]);
    if !path.is_absolute() {
        return Err(err("需要絕對清單路徑"));
    }
    let _lock = editor_lock()?;
    let flow=selection_flow::flow();
    // A dedicated settings entry has no app selector. Do not read/parse the app
    // inventory, serialize every row or index its icons just to edit a conf.
    // Combined managers and active backup/restore selection flows keep snapshots.
    let settings_only=flow.is_empty()&&selection.is_none()&&args.get(5).is_some_and(|p|p=="settings");
    let session = if settings_only {Err(err("此入口僅編輯設定"))}
        else if let Some(kind)=selection {Session::new_kind(path,Some(kind))} else {Session::new(path,true)};
    // Validate the same held snapshot used by the editor, before binding HTTP
    // or installing/launching the APK. Settings and archive selectors are independent.
    if flow.is_empty() && selection.is_none() && args.get(5).is_none_or(|panel| panel != "settings") {
        match &session {
            Ok(session) if session.rows.is_empty() => return Err(err("請先生成應用列表。")),
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Err(err("請先生成應用列表。")),
            Err(_) => return Err(session.err().unwrap()),
            _ => {}
        }
    }
    if args.len() < 4 && session.is_err() {
        return Err(session.err().unwrap());
    }
    let mut session=session;
    if flow=="restore" && std::env::var("SPEEDBACKUP_SSAID_SELECTION").as_deref()==Ok("1") {
        let list=session.as_mut().map_err(|e|err(&e.to_string()))?;
        let mut allowed=BTreeSet::new();
        for row in &list.rows {
            if Path::new(&row.label).file_name().and_then(|s|s.to_str())!=Some(&row.label){continue;}
            let dir=list.parent.join(&row.label);
            if !fs::symlink_metadata(&dir).is_ok_and(|m|m.is_dir()){continue;}
            let path=dir.join("app_details.json");
            if fs::symlink_metadata(&path).is_ok_and(|m|m.is_file()) &&
                super::profile::backup_ssaid_package(&path).ok().flatten().as_deref()==Some(row.pkg.as_str()){allowed.insert(row.pkg.clone());}
        }
        list.ssaid_packages=Some(allowed);
    }
    let list_data=if settings_only {"[]".to_string()} else {selection_flow::list_data(session.as_ref().ok(),selection)?};
    let shared_for_sizes=std::env::var_os("SPEEDBACKUP_SHARED_CONFIG").map(PathBuf::from)
        .or_else(||args.get(3).map(|root|Path::new(root).join("backup_settings.json")));
    let request_wake=RequestWake::new()?;
    let mut size_wait:Option<(UiStream,u64,Instant)>=None;
    let size_scanner=if settings_only {None} else {selection_flow::AsyncSizeScanner::start(session.as_ref().ok(),selection,shared_for_sizes.as_deref(),request_wake.writer.clone())};
    ui_event("selection-open",concat!("build=",env!("CARGO_PKG_VERSION")));
    let mut configs: BTreeMap<&str, Result<Session, io::Error>> = BTreeMap::new();
    if let Some(root) = args.get(3) {
        let root = Path::new(root);
        if !root.is_absolute() {
            return Err(err("設定目錄必須是絕對路徑"));
        }
        let mode=if args[4]=="restore" {"restore"} else {"backup"};
        let shared=std::env::var_os("SPEEDBACKUP_SHARED_CONFIG").map(PathBuf::from)
            .unwrap_or_else(||root.join("backup_settings.json"));
        if !shared.is_absolute() || !matches!(shared.file_name().and_then(|n|n.to_str()), Some("backup_settings.json" | "backup_settings.conf")){
            return Err(err("共用配置路徑無效"));
        }
        configs.insert(mode,Session::new(&shared,false));
    }
    let mut random = [0u8; 32];
    File::open("/dev/urandom")?.read_exact(&mut random)?;
    let token = random
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<String>();
    let (listener,host) = ui_bind()?;
    listener.set_nonblocking(true)?;
    let origin = format!("unix://{host}");
    let url = format!("{origin}/#{token}");
    let auth_setup=std::env::var("SPEEDBACKUP_AUTH_SETUP").is_ok_and(|v|v=="1");
    // The worker is waiting for a deletion choice while it displays this page.
    // A slow remote inventory may already have printed progress to the console.
    let review_output = !auth_setup && selection != Some("remote-delete");
    let mut _console_page=web_console::Page::register(&url,review_output)?;
    let mut return_task = if args.len() >= 2 && _console_page.is_none() {
        ReturnTask::capture(if args.get(1).is_some_and(|s| s == "--open") {
            Some(&url)
        } else {
            None
        })
    } else {
        None
    };
    if args.get(1).is_some_and(|s| s == "--open") && return_task.is_none() && _console_page.is_none() {
        return Err(err("無法安全啟動編輯視窗，已取消等待；請重試或使用終端編輯"));
    }
    if _console_page.is_none(){terminal_println!("正在開啟應用清單；儲存或取消後返回原畫面。");}
    io::stdout().flush()?;
    if args.len() >= 2 && _console_page.is_none() {
        terminal_println!(
            "{}",
            if return_task.is_some() {
                "已記錄原終端任務，完成後會嘗試切回。"
            } else {
                "無法記錄原終端任務，完成後請手動返回。"
            }
        );
    }
    // Same monitor subscription as the main menu; the editor never probes LAN itself.
    struct EditorHealthStream(Option<UiStream>);
    impl Drop for EditorHealthStream { fn drop(&mut self){if let Some(s)=self.0.take(){let _=s.shutdown(std::net::Shutdown::Both);}} }
    let mut editor_health=EditorHealthStream(None);
    let health_conf=std::env::var_os("SPEEDBACKUP_SHARED_CONFIG").map(PathBuf::from).or_else(||args.get(3).map(|root|Path::new(root).join("backup_settings.json"))).unwrap_or_default();
    let discovery = lan_discovery::Discovery::default();
    let mut configs_saved = false;
    // Root worker owns this display-only draft. It never authorizes a save or
    // operation, and disappears with this editor session. A reconnect claims a
    // new lease so late requests from the previous WebView cannot overwrite it.
    let mut draft = String::from("{}");
    let mut draft_lease = 0u64;
    let mut theme_cache: Option<(Instant, io::Result<String>)> = None;
    // Enumeration may wait on Android's package service. Keep it off the
    // editor dispatcher so drafts, navigation and cancellation stay responsive.
    let users_busy=std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
    let started = Instant::now();
    let mut last = started;
    let (icon_packages,icon_values)=session.as_ref().map(|s|icon_packages(s,args.get(4).is_some_and(|v|v=="restore"))).unwrap_or_default();
    let icon_bytes=icon_values.values().map(String::len).sum();
    let mut icons = Icons {
        values: icon_values,
        bytes: icon_bytes,
        user: args.get(2).cloned().unwrap_or_else(|| "0".into()),
        packages:icon_packages,
        attempted:BTreeSet::new(),
    };
    let (tx, rx) = std::sync::mpsc::sync_channel(8);
    let active = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
    loop {
        if let Some((_,rev,since))=&size_wait {
            if size_scanner.as_ref().is_some_and(|s|s.publish_due(*rev,since.elapsed())) {
                if let Some((mut stream,rev,_))=size_wait.take() {
                    if let Some(scanner)=&size_scanner {
                        let _=respond(&mut stream,"200 OK","application/json",&scanner.snapshot_json(Some(rev),true));
                    }
                }
            }
        }
        if return_task
            .as_mut()
            .is_some_and(ReturnTask::externally_closed)
        {
            ui_event("editor-close","external_close");
            terminal_println!(
                "獨立編輯視窗已關閉；未儲存的修改已取消。{}",
                if configs_saved {
                    "先前已儲存的設定仍保留，請重新執行入口套用。"
                } else {
                    ""
                }
            );
            return Ok(if selection.is_some()||!flow.is_empty()||auth_setup{130}else if configs_saved||auth_setup { 10 } else { 0 });
        }
        if unsafe { getppid() } != owner
            || (_console_page.is_none() && (last.elapsed() > Duration::from_secs(900)
            || started.elapsed() > Duration::from_secs(3600)))
        {
            ui_event("editor-close","owner_exit_or_timeout");
            terminal_println!(
                "{}",
                if configs_saved {
                    "清單編輯已結束；先前儲存的設定仍保留。"
                } else {
                    "清單編輯已結束，未儲存。"
                }
            );
            return Ok(if selection.is_some()||!flow.is_empty()||auth_setup{130}else if configs_saved||auth_setup { 10 } else { 0 });
        }
        use std::sync::atomic::Ordering;
        match listener.accept() {
            Ok((mut stream, _)) => {
                if active.load(Ordering::Relaxed) < 8 {
                    active.fetch_add(1, Ordering::Relaxed);
                    let active = active.clone();
                    let tx = tx.clone();
                    let wake=request_wake.writer.clone();
                    std::thread::spawn(move || {
                        let req = request(&mut stream);
                        let _ = tx.send((stream, req));
                        let _ = wake.send(&[1]);
                        active.fetch_sub(1, Ordering::Relaxed);
                    });
                }
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
            Err(e) => return Err(e),
        }
        let (mut stream, req) = match rx.try_recv() {
            Ok(v) => v,
            Err(std::sync::mpsc::TryRecvError::Empty) => {request_wake.wait(&listener)?;continue;},
            Err(_) => return Err(err("editor request channel closed")),
        };
        let req = match req {
            Ok(v) => v,
            Err(_) => {
                let _ = respond(&mut stream, "400 Bad Request", "text/plain", "請求格式錯誤");
                continue;
            }
        };
        if req.headers.get("host") != Some(&host)
            || req.headers.get("origin").is_some_and(|o| o != &origin)
            || (req.path.starts_with("/api/")
                && req
                    .headers
                    .get("sec-fetch-site")
                    .is_some_and(|v| !matches!(v.as_str(), "same-origin" | "none")))
        {
            let _ = respond(&mut stream, "403 Forbidden", "text/plain", "來源不符");
            continue;
        }
        if req.headers.get("x-speedbackup-token") != Some(&token) {
            let _ = respond(&mut stream, "403 Forbidden", "text/plain", "編輯憑證無效");
            continue;
        }
    if req.method=="GET" && req.path=="/api/session" && req.body.is_empty() {
        let _=respond(&mut stream,"200 OK","application/json",r#"{"protocol":1,"kind":"editor","native":true}"#);continue;
    }
        if req.method=="GET" && req.path=="/api/remote-health" {
            if let Ok(dir)=std::env::var("SPEEDBACKUP_REMOTE_HEALTH_DIR") {
                if let Some(old)=editor_health.0.take(){let _=old.shutdown(std::net::Shutdown::Both);}
                editor_health.0=stream.try_clone().ok();let conf=health_conf.clone();
                std::thread::spawn(move||{let _=super::remote_health::stream(stream,conf,PathBuf::from(dir));});continue;
            }
            let _=respond(&mut stream,"503 Service Unavailable","text/plain","區域網路狀態服務未連線");continue;
        }
        if req.method=="POST" && matches!(req.path.as_str(),"/api/discovery"|"/api/discovery-target") {
            let available=std::env::var("SPEEDBACKUP_REMOTE_HEALTH_DIR").ok().is_some_and(|dir|super::remote_health::snapshot(&health_conf,Path::new(&dir))["lanAvailable"]==true);
            if !available {let _=respond(&mut stream,"409 Conflict","text/plain","未連接區域網路，無法自動搜尋");continue;}
        }
        if req.method=="POST" && req.path=="/api/discovery" {
            match stream.try_clone().and_then(|peer|discovery.start(peer,&req.body)) {
                Ok(())=>{}, Err(error)=>{let _=respond(&mut stream,"409 Conflict","text/plain",&error.to_string());}
            }
            continue;
        }
        if req.method=="POST" && req.path=="/api/discovery-stop" {
            discovery.stop(&req.body);let _=respond(&mut stream,"200 OK","text/plain","ok");continue;
        }
        if req.method=="POST" && req.path=="/api/discovery-target-stop" {
            discovery.stop_target(&req.body);let _=respond(&mut stream,"200 OK","text/plain","ok");continue;
        }
        if req.method=="POST" && req.path=="/api/discovery-target" {
            match stream.try_clone().and_then(|peer|discovery.target(peer,req.body)) {
                Ok(())=>{},Err(error)=>{let _=respond(&mut stream,"409 Conflict","text/plain",&error.to_string());}
            }
            continue;
        }
        if appearance_request(&mut stream, &req) { continue; }
        if req.path == LANGUAGE_PATH {
            let config = configs.values_mut().find_map(|s| s.as_mut().ok());
            configs_saved |= language_request(&mut stream, &req, config, None);
            continue;
        }
        // Existing ping is sent only after recent user interaction; preserve that keepalive.
        if req.path != "/api/theme" && req.path != "/api/lifecycle" {
            last = Instant::now();
        }
        match (req.method.as_str(), req.path.as_str()) {
            ("POST", "/api/lifecycle") if req.headers.get("content-type").is_some_and(|v|v=="text/plain;charset=UTF-8") && matches!(req.body.as_str(),"hidden"|"visible"|"pageshow") => {
                ui_event("lifecycle",&req.body);
                let _=respond(&mut stream,"200 OK","text/plain","ok");
            }
            ("GET", "/api/timeline") if req.body.is_empty() => {
                match timeline_options::catalog(){Ok(value)=>{let _=respond(&mut stream,"200 OK","application/json",&value);},Err(e)=>{ui_error("timeline-catalog",&e.to_string());let _=respond(&mut stream,"409 Conflict","text/plain",&e.to_string());}}
            }
            ("GET", "/api/draft") if req.body.is_empty() => {
                draft_lease = draft_lease.saturating_add(1);
                ui_event("draft-open",if draft.is_empty(){"empty"}else{"restored"});
                let _ = respond(&mut stream,"200 OK","text/plain",&format!("{draft_lease}\n{draft}"));
            }
            ("POST", "/api/draft") if req.headers.get("content-type").is_some_and(|v|v=="text/plain;charset=UTF-8") => {
                if let Some((lease,body))=req.body.split_once('\n').filter(|(lease,body)|lease.parse::<u64>().ok()==Some(draft_lease)&&draft_lease!=0&&body.len()<=1024*1024) {
                    let _=lease;
                    draft=body.to_owned();
                    let _=respond(&mut stream,"200 OK","text/plain","ok");
                } else {let _=respond(&mut stream,"409 Conflict","text/plain","draft lease or size");}
            }
            ("POST", "/api/browse-path") if req.headers.get("content-type").is_some_and(|v| v == "text/plain;charset=UTF-8") => {
                let result = (|| -> io::Result<String> {
                    let parts: Vec<_> = req.body.split('\n').collect();
                    if !(4..=7).contains(&parts.len()) || !matches!(parts[1], "Custom_path" | "Output_path" | "list_location") {
                        return Err(err("路徑選擇請求無效"));
                    }
                    let state = configs.get(parts[0]).and_then(|v|v.as_ref().ok()).ok_or_else(||err("設定檔無法編輯"))?;
                    if !super::web_settings::parse(&state.original)?.iter().any(|f|f.key == parts[1]) {
                        return Err(err("此設定沒有該路徑欄位"));
                    }
                    let offset = parts[2].parse::<usize>().map_err(|_|err("頁碼無效"))?;
                    let show_hidden = parts.get(4).is_some_and(|v| *v == "1");
                    let sort_by = parts.get(5).copied().unwrap_or("name");
                    let sort_desc = parts.get(6).is_some_and(|v| *v == "1");
                    picker_listing(state.path.parent().unwrap_or(Path::new("/")), parts[3], offset, parts[1] == "list_location", show_hidden, sort_by, sort_desc)
                })();
                match result {
                    Ok(body) => { let _ = respond(&mut stream, "200 OK", "application/json", &body); }
                    Err(e) => { ui_error("browse", &e.to_string()); let _ = respond(&mut stream, "400 Bad Request", "text/plain", &e.to_string()); }
                }
            }
            ("POST", "/api/picker-manage") if req.headers.get("content-type").is_some_and(|v| v == "text/plain;charset=UTF-8") => {
                let result = (|| -> io::Result<String> {
                    let parts: Vec<_> = req.body.split('\n').collect();
                    if parts.len() != 3 { return Err(err("目錄操作請求無效")); }
                    picker_manage(parts[0], parts[1], parts[2])
                })();
                match result {
                    Ok(body) => { let _ = respond(&mut stream, "200 OK", "text/plain", &body); }
                    Err(e) => { ui_error("picker-manage", &e.to_string()); let _ = respond(&mut stream, "400 Bad Request", "text/plain", &e.to_string()); }
                }
            }
            ("POST", "/api/icons") => match icons.get(
                &req.body,
                session.as_ref().map(|s| s.rows.as_slice()).unwrap_or(&[]),
                return_task.as_mut(),
            ) {
                Ok(body) => {
                    let _ = respond(&mut stream, "200 OK", "application/json", &body);
                }
                Err(e) => {
                    ui_error("icons", &e.to_string());
                    let _ = respond(&mut stream, "400 Bad Request", "text/plain", &e.to_string());
                }
            },
            ("GET", "/api/theme") => {
                if theme_cache
                    .as_ref()
                    .is_none_or(|(time, _)| time.elapsed() > Duration::from_secs(10))
                {
                    theme_cache = Some((Instant::now(), read_theme()));
                }
                match &theme_cache.as_ref().unwrap().1 {
                    Ok(body) => {
                        let _ = respond(&mut stream, "200 OK", "application/json", body);
                    }
                    Err(_) => {
                        let _ = respond(
                            &mut stream,
                            "503 Service Unavailable",
                            "text/plain",
                            "動態配色暫時無法取得",
                        );
                    }
                }
            }
            ("GET", "/api/ping") => {
                let _ = respond(&mut stream, "200 OK", "text/plain", "ok");
            }
            ("GET", "/api/users") => {
                if users_busy.swap(true,std::sync::atomic::Ordering::AcqRel) {
                    let _=respond(&mut stream,"503 Service Unavailable","text/plain","使用者清單讀取中");
                } else {
                    let busy=users_busy.clone();
                    std::thread::spawn(move || {
                        match device_users() {
                            Ok(body) => { let _ = respond(&mut stream, "200 OK", "application/json", &body); }
                            Err(error) => { let _ = respond(&mut stream, "503 Service Unavailable", "text/plain", &error.to_string()); }
                        }
                        busy.store(false,std::sync::atomic::Ordering::Release);
                    });
                }
            }
            ("GET", "/api/manager") => {
                let scope = if flow.is_empty() { String::new() } else {
                    let parts = [flow.as_str(), args.get(2).map(String::as_str).unwrap_or("0"), &args[0]];
                    let origin = std::env::var("SPEEDBACKUP_SELECTION_ORIGIN").unwrap_or_default();
                    let origin = if std::env::var("SPEEDBACKUP_SSAID_SELECTION").as_deref()==Ok("1"){format!("{origin}\0ssaid")}else{origin};
                    super::sha256_reader_hex(format!("{}\0{}",parts.join("\0"),origin).as_bytes())?
                };
                let available = |k: &str| configs.get(k).is_some_and(|v| v.is_ok());
                let body = format!(
                    "{{\"apps\":{},\"backup\":{},\"restore\":{},\"panel\":{},\"managed\":{},\"choiceScope\":{},\"choiceBefore\":{},\"choiceRevision\":{},\"extras\":{},\"flow\":{},\"mode\":{},\"discoverySetup\":{},\"authSetup\":{}}}",
                    session.is_ok(),
                    available("backup"),
                    available("restore"),
                    json(args.get(5).map(String::as_str).unwrap_or("manager")),
                    _console_page.is_some(),
                    json(&scope),
                    json(&std::env::var("SPEEDBACKUP_SELECTION_BEFORE").unwrap_or_default()),
                    json(&session.as_ref().ok().and_then(|s|selection_revision_parts(&s.original, &s.metadata).ok()).unwrap_or_default()),
                    json(&std::env::var("SPEEDBACKUP_PICKER_EXTRAS").unwrap_or_default()),
                    json(&flow),
                    json(selection.unwrap_or_else(||args.get(4).map(String::as_str).unwrap_or("apps"))),
                    std::env::var("SPEEDBACKUP_DISCOVERY_SETUP").is_ok_and(|v|v=="1"),
                    std::env::var("SPEEDBACKUP_AUTH_SETUP").is_ok_and(|v|v=="1")
                );
                let _ = respond(&mut stream, "200 OK", "application/json", &body);
            }
            ("GET", "/api/backup" | "/api/restore") => {
                let key = req.path.trim_start_matches("/api/");
                match configs
                    .get(key)
                    .and_then(|v| v.as_ref().ok())
                    .and_then(|s| super::web_settings::data(&s.original).ok())
                {
                    Some(body) => {
                        let _ = respond(&mut stream, "200 OK", "application/json", &body);
                    }
                    None => {
                        let _ = respond(
                            &mut stream,
                            "409 Conflict",
                            "text/plain",
                            "設定檔不存在、不是一般檔案，或格式無法安全編輯；請用終端確認",
                        );
                    }
                }
            }
            ("POST", "/api/save-backup" | "/api/save-restore")
                if req
                    .headers
                    .get("content-type")
                    .is_some_and(|v| v == "text/plain;charset=UTF-8") =>
            {
                let key = req.path.trim_start_matches("/api/save-");
                let result = (|| -> io::Result<()> {
                    let state = configs
                        .get_mut(key)
                        .and_then(|v| v.as_mut().ok())
                        .ok_or_else(|| err("此設定無法編輯"))?;
                    let output = super::web_settings::edit(&state.original, &req.body)?;
                    if std::env::var("SPEEDBACKUP_AUTH_SETUP").is_ok_and(|v|v=="1") {
                        let old=super::web_settings::parse(&state.original)?;
                        let protocol=old.iter().find(|f|f.key=="remote_type").map(|f|f.value.as_str()).unwrap_or("");
                        if !matches!(protocol,"smb"|"webdav"){return Err(err("invalid credential protocol"));}
                        let new=super::web_settings::parse(&output)?;
                        let allowed=[format!("{protocol}_remote_user"),format!("{protocol}_remote_pass")];
                        if old.len()!=new.len()||old.iter().zip(&new).any(|(a,b)|a.key!=b.key||(!allowed.contains(&a.key)&&a.value!=b.value)){return Err(err("帳密重填不能修改地址或其他設定"));}
                    }
                    state.save_text(&output)?;
                    configs_saved |= output != state.original;
                    // A successful publish is never rolled back if refreshing fails.
                    let (actual, metadata) = read(&state.path)
                        .map_err(|_| err("設定已寫入，但無法重新確認；請重新開啟管理頁"))?;
                    if actual != output {
                        return Err(err("設定已寫入，但隨後有其他寫入；請重新開啟管理頁"));
                    }
                    state.original = actual;
                    state.metadata = metadata;
                    Ok(())
                })();
                match result {
                    Ok(()) => {
                        let _ = respond(&mut stream, "200 OK", "text/plain", "設定已儲存");
                    }
                    Err(error) => {
                        ui_error("save-settings", &error.to_string());
                        let _ = respond(
                            &mut stream,
                            "409 Conflict",
                            "text/plain",
                            &error.to_string(),
                        );
                    }
                }
            }
            ("POST", "/api/finish") if flow.is_empty() && req.body.is_empty() => {
                let _ = respond(&mut stream, "200 OK", "text/plain", "管理已完成");
                if selection.is_none(){if let Some(page)=_console_page.as_mut(){page.return_to_menu();}}
                if !finish_return(&mut return_task) && (selection.is_some()||!flow.is_empty()||auth_setup){return Ok(130);}
                return Ok(if configs_saved||auth_setup { 10 } else { 0 });
            }
            ("GET", "/api/list") => {
                let _ = respond(
                    &mut stream,
                    "200 OK",
                    "application/json",
                    &list_data,
                );
            }
            ("GET", "/api/sizes") => {
                let known_revision = req.headers.get("x-size-revision").and_then(|value| value.parse::<u64>().ok());
                if req.headers.contains_key("x-size-wait") {
                    if let (Some(scanner),Some(rev))=(&size_scanner,known_revision) {
                        if !scanner.publish_due(rev,Duration::ZERO) {
                            // Keep only one parked read. The dispatcher still serves save and cancel.
                            if size_wait.is_none() {
                                size_wait=Some((stream,rev,Instant::now()));
                            } else {
                                // Concurrent readers get a snapshot and the client's bounded retry delay.
                                let body=scanner.snapshot_json(Some(rev),false);
                                let _=respond(&mut stream,"200 OK","application/json",&body);
                            }
                            continue;
                        }
                    }
                }
                let body = size_scanner
                    .as_ref()
                    .map(|s| s.snapshot_json(known_revision,true))
                    .unwrap_or_else(|| "{\"done\":true,\"revision\":0,\"sizes\":{}}".to_string());
                let _ = respond(&mut stream, "200 OK", "application/json", &body);
            }
            ("POST", "/api/cancel") if req.body.is_empty() => {
                let remote_manage_cancel = !configs_saved && !auth_setup && flow.is_empty()
                    && selection == Some("remote-delete")
                    && std::env::var("SPEEDBACKUP_REMOTE_MANAGE_CANCEL_ACK").as_deref() == Ok("1");
                ui_event("selection-close","cancelled");
                let cancel_text=if flow.is_empty() { "已取消，原檔未修改" } else { "已返回，未開始作業" };
                let reply_sent = respond(&mut stream, "200 OK", "text/plain", cancel_text).is_ok();
                let _ = writeln!(io::stdout(), "{}", terminal_text(cancel_text));
                if let Some(page)=_console_page.as_mut(){if flow.is_empty(){page.return_to_menu();}else{page.cancel_selection();}}
                if remote_manage_cancel || (matches!(flow.as_str(), "remote" | "restore") && !configs_saved && !auth_setup && std::env::var("SPEEDBACKUP_LOCAL_CANCEL_ACK").as_deref() == Ok("1")) {
                    // Keep the editor foreground for the parent's next menu. A
                    // stop, lost return task or failed handoff is never a cancel receipt.
                    let acknowledged = reply_sent && match _console_page.as_mut() {
                        Some(page) => page.acknowledge_remote_cancel(),
                        None => return_task.take().is_some_and(|task| task.finish(true, false)),
                    };
                    return Ok(if acknowledged {21} else {130});
                }
                if !finish_return(&mut return_task) && (selection.is_some()||!flow.is_empty()||auth_setup){return Ok(130);}
                if !configs_saved && !auth_setup && selection_flow::local_cancel_ack(&flow){return Ok(21);}
                if !configs_saved && !auth_setup && flow.is_empty() && selection == Some("remote-delete")
                    && std::env::var("SPEEDBACKUP_LOCAL_MANAGE_CANCEL_ACK").as_deref() == Ok("1") {
                    return Ok(21);
                }
                return Ok(if selection.is_some()||!flow.is_empty()||auth_setup{130}else if configs_saved||auth_setup { 10 } else { 0 });
            }
            ("POST", "/api/save")
                if req
                    .headers
                    .get("content-type")
                    .is_some_and(|v| v == "text/plain;charset=UTF-8") =>
            {
                match session
                    .as_ref()
                    .map_err(|_| err("應用清單無法編輯，請先生成或修正清單"))
                    .and_then(|s| {if !flow.is_empty()&&!req.body.lines().any(|l|l.split('\t').nth(1)==Some("1")){return Err(err("請至少選擇一個項目"));}timeline_options::save(s,&req.body)})
                {
                    Ok(()) => {
                        ui_event("selection-close","saved");
                        let _ = respond(&mut stream, "200 OK", "text/plain", "已儲存");
                        let _ = writeln!(io::stdout(), "{}", terminal_text("應用列表已儲存。"));
                if flow.is_empty()&&selection.is_none(){if let Some(page)=_console_page.as_mut(){page.return_to_menu();}}
                        if !finish_return(&mut return_task) && (selection.is_some()||!flow.is_empty()||auth_setup){return Ok(130);}
                        return Ok(if !flow.is_empty(){20}else if configs_saved||auth_setup { 10 } else { 0 });
                    }
                    Err(e) => {
                        ui_error("save-selection", &e.to_string());
                        let _ = respond(&mut stream, "409 Conflict", "text/plain", &e.to_string());
                    }
                }
            }
            _ => {
                let _ = respond(&mut stream, "404 Not Found", "text/plain", "無此操作");
            }
        }
    }
}
pub fn run(args: &[String]) -> i32 {
    match serve_kind(args,None) {
        Ok(rc) => rc,
        Err(e) if e.to_string() == "請先生成應用列表。" => 66,
        Err(e) => {
            ui_error("open-app-list", &e.to_string());
            1
        }
    }
}

pub fn selection(args:&[String])->i32 {
    if args.len()==2 && args[0]=="--revision" {
        return match selection_revision(Path::new(&args[1])) {
            Ok(value)=>{println!("{value}");0},
            Err(_)=>{println!("missing");0},
        };
    }
    if let Some(result)=selection_plan::command(args){return match result{Ok(())=>0,Err(e) if args.first().is_some_and(|s|s=="--has-media-all") && e.to_string()=="no Media marker"=>1,Err(e)=>{ui_error("selection-plan", &e.to_string());65}};}
    if args.len()==3&&args[0]=="--timeline-metadata"{return match selection_flow::timeline_metadata(args){Ok(())=>0,Err(e)=>{ui_error("timeline-metadata",&e.to_string());65}};}
    if args.len()==2&&args[0]=="--emit-selected"{return match selection_flow::emit_selected(Path::new(&args[1])){Ok(())=>0,Err(e)=>{ui_error("selection-emit", &e.to_string());65}};}
    if args.first().is_some_and(|v|v=="--project-local"){return match selection_flow::project(args){Ok(())=>0,Err(e)=>{ui_error("local-project", &e.to_string());65}};}
    if args.first().is_some_and(|v|v=="--sync"){return match selection_flow::sync(args){Ok(())=>0,Err(e)=>{ui_error("selection-sync", &e.to_string());65}};}
    if args.len()==2 && args[0]=="--has-icon-map" {return if icon_map_path(Path::new(&args[1])).ok().and_then(|p|fs::metadata(p).ok()).is_some_and(|m|m.is_file()&&m.len()>0){0}else{1};}

    if args.len()==3 && args[0]=="--copy-remote-delete-icon-map" {
        return match copy_remote_delete_icon_map(Path::new(&args[1]), Path::new(&args[2])) {
            Ok(digest) => {println!("{digest}"); 0}
            Err(_) => 1,
        };
    }
    if args.len()==2 && args[0]=="--clear-icon-map" {return match clear_icon_map(Path::new(&args[1])){Ok(())=>0,Err(_)=>1};}
    if matches!(args.len(),3|4) && args[0]=="--icon-map" {return match build_icon_map(args){Ok(())=>0,Err(e)=>{terminal_eprintln!("ICON_MAP_UNAVAILABLE: {e}");1}};}
    if matches!(args.len(),3|4) && args[0]=="--export-lines" {return match selection_flow::export_list_lines(args){Ok(())=>0,Err(e)=>{ui_error("selection-export",&e.to_string());65}};}
    if args.len()==3 && args[0]=="--export-indices" {return match selection_flow::export_list_indices(args){Ok(())=>0,Err(e)=>{ui_error("selection-indices",&e.to_string());65}};}
    if args.len()==4 && args[0]=="--from-tsv" {return match selection_flow::from_tsv(args){Ok(())=>0,Err(e)=>{ui_error("selection-from-tsv",&e.to_string());65}};}
    if args.len()==4 && args[0]=="--convert-json" {return match selection_flow::convert_to_json(args){Ok(())=>0,Err(e)=>{ui_error("selection-convert",&e.to_string());65}};}
    if args.len()==4 && args[0]=="--prune" {return match selection_flow::prune_list(args){Ok(())=>0,Err(e)=>{ui_error("selection-prune",&e.to_string());65}};}
    if args.len()!=4 || !matches!(args[3].as_str(),"remote"|"media"|"remote-delete") {return 64;}
    let ok_name = match (args[3].as_str(), Path::new(&args[0]).file_name().and_then(|s| s.to_str())) {
        ("remote", Some("appList_network.json" | "appList_network.txt")) => true,
        ("remote-delete", Some("remote_delete.json" | "remote_delete.txt")) => true,
        ("media", Some("mediaList.json" | "mediaList.txt")) => true,
        _ => false,
    };
    if !ok_name { return 64; }
    match serve_kind(&args[..3],Some(&args[3])){Ok(code)=>code,Err(e)=>{ui_error("open-selection", &e.to_string());65}}
}

#[path = "web_menu.rs"]
mod web_menu;
#[path = "web_connection.rs"]
mod web_connection;
#[path = "web_console.rs"]
mod web_console;
#[path = "web_speedtest.rs"]
mod web_speedtest;
pub fn console(args:&[String])->i32 { web_console::run(args) }
pub fn menu(args: &[String]) -> i32 { web_menu::run(args) }
pub fn speedtest(args: &[String]) -> i32 { web_speedtest::run(args) }

fn web_language(save: Option<&str>) -> io::Result<String> {
    web_preference("language", "zh-Hant", |v| matches!(v,"zh-Hant"|"zh-Hans"), save)
}
fn valid_appearance(value: &str) -> bool {
    let fields:Vec<_>=value.split('\t').collect();
    fields.len()==2 && matches!(fields[0],"system"|"light"|"dark"|"amoled"|"space"|"night"|"rainbow") && matches!(fields[1],"full"|"system"|"reduce")
}
const PREF_KEYS: &[&str] = &["appearance","scale","style","material-palette","material-spec","monet","miuix-monet","glass-blur","glass-blur-strength","glass-light","glass-transparency","glass-refraction","glass-adaptive","glass-content","font-adaptive","language","monitor-transparency"];
type Preferences = BTreeMap<String,String>;

// All writers use the existing authenticated UI API (or the launcher's local
// upgrade command). The app only needs read access for pre-launch UI/overlays.
fn preference_store(changes:Option<&Preferences>, missing_only:bool)->io::Result<Preferences>{
    use std::os::unix::fs::{DirBuilderExt,PermissionsExt};
    let base=Path::new(speedbackup_native_rs::host_path!("/.speedbackup"));
    let open_dir=|p:&Path| OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_DIRECTORY_NATIVE|speedbackup_native_rs::O_NOFOLLOW_NATIVE).open(p);
    let runtime=open_dir(base)?;
    let fd_path=|f:&File| PathBuf::from(format!("/proc/self/fd/{}",f.as_raw_fd()));
    let pinned=fd_path(&runtime);
    let resolved=fs::read_link(&pinned)?;
    let primary_alias=speedbackup_native_rs::host_user()==0 && resolved==Path::new("/data/data/io.github.yawasau.speedbackup.webview/files/.speedbackup");
    let meta=runtime.metadata()?;
    if (resolved!=base && !primary_alias)||meta.uid()!=0||meta.mode()&0o022!=0{return Err(err("private runtime identity"));}
    let folder=pinned.join("appearance");
    let dir=match open_dir(&folder){
        Ok(d)=>d,
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{
            match fs::DirBuilder::new().mode(0o755).create(&folder){Ok(())=>{},Err(e) if e.kind()==io::ErrorKind::AlreadyExists=>{},Err(e)=>return Err(e)}
            open_dir(&folder)?
        },Err(e)=>return Err(e)
    };
    let meta=dir.metadata()?;
    if meta.uid()!=0||meta.mode()&0o022!=0{return Err(err("appearance directory identity"));}
    if meta.mode()&0o777!=0o755{dir.set_permissions(fs::Permissions::from_mode(0o755))?;}
    if changes.is_some(){dir.lock()?;}else{dir.lock_shared()?;}
    let parent=fd_path(&dir);
    let path=parent.join("preferences.json");
    let mut exists=true;
    let mut values:Preferences=match open(&path){
        Ok(f)=>{
            let meta=f.metadata()?;
            if meta.uid()!=0 || meta.nlink()!=1 || meta.mode()&0o022!=0 || meta.len()>8192{return Err(err("invalid appearance file"));}
            serde_json::from_reader(f.take(8193))?
        },
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{exists=false;Preferences::new()},Err(e)=>return Err(e)
    };
    if let Some(changes)=changes {
        let mut changed=false;
        for (k,v) in changes {
            if !PREF_KEYS.contains(&k.as_str())||!preference_rule(k).1(v){return Err(err("invalid appearance preference"));}
            if (!missing_only||!values.contains_key(k)) && values.get(k)!=Some(v){values.insert(k.clone(),v.clone());changed=true;}
        }
        if changed||!exists {
            let stage=parent.join(format!(".prefs-{}",random_hex()?));
            let mut f=OpenOptions::new().write(true).create_new(true).mode(0o600).open(&stage)?;
            let result=(||->io::Result<()>{
                serde_json::to_writer(&mut f,&values)?;
                f.set_permissions(fs::Permissions::from_mode(0o644))?;
                f.sync_all()?;
                fs::rename(&stage,&path)?;
                dir.sync_all()
            })();
            if result.is_err(){let _=fs::remove_file(stage);}
            result?;
        }
    }
    Ok(values)
}
pub fn import_appearance(args:&[String])->i32 {
    let result=(||->io::Result<()>{
        if args.len()!=2{return Err(err("appearance import arguments"));}
        let import=|raw:&str|->io::Result<()>{
            if raw.len()>8192{return Err(err("appearance import too large"));}
            let fields:Preferences=serde_json::from_str(raw)?;
            let valid=fields.iter().filter(|(k,_)|PREF_KEYS.contains(&k.as_str())).filter_map(|(k,v)|normalize_preference(k,v).map(|v|(k.clone(),v))).collect();
            preference_store(Some(&valid),true)?;
            Ok(())
        };
        import(&args[0])?;
        migrate_web_preferences()?;
        import(&args[1])
    })();
    match result{Ok(())=>0,Err(e)=>{eprintln!("appearance import: {e}");1}}
}
fn normalize_preference(key:&str,raw:&str)->Option<String>{
    let (_,valid)=preference_rule(key);
    let value=raw.trim_end_matches(['\r','\n']);
    if valid(value){return Some(value.into());}
    if key=="appearance" {
        let full=format!("{value}\tfull");
        if valid(&full){return Some(full);}
    }
    if key=="style" {
        return match value {"md3e"=>Some("material".into()),"fluent"|"compose"|"shadcn"=>Some("miuix".into()),_=>None};
    }
    None
}
fn migrate_web_preferences()->io::Result<()> {
    // The old namespace was global. Only its original owner profile can claim it.
    if speedbackup_native_rs::host_user()!=0{return Ok(());}
    let parent=Path::new("/data/local/tmp/.speedbackup-web-preferences");
    let dir=match OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE|speedbackup_native_rs::O_DIRECTORY_NATIVE).open(parent){
        Ok(dir)=>dir,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(()),Err(e)=>return Err(e)
    };
    let meta=dir.metadata()?;
    if meta.uid()!=0 || meta.mode()&0o777!=0o700{return Err(err("legacy preferences directory identity"));}
    let pinned=PathBuf::from(format!("/proc/self/fd/{}",dir.as_raw_fd()));
    let mut imported=Preferences::new();
    let mut stamps=BTreeMap::new();
    for &key in PREF_KEYS {
        if key=="monitor-transparency"{continue;} // Only the native prefs ever owned this key.
        let path=pinned.join(key);
        let m=match fs::symlink_metadata(&path){Ok(m)=>m,Err(e) if e.kind()==io::ErrorKind::NotFound=>continue,Err(e)=>return Err(e)};
        if !m.is_file() || m.uid()!=0 || m.nlink()!=1 || m.mode()&0o777!=0o600 || m.len()>128 {continue;}
        let mut f=OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE).open(&path)?;
        if stamp(&f.metadata()?)!=stamp(&m){continue;}
        let mut raw=String::new();
        if f.read_to_string(&mut raw).is_err(){continue;}
        if let Some(value)=normalize_preference(key,&raw){
            imported.insert(key.into(),value);
            stamps.insert(key,stamp(&m));
        }
    }
    if !imported.is_empty(){
        preference_store(Some(&imported),true)?;
        let verified=preference_store(None,false)?;
        for (key,identity) in stamps {
            let path=pinned.join(key);
            if verified.get(key)==imported.get(key) && fs::symlink_metadata(&path).is_ok_and(|m|stamp(&m)==identity) {
                fs::remove_file(path)?;
            }
        }
    }
    if fs::read_dir(&pinned)?.next().is_none() && fs::symlink_metadata(parent).is_ok_and(|m|(m.dev(),m.ino())==(meta.dev(),meta.ino())){
        let _=fs::remove_dir(parent);
    }
    Ok(())
}
fn web_preference(key:&str,default:&str,valid:fn(&str)->bool,save:Option<&str>)->io::Result<String>{
    migrate_web_preferences()?;
    let values=if let Some(value)=save {
        if !valid(value){return Err(err("invalid web preference"));}
        preference_store(Some(&BTreeMap::from([(key.into(),value.into())])),false)?
    }else{preference_store(None,false)?};
    Ok(values.get(key).and_then(|v|normalize_preference(key,v)).unwrap_or_else(||default.into()))
}

const LANGUAGE_PATH: &str = "/api/language";

// Return whether the session's config changed on disk, including commits
// followed by a failed readback, preference update, or HTTP response.
fn language_request(stream: &mut UiStream, req: &Request, config: Option<&mut Session>, queue: Option<&Path>) -> bool {
    let mut config_changed = false;
    let result=match req.method.as_str(){
        "GET" if req.body.is_empty()=>web_language(None),
        "POST" if req.headers.get("content-type").is_some_and(|v|v=="text/plain;charset=UTF-8")=> (||->io::Result<String>{
            if !matches!(req.body.as_str(),"zh-Hant"|"zh-Hans"){return Err(err("invalid web language"));}
            if let Some(state)=config {
                let output=super::web_settings::language(&state.original,&req.body)?;
                state.save_text(&output)?;
                // Record the committed write even if a concurrent replacement prevents revalidation.
                config_changed = output != state.original;
                state.original = output;
                let (actual,metadata)=read(&state.path)?;
                if actual!=state.original{return Err(err("語言已寫入，但設定隨後變更，請重新開啟"));}
                state.metadata=metadata;
            }
            if let Some(dir)=queue {web_console::queue_language(dir,&req.body)?;}
            web_language(Some(&req.body))
        })(),
        _=>Err(err("invalid language request")),
    };
    match result {Ok(text)=>{let _=respond(stream,"200 OK","text/plain",&text);},Err(e)=>{ui_error("preferences", &e.to_string());let _=respond(stream,"400 Bad Request","text/plain",&e.to_string());}}
    config_changed
}

// Called by the shell only at idle/completion boundaries. Never executes a job.
pub fn language_reload(args:&[String])->i32 {
    let result=(||->io::Result<bool>{
        let output=args.get(2).map(String::as_str);
        if !(2..=3).contains(&args.len()) || !matches!(args[1].as_str(),"zh-TW"|"zh-CN") || !matches!(output,None|Some("snapshot"|"language")) {return Err(err("language-reload arguments"));}
        let mut state=Session::new(Path::new(&args[0]),false)?;
        let pending=web_console::pending_language()?;
        // Explicit App preference is shared by backup/restore configs, including
        // a different entry directory selected after the original language change.
        let saved=web_preference("language", "", |v| matches!(v,"zh-Hant"|"zh-Hans"), None)?;
        let target=pending.as_ref().map(|(_,value,_)|value.as_str()).or_else(||if saved.is_empty(){None}else{Some(saved.as_str())});
        if let Some(value)=target {
            let output=super::web_settings::language(&state.original,value)?;
            if output!=state.original {state.save_text(&output)?;state.original=output;}
        }
        if let Some((path,value,_lock))=pending {
            if value!=saved {web_language(Some(&value))?;}
            fs::remove_file(path)?;
        }
        let fields=super::web_settings::parse(&state.original)?;
        let target=fields.iter().find(|f|f.key=="Shell_LANG").map(|f|f.value.as_str());
        if let Some(output)=output {
            // JSON editor and runtime fields coincide. Legacy text has distinct literal rules.
            let only=if output=="snapshot" {""} else {"Shell_LANG"};
            let quoted=if state.original.trim_start().starts_with('{') {
                super::runtime_conf::quoted_assignments(&fields, only)
            } else {
                super::runtime_conf::assignments(&state.original, only)?
            };
            let quoted=if output=="snapshot" {super::runtime_conf::with_unset_header(&quoted)} else {quoted};
            print!("{quoted}");
        }
        Ok(matches!((target,args[1].as_str()),(Some("0"),"zh-CN")|(Some("1"),"zh-TW")))
    })();
    match result {Ok(true)=>10,Ok(false)=>0,Err(e)=>{eprintln!("language reload: {e}");1}}
}

// Used only by shell fallback after a web transport error. No HTTP dispatch.
pub fn focus_origin(args: &[String]) -> i32 {
    if !args.is_empty() { return 2; }
    let result=(|| -> io::Result<bool> {
        let dex=std::env::current_exe()?.parent().ok_or_else(||err("dex parent"))?.join("classes.dex");
        let (status,text)=bounded_output(Command::new("/system/bin/app_process").current_dir("/").env("CLASSPATH",dex).args(["/system/bin","com.xayah.dex.AppListReturn","--focus-origin"]),10)?;
        Ok(status.success() && matches!(text.trim(),"RETURNED"|"ALREADY_ORIGIN"))
    })();
    if matches!(result,Ok(true)) {0} else {130}
}

pub fn prepare_origin(args: &[String]) -> i32 {
    if args.len()!=1 || !matches!(args[0].as_str(),"0"|"1") { return 2; }
    let result=(|| -> io::Result<bool> {
        let dex=std::env::current_exe()?.parent().ok_or_else(||err("dex parent"))?.join("classes.dex");
        let (status,text)=bounded_output(Command::new("/system/bin/app_process").current_dir("/").env("CLASSPATH",dex).args(["/system/bin","com.xayah.dex.AppListReturn","--prepare-origin",&args[0]]),20)?;
        let ok=status.success() && text.trim()=="ORIGIN_OK";
        if !ok{terminal_eprintln!("ORIGIN_PREPARE_FAILED status={} detail={}",status,super::crash_diagnostics::redact(&text.chars().take(4096).collect::<String>()));}
        Ok(ok)
    })();
    if matches!(result,Ok(true)) {0} else {130}
}

fn preference_rule(key:&str)->(&'static str,fn(&str)->bool){
    match key {
        "monitor-transparency"=>return ("65",|v|v.parse::<u8>().is_ok_and(|n|n<=100&&n.to_string()==v)),
        "language"=>return ("zh-Hant",|v|matches!(v,"zh-Hant"|"zh-Hans")),
        "style"=>return ("miuix",|v|matches!(v,"miuix"|"material")),
        "material-palette"=>return ("TonalSpot",|v|matches!(v,"TonalSpot"|"Neutral"|"Vibrant"|"Expressive"|"Rainbow"|"FruitSalad"|"Monochrome"|"Fidelity"|"Content"|"Cmf")),
        "material-spec"=>return ("SPEC_2025",|v|matches!(v,"SPEC_2021"|"SPEC_2025"|"SPEC_2026")),
        _=>{}
    }
    let (_,default,valid):(&str,&str,fn(&str)->bool)=if key=="scale" {
        ("scale","100",|v|matches!(v,"80"|"90"|"100"|"110"|"120"|"130"))
    }else if key=="monet"{("monet","on",|v|matches!(v,"on"|"off"))}
    else if key=="miuix-monet"{("miuix-monet","off",|v|matches!(v,"on"|"off"))}
    else if key=="glass-blur"{("glass-blur","on",|v|matches!(v,"on"|"off"))}
    else if key=="glass-content"{("glass-content","off",|v|matches!(v,"on"|"off"))}
    else if key=="font-adaptive"{("font-adaptive","off",|v|matches!(v,"on"|"off"))}
    else if key=="glass-adaptive"{("glass-adaptive","off",|v|matches!(v,"on"|"off"))}
    else if matches!(key,"glass-blur-strength"|"glass-light"|"glass-transparency"|"glass-refraction"){
        (key,"100",|v|v.parse::<u8>().is_ok_and(|n|n<=100&&n.to_string()==v))
    }else{("appearance","system\tfull",valid_appearance)};
    (default,valid)
}
fn native_preference(key:&str,save:Option<&str>)->io::Result<String>{
    let (default,valid)=preference_rule(key);
    web_preference(key,default,valid,save)
}

fn appearance_request(stream: &mut UiStream, req: &Request) -> bool {
    // Called only after origin and session-token checks by all three controllers.
    if req.path=="/api/process-monitor" {
        if req.method!="GET" {
            let _=respond(stream,"405 Method Not Allowed","text/plain","GET required");
        } else if !req.body.is_empty() {
            let _=respond(stream,"400 Bad Request","text/plain","empty body required");
        } else {
            match process_monitor::snapshot(stream) {
                Ok(value)=>{let _=respond(stream,"200 OK","application/json",&value.to_string());}
                Err(e)=>{
                    ui_error("process-monitor",&e.to_string());
                    let _=respond(stream,"500 Internal Server Error","text/plain","process snapshot unavailable");
                }
            }
        }
        return true;
    }
    if req.path=="/api/monitor-permission" {
        // The authenticated native IPC caller requests this only on explicit
        // monitor enablement. No startup grant, package/user input or preferences.
        if req.method!="POST" {
            let _=respond(stream,"405 Method Not Allowed","text/plain","POST required");
            return true;
        }
        if !req.body.is_empty() {
            let _=respond(stream,"400 Bad Request","text/plain","empty body required");
            return true;
        }
        // NativeApi.post sends an empty string as text/plain;charset=UTF-8;
        // this endpoint does not parse JSON or require a JSON content type.
        let result=(||->io::Result<()> {
            let dex=std::env::current_exe()?.parent().ok_or_else(||err("dex parent"))?.join("classes.dex");
            // Dex verifies the installed host identity and current Android user
            // before setting Android's named overlay AppOp, then reads it back.
            let (status,text)=bounded_output(
                Command::new("/system/bin/app_process").current_dir("/")
                    .env("CLASSPATH",dex)
                    .args(["/system/bin","com.xayah.dex.AppListReturn","--grant-overlay"]),
                10
            )?;
            // Exact stdout only: extra output or a failed exit is never success.
            if !status.success() || text!="OVERLAY_OK" {
                return Err(err("overlay permission was not confirmed"));
            }
            Ok(())
        })();
        match result {
            Ok(())=>{let _=respond(stream,"200 OK","text/plain","OVERLAY_OK");}
            Err(e)=>{
                ui_error("monitor-permission",&e.to_string());
                let _=respond(stream,"500 Internal Server Error","text/plain","overlay permission unavailable");
            }
        }
        return true;
    }
    if matches!(req.path.as_str(),"/api/diagnostic-files"|"/api/diagnostic-view"|"/api/diagnostic-export"|"/api/diagnostic-sources") {
        let mut response_started=false;
        let result=(||->io::Result<()> {
            if req.path=="/api/diagnostic-sources"{
                if req.method!="GET"{return Err(err("invalid diagnostic method"));}
                return respond(stream,"200 OK","application/json",&super::diagnostic_session::sources()?.to_string());
            }
            let parsed=serde_json::from_str::<serde_json::Value>(&req.body).ok();
            let source=parsed.as_ref().and_then(|v|v.get("source")).and_then(|v|v.as_str()).unwrap_or("");
            let selected=parsed.as_ref().and_then(|v|v.get("file")).and_then(|v|v.as_str()).unwrap_or(&req.body);
            let level=parsed.as_ref().and_then(|v|v.get("level")).and_then(|v|v.as_str()).unwrap_or("ALL");
            if !matches!(level,"ALL"|"ERROR"|"WARN"|"INFO"|"DEBUG"|"VERBOSE"|"FATAL"|"OTHER"){return Err(err("invalid diagnostic level"));}
            if !source.is_empty()&&matches!(req.path.as_str(),"/api/diagnostic-files"|"/api/diagnostic-view"){
                if req.method!="POST"{return Err(err("invalid historical method"));}
                let view=super::diagnostic_session::history_response(source,if req.path=="/api/diagnostic-view"{Some(selected)}else{None},level)?;
                return respond(stream,"200 OK","application/json",&view.to_string());
            }
            if req.path=="/api/diagnostic-export" {
                if req.method!="GET"{return Err(err("invalid export method"));}
                let selected_archive=req.headers.get("x-speedbackup-diagnostic-archive").map(String::as_str).unwrap_or("");
                let path=if selected_archive.is_empty(){PathBuf::from(std::env::var("SPEED_DEBUG_ARCHIVE").map_err(|_|err("尚無除錯包"))?)}else{super::diagnostic_session::source_path(selected_archive)?};
                if !path.parent().is_some_and(|p| (p==Path::new(speedbackup_native_rs::host_path!("/.speedbackup/debug")) || (speedbackup_native_rs::host_user()==0 && p==Path::new("/data/speed_debug"))) && super::diagnostic_session::valid_debug_path(p) || (speedbackup_native_rs::host_user()==0 && p==Path::new("/data/.speedbackup/debug") && path.file_name().and_then(|n|n.to_str()).is_some_and(|n|super::diagnostic_session::source_path(&format!("script:{n}")).is_ok_and(|found|found==path)))) || path.canonicalize()?!=path || !path.file_name().is_some_and(|v|v.to_string_lossy().starts_with("speed_debug_")&&v.to_string_lossy().ends_with(".tar")){return Err(err("invalid archive"));}
                let file=OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE|speedbackup_native_rs::O_NONBLOCK).open(path)?;
                let m=file.metadata()?;
                if !m.is_file() || m.nlink()!=1 || m.len()==0 || m.len()>1024*1024*1024{return Err(err("invalid archive size"));}
                // Even a partial header write commits this response; never append a second HTTP response.
                response_started=true;
                write!(stream,"HTTP/1.1 200 OK\r\nContent-Type: application/x-tar\r\nContent-Length: {}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n",m.len())?;
                io::copy(&mut file.take(m.len()),stream)?;return Ok(());
            }
            // Paths come only from the root-owned log menu, never HTTP input.
            let run=PathBuf::from(std::env::var("SPEED_DEBUG_RUN_DIR").map_err(|_|err("日誌入口尚未準備"))?);
            if !super::diagnostic_session::valid_debug_path(&run) || run.canonicalize()?!=run || !run.is_dir(){return Err(err("invalid diagnostic directory"));}
            let mut files=Vec::new();
            fn scan(root:&Path,dir:&Path,depth:usize,out:&mut Vec<String>)->io::Result<()> {
                if depth>4 || out.len()>=256{return Ok(());}
                let mut entries=fs::read_dir(dir)?.collect::<Result<Vec<_>,_>>()?;entries.sort_by_key(|e|e.file_name());
                for e in entries {
                    if out.len()>=256{break;}
                    let kind=e.file_type()?;let p=e.path();
                    if kind.is_dir(){scan(root,&p,depth+1,out)?;}
                    else if kind.is_file() && matches!(p.extension().and_then(|s|s.to_str()),Some("log"|"txt"|"tsv")){out.push(p.strip_prefix(root).map_err(|_|err("log path"))?.to_string_lossy().into_owned());}
                }Ok(())
            }
            scan(&run,&run,0,&mut files)?;
            if req.path=="/api/diagnostic-files" {
                if req.method!="GET"{return Err(err("invalid list method"));}
                return respond(stream,"200 OK","application/json",&format!("[{}]",files.iter().map(|s|json(s)).collect::<Vec<_>>().join(",")));
            }
            if req.method!="POST" || !files.iter().any(|f|f==selected) || !matches!(level,"ALL"|"ERROR"|"WARN"|"INFO"|"DEBUG"|"VERBOSE"|"FATAL"|"OTHER"){return Err(err("invalid log selection"));}
            let path=run.join(selected);
            if path.canonicalize()?!=path{return Err(err("log link rejected"));}
            let mut file=OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE|speedbackup_native_rs::O_NONBLOCK).open(path)?;
            let m=file.metadata()?;if !m.is_file(){return Err(err("invalid log file"));}
            use std::io::{Seek,SeekFrom};
            let start=m.len().saturating_sub(65536);file.seek(SeekFrom::Start(start))?;
            let mut bytes=Vec::new();file.take(65536).read_to_end(&mut bytes)?;
            let text=String::from_utf8_lossy(&bytes);let text=if start>0{text.split_once('\n').map(|(_,s)|s).unwrap_or("")}else{&text};
            let text=super::crash_diagnostics::redact(text);
            let result=if parsed.is_some(){super::diagnostic_session::view_file(selected,&text,level,start>0)}else{serde_json::json!({"text":text,"truncated":start>0})};
            respond(stream,"200 OK","application/json",&result.to_string())
        })();
        if let Err(e)=result{if !response_started{let _=respond(stream,"400 Bad Request","text/plain",&format!("日誌操作失敗：{e}"));}}
        return true;
    }
    if req.path=="/api/system-wallpaper" {
        let image=(||->io::Result<File>{
            if req.method!="POST" || req.body.is_empty() || req.body.len()>4 || !req.body.bytes().all(|b|b.is_ascii_digit()){return Err(err("invalid user"));}
            let user=req.body.parse::<u32>().map_err(|_|err("invalid user"))?;
            // Fixed home-wallpaper paths only. No shell or caller-supplied filesystem path.
            for path in [format!("/data/system/users/{user}/wallpaper"),format!("/data/system/users/{user}/wallpaper_orig"),format!("/data/system/users/{user}/wallpaper_desktop"),format!("/data/system/theme_magic/users/{user}/wallpaper")] {
                if let Ok(file)=OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE | speedbackup_native_rs::O_NONBLOCK).open(path){
                    let m=file.metadata()?;
                    if m.is_file() && m.len()>0 && m.len()<=32*1024*1024{return Ok(file);}
                }
            }
            Err(err("system wallpaper unavailable"))
        })();
        match image {
            Ok(file)=>{let _=(||->io::Result<()>{let size=file.metadata()?.len().min(32*1024*1024);write!(stream,"HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: {size}\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n\r\n")?;io::copy(&mut file.take(size),stream)?;Ok(())})();}
            Err(_)=>{let _=respond(stream,"404 Not Found","text/plain","無法讀取系統靜態壁紙；原背景已保留。");}
        }
        return true;
    }
    if req.path=="/api/preferences" {
        let result=(||->io::Result<String>{
            let mut fields=Vec::new();
            migrate_web_preferences()?;
            let saved=match req.method.as_str(){
                "GET" if req.body.is_empty()=>preference_store(None,false)?,
                "POST" if req.body.len()<=4096 && req.headers.get("content-type").is_some_and(|v|v=="text/plain;charset=UTF-8")=>{
                    let changes:Preferences=serde_json::from_str(&req.body)?;
                    if changes.contains_key("language"){return Err(err("use language endpoint"));}
                    preference_store(Some(&changes),false)?
                },_=>return Err(err("invalid preferences request"))
            };
            for &key in PREF_KEYS {
                let value=saved.get(key).and_then(|v|normalize_preference(key,v)).unwrap_or_else(||preference_rule(key).0.into());
                fields.push(format!("{}:{}",json(key),json(&value)));
            }
            Ok(format!("{{{}}}",fields.join(",")))
        })();
        match result {Ok(value)=>{let _=respond(stream,"200 OK","application/json",&value);},Err(e)=>{ui_error("preferences",&e.to_string());let _=respond(stream,"400 Bad Request","text/plain",&e.to_string());}}
        return true;
    }
    if req.path=="/api/diagnostic" {
        if req.method=="POST" && req.body.starts_with("native-") && req.body.len()<=128 && req.body.bytes().all(|b|b.is_ascii_alphanumeric()||matches!(b,b'-'|b':')) {
            let event=req.body.as_str();
            if matches!(event,"native-open"|"native-visible"|"native-hidden"|"native-close") {ui_event("native-lifecycle",event);}
            else if event.starts_with("native-model-slow:") {ui_event("native-performance",event);}
            else {ui_transport_error("native-client",event);}
            let _=respond(stream,"200 OK","text/plain","OK");return true;
        }
        if req.method=="POST" && matches!(req.body.as_str(),"script-error"|"unhandled-rejection"|"network-failure"|"visible"|"hidden"|"pageshow") {
            ui_transport_error(if matches!(req.body.as_str(),"visible"|"hidden"|"pageshow"){"browser-lifecycle"}else{"browser"},&req.body);
            let _=respond(stream,"200 OK","text/plain","OK");
        } else {let _=respond(stream,"400 Bad Request","text/plain","無效診斷事件");}
        return true;
    }
    if !matches!(req.path.as_str(),"/api/appearance"|"/api/scale"|"/api/style"|"/api/material-palette"|"/api/material-spec"|"/api/monet"|"/api/miuix-monet"|"/api/glass-blur-strength"|"/api/glass-blur"|"/api/glass-light"|"/api/glass-transparency"|"/api/glass-refraction"|"/api/glass-adaptive"|"/api/glass-content"|"/api/font-adaptive"|"/api/monitor-transparency") {return false;}
    let result=match req.method.as_str(){
        "GET" if req.body.is_empty()=>native_preference(req.path.trim_start_matches("/api/"),None),
        "POST" if req.headers.get("content-type").is_some_and(|v|v=="text/plain;charset=UTF-8")=>native_preference(req.path.trim_start_matches("/api/"),Some(&req.body)),
        _=>Err(err("invalid appearance request")),
    };
    match result {Ok(text)=>{let _=respond(stream,"200 OK","text/plain",&text);},Err(e)=>{ui_error("preferences", &e.to_string());let _=respond(stream,"400 Bad Request","text/plain",&e.to_string());}}
    true
}

#[cfg(test)]
mod metadata_resume_tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;
    #[test]
    fn ctime_only_resume_saves_but_permission_and_content_changes_conflict() {
        let dir=PathBuf::from(format!("/data/local/tmp/sb-ctime-{}",random_hex().unwrap()));
        fs::create_dir(&dir).unwrap();
        let path=dir.join("appList.txt");
        fs::write(&path,"# kept comment\nExample com.example.test\n").unwrap();
        fs::set_permissions(&path,fs::Permissions::from_mode(0o600)).unwrap();
        let session=Session::new_kind(&path,Some("apps")).unwrap();
        std::thread::sleep(Duration::from_millis(20));
        fs::set_permissions(&path,fs::Permissions::from_mode(0o600)).unwrap();
        assert_ne!((session.metadata.ctime(),session.metadata.ctime_nsec()),(fs::metadata(&path).unwrap().ctime(),fs::metadata(&path).unwrap().ctime_nsec()));
        session.save_text("# kept comment\n#Example com.example.test\n").unwrap();
        assert_eq!(fs::read_to_string(&path).unwrap(),"# kept comment\n#Example com.example.test\n");
        let session=Session::new_kind(&path,Some("apps")).unwrap();
        fs::set_permissions(&path,fs::Permissions::from_mode(0o640)).unwrap();
        assert!(session.unchanged().is_err());
        fs::set_permissions(&path,fs::Permissions::from_mode(0o600)).unwrap();
        fs::write(&path,"# external change\n").unwrap();
        assert!(session.save_text("overwrite").is_err());
        assert_eq!(fs::read_to_string(&path).unwrap(),"# external change\n");
        fs::remove_file(&path).unwrap();fs::remove_dir(&dir).unwrap();
    }
}

#[cfg(test)]
mod language_commit_tests {
    use super::*;

    #[test]
    fn track_changed_config_even_when_followup_fails() {
        let dir = std::env::temp_dir().join(format!("sb-language-{}", random_hex().unwrap()));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("backup_settings.json");
        let original = super::super::web_settings::language("Shell_LANG=0\n", "zh-Hant").unwrap();
        fs::write(&path, &original).unwrap();
        let mut state = Session::new(&path, false).unwrap();

        // An unavailable console queue rejects the request after config publication
        // and refresh, before any real global preference can be read or written.
        let missing_queue = dir.join("missing");
        let send = |state: &mut Session, text: &str| {
            let req = Request {
                method: "POST".into(), path: LANGUAGE_PATH.into(), body: text.into(),
                headers: BTreeMap::from([("content-type".into(), "text/plain;charset=UTF-8".into())]),
            };
            let (mut server, mut client) = UiStream::pair().unwrap();
            let changed = language_request(&mut server, &req, Some(state), Some(&missing_queue));
            drop(server);
            let mut response = String::new();
            client.read_to_string(&mut response).unwrap();
            assert!(response.starts_with("HTTP/1.1 400 Bad Request"));
            changed
        };
        assert!(!send(&mut state, "invalid"));
        assert!(!send(&mut state, "zh-Hant"));
        assert_eq!(state.original, original);
        assert!(send(&mut state, "zh-Hans"));
        let changed = super::super::web_settings::language(&original, "zh-Hans").unwrap();
        assert_eq!(fs::read_to_string(&path).unwrap(), changed);
        assert_eq!(state.original, changed);
        fs::write(&path, &original).unwrap();
        assert!(!send(&mut state, "zh-Hant"));
        assert_eq!(state.original, changed);
        fs::remove_dir_all(dir).unwrap();
    }
}

#[cfg(test)]
mod diagnostic_export_tests {
    use super::*;
    #[test]
    #[ignore = "isolated Android root-device test"]
    fn diagnostic_preview_and_export() {
        let root=Path::new("/data/speed_debug");fs::create_dir_all(root).unwrap();
        let tag=format!("test_logs_{}",std::process::id());let run=root.join(&tag);
        fs::create_dir(&run).unwrap();
        let archive=root.join(format!("speed_debug_{tag}.tar"));
        struct Cleanup(PathBuf,PathBuf);impl Drop for Cleanup{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);let _=fs::remove_file(&self.1);}}
        let _cleanup=Cleanup(run.clone(),archive.clone());
        fs::write(run.join("main.log"),"[ERROR] failure\n[DEBUG] detail\n").unwrap();
        fs::write(run.join("large.log"),"[INFO] line\n".repeat(10000)).unwrap();
        std::os::unix::fs::symlink(run.join("main.log"),run.join("link.log")).unwrap();
        fs::write(&archive,b"complete archive snapshot").unwrap();
        unsafe{std::env::set_var("SPEED_DEBUG_RUN_DIR",&run);std::env::set_var("SPEED_DEBUG_ARCHIVE",&archive);}
        fn call(method:&str,path:&str,body:&str)->String{
            let (listener,host)=ui_bind().unwrap();
            let mut client=ui_connect(&host).unwrap();
            let (mut server,_)=listener.accept().unwrap();
            let mut headers=BTreeMap::new();
            if path=="/api/diagnostic-export"&&!body.is_empty(){headers.insert("x-speedbackup-diagnostic-archive".into(),body.into());}
            let req=Request{method:method.into(),path:path.into(),headers,body:body.into()};
            let t=std::thread::spawn(move||assert!(appearance_request(&mut server,&req)));
            let mut result=String::new();client.read_to_string(&mut result).unwrap();t.join().unwrap();result
        }
        let list=call("GET","/api/diagnostic-files","");assert!(list.contains("main.log"));assert!(!list.contains("link.log"));
        let view=call("POST","/api/diagnostic-view","main.log");assert!(view.contains("[ERROR] failure"));assert!(view.contains("[DEBUG] detail"));
        let large=call("POST","/api/diagnostic-view","large.log");assert!(large.contains("\"truncated\":true"));assert!(large.len()<132000);
        for name in ["../main.log","/etc/passwd","link.log"]{assert!(call("POST","/api/diagnostic-view",name).starts_with("HTTP/1.1 400"));}
        let filtered=call("POST","/api/diagnostic-view",r#"{"file":"main.log","level":"ERROR"}"#);
        // Application logs are complete reports; only logcat records are level-filtered.
        assert!(filtered.contains("[ERROR] failure"));assert!(filtered.contains("[DEBUG] detail"));
        fs::write(run.join("logcat-test.log"),"11-09 23:00:00.000 123 456 E Tag: failure\n11-09 23:00:00.001 123 456 D Tag: detail\n").unwrap();
        let filtered=call("POST","/api/diagnostic-view",r#"{"file":"logcat-test.log","level":"ERROR"}"#);
        assert!(filtered.contains("Tag: failure"));assert!(!filtered.contains("Tag: detail"));
        assert!(call("POST","/api/diagnostic-view",r#"{"file":"../main.log","level":"ALL"}"#).starts_with("HTTP/1.1 400"));
        assert!(call("POST","/api/diagnostic-files",r#"{"source":"../outside.tar"}"#).starts_with("HTTP/1.1 400"));
        let exported=call("GET","/api/diagnostic-export","");assert!(exported.ends_with("complete archive snapshot"));
        assert!(call("GET","/api/diagnostic-export",archive.file_name().unwrap().to_str().unwrap()).ends_with("complete archive snapshot"));
        assert!(call("GET","/api/diagnostic-export","../outside.tar").starts_with("HTTP/1.1 400"));
        assert!(call("POST","/api/diagnostic-export","").starts_with("HTTP/1.1 400"));
        unsafe{std::env::remove_var("SPEED_DEBUG_RUN_DIR");}
        assert!(call("GET","/api/diagnostic-export",archive.file_name().unwrap().to_str().unwrap()).ends_with("complete archive snapshot"));
        assert!(call("GET","/api/diagnostic-files","").starts_with("HTTP/1.1 400"));
        unsafe{std::env::remove_var("SPEED_DEBUG_RUN_DIR");std::env::remove_var("SPEED_DEBUG_ARCHIVE");}
    }
}

#[cfg(test)]
mod preference_recovery_tests {
    use super::*;
    #[test]
    fn normalize_saved_appearance() {
        assert_eq!(normalize_preference("appearance","dark").as_deref(),Some("dark\tfull"));
        assert_eq!(normalize_preference("style","md3e\r\n").as_deref(),Some("material"));
        assert_eq!(normalize_preference("monet","md3e"),None);
    }
}

#[cfg(test)]
mod transport_regression_tests {
    use super::*;
    #[test]
    fn terminal_peer_close_does_not_panic_and_successful_output_is_preserved() {
        let (mut writer,reader)=std::os::unix::net::UnixStream::pair().unwrap();
        drop(reader);
        assert_eq!(writer.write(b"probe").unwrap_err().kind(),io::ErrorKind::BrokenPipe);
        terminal_notice_to(&mut writer,"worker already started");
        // A working terminal still receives the same translated line.
        let mut output=Vec::new();terminal_notice_to(&mut output,"fixture");
        assert_eq!(output,b"fixture\n");
    }
    fn parse(bytes:&[u8])->(io::Result<Request>,(&'static str,usize,usize)) {
        let (listener,host)=ui_bind().unwrap();
        let mut client=ui_connect(&host).unwrap();
        let (mut server,_)=listener.accept().unwrap();
        client.write_all(bytes).unwrap();client.shutdown(std::net::Shutdown::Write).unwrap();
        let mut progress=("headers",0,0);let result=request_inner(&mut server,&mut progress);(result,progress)
    }
    #[test]
    fn empty_and_truncated_requests_remain_errors_with_byte_evidence() {
        let (r,p)=parse(b"");assert_eq!(r.err().unwrap().kind(),io::ErrorKind::UnexpectedEof);assert_eq!(p,("headers",0,0));
        let (r,p)=parse(b"GET /api/ping");assert!(r.is_err());assert_eq!(p,("headers",13,0));
        let (r,p)=parse(b"POST /api/close HTTP/1.1\r\nContent-Length: 4\r\n\r\nab");assert!(r.is_err());assert_eq!(p,("body",2,4));
        let (r,p)=parse(b"GET /api/ping HTTP/1.1\r\nContent-Length: 0\r\n\r\n");assert_eq!(r.unwrap().path,"/api/ping");assert_eq!(p,("body",0,0));
    }
}

#[cfg(test)]
mod icon_names_tests {
    use super::*;
    #[test]
    fn names_only_preserves_duplicate_and_invalid_icon_semantics() {
        let valid="iVBORw0KGgoAAAANSUhEUgAAADAAAAAwCAYAAABXAvmHAAAAZUlEQVR4nO3PMQ0AIADAMPxbQAo28AMiOBqSHfu7sec6Pzc0oAENaEADGtCABjSgAQ1oQAMa0IAGNKABDWhAAxrQgAY0oAENaEADGtCABjSgAQ1oQAMa0IAGNKABDWhAAxrQgNcuEHhypQ9/px8AAAAASUVORK5CYII=";
        let text=format!("甲\tcom.test.a\t{valid}\t1\n甲\tcom.test.b\tbroken\t0\n乙\tcom.test.c\t{valid}\t1\n無\tinvalid\t{valid}\n舊\tcom.test.d\nignored\n");
        let full=parse_icon_map(&text,true);let names=parse_icon_map(&text,false);
        assert_eq!(full.iter().map(|(k,(p,_))|(k,p)).collect::<Vec<_>>(),names.iter().map(|(k,(p,_))|(k,p)).collect::<Vec<_>>());
        assert_eq!(full["甲"],("com.test.b".into(),String::new()));
        assert_eq!(full["乙"].1,valid);assert!(!full.contains_key("無"));
        assert!(names.values().all(|(_,v)|v.is_empty()));
        assert_eq!(full.len(),3);
    }
}

#[cfg(test)] mod socket_domain_tests {
    use super::*;
    #[test] fn root_domains_share_socket_label_policy(){
        for domain in ["magisk","ksu","su"] { for suffix in ["","\n","\0"] {
            assert!(needs_ui_socket_label(&format!("u:r:{domain}:s0{suffix}")));
        } }
        for context in ["u:r:shell:s0","u:r:untrusted_app:s0","u:r:ksu_fake:s0","u:r:su_fake:s0","u:r:su:s0:c1",""] { assert!(!needs_ui_socket_label(context)); }
    }
}

#[cfg(test)]
mod picker_paging_tests {
    use super::*;
    #[test]
    fn filtered_directory_pages_are_sorted_complete_and_repeatable() {
        let dir = std::env::temp_dir().join(format!("sb-picker-pages-{}-{}", std::process::id(),
            std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
        fs::create_dir(&dir).unwrap();
        for n in (0..405).rev() {
            fs::create_dir(dir.join(format!("dir-{n:04}"))).unwrap();
            fs::write(dir.join(format!("file-{n:04}")), b"").unwrap();
        }
        fs::create_dir(dir.join(".hidden")).unwrap();
        let mut names = Vec::new();
        for offset in [0, 200, 400] {
            let response = picker_listing(&dir, "", offset, false, false, "name", false).unwrap();
            assert_eq!(response, picker_listing(&dir, "", offset, false, false, "name", false).unwrap());
            let value: serde_json::Value = serde_json::from_str(&response).unwrap();
            let rows = value["entries"].as_array().unwrap();
            assert_eq!(rows.len(), if offset == 400 { 5 } else { 200 });
            if offset == 400 { assert!(value["next"].is_null()); }
            else { assert_eq!(value["next"].as_u64(), Some((offset+200) as u64)); }
            names.extend(rows.iter().map(|v| v["name"].as_str().unwrap().to_owned()));
        }
        assert_eq!(names, (0..405).map(|n|format!("dir-{n:04}")).collect::<Vec<_>>());
        fs::remove_dir_all(dir).unwrap();
    }
}
