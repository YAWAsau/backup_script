//! Session-owned remote health. Events invalidate immediately; only the matching
//! generation's authenticated protocol probe can turn the status green.
use serde_json::{json, Value};
use speedbackup_native_rs::{
    inotify_add_watch, inotify_init1, poll, read, PollFd, O_CLOEXEC, O_NONBLOCK, POLLIN,
};
use std::{
    collections::BTreeMap,
    ffi::CString,
    fs::{self, OpenOptions},
    io::{self, BufRead, BufReader, Read, Write},
    os::{
        fd::{AsRawFd, FromRawFd, OwnedFd},
        unix::{
            fs::{MetadataExt, OpenOptionsExt},
            net::{UnixDatagram, UnixListener, UnixStream},
        },
    },
    path::{Path, PathBuf},
};
struct WifiWatcher(super::command_lifecycle::OwnedChild);
impl WifiWatcher {
    fn start(dir: &Path) -> io::Result<Self> {
        use std::process::{Command,Stdio};
        let dex=std::env::current_exe()?.parent().ok_or_else(||error("executable parent"))?.join("classes.dex");
        let child=super::command_lifecycle::OwnedChild::spawn(Command::new("/system/bin/app_process").current_dir("/").env("CLASSPATH",dex)
            .args(["/system/bin","com.xayah.dex.WifiConnectionWatch"]).arg(dir.canonicalize()?)
            .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::inherit()))?;
        Ok(Self(child))
    }
}
impl Drop for WifiWatcher {
    fn drop(&mut self) {
        drop(self.0.stdin.take());
        // OwnedChild kills/reaps without blocking on a stuck vendor driver.
    }
}
fn wifi_snapshot(dir: &Path, alive: bool) -> Value {
    let unavailable=|reason:&str|json!({"available":false,"snapshotDiagnostic":reason});
    if !alive {return unavailable("monitor_not_alive");}
    match fs::read(dir.join("wifi.json")) {
        Err(e)=>json!({"available":false,"snapshotDiagnostic":"read_failed","readErrorKind":format!("{:?}",e.kind())}),
        Ok(bytes) if bytes.len()>4096=>unavailable("snapshot_too_large"),
        Ok(bytes)=>match serde_json::from_slice::<Value>(&bytes) {
            Ok(value) if value.is_object()=>value,
            _=>unavailable("invalid_json_object"),
        }
    }
}
fn error(s: &str) -> io::Error {
    io::Error::other(s)
}
fn private(dir: &Path) -> io::Result<()> {
    let m = fs::symlink_metadata(dir)?;
    if !m.is_dir() || m.uid() != unsafe { getuid() } || m.mode() & 0o777 != 0o700 {
        return Err(error("health directory"));
    }
    Ok(())
}
unsafe extern "C" {
    fn getuid() -> u32;
    fn getppid() -> i32;
    fn prctl(
        option: i32,
        a: std::os::raw::c_ulong,
        b: std::os::raw::c_ulong,
        c: std::os::raw::c_ulong,
        d: std::os::raw::c_ulong,
    ) -> i32;
    fn socket(d: i32, t: i32, p: i32) -> i32;
    fn bind(fd: i32, a: *const std::ffi::c_void, n: u32) -> i32;
    fn recv(fd: i32, b: *mut std::ffi::c_void, n: usize, f: i32) -> isize;
}
fn fd(n: i32) -> io::Result<OwnedFd> {
    if n < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(unsafe { OwnedFd::from_raw_fd(n) })
    }
}
fn ino(paths: &[&Path]) -> io::Result<OwnedFd> {
    let f = fd(unsafe { inotify_init1(O_CLOEXEC | O_NONBLOCK) })?;
    for p in paths {
        let c = CString::new(p.as_os_str().as_encoded_bytes())?;
        if unsafe { inotify_add_watch(f.as_raw_fd(), c.as_ptr(), 0x00000fc8) } < 0 {
            return Err(io::Error::last_os_error());
        }
    }
    Ok(f)
}
fn network() -> io::Result<OwnedFd> {
    let f = fd(unsafe { socket(16, 3 | O_CLOEXEC | O_NONBLOCK, 0) })?;
    #[repr(C)]
    struct Addr {
        family: u16,
        pad: u16,
        pid: u32,
        groups: u32,
    }
    let a = Addr {
        family: 16,
        pad: 0,
        pid: 0,
        groups: 1 | 0x10 | 0x40 | 0x100 | 0x400,
    };
    if unsafe { bind(f.as_raw_fd(), &a as *const _ as *const std::ffi::c_void, 12) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(f)
}
fn identity(pid: u32) -> String {
    fs::read_to_string(format!("/proc/{pid}/stat"))
        .ok()
        .and_then(|s| {
            speedbackup_native_rs::proc_stat::split(&s).map(|(_, v)| {
                if v.starts_with("Z ") {
                    String::new()
                } else {
                    v.split_whitespace().nth(19).unwrap_or("").to_owned()
                }
            })
        })
        .unwrap_or_default()
}
pub(crate) fn target_key(conf: &Path) -> String {
    let Ok(raw) = super::runtime_conf::read(conf) else { return String::new(); };
    target_key_from_text(&raw)
}
pub(crate) fn target_key_from_text(raw: &str) -> String {
    let Ok(fields) = super::web_settings::parse_runtime(raw) else { return String::new(); };
    let map: BTreeMap<_, _> = fields.into_iter().map(|f| (f.key, f.value)).collect();
    let keys = [
        "backup_location",
        "remote_type",
        "remote_address_mode",
        "remote_smb_identity",
        "remote_webdav_identity",
        "smb_url",
        "smb_remote_user",
        "webdav_url",
        "webdav_remote_user",
        "Output_path",
        "Compression_method",
        "user",
        "Backup_suffix",
    ];
    let relevant: Vec<_> = keys.iter().map(|k| (*k, map.get(*k))).collect();
    serde_json::to_vec(&relevant)
        .ok()
        .and_then(|bytes| super::sha256_reader_hex(bytes.as_slice()).ok())
        .unwrap_or_default()
}

fn connection(conf: &Path) -> io::Result<(String, String, bool)> {
    connection_from_text(&super::runtime_conf::read(conf)?)
}
fn connection_from_text(text: &str) -> io::Result<(String, String, bool)> {
    let fields = super::web_settings::parse_runtime(text)?;
    let map: BTreeMap<_, _> = fields.into_iter().map(|f| (f.key, f.value)).collect();
    let protocol = if map.get("backup_location").is_some_and(|v|v=="local") {String::new()} else {map.get("remote_type").cloned().unwrap_or_default()};
    let keys = [
        "backup_location",
        "remote_type",
        "remote_address_mode",
        "remote_smb_identity",
        "remote_webdav_identity",
        "smb_url",
        "smb_remote_user",
        "smb_remote_pass",
        "webdav_url",
        "webdav_remote_user",
        "webdav_remote_pass",
    ];
    let relevant: Vec<_> = keys.iter().map(|k| (*k, map.get(*k))).collect();
    let key = super::sha256_reader_hex(serde_json::to_vec(&relevant)?.as_slice())?;
    Ok((
        key,
        if protocol.is_empty() {
            "local".into()
        } else {
            protocol
        },
        map.get("remote_address_mode").is_some_and(|v|v=="auto"),
    ))
}
fn usable_lan(name: &str, up: bool, loopback: bool, p2p: bool) -> bool {
    up && !loopback && !p2p && !["rmnet","r_rmnet","ccmni","pdp","wwan","clat","v4-","dummy","ifb","tun","gre","erspan","ip_vti","ip6_vti","sit","ip6tnl","ip6gre","veth","p2p","wifi-aware"].iter().any(|prefix|name.starts_with(prefix))
}
fn local_network_available() -> bool {
    if_addrs::get_if_addrs().is_ok_and(|interfaces| interfaces.iter().any(|i|
        usable_lan(&i.name,i.is_oper_up(),i.is_loopback(),i.is_p2p) && !i.ip().is_unspecified()))
}
// Shared metadata can identify VPN and OEM tether interfaces that interface-name
// heuristics cannot. Complete metadata is authoritative; otherwise retain the
// interface fallback so unavailable vendor APIs cannot disable working routes.
fn metadata_has_local_path(wifi:&Value)->bool {
    wifi["sharing"].as_array().is_some_and(|v|!v.is_empty()) ||
    wifi["links"].as_array().is_some_and(|v|v.iter().any(|link|link["kind"].as_str().is_some_and(|k|k!="cellular")))
}
fn available_network(dir:&Path)->bool { network_from_metadata(&wifi_snapshot(dir,true)) }
fn network_from_metadata(wifi:&Value)->bool {
    if wifi["networkKnown"]==true && wifi["sharingKnown"]==true {metadata_has_local_path(&wifi)}
    else {local_network_available() || metadata_has_local_path(&wifi)}
}
fn display_reason<'a>(reason:&'a str,wifi:&Value)->&'a str {
    let only_cellular=wifi["networkKnown"]==true && wifi["sharingKnown"]==true && !metadata_has_local_path(wifi) &&
        wifi["links"].as_array().is_some_and(|v|!v.is_empty()&&v.iter().all(|link|link["kind"]=="cellular"));
    if reason=="no_lan"&&only_cellular {"no_lan_cellular"} else {reason}
}
fn target_requires_lan(conf:&Path)->bool {
    let Ok(text)=super::runtime_conf::read(conf) else{return false;};
    let Ok(fields)=super::web_settings::parse_runtime(&text) else{return false;};
    let get=|key:&str|fields.iter().find(|f|f.key==key).map(|f|f.value.as_str()).unwrap_or("");
    if get("remote_address_mode")=="auto"{return true;}
    let protocol=get("remote_type");
    let Ok((host,_))=super::remote_control::endpoint(protocol,get(if protocol=="smb"{"smb_url"}else{"webdav_url"})) else{return false;};
    host_requires_lan(&host)
}
fn host_requires_lan(host:&str)->bool {
    match host.parse::<std::net::IpAddr>() {
        Ok(std::net::IpAddr::V4(ip))=>ip.is_private()||ip.is_link_local(),
        Ok(std::net::IpAddr::V6(ip))=>ip.is_unique_local()||ip.is_unicast_link_local(),
        Err(_)=>host.to_ascii_lowercase().ends_with(".local"),
    }
}
fn next_check(protocol: &str) -> (&'static str, &'static str, bool) {
    if protocol=="local" {("local","",false)}else {("checking","",true)}
}
fn keep_ready_on_resume(previous:&str,next:&str,unchanged:bool)->bool {
    previous=="ready"&&next=="checking"&&unchanged
}
fn connection_check(protocol:&str,conf:&Path,lan:bool)->(&'static str,&'static str,bool){
    if protocol!="local"&&target_requires_lan(conf)&&!lan{("offline","no_lan",false)}
    else{next_check(protocol)}
}
fn route_key(conf: &Path) -> Option<String> {
    let fields = super::web_settings::parse_runtime(&super::runtime_conf::read(conf).ok()?).ok()?;
    let get = |key: &str| {
        fields
            .iter()
            .find(|f| f.key == key)
            .map(|f| f.value.as_str())
            .unwrap_or("")
    };
    let protocol = get("remote_type");
    let url = get(if protocol == "smb" {
        "smb_url"
    } else {
        "webdav_url"
    });
    let (host, _) = super::remote_control::endpoint(protocol, url).ok()?;
    // Numeric endpoints need no DNS request. Hostnames invalidate conservatively.
    host.parse::<std::net::IpAddr>().ok()?;
    use std::process::{Command,Stdio};
    let mut child=super::command_lifecycle::OwnedChild::spawn(Command::new("/system/bin/ip")
        .args(["route","get",&host]).stdout(Stdio::piped()).stderr(Stdio::null())).ok()?;
    let status=super::command_lifecycle::wait_checked(&mut child,std::time::Duration::from_secs(1),||Ok(())).ok()?;
    if !status.success(){return None;}
    let mut text=String::new();child.stdout.take()?.take(4097).read_to_string(&mut text).ok()?;
    if text.len()>4096{return None;}
    let parts: Vec<_> = text.split_whitespace().collect();
    Some(
        parts
            .windows(2)
            .filter(|v| matches!(v[0], "dev" | "src" | "via" | "table"))
            .map(|v| format!("{}={}", v[0], v[1]))
            .collect::<Vec<_>>()
            .join("|"),
    )
}

