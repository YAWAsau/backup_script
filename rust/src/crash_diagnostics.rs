//! Bounded, best-effort Android crash evidence. Never clears system buffers.
use std::{collections::{BTreeMap},fs::{self,OpenOptions},io::{self,Read},os::unix::fs::{OpenOptionsExt,MetadataExt},path::Path,process::{Command,Stdio},sync::mpsc,time::{Duration,SystemTime,Instant}};
const LIMIT:u64=262144;
const ANR_SCAN_LIMIT:u64=16*1024*1024;
// Tool aliases are identities only under our private/deployed tools directory.
// A bare "cgfreezer" (or another app's executable with that name) is ambiguous.
fn own_tool_alias(token:&str)->bool {
    let Some((parent,name))=token.rsplit_once('/') else{return false;};
    if !matches!(name,"cgfreezer"|"eventwait"|"filewatch"|"netwatch"|"procwait"|"uidexec"|"unixsock"){return false;}
    if matches!(parent,"/data/.speedbackup/tools"|"/data/adb/modules/SpeedBackup/tools"|"/data/data/io.github.yawasau.speedbackup.webview/files/.speedbackup/tools"){return true;}
    let Some(rest)=parent.strip_prefix("/data/user/") else{return false;};
    let Some((user,suffix))=rest.split_once('/') else{return false;};
    !user.is_empty()&&user.bytes().all(|b|b.is_ascii_digit())&&suffix=="io.github.yawasau.speedbackup.webview/files/.speedbackup/tools"
}
fn related(text:&str)->bool {
    text.lines().any(|line|["Cmdline:","Cmd line:","Process:",">>>","ANR in "].iter().any(|marker|{
        let Some((_,value))=line.split_once(marker) else{return false;};
        let token=value.trim().split(|c:char|c.is_whitespace()||c==','||c=='<').next().unwrap_or("");
        own_tool_alias(token)||token=="io.github.yawasau.speedbackup.webview"||token.starts_with("io.github.yawasau.speedbackup.webview:")||token.starts_with("com.xayah.dex.")||matches!(token.rsplit('/').next(),Some("speednative"|"speedscan"))
    }))
}
pub(crate) fn redact(text:&str)->String {text.lines().map(|line|{if line.contains("http://127.0.0.1:")||line.contains("unix://sb-ui-"){line.split_whitespace().map(|w|if w.contains("http://127.0.0.1:")||w.contains("unix://sb-ui-"){"[local-ui-url]"}else{w}).collect::<Vec<_>>().join(" ")}else{line.into()}}).collect::<Vec<_>>().join("\n")+"\n"}
fn pid_record(text:&str,pid:Option<u32>)->bool {
    pid.is_some_and(|pid|["pid: ","PID: "].iter().any(|prefix|text.match_indices(prefix).any(|(i,_)|text[i+prefix.len()..].chars().take_while(char::is_ascii_digit).collect::<String>().parse::<u32>().ok()==Some(pid))))
}
fn has_identity(text:&str)->bool {text.lines().any(|l|["Cmdline:","Cmd line:","Process:",">>>","ANR in "].iter().any(|v|l.contains(v)))}
#[cfg(test)]
fn crash_groups(text:&str,pid:Option<u32>)->String {crash_groups_many(text,&pid.into_iter().collect::<Vec<_>>())}
fn crash_groups_many(text:&str,pids:&[u32])->String {
    // Separate events even when debuggerd/system_server reuses the same reporting PID.
    let mut groups=Vec::<Vec<(usize,&str)>>::new();let mut current=BTreeMap::<String,usize>::new();
    for (index,line) in text.lines().enumerate() {
        let f=line.split_whitespace().collect::<Vec<_>>();if f.len()<6||f[2].parse::<u32>().is_err()||f[3].parse::<u32>().is_err(){continue;}
        let tag=f[5].trim_end_matches(':');if tag!="AndroidRuntime"&&!tag.starts_with("DEBUG")&&tag!="ActivityManager"&&tag!="SpeedBackupNative"{continue;}
        let key=format!("{}:{}:{tag}",f[2],f[3]);
        if tag=="ActivityManager" {
            // Keep the ANR identity/reason, not unrelated later system_server errors.
            let message=line.split_once("ActivityManager").map(|(_,v)|v.trim_start_matches(':').trim()).unwrap_or("");
            if !["ANR in ","PID:","Reason:","Parent:","ErrorId:","Frozen:","Load:"].iter().any(|p|message.starts_with(p)) {
                current.remove(&key);continue;
            }
        }
        let identity_boundary=current.get(&key).is_some_and(|&g|["Cmdline:","Process:","pid: "].iter().any(|marker|line.contains(marker)&&groups[g].iter().any(|(_,old)|old.contains(marker))));
        let starts=identity_boundary||line.contains("*** *** ***")||line.contains("FATAL EXCEPTION:")||line.contains("ANR in ");
        if starts||!current.contains_key(&key){current.insert(key.clone(),groups.len());groups.push(Vec::new());}
        groups[*current.get(&key).unwrap()].push((index,line));
    }
    let mut selected=groups.into_iter().filter(|v|{let text=v.iter().map(|(_,l)|*l).collect::<Vec<_>>().join("\n");related(&text)||(!has_identity(&text)&&pids.iter().any(|p|pid_record(&text,Some(*p))))}).flatten().collect::<Vec<_>>();selected.sort_by_key(|(index,_)|*index);
    let selected=selected.into_iter().map(|(_,l)|l).collect::<Vec<_>>().join("\n");
    if selected.is_empty(){String::new()}else{redact(&selected)}
}
fn logcat_command(buffers:&[&str])->Command {
    let mut command=Command::new("/system/bin/logcat");
    for buffer in buffers {command.args(["-b",buffer]);}
    command.args(["-d","-v","threadtime","-t","2000","AndroidRuntime:V","DEBUG:F","DEBUG32:F","DEBUG64:F","ActivityManager:E","SpeedBackupNative:V","SpeedBackupGuard:V","appproc:E","System:E","app_process:F","libc:F","*:S"]);
    command
}
// Before RuntimeInit sets the process name, a broken Dex reports through appproc/System.
// A project class identity is required; a generic app_process/PID alone is insufficient.
fn dex_loader_marker(line:&str)->bool { ["could not find class 'com.xayah.dex.","ClassNotFoundException: com.xayah.dex.","NoClassDefFoundError: com/xayah/dex/"].iter().any(|marker|line.contains(marker)) }
fn dex_loader_groups(text:&str)->String {
    let mut groups=Vec::<Vec<(usize,&str)>>::new();let mut active=BTreeMap::<u32,usize>::new();
    for (index,line) in text.lines().enumerate() {
        let f=line.split_whitespace().collect::<Vec<_>>();if f.len()<6{continue;}
        let Ok(pid)=f[2].parse::<u32>() else{continue;};
        if !matches!(f[5].trim_end_matches(':'),"AndroidRuntime"|"appproc"|"System"|"app_process"|"libc"){continue;}
        if line.contains(">>>>>> START")||has_identity(line)||!active.contains_key(&pid){active.insert(pid,groups.len());groups.push(Vec::new());}
        groups[*active.get(&pid).unwrap()].push((index,line));
    }
    let mut selected=groups.into_iter().filter(|group|group.iter().any(|(_,line)|dex_loader_marker(line))).flatten().collect::<Vec<_>>();selected.sort_by_key(|(i,_)|*i);
    if selected.is_empty(){String::new()}else{redact(&selected.into_iter().map(|(_,l)|l).collect::<Vec<_>>().join("\n"))}
}
fn bounded_logcat()->io::Result<(String,String)> {
    // logd applies the tail across merged buffers before tag filtering. Busy main/system
    // traffic must not push retained crash records outside the crash capture window.
    let mut text=String::new();let mut status=String::new();
    for (name,buffers) in [("crash",&["crash"][..]),("system-main",&["system","main"][..])] {
        match bounded_capture(&mut logcat_command(buffers)) {
            Ok((part,result))=>{text.push_str(&part);text.push('\n');status.push_str(&format!("buffer={name} {result}\n"));},
            Err(e)=>status.push_str(&format!("buffer={name} logcat_unavailable={e}\n")),
        }
    }
    Ok((text,status))
}
fn socket_scope()->(Vec<u32>,Vec<String>) {
    let mut pids=Vec::new();let mut contexts=Vec::new();
    let deadline=Instant::now()+Duration::from_millis(500);
    if let Ok(entries)=fs::read_dir("/proc") {for entry in entries.flatten().take(8192) {
        if Instant::now()>=deadline{break;}
        let Some(pid)=entry.file_name().to_str().and_then(|v|v.parse::<u32>().ok()) else{continue;};
        let mut bytes=Vec::new();let Ok(file)=fs::File::open(entry.path().join("cmdline")) else{continue;};
        if file.take(512).read_to_end(&mut bytes).is_err(){continue;}
        let name=String::from_utf8_lossy(&bytes).split('\0').next().unwrap_or("").to_string();
        if !related(&format!("Cmdline: {name}")){continue;}
        pids.push(pid);
        // Shared root domains do not identify this application.
        if name.starts_with("io.github.yawasau.speedbackup.webview") {
            if let Ok(context)=fs::read_to_string(entry.path().join("attr/current")) {let context=context.trim_end_matches(['\n','\0']).to_string();if context.contains(":s0:c")&&!contexts.contains(&context){contexts.push(context);}}
        }
    }}(pids,contexts)
}
fn socket_denials(text:&str,pids:&[u32],contexts:&[String])->String {
    let selected=text.lines().filter(|line|line.contains("avc:")&&line.contains("denied")&&
        (line.contains("unix_stream_socket")||line.contains("sockcreate"))&&
        line.split_whitespace().any(|token|{
            matches!(token,"comm=\"speednative\""|"comm=\"speedscan\"")||
            token.strip_prefix("pid=").and_then(|v|v.parse::<u32>().ok()).is_some_and(|v|pids.contains(&v))||
            ["scontext=","tcontext="].iter().any(|prefix|token.strip_prefix(prefix).is_some_and(|v|contexts.iter().any(|c|c==v)))
        }))
        .collect::<Vec<_>>().join("\n");
    if selected.is_empty(){String::new()}else{redact(&selected)}
}
fn collect_socket_diagnostics(dir:&Path,status:&mut String)->io::Result<()> {
    let (pids,contexts)=socket_scope();
    let context=fs::read_to_string("/proc/self/attr/current").unwrap_or_else(|e|format!("unavailable: {e}"));
    status.push_str(&format!("collectorContext={}\nsocketAudit=SpeedBackup comm/PID or app-specific MLS context only; shared root/untrusted domains excluded; ambiguous records omitted\nsocketScopePids={pids:?}\n",context.trim_end_matches(['\n','\0'])));
    let mut log=Command::new("/system/bin/logcat");log.args(["-b","all","-d","-v","threadtime","-t","10000"]);
    let mut kernel=Command::new("/system/bin/dmesg");
    for (name,command) in [("logcat-socket-avc.log",&mut log),("kernel-socket-avc.log",&mut kernel)] {
        match bounded_capture(command) {
            Ok((text,result))=>{let selected=socket_denials(&text,&pids,&contexts);status.push_str(&format!("{name} {result} selectedBytes={}\n",selected.len()));if let Err(e)=write(dir,name,selected.as_bytes()){status.push_str(&format!("{name} write_failed={e}\n"));}},
            Err(e)=>{status.push_str(&format!("{name} unavailable={e}\n"));if let Err(e)=write(dir,name,b""){status.push_str(&format!("{name} write_failed={e}\n"));}}
        }
    }
    Ok(())
}
fn bounded_capture(command:&mut Command)->io::Result<(String,String)> {
    let mut child=super::command_lifecycle::OwnedChild::spawn(command.stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped()))?;
    let stdout=child.stdout.take().ok_or_else(||io::Error::other("logcat stdout"))?;
    let stderr=child.stderr.take().ok_or_else(||io::Error::other("logcat stderr"))?;
    let(tx,rx)=mpsc::channel();std::thread::spawn(move||{let mut bytes=Vec::new();let result=stdout.take(2*1024*1024).read_to_end(&mut bytes);let _=tx.send((result,bytes));});
    let(etx,erx)=mpsc::channel();std::thread::spawn(move||{let mut bytes=Vec::new();let result=stderr.take(16384).read_to_end(&mut bytes);let _=etx.send((result,bytes));});
    let deadline=Instant::now()+Duration::from_secs(3);
    let (read,bytes)=rx.recv_timeout(Duration::from_secs(3)).map_err(|_|io::Error::new(io::ErrorKind::TimedOut,"logcat stdout timeout; capture incomplete"))?;read?;
    let result=match super::command_lifecycle::wait_checked(&mut child,deadline.saturating_duration_since(Instant::now()),||Ok(())) {
        Ok(exit)=>format!("logcat_exit={exit} inputBytes={} limitBytes=2097152 capped={} empty={} complete={}",bytes.len(),bytes.len()==2*1024*1024,bytes.is_empty(),exit.success()&&bytes.len()<2*1024*1024),
        Err(e) if e.kind()==io::ErrorKind::TimedOut=>format!("logcat_exit_timeout partial=true inputBytes={}",bytes.len()),
        Err(e)=>return Err(e),
    };
    let errors=match erx.recv_timeout(deadline.saturating_duration_since(Instant::now())) {
        Ok((Ok(_),bytes))=>format!("stderrBytes={} stderrCapped={} stderr={:?}",bytes.len(),bytes.len()==16384,redact(&String::from_utf8_lossy(&bytes)).trim()),
        Ok((Err(e),_))=>format!("stderr_unavailable={e}"),
        Err(_)=>"stderr_unavailable=timeout".into(),
    };
    Ok((String::from_utf8_lossy(&bytes).into_owned(),format!("{result} {errors}")))
}

