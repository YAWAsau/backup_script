//! Read-only estimates from the selected inventory; never open archive contents.
use std::{collections::BTreeMap,fs,io,path::Path};
fn err()->io::Error{io::Error::other("invalid restore summary inventory")}
fn read(path:&Path)->io::Result<String>{
    let meta=fs::symlink_metadata(path)?;
    if !meta.is_file()||meta.len()>64*1024*1024{return Err(err());}
    fs::read_to_string(path)
}
fn entry(name:&str)->Option<&str>{
    if name.ends_with(".apk")&&!name.starts_with('.') {return Some("raw-apk");}
    let stem=super::restore_item::archive_stem(name)?;
    matches!(stem,"apk"|"user"|"user_de"|"data"|"obb"|"media"|"thanox"|"hma").then_some(stem)
}
fn number(v:&serde_json::Value)->Option<u128>{
    let text=v.as_str().map(str::to_owned).unwrap_or_else(||v.to_string());
    super::payload_stats::uint(&text).ok()
}
#[derive(Default,Debug)]
struct Total{apps:usize,archives:usize,unknown:usize,bytes:u128, remaining:Vec<u128>, required:u128}
impl Total{
    fn add(&mut self,n:Option<u128>)->io::Result<()>{
        self.archives+=1;
        match n{Some(n)=>self.bytes=self.bytes.checked_add(n).ok_or_else(err)?,None=>self.unknown+=1};Ok(())
    }
}
fn selected(line:&str,remote:bool)->Option<(String,String,bool)>{
    let mut line=line.trim();if line.is_empty()||line.starts_with(['#','＃']){return None;}
    for p in ["!play","！play"]{if let Some(rest)=line.strip_prefix(p).filter(|r|r.starts_with(char::is_whitespace)){line=rest.trim_start();break;}}
    let mut words=line.split_whitespace();let raw=words.next()?;let pkg=match words.next(){Some(pkg)=>pkg,None if remote=>"",None=>return None};
    let no_data=raw.starts_with(['!','！'])||raw.ends_with(['!','！'])||pkg=="bin.mt.plus";
    let name=raw.replace(['!','！'],"");
    Some((super::restore_catalog::safe_name(&name,pkg),pkg.into(),no_data))
}
fn compute(a:&[String])->io::Result<Total>{
    // root, selected, local/remote, remote files, size TSV, remote prefix,
    // single directory 0/1, installed-package list or -, skip installed data 0/1
    let guarded=a.len()==13;
    if (!guarded && a.len()!=9)||!matches!(a[2].as_str(),"local"|"remote")||!matches!(a[6].as_str(),"0"|"1")||!matches!(a[8].as_str(),"0"|"1"){return Err(err());}
    let remote=a[2]=="remote";let root=Path::new(&a[0]);
    if !fs::symlink_metadata(root)?.is_dir(){return Err(err());}
    let installed=if a[7]=="-"{String::new()}else{read(Path::new(&a[7]))?};
    let normalize=|s:&str|s.strip_prefix(&(a[5].clone()+"/")).unwrap_or(s).to_owned();
    let mut sizes=BTreeMap::new();
    if remote&&a[4]!="-"{for line in read(Path::new(&a[4]))?.lines(){
        let (key,value)=line.split_once('\t').ok_or_else(err)?;let n=super::payload_stats::uint(value)?;
        if sizes.insert(normalize(key),n).is_some_and(|old|old!=n){return Err(err());}
    }}
    let files=if remote&&a[3]!="-"{Some(read(Path::new(&a[3]))?)}else{None};
    let mut index:BTreeMap<String,Vec<(String,Option<u128>)>>=BTreeMap::new();
    if let Some(files)=&files{for line in files.lines(){
        let rel=normalize(line);if let Some((folder,file))=rel.split_once('/'){
            if !file.contains('/')&&entry(file).is_some(){index.entry(folder.into()).or_default().push((file.into(),sizes.get(&rel).copied()));}
        }
    }}
    let mut total=Total::default();
    for line in read(Path::new(&a[1]))?.lines(){
        let Some((name,pkg,mut no_data))=selected(line,remote) else{continue;};total.apps+=1;
        if guarded { total.remaining.push(total.required); }
        let folder=if a[6]=="1"{root.to_path_buf()}else{root.join(&name)};
        if !fs::symlink_metadata(&folder).is_ok_and(|m|m.is_dir()){if guarded { return Err(err()); } total.unknown+=1;continue;}
        if remote && files.is_none() { if guarded { return Err(err()); } total.unknown+=1; continue; }
        // Remote sizes come from the inventory. Only a full, name-only row
        // needs package metadata for the MT Manager and installed-app rules.
        let doc:Option<serde_json::Value>=if guarded || !remote || (pkg.is_empty() && !no_data) {
            read(&folder.join("app_details.json")).ok().and_then(|s|serde_json::from_str(&s).ok())
        } else { None };
        let package=if pkg.is_empty(){
            doc.as_ref().and_then(|v|v.as_object()) .and_then(|obj|obj.values().find_map(|v|v.get("PackageName")?.as_str())).unwrap_or("")
        }else{&pkg};
        no_data|=package=="bin.mt.plus"||(!package.is_empty()&&a[8]=="1"&&installed.lines().any(|p|p==package));
        let payloads=if remote{
            index.get(&name).cloned().unwrap_or_default()
        }else{
            let mut rows=Vec::new();for child in fs::read_dir(&folder)?{
                let child=child?;let file=child.file_name().into_string().map_err(|_|err())?;
                if entry(&file).is_some(){let ty=child.file_type()?;rows.push((file,if ty.is_file(){Some(child.metadata()?.len() as u128)}else{None}));}
            }rows
        };
        if guarded && payloads.is_empty() && remote { return Err(io::Error::other("missing remote payload inventory")); }
        for (file,stored) in payloads{
            let kind=entry(&file).ok_or_else(err)?;
            if no_data&&!matches!(kind,"apk"|"raw-apk"){continue;}
            let bytes=if remote||kind=="raw-apk"{stored}else{
                doc.as_ref().and_then(|d|{
                    let object=if kind=="apk"{d.as_object()?.values().find(|v|v.get("PackageName").is_some())?}else{d.get(kind)?};
                    number(object.get("archive_input_bytes")?)
                }).filter(|_|stored.is_some())
            };
            if guarded {
                let expanded=if kind=="raw-apk" {stored} else {
                    let item=doc.as_ref().and_then(|d| if kind=="apk" {
                        {
                            let mut items=d.as_object()?.values().filter(|v|v.get("PackageName").and_then(|p|p.as_str())==Some(package));
                            let item=items.next()?;
                            if items.next().is_some(){None}else{Some(item)}
                        }
                    } else { d.get(kind) });
                    item.and_then(|v| expanded_size(v,kind=="apk"))
                        .or_else(|| if file.ends_with(".tar") {stored} else {None})
                }.ok_or_else(err)?;
                total.required=total.required.checked_add(expanded).ok_or_else(err)?;
            }
            total.add(bytes)?;
        }
    }
    Ok(total)
}
fn expanded_size(item:&serde_json::Value,apk:bool)->Option<u128>{
    ["archive_input_bytes",if apk {"apk_size"} else {"Size"}].iter()
        .filter_map(|key| number(item.get(*key)?)).max()
}