fn atomic(dir: &Path, v: &Value) -> io::Result<()> {
    let serialized=v.to_string();
    if fs::read_to_string(dir.join("state")).ok().as_deref() == Some(serialized.as_str()) {
        return Ok(());
    }
    let p = dir.join("state.new");
    let mut f = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE)
        .open(&p)?;
    f.write_all(serialized.as_bytes())?;
    fs::rename(p, dir.join("state"))
}
fn safe_reason(reason: &str) -> &str {
    match reason {
        "account_missing"|"password_missing"|"discovery_unconfigured"|"no_lan"|"wrong_lan"|"auth_failed"|"account_unavailable"|"access_denied"|"share_missing"|"share_required"|"path_missing"|"timeout"|"protocol_error"|"server_error"|"rate_limited"|"discovery_failed"|"invalid_address"|"invalid_config"|"local_error"|"monitor_stopped"|"config_changed"|"connection_failed" => reason,
        _ => "connection_failed",
    }
}
fn probe_reason(reason:&str,lan:bool)->&str {
    if !lan&&matches!(reason,"connection_failed"|"timeout"|"discovery_failed"){"no_lan"}else{safe_reason(reason)}
}
fn network_display(wifi:&Value,route:Option<&str>,ready:bool)->Value {
    let interface=route.and_then(|r|r.split('|').find_map(|v|v.strip_prefix("dev="))).unwrap_or("");
    let sharing=wifi["sharing"].as_array().map(Vec::as_slice).unwrap_or(&[]);
    let links=wifi["links"].as_array().map(Vec::as_slice).unwrap_or(&[]);
    let kind=sharing.iter().chain(links).find(|v|v["interface"]==interface).and_then(|v|v["kind"].as_str()).unwrap_or("");
    let label=|kind:&str|match kind{"usb_tether"=>"USB 網路分享","hotspot"=>"Wi-Fi 熱點分享","ethernet"=>"有線網路","wifi"=>"Wi-Fi","cellular"=>"行動網路","vpn"=>"VPN","bluetooth_tether"=>"藍牙網路分享","ethernet_tether"=>"乙太網路分享","tether"=>"網路分享",_=>"網路"};
    let mut rows=Vec::new();let mut detail=Vec::new();
    if !kind.is_empty(){rows.push(json!({"label":"連線","caption":label(kind)}));}
    else if ready {rows.push(json!({"label":"連線","caption":if interface.is_empty(){"網路（類型未提供）"}else{"網路介面"}}));}
    let mut shared=std::collections::BTreeSet::new();
    for link in sharing {if let Some(kind)=link["kind"].as_str(){shared.insert(format!("{}中",label(kind)));}}
    detail.extend(shared);
    // WifiInfo describes the station, not necessarily the selected route (or AP).
    let separate_wifi=kind!="wifi"&&(!interface.is_empty()||!sharing.is_empty());
    if wifi["connected"]==true && wifi["available"]!=false {
        let wifi_start=rows.len();
        let frequency=wifi["frequencyMhz"].as_i64().unwrap_or(0);
        let band=match frequency{2400..=2500=>"2.4 GHz",4900..=5924=>"5 GHz",5925..=7125=>"6 GHz",_=>"無法取得"};
        let rssi=wifi["rssiDbm"].as_i64();
        let signal=match rssi{Some(-50..=0)=>"非常好",Some(-60..=-51)=>"很好",Some(-67..=-61)=>"良好",Some(-75..=-68)=>"偏弱",Some(-85..=-76)=>"差",Some(_)=>"非常差",None=>"無法取得"};
        let width=wifi["linkWidthMhz"].as_str().filter(|s|!s.is_empty()).map(|w|format!("{w} MHz"))
            .or_else(||wifi["widthMhz"].as_str().filter(|s|!s.is_empty()).map(|w|format!("{w} MHz（AP）"))).unwrap_or("無法取得".into());
        for(name,value)in[("頻段",band.to_owned()),("頻率",if frequency>0{format!("{frequency} MHz")}else{"無法取得".into()}),("訊號",rssi.map(|r|format!("{r} dBm {signal}")).unwrap_or_else(||signal.into())),("頻寬",width)]{rows.push(json!({"label":name,"caption":value}));}
        let rate=wifi["linkSpeedMbps"].as_u64().filter(|n|*n>0).map(|n|format!("{n} Mbps")).unwrap_or_else(||"無法取得".into());
        rows.push(json!({"label":"連線速率","caption":rate}));
        let standard=match wifi["wifiStandard"].as_i64(){Some(1)=>"802.11a/b/g",Some(4)=>"Wi-Fi 4",Some(5)=>"Wi-Fi 5",Some(6)=>"Wi-Fi 6",Some(7)=>"802.11ad",Some(8)=>"Wi-Fi 7",_=>"無法取得"};
        let caption=if standard=="無法取得"{"Wi-Fi"}else{standard};
        if separate_wifi {
            // Explicit station labels prevent upstream RSSI/rate being read as AP or VPN data.
            for row in &mut rows[wifi_start..] {
                row["label"]=json!(format!("Wi-Fi {}",row["label"].as_str().unwrap_or("")));
            }
            if let Some(row)=rows[..wifi_start].iter_mut().find(|row|row["label"]=="連線") {
                row["caption"]=json!(format!("{}；{}",row["caption"].as_str().unwrap_or(""),caption));
            } else {
                rows.insert(wifi_start,json!({"label":"Wi-Fi 連線","caption":caption}));
            }
        } else if let Some(row)=rows.iter_mut().find(|row|row["label"]=="連線"){row["caption"]=json!(caption);}else{rows.insert(0,json!({"label":"連線","caption":caption}));}
        if rssi.is_some_and(|r|r< -67){detail.push(if separate_wifi{"Wi-Fi 訊號偏弱，傳輸速度可能受限"}else{"訊號偏弱，傳輸速度可能受限"}.into());}
    }
    if detail.is_empty()&&!ready&&kind.is_empty()&&wifi["available"]!=true {detail.push("連線方式資訊無法取得".into());}
    json!({"rows":rows,"detail":detail.join("；"),"interface":interface,"kind":kind})
}
// Keep diagnostic output bounded and omit SSID/BSSID, addresses, routes and credentials.
fn wifi_diagnostic(wifi:&Value, network:&Value, alive:bool, status:&str) {
    static LAST:std::sync::Mutex<(String,usize)>=std::sync::Mutex::new((String::new(),0));
    let mut fields=serde_json::Map::new();
    for key in ["available","connected","frequencyMhz","rssiDbm","wifiStandard","linkSpeedMbps","linkWidthMhz","widthMhz","networkKnown","sharingKnown","diagnostic","snapshotDiagnostic","readErrorKind"] {
        if let Some(value)=wifi.get(key){fields.insert(key.into(),value.clone());}
    }
    let kinds=|key:&str|wifi[key].as_array().map(|values|values.iter().map(|v|v["kind"].clone()).collect::<Vec<_>>()).unwrap_or_default();
    let record=json!({"stage":"rust_display","monitorAlive":alive,"status":status,"wifi":fields,
        "linkKinds":kinds("links"),"sharingKinds":kinds("sharing"),"routeInterfacePresent":network["interface"].as_str().is_some_and(|s|!s.is_empty()),
        "selectedKind":network["kind"],"rows":network["rows"],"rowCount":network["rows"].as_array().map_or(0,Vec::len)}).to_string();
    if let Ok(mut last)=LAST.lock(){
        if last.0!=record&&last.1<128 {
            let _=writeln!(io::stdout().lock(),"[DEBUG] WIFI_DIAG {record}");
            last.0=record;last.1+=1;
            if last.1==128 {let _=writeln!(io::stdout().lock(),"[DEBUG] WIFI_DIAG limit_reached=128");}
        }
    }
}
enum HealthView {
    Status,
    Display,
}