fn write(dir:&Path,name:&str,bytes:&[u8])->io::Result<()> {
    let target=dir.join(name);
    super::publish_file::publish_bytes_guarded(bytes,&target,Some(0o600),false,&mut||Ok(())).map(|_|())
}
fn collect_from(dir:&Path,tombs:&Path,log:io::Result<(String,String)>,pids:&[u32])->io::Result<()> {
    let meta=fs::symlink_metadata(dir)?;
    if !meta.is_dir()||meta.uid()!=0||dir.canonicalize()?!=dir{return Err(io::Error::other("invalid crash output directory"));}
    let mut status=format!("collectedEpoch={}\nscope=SpeedBackup Java/native/ANR events in retained logcat windows; related text tombstones from last 24h\nnote=Interleaved ambiguous ANR continuation lines are omitted to avoid unrelated process data; prefer scoped ANR reports.\nlimits=logcat crash and system-main independently, each 2000 records/2MiB/3s; scan 64 tombstones; retain 4 x 256KiB\n",SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap_or_default().as_secs());
    match log {Ok((text,result))=>{let filtered=crash_groups_many(&text,pids);write(dir,"logcat-dex-loader.log",dex_loader_groups(&text).as_bytes())?;let own=text.lines().filter(|line|{let f=line.split_whitespace().collect::<Vec<_>>();f.len()>=6&&f[2].parse::<u32>().is_ok()&&f[3].parse::<u32>().is_ok()&&matches!(f[5].trim_end_matches(':'),"SpeedBackupNative"|"SpeedBackupGuard")}).collect::<Vec<_>>().join("\n");write(dir,"logcat-speedbackup.log",if own.is_empty(){String::new()}else{redact(&own)}.as_bytes())?;status.push_str(&format!("{result} selectedBytes={}\n",filtered.len()));write(dir,"logcat-crash.log",filtered.as_bytes())?;},Err(e)=>{status.push_str(&format!("logcat_unavailable={e}\n"));}}
    let mut candidates=Vec::new();
    match fs::read_dir(tombs){Ok(entries)=>{for e in entries.take(256).flatten(){let name=e.file_name();let name=name.to_string_lossy();if !name.starts_with("tombstone_")||!name[10..].bytes().all(|b|b.is_ascii_digit()){continue;}
        if let Ok(m)=e.metadata(){if m.is_file()&&m.modified().ok().and_then(|t|SystemTime::now().duration_since(t).ok()).is_some_and(|age|age<=Duration::from_secs(86400)){candidates.push((m.modified().unwrap(),e.path()));}}}},Err(e)=>status.push_str(&format!("tombstones_unavailable={e}\n"))}
    candidates.sort_by(|a,b|b.0.cmp(&a.0));let mut saved=0;let deadline=Instant::now()+Duration::from_secs(2);
    for (modified,path) in candidates.into_iter().take(64) {
        if Instant::now()>=deadline{status.push_str("tombstone_scan_time_limit\n");break;}
        let result=(||{let mut file=OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE|speedbackup_native_rs::O_NONBLOCK).open(&path)?;
            if !file.metadata()?.is_file(){return Err(io::Error::other("nonregular tombstone"));}let mut bytes=Vec::new();(&mut file).take(LIMIT).read_to_end(&mut bytes)?;Ok(bytes)})();
        match result {Ok(bytes)=>{let text=String::from_utf8_lossy(&bytes);if !related(&text)&&!(!has_identity(&text)&&pids.iter().any(|p|pid_record(&text,Some(*p)))&&SystemTime::now().duration_since(modified).is_ok_and(|age|age<=Duration::from_secs(60))){continue;}let name=format!("native-tombstone-{saved}.log");write(dir,&name,redact(&text).as_bytes())?;saved+=1;status.push_str(&format!("saved={name} source={} bytes={} capped={}\n",path.display(),bytes.len(),bytes.len() as u64==LIMIT));if saved==4{break;}},Err(e)=>status.push_str(&format!("tombstone_read_failed={e}\n"))}
    }
    status.push_str(&format!("tombstonesSaved={saved}\n"));
    collect_anr(dir,Path::new("/data/anr"),&mut status);
    #[cfg(target_os="android")]
    if let Err(e)=collect_socket_diagnostics(dir,&mut status){status.push_str(&format!("socketDiagnostics unavailable={e}\n"));}
    write(dir,"status.log",status.as_bytes())
}
// ANR files can contain multiple processes (often several MiB); stream-scan up to
// ANR_SCAN_LIMIT and retain only identified SpeedBackup sections up to LIMIT bytes.
fn anr_sections_from_reader<R:Read>(reader:R,max_scan:u64,max_out:usize)->io::Result<String> {
    use std::io::BufRead;
    enum State { Idle, Pending(String), Keep, Skip }
    let mut br=io::BufReader::with_capacity(16384,reader.take(max_scan));
    let mut line_buf=Vec::with_capacity(512);
    let mut output=String::new();
    let mut state=State::Idle;
    fn push_capped(out:&mut String,s:&str,cap:usize)->bool {
        if out.len()>=cap { return false; }
        let rem=cap-out.len();
        if s.len()<=rem { out.push_str(s); true }
        else {
            let mut end=rem;
            while end>0 && !s.is_char_boundary(end) { end-=1; }
            out.push_str(&s[..end]);
            false
        }
    }
    loop {
        line_buf.clear();
        if br.read_until(b'\n',&mut line_buf)?==0 { break; }
        let line=String::from_utf8_lossy(&line_buf);
        if line.starts_with("----- pid ") {
            if output.len()>=max_out { break; }
            let mut pending=String::new();
            pending.push_str(&line);
            state=State::Pending(pending);
            continue;
        }
        if line.starts_with("----- end ") {
            if matches!(state,State::Keep) {
                let _=push_capped(&mut output,&line,max_out);
                if output.len()>=max_out { break; }
            }
            state=State::Idle;
            continue;
        }
        match &mut state {
            State::Idle|State::Skip => {}
            State::Pending(pending) => {
                if line.starts_with("Cmd line:") || line.starts_with("Cmdline:") {
                    if related(&line) {
                        let header=std::mem::take(pending);
                        if !push_capped(&mut output,&header,max_out) || !push_capped(&mut output,&line,max_out) { break; }
                        state=State::Keep;
                    } else {
                        state=State::Skip;
                    }
                } else if pending.len()<4096 {
                    pending.push_str(&line);
                } else {
                    state=State::Skip;
                }
            }
            State::Keep => {
                if !push_capped(&mut output,&line,max_out) { break; }
            }
        }
    }
    Ok(output)
}
fn collect_anr(dir:&Path,source:&Path,status:&mut String) {
    let entries=match fs::read_dir(source){Ok(v)=>v,Err(e)=>{status.push_str(&format!("anr_unavailable={e}\n"));return;}};
    let mut candidates=entries.take(256).flatten().filter_map(|e|{let m=fs::symlink_metadata(e.path()).ok()?;let time=m.modified().ok()?;if !m.is_file()||!SystemTime::now().duration_since(time).is_ok_and(|age|age<=Duration::from_secs(86400)){return None;}Some((time,e.path()))}).collect::<Vec<_>>();
    candidates.sort_by(|a,b|b.0.cmp(&a.0));let mut saved=0;let deadline=Instant::now()+Duration::from_secs(2);
    for (_,path) in candidates.into_iter().take(64) {
        if Instant::now()>=deadline{status.push_str("anr_scan_time_limit\n");break;}
        let result=(||->io::Result<String>{let file=OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE|speedbackup_native_rs::O_NONBLOCK).open(path)?;if !file.metadata()?.is_file(){return Err(io::Error::other("nonregular ANR"));}anr_sections_from_reader(file,ANR_SCAN_LIMIT,LIMIT as usize)})();
        match result{Ok(text) if !text.is_empty()=>{let name=format!("anr-{saved}.log");match write(dir,&name,redact(&text).as_bytes()){Ok(())=>{saved+=1;if saved==4{break;}},Err(e)=>status.push_str(&format!("anr_write_failed={e}\n"))}},Err(e)=>status.push_str(&format!("anr_read_failed={e}\n")),_=>{}}
    }
    status.push_str(&format!("anrSaved={saved} limitBytes={LIMIT} scanLimitBytes={ANR_SCAN_LIMIT} maxReports=4 scope=SpeedBackup\n"));
}
pub fn collect(dir:&Path)->io::Result<()> {collect_from(dir,Path::new("/data/tombstones"),bounded_logcat(),&[])}
// Caller-owned evidence: works even if no supervisor exists. Never touches its
// lock, readiness, worker or live crash directory, and never clears log buffers.
pub fn capture_start_failure(reason:&str) {
    if let Err(e)=start_failure_archive(reason) {eprintln!("START_DIAGNOSTICS unavailable: {e}; original failure unchanged");}
}
fn start_failure_archive(reason:&str)->io::Result<std::path::PathBuf> {
    use std::os::unix::fs::DirBuilderExt;
    let root=Path::new(speedbackup_native_rs::host_path!("/.speedbackup"));
    let m=fs::symlink_metadata(root)?;
    if !m.is_dir()||m.uid()!=0||m.mode()&0o7777!=0o711||root.canonicalize()?!=root{return Err(io::Error::other("runtime root identity"));}
    let base=root.join("debug");
    if !base.exists(){fs::DirBuilder::new().mode(0o700).create(&base)?;}
    if !super::diagnostic_session::valid_debug_path(&base){return Err(io::Error::other("debug root identity"));}
    let archive=failure_archive_in(&base,reason,|dir|super::diagnostic_session::snapshot_command(&[dir.to_string_lossy().into_owned(),String::new()]))?;
    super::debug_archive::prune_command(&[base.to_string_lossy().into_owned(),"10".into()]);
    Ok(archive)
}
/// Independent diagnostic-only entry: no session lock, launch, cancellation or reconnect.
pub fn startup_command(args:&[String])->i32 {
    if !(args.len()==1||(args.len()==2&&args[1]=="--stream"))||!matches!(args[0].as_str(),"launcher_timeout"|"launcher_exit_failed"|"launcher_root_unavailable"|"launcher_entry_unregistered"|"native_exit_unexpected"){return 2;}
    let exit=std::env::var("SPEEDBACKUP_START_EXIT").ok().and_then(|v|v.parse::<u8>().ok());
    let reason=format!("{}\ncallerExit={exit:?}",args[0]);
    match start_failure_archive(&reason) {
        Ok(path) if args.len()==1=>{println!("START_DIAGNOSTICS archive={}",path.display());0},
        Ok(path)=>match fs::File::open(path).and_then(|mut f|io::copy(&mut f,&mut io::stdout()).map(|_|())) {Ok(())=>0,Err(e)=>{eprintln!("START_DIAGNOSTICS export_failed={e}");1}},
        Err(e)=>{eprintln!("START_DIAGNOSTICS unavailable: {e}; original work unchanged");1},
    }
}
fn failure_archive_in(base:&Path,reason:&str,snapshot:impl FnOnce(&Path)->i32)->io::Result<std::path::PathBuf> {
    use std::os::unix::fs::DirBuilderExt;
    let name=format!("run_startup_{}_{}",SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap_or_default().as_nanos(),std::process::id());
    let dir=base.join(&name);fs::DirBuilder::new().mode(0o700).create(&dir)?;
    write(&dir,"failure.log",redact(&format!("phase=console-start-or-reconnect\nreason={reason}\noriginalWork=untouched\n")).as_bytes())?;
    if let Ok(raw)=std::env::var("SPEEDBACKUP_START_STDERR") {
        let captured=(||->io::Result<()> {
            use std::io::{Seek,SeekFrom};
            let path=Path::new(&raw);let parent=path.parent().ok_or_else(||io::Error::other("stderr parent"))?;
            if !path.starts_with(speedbackup_native_rs::host_path!("/.speedbackup/console_boot"))||!path.file_name().is_some_and(|v|v.to_string_lossy().starts_with("start-stderr."))||parent.canonicalize()?!=parent{return Err(io::Error::other("stderr scope"));}
            let m=fs::symlink_metadata(parent)?;if !m.is_dir()||m.uid()!=0||m.mode()&0o077!=0{return Err(io::Error::other("stderr parent identity"));}
            let mut input=OpenOptions::new().read(true).custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE|speedbackup_native_rs::O_NONBLOCK).open(path)?;
            let m=input.metadata()?;if !m.is_file()||m.uid()!=0||m.nlink()!=1||m.mode()&0o077!=0{return Err(io::Error::other("stderr identity"));}
            input.seek(SeekFrom::Start(m.len().saturating_sub(65536)))?;let mut bytes=Vec::new();input.take(65536).read_to_end(&mut bytes)?;
            write(&dir,"launcher-stderr.log",redact(&String::from_utf8_lossy(&bytes)).as_bytes())
        })();
        if let Err(e)=captured{write(&dir,"launcher-stderr-status.log",format!("unavailable={e}\n").as_bytes())?;}
    }
    // Includes bounded service/caller/bridge tails and fresh logcat/dmesg status.
    let rc=snapshot(&dir);
    if rc!=0{write(&dir,"snapshot-error.log",format!("snapshot exit={rc}\n").as_bytes())?;}
    let archive=base.join(format!("speed_debug_startup_{}.tar",name.trim_start_matches("run_startup_")));
    let partial=archive.with_extension("tar.part");
    let output=OpenOptions::new().write(true).create_new(true).mode(0o600).open(&partial)?;
    let errors=OpenOptions::new().write(true).create_new(true).mode(0o600).open(dir.join("archive-status.log"))?;
    let result=(||->io::Result<()> {
        let mut child=super::command_lifecycle::OwnedChild::spawn(Command::new("/system/bin/tar").args(["-cf","-"]).arg("-C").arg(&base).arg(&name).stdin(Stdio::null()).stdout(output).stderr(errors))?;
        let rc=super::command_lifecycle::wait_checked(&mut child,Duration::from_secs(5),||Ok(()))?;
        if !rc.success(){return Err(io::Error::other(format!("archive exit={rc}")));}fs::rename(&partial,&archive)
    })();
    if let Err(e)=result {write(&dir,"archive-error.log",format!("archive unavailable={e}\nraw evidence retained={}\n",dir.display()).as_bytes())?;return Err(e);}
    eprintln!("START_DIAGNOSTICS archive={}",archive.display());
    // Only this invocation's freshly-created directory is owned by us.
    if let Err(e)=fs::remove_dir_all(&dir){eprintln!("START_DIAGNOSTICS cleanup unavailable: {e}");}
    Ok(archive)
}
pub fn run(args:&[String])->i32 {if args.len()!=1{return 2;}match collect(Path::new(&args[0])){Ok(())=>0,Err(e)=>{eprintln!("CRASH_DIAGNOSTICS unavailable: {e}");1}}}
#[derive(Default)]
struct CaptureState {running:bool,pending:bool,pids:Vec<u32>}
impl CaptureState {
    fn enqueue(&mut self,pid:Option<u32>)->bool {
        if let Some(pid)=pid {if !self.pids.contains(&pid){if self.pids.len()==32{self.pids.remove(0);}self.pids.push(pid);}}
        self.pending=true;
        if self.running{return false;}self.running=true;true
    }
}
static CAPTURE:std::sync::Mutex<CaptureState>=std::sync::Mutex::new(CaptureState{running:false,pending:false,pids:Vec::new()});
pub struct Monitor(std::process::Child);
impl Drop for Monitor {fn drop(&mut self){let _=self.0.kill();let _=self.0.wait();}}
pub fn monitor()->io::Result<Monitor> {
    use std::io::BufRead;
    let mut child=Command::new("/system/bin/logcat").args(["-b","crash","-b","system","-b","main","-v","threadtime","-T","1","AndroidRuntime:E","DEBUG:F","DEBUG32:F","DEBUG64:F","ActivityManager:E","SpeedBackupNative:V","SpeedBackupGuard:V","appproc:E","app_process:F","*:S"]).stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::null()).spawn()?;
    let stdout=child.stdout.take().ok_or_else(||io::Error::other("crash monitor stdout"))?;
    std::thread::spawn(move||{let reader=io::BufReader::new(stdout);for line in reader.lines().map_while(Result::ok){if (related(&line)||dex_loader_marker(&line))&&!line.contains("SpeedBackupNative"){capture_console();}}});
    Ok(Monitor(child))
}
pub fn capture_console() {capture_process(None)}
pub fn capture_process(pid:Option<u32>) {
    if !CAPTURE.lock().unwrap().enqueue(pid){return;}
    std::thread::spawn(move||loop {
        std::thread::sleep(Duration::from_secs(2));
        let pids={let mut state=CAPTURE.lock().unwrap();state.pending=false;state.pids.clone()};
        let dir=Path::new(speedbackup_native_rs::host_path!("/.speedbackup/console/active/crashes"));
        let result=fs::create_dir_all(dir).and_then(|_|collect_from(dir,Path::new("/data/tombstones"),bounded_logcat(),&pids));
        match result{Ok(())=>eprintln!("CRASH_DIAGNOSTICS path={}",dir.display()),Err(e)=>eprintln!("CRASH_DIAGNOSTICS unavailable: {e}")}
        let mut state=CAPTURE.lock().unwrap();
        if !state.pending {state.running=false;state.pids.clear();break;}
    });
}