pub(super) fn available(path:&Path)->io::Result<u128>{
    use std::os::unix::ffi::OsStrExt;
    let path=std::ffi::CString::new(path.as_os_str().as_bytes())?;
    let mut vfs=super::StatVfs::default();
    if unsafe { super::statvfs(path.as_ptr(), &mut vfs) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let block=if vfs.f_frsize==0 {vfs.f_bsize} else {vfs.f_frsize};
    if block==0 {return Err(err());}
    Ok(u128::from(vfs.f_bavail)*u128::from(block))
}

fn media_destination(source:&str,user:&str)->io::Result<std::path::PathBuf>{
    let path=Path::new(source);
    if !path.is_absolute() || path.components().any(|p|p==std::path::Component::ParentDir) {return Err(err());}
    let tail=if let Some(t)=source.strip_prefix("/sdcard/").or_else(||source.strip_prefix("/storage/self/primary/")) {Some(t)}
    else if let Some(t)=source.strip_prefix("/storage/emulated/").or_else(||source.strip_prefix("/data/media/"))
        .or_else(||source.starts_with("/mnt/").then(||source.split_once("/emulated/").map(|p|p.1)).flatten()) {
        let (uid,t)=t.split_once('/').ok_or_else(err)?;
        if !uid.bytes().all(|c|c.is_ascii_digit()) {return Err(err());} Some(t)
    } else {None};
    Ok(match tail {Some(t)=>Path::new("/data/media").join(user).join(t.trim_start_matches('/')),None=>path.into()})
}

fn capacity(args:&[String])->io::Result<()>{
    use std::os::unix::fs::MetadataExt;
    let t=compute(args)?;
    let data=Path::new(&args[9]);
    let device=fs::metadata(data)?.dev();
    let mut volumes=BTreeMap::from([(device,(data.to_path_buf(),t.required))]);
    if args[10]!="-" {
        if args[11].is_empty() || !args[11].bytes().all(|b|b.is_ascii_digit()){return Err(err());}
        let doc:serde_json::Value=serde_json::from_str(&read(&Path::new(&args[0]).join("Media/app_details.json"))?)?;
        for file in read(Path::new(&args[10]))?.lines().map(str::trim).filter(|l|!l.is_empty()&&!l.starts_with(['#','＃'])) {
            let key=super::restore_item::archive_stem(file).ok_or_else(err)?;
            if file.contains('/') { return Err(err()); }
            let item=doc.get(key).ok_or_else(err)?;
            let destination=media_destination(item["path"].as_str().ok_or_else(err)?,&args[11])?;
            let mut target=destination.as_path();
            let dev=loop {match fs::metadata(target) {
                Ok(m)=>break m.dev(),Err(e) if e.kind()==io::ErrorKind::NotFound=>target=target.parent().ok_or_else(err)?,
                Err(e)=>return Err(e)
            }};
            let (_,sum)=volumes.entry(dev).or_insert((target.to_owned(),0));
            *sum=sum.checked_add(expanded_size(item,false).ok_or_else(err)?).ok_or_else(err)?;
        }
    }
    for (path,need) in volumes.values(){
        let free=available(path)?;
        if *need>free {println!("BLOCKED {need} {free}");return Ok(());}
    }
    // Media runs after every app. Its same-volume requirement must remain
    // reserved until the final app completes.
    let total=volumes[&device].1;
    let mut rows=String::new();
    for before in t.remaining {use std::fmt::Write; writeln!(rows,"{}",total-before).unwrap();}
    fs::write(&args[12],rows)?;
    println!("RESTORE_SUMMARY_1 {} {} {} {}",t.apps,t.archives,t.bytes,t.unknown);
    Ok(())
}

pub fn command(args:&[String])->i32{
    if args.len()==13 {
        return match capacity(args) {
            Ok(())=>0,Err(e)=>{eprintln!("restore capacity unavailable: {e}");3}
        };
    }
    match compute(args){Ok(t)=>{println!("RESTORE_SUMMARY_1 {} {} {} {}",t.apps,t.archives,t.bytes,t.unknown);0},Err(e)=>{eprintln!("RESTORE_SUMMARY unavailable={e}");3}}
}
#[cfg(test)]mod tests{
    use super::*;
    #[test]fn markers_and_unknown(){
        assert_eq!(selected(" !play !照片！ a.b note",false),Some(("照片".into(),"a.b".into(),true)));
        assert!(selected("＃disabled a.b",false).is_none());
        assert_eq!(entry("user.tar.zst"),Some("user"));assert!(entry("../user.tar").is_none());
        let mut t=Total::default();t.add(Some(u64::MAX as u128)).unwrap();t.add(None).unwrap();
        assert_eq!(t.bytes,u64::MAX as u128);assert_eq!(t.unknown,1);
        assert!(number(&serde_json::json!("1.5 GB")).is_none());
    }
    #[test]fn local_remote_selection_and_legacy_unknown(){
        let base=if cfg!(target_os="android"){std::path::PathBuf::from("/data/local/tmp")}else{std::env::temp_dir()};
        let root=base.join(format!("sb-summary-test-{}-{}",std::process::id(),std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
        fs::create_dir(&root).unwrap();fs::create_dir(root.join("App")).unwrap();
        fs::write(root.join("App/app_details.json"),r#"{"App":{"PackageName":"a.b","archive_input_bytes":"1024"},"user":{"archive_input_bytes":"18446744073709551615"}}"#).unwrap();
        for file in ["apk.tar.zst","user.tar.zst","data.tar.zst"]{fs::write(root.join("App").join(file),b"not archive content").unwrap();}
        fs::write(root.join("selection"),"App a.b\n#Other c.d\n").unwrap();
        let mut a=vec![root.to_str().unwrap().into(),root.join("selection").to_str().unwrap().into(),"local".into(),"-".into(),"-".into(),"Backup".into(),"0".into(),"-".into(),"0".into()];
        let t=compute(&a).unwrap();assert_eq!((t.apps,t.archives,t.unknown,t.bytes),(1,3,1,u64::MAX as u128+1024));
        fs::write(root.join("selection"),"!play !App a.b\n").unwrap();
        let t=compute(&a).unwrap();assert_eq!((t.archives,t.unknown,t.bytes),(1,0,1024));
        fs::write(root.join("files"),"Backup/App/apk.tar.zst\nBackup/App/user.tar.zst\nOther/apk.tar\n").unwrap();
        fs::write(root.join("sizes"),"App/apk.tar.zst\t25\nApp/user.tar.zst\t50\n").unwrap();
        a[2]="remote".into();a[3]=root.join("files").to_str().unwrap().into();a[4]=root.join("sizes").to_str().unwrap().into();
        assert_eq!(compute(&a).unwrap().bytes,25);
        fs::write(root.join("selection"),"App\n").unwrap();
        assert_eq!(compute(&a).unwrap().bytes,75);
        fs::write(root.join("installed"),"a.b\n").unwrap();
        a[7]=root.join("installed").to_str().unwrap().into();a[8]="1".into();
        assert_eq!(compute(&a).unwrap().bytes,25);
        fs::write(root.join("selection"),"App other.package\n").unwrap();
        assert_eq!(compute(&a).unwrap().bytes,75);
        fs::write(root.join("selection"),"App\n").unwrap();
        fs::write(root.join("App/app_details.json"),r#"{"App":{"PackageName":"bin.mt.plus"}}"#).unwrap();
        a[8]="0".into();
        assert_eq!(compute(&a).unwrap().bytes,25);
        fs::write(root.join("App/app_details.json"),"{").unwrap();
        assert_eq!(compute(&a).unwrap().bytes,75);
        fs::write(root.join("selection"),"!App\n").unwrap();
        a[4]="-".into();let t=compute(&a).unwrap();assert_eq!((t.bytes,t.unknown),(0,1));
        a[3]="-".into();assert_eq!(compute(&a).unwrap().unknown,1);
        fs::remove_dir_all(root).unwrap();
    }
}