pub fn snapshot(conf: &Path, dir: &Path) -> Value {
    read_health(conf, dir, HealthView::Display)
}

fn read_health(conf: &Path, dir: &Path, view: HealthView) -> Value {
    let (key, protocol, auto_discovery) = connection(conf).unwrap_or_else(|_| (String::new(), "invalid".into(), false));
    let state = fs::read(dir.join("state"))
        .ok()
        .and_then(|s| serde_json::from_slice::<Value>(&s).ok())
        .unwrap_or(json!({}));
    let pid = state["pid"].as_u64().unwrap_or(0) as u32;
    let alive = pid > 0
        && !identity(pid).is_empty()
        && identity(pid) == state["start"].as_str().unwrap_or("");
    let wifi=wifi_snapshot(dir,alive);
    let lan=network_from_metadata(&wifi);
    let no_lan=protocol!="local"&&target_requires_lan(conf)&&!lan;
    let status = if no_lan {"offline"} else if protocol == "local" {
        "local"
    } else if alive && state["key"] == key {
        state["status"]
            .as_str()
            .filter(|s| matches!(*s, "ready" | "checking" | "offline"))
            .unwrap_or("offline")
    } else {
        "offline"
    };
    // The CLI gate needs the same live checks as the UI, but only consumes status.
    if matches!(view, HealthView::Status) {
        return json!({"status": status});
    }
    let reason=if no_lan {"no_lan"} else if status!="offline" {""} else if protocol=="invalid" {"invalid_config"}
        else if !alive && state["key"]==key && state["status"]=="offline" && state["reason"]=="timeout" {"timeout"}
        else if !alive {"monitor_stopped"} else if state["key"]!=key {"config_changed"}
        else {safe_reason(state["reason"].as_str().unwrap_or("connection_failed"))};
    let reason=display_reason(reason,&wifi);
    let network=network_display(&wifi,state["route"].as_str(),status=="ready");
    let tkey=target_key(conf);
    json!({"addressChange":if status=="ready" {&state["addressChange"]} else {&Value::Null},"smbDialect":if status=="ready"&&protocol=="smb"{state["smbDialect"].as_str().unwrap_or("")}else{""},"autoDiscovery":auto_discovery,"lanAvailable":alive&&lan,"protocol":protocol,"status":status,"reason":reason,"targetKey":tkey,"network":network,"wifi":wifi,"daemons":super::daemon_health::snapshot(dir,alive),"generation":state["generation"].as_u64().unwrap_or(0)})
}
pub fn event(dir: &Path, message: &str) -> io::Result<()> {
    private(dir)?;
    let s = UnixDatagram::unbound()?;
    s.set_nonblocking(true)?;
    s.send_to(message.as_bytes(), dir.join("control"))?;
    Ok(())
}
// LAN transfers with a manual IPv4 destination record the route neighbour seen
// before the first byte. A fresh route must resolve that neighbour before an
// authenticated probe. ICMP here is only used to populate the neighbour table.
fn original_peer_matches(conf: &Path, dir: &Path) -> bool {
    let pin = match fs::read_to_string(dir.join("transfer-peer")) {
        Ok(pin) => pin,
        Err(e) => return e.kind() == io::ErrorKind::NotFound,
    };
    let fields: Vec<_> = pin.split_whitespace().collect();
    let [owner, birth, host, interface, mac] = fields.as_slice() else {return false;};
    if owner.parse::<u32>().ok().is_some_and(|pid|identity(pid) != *birth) {return true;}
    let Some(route) = route_key(conf) else {return false;};
    let mut parts = route.split('|').filter_map(|v|v.split_once('='));
    if !parts.clone().any(|v|v == ("dev", *interface)) {return false;}
    let hop = parts.find(|v|v.0=="via").map_or(*host,|v|v.1);
    if hop.parse::<std::net::Ipv4Addr>().is_err() {return false;}
    let neighbour = || fs::read_to_string("/proc/net/arp").unwrap_or_default().lines().any(|line|{
        let cols: Vec<_> = line.split_whitespace().collect();
        cols.len() >= 6 && cols[0]==hop && cols[2] != "0x0" && cols[3].eq_ignore_ascii_case(mac) && cols[5]==*interface
    });
    if neighbour() {return true;}
    let _ = std::process::Command::new("/system/bin/ping").args(["-I",interface,"-c","1","-W","1",hop])
        .stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null()).status();
    neighbour()
}
struct AddressChange {
    key: String,
    event: Value,
}
impl AddressChange {
    fn committed(text: &str, protocol: &str, old: &str, new: &str, id: &str) -> Option<Self> {
        let ip = |url| super::remote_control::endpoint(protocol,url).ok()?.0.parse::<std::net::IpAddr>().ok();
        let (old_ip,new_ip) = (ip(old)?,ip(new)?);
        if old_ip == new_ip {return None;}
        let (key,_,_) = connection_from_text(text).ok()?;
        Some(Self {key,event:json!({"id":id,"protocol":protocol,"oldIp":old_ip,"newIp":new_ip})})
    }
    fn visible(&self,key:&str,status:&str)->Option<&Value> {
        (status=="ready" && self.key==key).then_some(&self.event)
    }
}
struct ProbeWorker(std::sync::Arc<super::command_lifecycle::CancelEvent>);
impl Drop for ProbeWorker {fn drop(&mut self){self.0.store(true,std::sync::atomic::Ordering::Release);}}
fn begin_probe(conf:&Path,dir:&Path,generation:u64,recovering:bool, changes:std::sync::mpsc::Sender<AddressChange>,start:&str)->io::Result<ProbeWorker>{
    let cancel=std::sync::Arc::new(super::command_lifecycle::CancelEvent::new()?);
    let flag=cancel.clone();let conf=conf.to_owned();let dir=dir.to_owned();
    let event_id=format!("{}-{start}-{generation}",std::process::id());
    std::thread::Builder::new().name("remote-probe".into()).spawn(move||{
        let result = if original_peer_matches(&conf, &dir) {
            super::remote_probe::probe_for_health(&conf,Some(&flag),recovering,&mut |text,protocol,old,new| {
                if let Some(change)=AddressChange::committed(text,protocol,old,new,&event_id) {
                    let _=changes.send(change);
                }
            })
        } else {
            Err("wrong_lan".into())
        };
        let(status,reason)=match result{Ok(dialect)=>("ready",dialect),Err(reason)=>("offline",reason)};
        // Completion cannot be dropped on a full control queue. A bounded blocking
        // send is event driven and the owner continues draining while probes run.
        if let Ok(socket)=UnixDatagram::unbound(){
            let _=socket.set_write_timeout(Some(std::time::Duration::from_secs(2)));
            let _=socket.send_to(format!("result {generation} {status} {reason}").as_bytes(),dir.join("control"));
        }
    })?;
    Ok(ProbeWorker(cancel))
}
fn watch(conf: &Path, dir: &Path, owner: u32) -> io::Result<()> {
    private(dir)?;
    // The shell execs this worker directly: parent death is an event even on
    // Android kernels predating pidfd_open. Close the setup race explicitly.
    if unsafe { getppid() } as u32 != owner {
        return Err(error("health owner changed"));
    }
    if unsafe { prctl(1, 15, 0, 0, 0) } != 0 {
        return Err(io::Error::last_os_error());
    }
    if unsafe { getppid() } as u32 != owner {
        return Err(error("health owner changed"));
    }
    let subscribers = UnixListener::bind(dir.join("events"))?;
    subscribers.set_nonblocking(true)?;
    let mut clients: Vec<UnixStream> = Vec::new();
    let mut last_event = String::new();
    let control = UnixDatagram::bind(dir.join("control"))?;
    control.set_nonblocking(true)?;
    let changes = ino(&[conf.parent().ok_or_else(|| error("conf parent"))?, dir])?;
    let net = network()?;
    let mut wifi=match WifiWatcher::start(dir){Ok(w)=>Some(w),Err(e)=>{let _=writeln!(io::stderr().lock(),"[ERROR] WIFI_WATCH watcher_start_error={:?}",e.kind());None}};
    super::daemon_health::register_process("wifi_watcher",wifi.as_ref().map(|w|w.0.id()).unwrap_or(0))?;
    if let Ok(pid)=std::env::var("SPEEDBACKUP_CONSOLE_OWNER").unwrap_or_default().parse::<u32>() {super::daemon_health::register_process("console",pid)?;}
    super::daemon_health::register_process("remote_health",std::process::id())?;
    let _daemons=super::daemon_health::start(dir)?;
    let ownerfd = speedbackup_native_rs::pidfd_open(owner as i32)
        .ok()
        .map(|n| unsafe { OwnedFd::from_raw_fd(n) });
    let pid = std::process::id();
    let start = identity(pid);
    let (mut key, mut protocol, _) = connection(conf)?;
    let mut generation = 1u64;
    let mut busy = false;
    let mut active_generation=None;
    let mut recovering = false;
    let mut worker:Option<ProbeWorker>=None;
    let mut pending = false;
    let mut paused = false;
    let mut route = route_key(conf);
    let mut probe_deadline: Option<std::time::Instant> = None;
    let mut lan = available_network(dir);
    let (initial_status, initial_reason, initial_probe)=connection_check(&protocol,conf,lan);
    let mut reason = initial_reason.to_string();
    let mut status = initial_status;
    let (change_sender,change_receiver)=std::sync::mpsc::channel::<AddressChange>();
    let mut address_change:Option<AddressChange>=None;
    let mut loss_announced = false;
    let mut publish = |key: &str, protocol: &str, status: &str, generation: u64, reason: &str, route: Option<&str>, change:Option<&AddressChange>| {
        let active = dir.join("transfer-active").is_file();
        let offline = status == "offline" && matches!(reason, "no_lan" | "no_lan_cellular" | "wrong_lan");
        let notice = if active && !loss_announced && offline {
            loss_announced = true;
            Some("\n區域網路已中斷，等待原遠端位置重新連線。\n")
        } else if active && loss_announced && status == "ready" {
            loss_announced = false;
            Some("\n遠端連線檢查已通過。\n")
        } else {
            if !active { loss_announced = false; }
            None
        };
        if let (Some(message), Some(path)) = (notice, std::env::var_os("SPEEDBACKUP_WEB_PROGRESS_FIFO")) {
            if let Ok(mut fifo) = fs::OpenOptions::new().write(true).custom_flags(O_NONBLOCK | speedbackup_native_rs::O_NOFOLLOW_NATIVE).open(path) {
                let _ = fifo.write_all(message.as_bytes());
            }
        }
        atomic(
            dir,
            &json!({"addressChange":change.and_then(|c|c.visible(key,status)),"key":key,"protocol":protocol,"status":status,"smbDialect":if status=="ready"&&protocol=="smb"{super::remote_probe::dialect_name(reason)}else{""},"reason":if status=="offline"{safe_reason(reason)}else{""},"generation":generation,"pid":pid,"start":start,"route":route}),
        )
    };
    publish(&key, &protocol, status, generation, &reason,route.as_deref(),address_change.as_ref())?;
    if initial_probe {
        worker=Some(begin_probe(conf,dir,generation,recovering,change_sender.clone(),&start)?);
        active_generation=Some(generation);
        busy = true;
        probe_deadline = Some(std::time::Instant::now() + std::time::Duration::from_secs(60));
    }
    loop {
        let view = snapshot(conf, dir);
        // Only the session-owned watcher logs diagnostics. Its stdout is routed
        // to wifi_diagnostic.log; stderr remains separate for failures.
        wifi_diagnostic(&view["wifi"], &view["network"], true, view["status"].as_str().unwrap_or("offline"));
        let update = view.to_string() + "\n";
        if update != last_event {
            clients.retain_mut(|c| c.write_all(update.as_bytes()).is_ok());
            last_event = update;
        }
        let mut fds = vec![
            PollFd {
                fd: control.as_raw_fd(),
                events: POLLIN,
                revents: 0,
            },
            PollFd {
                fd: changes.as_raw_fd(),
                events: POLLIN,
                revents: 0,
            },
            PollFd {
                fd: net.as_raw_fd(),
                events: POLLIN,
                revents: 0,
            },
        ];
        fds.push(PollFd {
            fd: subscribers.as_raw_fd(),
            events: POLLIN,
            revents: 0,
        });
        if let Some(f) = &ownerfd {
            fds.push(PollFd {
                fd: f.as_raw_fd(),
                events: POLLIN,
                revents: 0,
            });
        }
        let owner_index=if ownerfd.is_some(){Some(4)}else{None};
        let wifi_index=wifi.as_ref().and_then(|w|w.0.stdout.as_ref()).map(|out|{
            let index=fds.len();fds.push(PollFd{fd:out.as_raw_fd(),events:POLLIN,revents:0});index
        });
        let timeout = probe_deadline
            .map(|d| {
                d.saturating_duration_since(std::time::Instant::now())
                    .as_millis()
                    .min(i32::MAX as u128) as i32
            })
            .unwrap_or(-1);
        let rc = unsafe { poll(fds.as_mut_ptr(), fds.len() as _, timeout) };
        if rc == 0 {
            // A probe started before a LAN/config change must not overwrite its cause.
            let (s,r)=if protocol=="local" {("local","")} else if target_requires_lan(conf)&&!available_network(dir) {("offline","no_lan")} else {("offline","timeout")};
            publish(&key, &protocol, s, generation + 1, r,route.as_deref(),address_change.as_ref())?;
            return Err(error("health probe deadline"));
        }
        if rc < 0 {
            if io::Error::last_os_error().kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(io::Error::last_os_error());
        }
        if owner_index.is_some_and(|i|fds[i].revents != 0) {
            return Ok(());
        }
        if wifi_index.is_some_and(|i|fds[i].revents != 0) {
            wifi=None;let _=fs::remove_file(dir.join("wifi.json"));
        }
        let mut invalidate = false;
        let mut failure = false;
        if fds[1].revents != 0 {
            let mut b = [0u8; 65536];
            while unsafe { read(changes.as_raw_fd(), b.as_mut_ptr() as _, b.len()) } > 0 {}
            if !dir.is_dir() {
                return Ok(());
            }
            let (k, p, _) = connection(conf).unwrap_or_else(|_| (String::new(), "invalid".into(), false));
            let current_lan=available_network(dir);
            if current_lan!=lan {lan=current_lan;invalidate=true;}
            if k != key || p != protocol {
                if address_change.as_ref().is_some_and(|c|c.key!=k) { address_change=None; }
                key = k;
                protocol = p;
                route = route_key(conf);
                invalidate = true;
            }
        }
        if fds[2].revents != 0 {
            let previous_lan=lan;
            lan=available_network(dir);
            let previous_route = route.clone();
            let mut network_event = false;
            let mut b = [0u8; 65536];
            loop {
                let n = unsafe { recv(net.as_raw_fd(), b.as_mut_ptr() as _, b.len(), 0x40) };
                if n < 0 {
                    if io::Error::last_os_error().raw_os_error() == Some(105) {
                        network_event = true;
                    }
                    break;
                }
                if n == 0 {
                    return Err(error("netlink EOF"));
                }
                network_event = true;
            }
            route = route_key(conf);
            if network_event && (lan != previous_lan || route.is_none() || route != previous_route) {
                invalidate = true;
            }
        }
        if invalidate {
            if busy {probe_deadline=Some(std::time::Instant::now()+std::time::Duration::from_secs(5));}
            if let Some(worker)=&worker{worker.0.store(true,std::sync::atomic::Ordering::Release);}
            generation += 1;
            let (s,r,p)=connection_check(&protocol,conf,lan);status=s;reason=r.into();pending=p;
            publish(&key, &protocol, status, generation, &reason,route.as_deref(),address_change.as_ref())?;
        }
        if fds[0].revents != 0 {
            let mut b = [0u8; 256];
            while let Ok(n) = control.recv(&mut b) {
                let msg = std::str::from_utf8(&b[..n]).unwrap_or("");
                let parts: Vec<_> = msg.split_whitespace().collect();
                match parts.as_slice() {
                    ["stop"] => return Ok(()),
                    ["pause"] => {
                        paused = true;
                        if let Some(worker)=&worker{worker.0.store(true,std::sync::atomic::Ordering::Release);}
                    }
                    ["resume"] => {
                        let _=fs::write(dir.join("daemon-refresh"),b"refresh");
                        paused = false;
                        generation += 1;
                        let current_lan=available_network(dir);
                        let unchanged=current_lan==lan&&route_key(conf)==route&&
                            connection(conf).is_ok_and(|(k,p,_)|k==key&&p==protocol);
                        lan=current_lan;
                        let (s,r,p)=connection_check(&protocol,conf,lan);
                        // Returning from settings still rechecks the server. Retain
                        // the last verified presentation (including SMB dialect)
                        // while the same endpoint/route is checked in background.
                        if !keep_ready_on_resume(status,s,unchanged){status=s;reason=r.into();}
                        pending=p;
                    }
                    ["recover", requester] if requester.parse::<u128>().is_ok() => {
                        let ack = dir.join(format!("transfer-{}",requester));
                        let Ok(mut reply) = fs::OpenOptions::new().write(true).open(ack) else {continue;};
                        if writeln!(reply, "{}", generation + 1).is_err() {continue;}
                        recovering = true;
                        // The confirmed transfer owns a recovery request even if the
                        // menu has paused its idle probes. Supersede stale results.
                        paused = false;
                        if let Some(worker) = &worker { worker.0.store(true, std::sync::atomic::Ordering::Release); }
                        generation += 1;
                        lan = available_network(dir);
                        let (s,r,p) = connection_check(&protocol,conf,lan);
                        status=s; reason=r.into(); pending=p;
                    }
                    ["refresh"] if !paused => {
                        // Local handshakes are independent of an in-flight remote probe.
                        let _=fs::write(dir.join("daemon-refresh"),b"refresh");
                        if !busy {
                            generation += 1;
                            lan=available_network(dir);
                            let (s,r,p)=connection_check(&protocol,conf,lan);status=s;reason=r.into();pending=p;
                        }
                    }
                    ["failure", details @ ..] if details.len()<=1 => {
                        if let Some(worker)=&worker{worker.0.store(true,std::sync::atomic::Ordering::Release);}
                        if busy{probe_deadline=Some(std::time::Instant::now()+std::time::Duration::from_secs(5));}
                        lan=available_network(dir);
                        reason=probe_reason(details.first().copied().unwrap_or("connection_failed"),lan||!target_requires_lan(conf)).to_string();
                        generation += 1;
                        status = "offline";
                        pending = false;
                        failure = true;
                    }
                    ["result", g, s, details @ ..] if details.len()<=1 => {
                        if g.parse::<u64>().ok()!=active_generation {continue;}
                        // A saved move invalidates its own probe generation. Carry the
                        // receipt to the next probe, which verifies the new endpoint.
                        if let Ok(change)=change_receiver.try_recv() {
                            address_change=Some(change);
                        }
                        busy = false;
                        active_generation=None;
                        worker=None;
                        probe_deadline = None;
                        if !paused && g.parse::<u64>().ok() == Some(generation)
                            && matches!(*s, "ready" | "offline")
                        {
                            lan=available_network(dir);
                            reason=if *s=="ready"{details.first().copied().filter(|v|!super::remote_probe::dialect_name(v).is_empty()).unwrap_or("").to_owned()}else{probe_reason(details.first().copied().unwrap_or("connection_failed"),lan||!target_requires_lan(conf)).to_owned()};
                            status = if protocol == "local" {
                                "local"
                            } else if *s == "ready" {
                                "ready"
                            } else {
                                "offline"
                            };
                            if status == "ready" { recovering = false; }
                            publish(&key, &protocol, status, generation, &reason,route.as_deref(),address_change.as_ref())?;
                        }
                    }
                    _ => {}
                }
            }
        }
        if pending && !busy && !failure && !paused {
            pending = false;
            busy = true;
            probe_deadline = Some(std::time::Instant::now() + std::time::Duration::from_secs(60));
            worker=Some(begin_probe(conf,dir,generation,recovering,change_sender.clone(),&start)?);
            active_generation=Some(generation);
        }
        publish(&key, &protocol, status, generation, &reason,route.as_deref(),address_change.as_ref())?;
        if fds[3].revents != 0 {
            clients.retain(|c| {
                let mut p = PollFd { fd: c.as_raw_fd(), events: POLLIN, revents: 0 };
                (unsafe { poll(&mut p, 1, 0) }) == 0
            });
            while let Ok((mut c, _)) = subscribers.accept() {
                c.set_write_timeout(Some(std::time::Duration::from_millis(200)))?;
                if clients.len() < 8 && c.write_all((snapshot(conf,dir).to_string()+"\n").as_bytes()).is_ok() {
                    clients.push(c);
                }
            }
        }
    }
}
pub fn stream(tcp: UnixStream, conf: PathBuf, dir: PathBuf) -> io::Result<()> {
    stream_with(tcp,conf,dir,|_|{})
}
pub(super) fn stream_with(mut tcp: UnixStream, conf: PathBuf, dir: PathBuf, project:impl Fn(&mut Value)) -> io::Result<()> {
    let mut pending=Vec::new();
    let mut events = UnixStream::connect(dir.join("events"))?;
    tcp.set_write_timeout(Some(std::time::Duration::from_secs(3)))?;
    tcp.write_all(b"HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")?;
    loop {
        let mut fds = [
            PollFd {
                fd: events.as_raw_fd(),
                events: POLLIN,
                revents: 0,
            },
            PollFd {
                fd: tcp.as_raw_fd(),
                events: POLLIN,
                revents: 0,
            },
        ];
        if unsafe { poll(fds.as_mut_ptr(), 2, -1) } < 0 {
            if io::Error::last_os_error().kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(io::Error::last_os_error());
        }
        if fds[1].revents != 0 {
            return Ok(());
        }
        let mut b = [0u8; 4096];
        let n = events.read(&mut b)?;
        if n == 0 {
            let mut last=snapshot(&conf,&dir);
            last["lanAvailable"]=json!(false);
            last["addressChange"]=Value::Null;
            if last["status"]!="local" {
                last["status"]=json!("offline");
                if last["reason"].as_str().unwrap_or("").is_empty(){last["reason"]=json!("monitor_stopped");}
            }
            project(&mut last);
            writeln!(tcp, "{}", last)?;
            return Ok(());
        }
        pending.extend_from_slice(&b[..n]);
        let mut consumed=0;
        while let Some(end)=pending[consumed..].iter().position(|b|*b==b'\n'){
            let mut value:Value=serde_json::from_slice(&pending[consumed..consumed+end])?;
            project(&mut value);
            writeln!(tcp,"{value}")?;
            consumed+=end+1;
        }
        pending.drain(..consumed);
        if pending.len()>1024*1024{return Err(io::Error::other("invalid health event length"));}
        tcp.flush()?;
    }
}
// Pin the selected backup location and credentials across a transfer. Only a
// tracked server may change authority, and only within its saved protocol/path.
fn transfer_target(conf: &Path) -> io::Result<(String, String)> {
    let fields = super::web_settings::parse_runtime(&super::runtime_conf::read(conf)?)?;
    let mut map: BTreeMap<_, _> = fields.into_iter().map(|f| (f.key, f.value)).collect();
    let protocol = map.get("remote_type").cloned().unwrap_or_default();
    if !matches!(protocol.as_str(), "webdav" | "smb") || map.get("backup_location").is_some_and(|v| v == "local") {
        return Err(error("remote location changed"));
    }
    let url_key = format!("{protocol}_url");
    let url = map.get(&url_key).cloned().ok_or_else(|| error("missing URL"))?;
    let (scheme, rest) = url.split_once("://").ok_or_else(|| error("invalid URL"))?;
    if map.get("remote_address_mode").is_some_and(|v| v == "auto") {
        let identity = map.get(&format!("remote_{protocol}_identity")).ok_or_else(|| error("missing server identity"))?;
        if identity.is_empty() { return Err(error("empty server identity")); }
        map.insert(url_key.clone(), format!("{scheme}:///{}", rest.split_once('/').map_or("", |v| v.1)));
    }
    let keys = ["backup_location", "remote_type", "remote_address_mode", "Output_path", "Compression_method", "user", "Backup_suffix"];
    let mut values: Vec<_> = keys.iter().map(|k| map.get(*k)).collect();
    for k in [url_key, format!("remote_{protocol}_identity"), format!("{protocol}_remote_user"), format!("{protocol}_remote_pass")] {
        values.push(map.get(&k));
    }
    Ok((super::sha256_reader_hex(serde_json::to_vec(&values)?.as_slice())?, url))
}