#[cfg(test)] mod tests {
    use super::*;
    #[test] fn private_tool_alias_crashes_are_collected_without_other_apps() {
        let ours="Cmdline: /data/user/0/io.github.yawasau.speedbackup.webview/files/.speedbackup/tools/cgfreezer daemon /private/socket\nAbort message: broken pipe\n";
        assert!(related(ours));
        assert!(related(&ours.replace("/data/user/0/","/data/data/")));
        assert!(related(&ours.replace("/user/0/","/user/999/")));
        assert!(!related("Cmdline: /data/user/0/other.app/files/.speedbackup/tools/cgfreezer"));
        assert!(!related("Cmdline: /data/local/tmp/cgfreezer"));
        assert!(!related("Cmdline: cgfreezer"));
        assert!(!related("Cmdline: /data/user/0/io.github.yawasau.speedbackup.webview/files/.speedbackup/tools/cgfreezer-other"));
        let event=format!("11-25 22:58:15.000 100 100 F DEBUG: {}",ours.replace("\n","\n11-25 22:58:15.001 100 100 F DEBUG: "));
        assert!(crash_groups(&event,None).contains("broken pipe"));
    }
    #[test] fn dex_loader_requires_project_class_and_splits_reused_pid(){
        let text="11-08 10:00:00.000 123 123 D AndroidRuntime: >>>>>> START\n11-08 10:00:00.001 123 123 E System: Unable to load dex file\n11-08 10:00:00.002 123 123 E appproc: ERROR: could not find class 'com.xayah.dex.RootDaemon'\n11-08 10:00:00.003 999 999 E appproc: ERROR: could not find class 'other.app.Secret'\n11-08 10:00:01.000 123 123 D AndroidRuntime: >>>>>> START\n11-08 10:00:01.001 123 123 E System: OTHER_SECRET\n";
        let out=dex_loader_groups(text);assert!(out.contains("Unable to load dex file")&&out.contains("com.xayah.dex.RootDaemon"));assert!(!out.contains("Secret")&&!out.contains("OTHER_SECRET"));
    }
    #[test] fn reused_pid_does_not_override_other_app_identity(){
        let text="11-08 10:00:00.000 100 100 E AndroidRuntime: Process: other.app, PID: 456\n11-08 10:00:00.001 100 100 E AndroidRuntime: unrelated secret\n";
        assert!(crash_groups(text,Some(456)).is_empty());
    }
    #[test] fn failed_start_archive_contains_failure_and_capture_status(){
        use std::os::unix::fs::DirBuilderExt;
        let base=std::path::PathBuf::from(format!("/data/local/tmp/sb-failure-{}",SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()));
        fs::DirBuilder::new().mode(0o700).create(&base).unwrap();
        let archive=failure_archive_in(&base,"fixture reconnect timeout unix://sb-ui-secret",|dir|{
            collect(dir).unwrap();7
        }).unwrap();
        let list=Command::new("/system/bin/tar").arg("-tf").arg(&archive).output().unwrap();let list=String::from_utf8(list.stdout).unwrap();
        for name in ["failure.log","status.log","logcat-socket-avc.log","kernel-socket-avc.log","snapshot-error.log"]{assert!(list.contains(name),"{list}");}
        let member=list.lines().find(|l|l.ends_with("/failure.log")).unwrap();let data=Command::new("/system/bin/tar").arg("-xOf").arg(&archive).arg(member).output().unwrap();let text=String::from_utf8(data.stdout).unwrap();assert!(text.contains("fixture reconnect timeout"));assert!(!text.contains("sb-ui-secret"));
        assert_eq!(fs::read_dir(&base).unwrap().count(),1);fs::remove_dir_all(base).unwrap();
    }
    #[test] fn socket_audit_excludes_shared_domains_and_other_apps(){
        let lines=[
            "avc: denied { connectto } scontext=u:r:untrusted_app:s0 tcontext=u:r:ksu:s0 tclass=unix_stream_socket unrelated",
            "avc: denied tclass=unix_stream_socket comm=\"speednative\" ours-native",
            "avc: denied tclass=unix_stream_socket scontext=u:r:untrusted_app:s0:c12,c34 ours-app",
            "avc: denied tclass=unix_stream_socket scontext=u:r:untrusted_app:s0:c56,c78 other-app",
            "avc: denied tclass=unix_stream_socket pid=123 ours-dex",
            "avc: denied tclass=unix_stream_socket pid=1234 other-pid",
        ];
        let selected=socket_denials(&lines.join("\n"),&[123],&["u:r:untrusted_app:s0:c12,c34".into()]);
        assert_eq!(selected.lines().count(),3);assert!(!selected.contains("unrelated")&&!selected.contains("other-"));
        assert_eq!(socket_denials(&lines.join("\n"),&[],&[]).lines().count(),1);
    }
    #[test] fn crash_tail_is_independent_of_busy_other_buffers() {
        let crash=logcat_command(&["crash"]);let args=crash.get_args().map(|a|a.to_str().unwrap()).collect::<Vec<_>>();
        assert_eq!(&args[..2], &["-b","crash"]);assert!(!args.contains(&"main")&&!args.contains(&"system"));
        let other=logcat_command(&["system","main"]);let args=other.get_args().map(|a|a.to_str().unwrap()).collect::<Vec<_>>();assert!(!args.contains(&"crash"));
    }
    #[test] fn stderr_and_nonzero_are_not_silent_empty_success() {
        let (text,status)=bounded_capture(Command::new("/system/bin/sh").args(["-c","echo denied >&2; exit 1"])).unwrap();
        assert!(text.is_empty());assert!(status.contains("denied")&&status.contains("complete=false"));
    }
    #[test] fn burst_crashes_preserve_both_pids_and_during_capture_trigger() {
        let mut state=CaptureState::default();assert!(state.enqueue(Some(101)));assert!(!state.enqueue(Some(202)));
        assert_eq!(state.pids,vec![101,202]);state.pending=false;assert!(!state.enqueue(Some(303)));assert!(state.pending);
        let text="11-08 10:00:00.000 10 10 F DEBUG : pid: 101, tid: 101\n11-08 10:00:01.000 20 20 F DEBUG : pid: 202, tid: 202\n11-08 10:00:02.000 30 30 F DEBUG : pid: 404, tid: 404\n";
        let out=crash_groups_many(text,&state.pids);assert!(out.contains("pid: 101")&&out.contains("pid: 202"));assert!(!out.contains("pid: 404"));
    }
    #[test] fn bounded_tombstones_and_unavailable_sources() {
        use std::os::unix::fs::{symlink,PermissionsExt};
        let root=std::env::temp_dir().join(format!("sb-crash-test-{}-{}",std::process::id(),SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap().as_nanos()));
        fs::create_dir_all(root.join("out")).unwrap();fs::create_dir(root.join("tombs")).unwrap();
        for i in 0..6 {fs::write(root.join(format!("tombs/tombstone_{i:02}")),format!("Cmdline: speednative\n{}", "trace\n".repeat(50000))).unwrap();}
        fs::write(root.join("tombs/tombstone_90"),"Cmdline: other.app\nprivate other-app trace").unwrap();
        fs::write(root.join("outside"),"Cmdline: speednative\nsymlink secret").unwrap();symlink(root.join("outside"),root.join("tombs/tombstone_99")).unwrap();
        collect_from(&root.join("out"),&root.join("tombs"),Err(io::Error::new(io::ErrorKind::PermissionDenied,"fixture denied")),&[]).unwrap();
        let files=fs::read_dir(root.join("out")).unwrap().map(|e|e.unwrap().path()).collect::<Vec<_>>();
        assert_eq!(files.iter().filter(|p|p.file_name().unwrap().to_string_lossy().starts_with("native-")).count(),4);
        for p in &files {let text=fs::read_to_string(p).unwrap();assert!(!text.contains("symlink secret")&&!text.contains("private other-app"));assert!(fs::metadata(p).unwrap().len()<=LIMIT+1024);assert_eq!(fs::metadata(p).unwrap().permissions().mode()&0o777,0o600);}
        assert!(fs::read_to_string(root.join("out/status.log")).unwrap().contains("fixture denied"));
        fs::create_dir(root.join("empty")).unwrap();collect_from(&root.join("empty"),&root.join("missing"),Ok((String::new(),"ok".into())),&[]).unwrap();
        assert!(fs::read_to_string(root.join("empty/status.log")).unwrap().contains("tombstones_unavailable"));
        fs::remove_dir_all(root).unwrap();
    }
    #[test] fn completed_output_survives_exit_timeout() {
        let (text,status)=bounded_capture(Command::new("/system/bin/sh").args(["-c","printf retained; exec 1>&-; exec sleep 30"])).unwrap();
        assert_eq!(text,"retained");assert!(status.contains("partial=true"));
    }
    #[test] fn stalled_log_reader_is_bounded() {
        let start=Instant::now();let result=bounded_capture(Command::new("/system/bin/sleep").arg("30"));
        assert_eq!(result.unwrap_err().kind(),io::ErrorKind::TimedOut);assert!(start.elapsed()<Duration::from_secs(5));
    }
    #[test] fn anonymous_runtime_matches_only_observed_pid() {
        assert!(!pid_record("Process: app, PID: 456",Some(45)));

        let text="11-08 10:00:00.000 101 101 F DEBUG : pid: 456, tid: 456, name: app_process\n11-08 10:00:00.001 101 101 F DEBUG : frame\n";
        assert!(crash_groups(text,None).is_empty());assert!(crash_groups(text,Some(456)).contains("frame"));assert!(crash_groups(text,Some(45)).is_empty());
    }
    #[test] fn selects_crash_pid_without_other_app() {
        let text="11-08 10:00:00.000 100 100 F DEBUG : Cmdline: com.xayah.dex.AppListReturn\n11-08 10:00:00.001 100 100 F DEBUG : backtrace frame\n11-08 10:00:00.002 200 200 E AndroidRuntime: Process: other.app, PID: 200\n11-08 10:00:00.003 200 200 E AndroidRuntime: secret\n";
        let out=crash_groups(text,None);assert!(out.contains("backtrace frame"));assert!(!out.contains("secret"));assert!(!out.contains("other.app"));
    }
    #[test] fn filters_unrelated_and_redacts_local_token() {assert!(!related("Cmdline: other.app"));assert!(!crash_groups("unframed other.app",None).contains("other.app"));assert!(!redact("Cmdline: app http://127.0.0.1:123/#secret").contains("secret"));}
    #[test] fn splits_reused_reporter_and_java_anr_events() {
        let text="11-08 10:00:00.000 100 100 F DEBUG : *** *** ***\n11-08 10:00:00.001 100 100 F DEBUG : Cmdline: speednative\n11-08 10:00:00.002 100 100 F DEBUG : ours\n11-08 10:00:01.000 100 100 F DEBUG : *** *** ***\n11-08 10:00:01.001 100 100 F DEBUG : Cmdline: other.app\n11-08 10:00:01.002 100 100 F DEBUG : secret\n11-08 10:00:02.000 200 201 E AndroidRuntime: FATAL EXCEPTION: main\n11-08 10:00:02.001 200 201 E AndroidRuntime: Process: io.github.yawasau.speedbackup.webview, PID: 200\n11-08 10:00:02.002 200 201 E AndroidRuntime: at our.frame\n11-08 10:00:03.000 300 301 E ActivityManager: ANR in io.github.yawasau.speedbackup.webview\n11-08 10:00:03.001 300 301 E ActivityManager: Reason: ours\n11-08 10:00:04.000 300 301 E ActivityManager: ANR in other.app\n11-08 10:00:04.001 300 301 E ActivityManager: Reason: secret\n";
        let text=format!("{text}11-08 10:00:05.000 300 301 E ActivityManager: ANR in io.github.yawasau.speedbackup.webview\n11-08 10:00:06.000 300 301 E ActivityManager: unrelated private error\n11-08 10:00:07.000 300 301 E ActivityManager: Reason: secret after unrelated\n");
        let out=crash_groups(&text,None);assert!(!out.contains("unrelated private"));assert!(out.contains("ours")&&out.contains("our.frame")&&out.contains("FATAL EXCEPTION")&&out.contains("ANR in io.github"));assert!(!out.contains("secret")&&!out.contains("other.app"));
    }
    #[test] fn anr_streaming_finds_speedbackup_section_past_256k_and_caps_output() {
        let mut dump=String::from("----- pid 1000 at 2026-11-27 10:00:00 -----\nCmd line: system_server\n");
        for _ in 0..8000 { dump.push_str("  at com.android.server.OtherFrame(Other.java:123)\n"); }
        dump.push_str("----- end 1000 -----\n");
        assert!(dump.len() > LIMIT as usize);
        dump.push_str("----- pid 2000 at 2026-11-27 10:00:01 -----\nCmd line: io.github.yawasau.speedbackup.webview\n\"main\" prio=5 tid=1 Blocked\n  at io.github.yawasau.speedbackup.webview.NativeApp.run(NativeApp.kt:42)\n----- end 2000 -----\n");
        dump.push_str("----- pid 3000 at 2026-11-27 10:00:02 -----\nCmd line: other.app\n  at other.secret.Frame(Secret.java:1)\n----- end 3000 -----\n");
        let extracted=anr_sections_from_reader(dump.as_bytes(),ANR_SCAN_LIMIT,LIMIT as usize).unwrap();
        assert!(extracted.contains("----- pid 2000"));
        assert!(extracted.contains("NativeApp.run"));
        assert!(!extracted.contains("system_server"));
        assert!(!extracted.contains("other.secret.Frame"));
        let capped=anr_sections_from_reader(dump.as_bytes(),ANR_SCAN_LIMIT,64).unwrap();
        assert!(capped.len()<=64);
    }
}