fn await_transfer(conf: &Path, dir: &Path, pinned: &str) -> io::Result<()> {
    private(dir)?;
    let socket = UnixStream::connect(dir.join("events"))?;
    let mut lines = BufReader::new(socket).lines();
    let mut random = [0u8;16];
    fs::File::open("/dev/urandom")?.read_exact(&mut random)?;
    let request = format!("recover {}", u128::from_le_bytes(random));
    let ack = dir.join(format!("transfer-{}", u128::from_le_bytes(random)));
    let _file = fs::OpenOptions::new().write(true).create_new(true).open(&ack)?;
    struct Cleanup(std::path::PathBuf);
    impl Drop for Cleanup { fn drop(&mut self) { let _ = fs::remove_file(&self.0); } }
    let _cleanup = Cleanup(ack.clone());
    let mut failed_checks = 0;
    let mut last_failure = None;
    event(dir, &request)?;
    while let Some(line) = lines.next().transpose()? {
        let state: Value = serde_json::from_str(&line)?;
        let (key, url) = transfer_target(conf)?;
        if key != pinned { return Err(error("backup destination changed")); }
        let generation = state["generation"].as_u64().ok_or_else(||error("missing generation"))?;
        let Some(request_generation) = fs::read_to_string(&ack)?.trim().parse::<u64>().ok() else { continue; };
        if generation < request_generation { continue; }
        let live = snapshot(conf,dir);
        if state["status"] == "ready" && live["status"] == "ready" && live["generation"] == generation
            && transfer_target(conf)? == (key,url.clone()) {
            println!("{url}");
            return Ok(());
        }
        if state["status"] == "offline" && state["lanAvailable"] == true {
            match state["reason"].as_str().unwrap_or("") {
                "account_missing" | "password_missing" | "auth_failed" | "access_denied" | "invalid_config" | "path_missing" | "protocol_error" | "share_required" | "share_missing" | "account_unavailable" | "invalid_address" | "discovery_unconfigured" => return Err(error("server verification rejected")),
                "timeout" | "connection_failed" | "server_error" | "discovery_failed" if last_failure != Some(generation) => {
                    last_failure = Some(generation);
                    failed_checks += 1;
                    if failed_checks >= 3 {return Err(error("server unavailable after verification attempts"));}
                    event(dir, &request)?;
                }
                "no_lan" | "no_lan_cellular" | "wrong_lan" => {}
                _ if last_failure != Some(generation) => return Err(error("server verification unavailable")),
                _ => {}
            }
        }
    }
    Err(error("health event stream closed"))
}

fn network_events(dir: &Path) -> io::Result<()> {
    let events = UnixStream::connect(dir.join("events"))?;
    let mut previous=String::new();
    for line in BufReader::new(events).lines() {
        let value:Value=serde_json::from_str(&line?)?;
        let available = value["lanAvailable"].as_bool();
        let current = json!([available, value["generation"], value["targetKey"]]).to_string();
        if current != previous {
            let state = match available { Some(true) => "up", Some(false) => "down", None => "unknown" };
            println!("LAN_UPDATE {state}");
            io::stdout().flush()?;
            previous = current;
        }
    }
    Err(error("health event stream closed"))
}
pub fn command(args: &[String]) -> i32 {
    let run = || -> io::Result<i32> {
        match args.first().map(String::as_str) {
            Some("watch") if args.len() == 4 => {
                watch(
                    Path::new(&args[1]),
                    Path::new(&args[2]),
                    args[3].parse().map_err(|_| error("owner"))?,
                )?;
                Ok(0)
            }
            Some("transfer-state") if args.len() == 4 => {
                let (key,url) = transfer_target(Path::new(&args[1]))?;
                if key != args[3] {return Err(error("destination changed"));}
                let view = snapshot(Path::new(&args[1]),Path::new(&args[2]));
                if view["status"] != "ready" {return Ok(1);}
                println!("{url}"); Ok(0)
            }
            Some("transfer-key") if args.len() == 2 => {
                println!("{}", transfer_target(Path::new(&args[1]))?.0); Ok(0)
            }
            Some("await-transfer") if args.len() == 4 => {
                await_transfer(Path::new(&args[1]), Path::new(&args[2]), &args[3])?; Ok(0)
            }
            Some("network-events") if args.len() == 2 => {
                use std::os::unix::process::CommandExt;
                let closed = network_events(Path::new(&args[1]));
                eprintln!("LAN health subscription ended: {closed:?}; using netlink");
                println!("LAN_UPDATE unknown");
                io::stdout().flush()?;
                Err(std::process::Command::new(std::env::current_exe()?).arg("netwatch").exec())
            }
            Some("event") if args.len() == 3 => {
                event(Path::new(&args[1]), &args[2])?;
                Ok(0)
            }
            Some("ready") if args.len() == 3 => Ok(
                if read_health(Path::new(&args[1]), Path::new(&args[2]), HealthView::Status)["status"] == "ready" {
                    0
                } else {
                    1
                },
            ),
            _ => Err(error("remote-health arguments")),
        }
    };
    match run() {
        Ok(rc) => rc,
        Err(e) => {
            eprintln!("REMOTE_HEALTH_ERROR {e}");
            1
        }
    }
}

#[cfg(test)] mod reason_tests {
    #[test]
    fn address_change_requires_committed_new_ip_and_verified_target() {
        let dir=std::env::temp_dir().join(format!("health-move-{}",std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let conf=dir.join("settings");
        for (protocol,scheme) in [("webdav","http"),("smb","smb")] {
            let old=format!("{scheme}://192.168.1.2/private");
            let new=format!("{scheme}://192.168.1.3/private");
            let config=format!("remote_type={protocol}\nremote_address_mode=auto\nremote_{protocol}_identity=id\n{protocol}_url={old}\n");
            std::fs::write(&conf,config).unwrap();
            let track=super::super::applist_web::lan_discovery::track_health_address;
            let mut event=None;
            for candidate in [None,Some(old.clone()),Some(new.clone())] {
                let moved=candidate.as_ref()==Some(&new);
                let found=candidate.is_some();
                assert_eq!(track(&conf,protocol,"id",&old,||Ok(candidate),&mut |text,p,a,b|{
                    event=super::AddressChange::committed(text,p,a,b,"test-event")
                }).unwrap(),found);
                assert_eq!(event.is_some(),moved);
            }
            let (key,_,_)=super::connection(&conf).unwrap();
            let event=event.unwrap();
            for status in ["checking","offline"] {assert!(event.visible(&key,status).is_none());}
            assert!(event.visible("other","ready").is_none());
            assert_eq!(event.visible(&key,"ready").unwrap(),&serde_json::json!({
                "id":"test-event","protocol":protocol,"oldIp":"192.168.1.2","newIp":"192.168.1.3"
            }));
        }
        std::fs::remove_dir_all(dir).unwrap();
    }
    #[test] fn state_publish_rejects_symlink_and_preserves_target(){
        use std::{fs,os::unix::fs::symlink};
        let dir=std::env::temp_dir().join(format!("sb-review-state-{}",std::process::id()));
        fs::create_dir(&dir).unwrap();
        let target=dir.join("target");fs::write(&target,b"untouched").unwrap();
        symlink(&target,dir.join("state.new")).unwrap();
        assert!(super::atomic(&dir,&serde_json::json!({"status":"ready"})).is_err());
        assert_eq!(fs::read(&target).unwrap(),b"untouched");
        fs::remove_file(dir.join("state.new")).unwrap();
        super::atomic(&dir,&serde_json::json!({"status":"ready"})).unwrap();
        assert_eq!(fs::read_to_string(dir.join("state")).unwrap(),"{\"status\":\"ready\"}");
        fs::remove_dir_all(dir).unwrap();
    }
    #[test] fn known_network_metadata_overrides_stale_interfaces(){
        let mut v=serde_json::json!({"networkKnown":true,"sharingKnown":true,"links":[{"kind":"cellular"}],"sharing":[]});
        assert!(!super::network_from_metadata(&v));
        assert_eq!(super::display_reason("no_lan",&v),"no_lan_cellular");
        v["networkKnown"]=serde_json::json!(false);assert_eq!(super::display_reason("no_lan",&v),"no_lan");
        v["networkKnown"]=serde_json::json!(true);
        for kind in ["wifi","ethernet","vpn"]{v["links"]=serde_json::json!([{"kind":kind}]);assert!(super::network_from_metadata(&v));}
        v["links"]=serde_json::json!([]);assert!(!super::network_from_metadata(&v));
        for kind in ["hotspot","usb_tether"]{v["sharing"]=serde_json::json!([{"kind":kind}]);assert!(super::network_from_metadata(&v));}
    }
    #[test] fn local_targets_do_not_include_internet_or_loopback(){
        for host in ["192.168.1.2","10.0.0.1","172.16.0.1","169.254.1.2","fd00::1","fe80::1","nas.local"]{assert!(super::host_requires_lan(host),"{host}");}
        for host in ["127.0.0.1","::1","8.8.8.8","example.com","2001:4860:4860::8888"]{assert!(!super::host_requires_lan(host),"{host}");}
    }
    #[test] fn missing_lan_metadata_never_blocks_protocol_probe() {
        assert_eq!(super::next_check("smb"),("checking","",true));
        assert_eq!(super::next_check("webdav"),("checking","",true));
        assert_eq!(super::next_check("local"),("local","",false));
        assert_eq!(super::next_check("smb"),("checking","",true));
        assert!(super::usable_lan("eth0",true,false,false));
        assert!(super::usable_lan("wlan0",true,false,false));
        assert!(!super::usable_lan("wlan0",false,false,false));
        assert!(!super::usable_lan("rmnet_data0",true,false,false));
        assert!(!super::usable_lan("lo",true,true,false));
        // Android reports IFF_RUNNING for these even with Wi-Fi disabled.
        assert!(!super::usable_lan("dummy0",true,false,false));
        assert!(!super::usable_lan("r_rmnet_data0",true,false,false));
        assert!(!super::usable_lan("wifi-aware0",true,false,false));
    }
    #[test] fn wifi_standard_uses_reported_connection_not_band() {
        for (standard,expected) in [(0,"無法取得"),(1,"802.11a/b/g"),(4,"Wi-Fi 4"),(5,"Wi-Fi 5"),(6,"Wi-Fi 6"),(7,"802.11ad"),(8,"Wi-Fi 7"),(99,"無法取得")] {
            let metadata=serde_json::json!({"connected":true,"wifiStandard":standard,"frequencyMhz":6135,"links":[{"interface":"wlan0","kind":"wifi"}]});
            let display=super::network_display(&metadata,Some("dev=wlan0"),true);
            assert_eq!(display["rows"].as_array().unwrap().len(),6);
            assert_eq!(display["rows"][0]["caption"],if expected=="無法取得"{"Wi-Fi"}else{expected});
        }
    }
    #[test] fn wifi_link_rate_is_reported_not_estimated() {
        for (rate,expected) in [(5764,"5764 Mbps"),(0,"無法取得"),(-1,"無法取得")] {
            let wifi=serde_json::json!({"connected":true,"linkSpeedMbps":rate});
            let view=super::network_display(&wifi,None,true);
            assert_eq!(view["rows"].as_array().unwrap().last().unwrap()["caption"],expected);
            let offline=super::network_display(&serde_json::json!({"connected":false,"linkSpeedMbps":rate}),None,false);
            assert!(!offline["rows"].as_array().unwrap().iter().any(|r|r["label"]=="連線速率"));
        }
    }
    #[test] fn connected_wifi_is_independent_of_route() {
        for (kind,caption) in [("","網路介面"),("vpn","VPN"),("cellular","行動網路"),("ethernet","有線網路"),("wifi","Wi-Fi 7")] {
            let mut metadata=serde_json::json!({"available":true,"connected":true,"frequencyMhz":6135,"linkSpeedMbps":2594,"linkWidthMhz":"320","rssiDbm":-39,"wifiStandard":8,"links":[{"kind":"cellular"},{"kind":"cellular"},{"interface":"wlan0","kind":"wifi"}]});
            if !kind.is_empty(){metadata["links"].as_array_mut().unwrap().push(serde_json::json!({"interface":"route0","kind":kind}));}
            for ready in [false,true] {
                let view=super::network_display(&metadata,Some("dev=route0"),ready);
                assert_eq!(view["kind"],kind);
                let rows=view["rows"].as_array().unwrap();
                assert_eq!(rows.len(),6);
                let expected=if kind=="wifi" {caption.to_owned()} else if ready||!kind.is_empty() {format!("{caption}；Wi-Fi 7")} else {"Wi-Fi 7".to_owned()};
                assert_eq!(rows[0]["caption"],expected);
                assert_eq!(rows[0]["label"],if !ready&&kind.is_empty(){"Wi-Fi 連線"}else{"連線"});
                assert!(rows.iter().any(|r|r["caption"]=="6135 MHz"));
                assert!(rows.iter().any(|r|r["caption"]=="2594 Mbps"));
                assert!(rows.iter().any(|r|r["caption"]=="320 MHz"));
                assert!(rows.iter().any(|r|r["label"]==if kind=="wifi"{"訊號"}else{"Wi-Fi 訊號"}));
            }
            metadata["connected"]=serde_json::json!(false);
            for ready in [false,true] {
                let view=super::network_display(&metadata,Some("dev=route0"),ready);
                assert!(view["rows"].as_array().unwrap().len()<=6);
                assert!(!view["rows"].as_array().unwrap().iter().any(|r|r["caption"]=="2594 Mbps"));
            }
        }
    }
    #[test] fn tether_route_wins_over_upstream_wifi() {
        let metadata=serde_json::json!({"available":true,"connected":true,"frequencyMhz":6135,"rssiDbm":-55,"links":[{"interface":"wlan0","kind":"wifi"}],"sharing":[{"interface":"vendor_usb42","kind":"usb_tether"},{"interface":"oem_ap7","kind":"hotspot"}]});
        for ready in [false,true] {
            for (route,kind,caption) in [("dev=vendor_usb42|src=192.168.42.129","usb_tether","USB 網路分享；Wi-Fi"),("dev=oem_ap7","hotspot","Wi-Fi 熱點分享；Wi-Fi"),("dev=wlan0","wifi","Wi-Fi")] {
                let view=super::network_display(&metadata,Some(route),ready);
                assert_eq!(view["kind"],kind);
                assert_eq!(view["rows"].as_array().unwrap().len(),6);
                assert_eq!(view["rows"][0]["caption"],caption);
                assert_eq!(view["rows"][3]["label"],if kind=="wifi"{"訊號"}else{"Wi-Fi 訊號"});
                assert_eq!(view["rows"][3]["caption"],"-55 dBm 很好");
                assert!(view["detail"].as_str().unwrap().contains("USB 網路分享中"));
            }
            let view=super::network_display(&metadata,None,ready);
            assert_eq!(view["rows"].as_array().unwrap().len(),6);
            assert_eq!(view["rows"][0]["caption"],if ready{"網路（類型未提供）；Wi-Fi"}else{"Wi-Fi"});
            assert_eq!(view["rows"][3]["label"],"Wi-Fi 訊號");
        }
        let unknown=super::network_display(&serde_json::json!({}),Some("dev=custom0"),true);
        assert_eq!(unknown["detail"],"");
        assert_eq!(super::probe_reason("auth_failed",false),"auth_failed");
        assert_eq!(super::probe_reason("connection_failed",false),"no_lan");
    }
    #[test] fn discovery_failure_reports_missing_network_without_overriding_auth() {
        let cellular=serde_json::json!({"networkKnown":true,"sharingKnown":true,"sharing":[],"links":[{"kind":"cellular"}]});
        assert!(!super::metadata_has_local_path(&cellular));
        assert_eq!(super::display_reason(super::probe_reason("discovery_failed",false),&cellular),"no_lan_cellular");
        assert_eq!(super::probe_reason("discovery_failed",true),"discovery_failed");
        for reason in ["auth_failed","access_denied","account_missing","invalid_address","discovery_unconfigured"] {
            assert_eq!(super::probe_reason(reason,false),reason);
        }
        for kind in ["wifi","ethernet","vpn","network"] {
            let v=serde_json::json!({"networkKnown":true,"sharingKnown":true,"sharing":[],"links":[{"kind":kind}]});
            assert!(super::metadata_has_local_path(&v));
            assert_eq!(super::display_reason("no_lan",&v),"no_lan");
        }
        for kind in ["usb_tether","hotspot","bluetooth_tether","ethernet_tether","tether"] {
            let mut v=cellular.clone();v["sharing"]=serde_json::json!([{"kind":kind}]);
            assert!(super::metadata_has_local_path(&v));
        }
        assert_eq!(super::display_reason("no_lan",&serde_json::json!({})),"no_lan");
        assert_eq!(super::next_check("webdav"),("checking","",true));
    }
    #[test] fn reasons_are_fixed_codes_not_server_text() {
        assert_eq!(super::safe_reason("auth_failed"),"auth_failed");
        assert_eq!(super::safe_reason("password=private\nserver reply"),"connection_failed");
    }
    #[test] fn resume_preserves_only_verified_unchanged_connections(){
        assert!(super::keep_ready_on_resume("ready","checking",true));
        for previous in ["checking","offline","local"]{assert!(!super::keep_ready_on_resume(previous,"checking",true));}
        assert!(!super::keep_ready_on_resume("ready","checking",false));
        assert!(!super::keep_ready_on_resume("ready","offline",true));
    }
    #[test] fn target_key_changes_on_server_account_or_dir(){
        let dir=std::env::temp_dir().join(format!("sb_tkey_test_{}",std::process::id()));
        let _=std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let conf=dir.join("backup_settings.conf");
        std::fs::write(&conf,"backup_location=remote\nremote_type=webdav\nwebdav_url=https://nas.local/dav\nwebdav_remote_user=alice\nCompression_method=zstd\nuser=0\nBackup_suffix=\n").unwrap();
        let k1=super::target_key(&conf);
        assert!(!k1.is_empty());
        // Different server
        std::fs::write(&conf,"backup_location=remote\nremote_type=webdav\nwebdav_url=https://nas2.local/dav\nwebdav_remote_user=alice\nCompression_method=zstd\nuser=0\nBackup_suffix=\n").unwrap();
        let k2=super::target_key(&conf);
        assert_ne!(k1,k2);
        // Different account
        std::fs::write(&conf,"backup_location=remote\nremote_type=webdav\nwebdav_url=https://nas.local/dav\nwebdav_remote_user=bob\nCompression_method=zstd\nuser=0\nBackup_suffix=\n").unwrap();
        let k3=super::target_key(&conf);
        assert_ne!(k1,k3);
        // Different backup directory/suffix
        std::fs::write(&conf,"backup_location=remote\nremote_type=webdav\nwebdav_url=https://nas.local/dav\nwebdav_remote_user=alice\nCompression_method=zstd\nuser=0\nBackup_suffix=_work\n").unwrap();
        let k4=super::target_key(&conf);
        assert_ne!(k1,k4);
        let _=std::fs::remove_dir_all(&dir);
    }
}
