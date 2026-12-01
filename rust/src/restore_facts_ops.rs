//! Fast, zero-fork-overhead restore post-install facts refresh and package compare map builder.
use std::collections::{BTreeSet, HashMap, HashSet};
use std::fs;
use std::io::{self, Write};
use std::path::Path;

fn all_digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}

fn atomic_write(path: &Path, content: &str) -> io::Result<()> {
    let parent = path.parent().unwrap_or_else(|| Path::new("."));
    let fname = path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("tmp");
    let tmp = parent.join(format!(".{fname}.sb_tmp.{}", std::process::id()));
    let write_res = (|| -> io::Result<()> {
        let mut f = fs::File::create(&tmp)?;
        f.write_all(content.as_bytes())?;
        Ok(())
    })();
    if let Err(e) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    Ok(())
}

/// Preserves first-seen key order while keeping the last value per key (matches legacy awk `seen[$1]=$0`).
fn update_kv_dedup(path: &Path, updates: &[(String, String)]) -> io::Result<()> {
    let mut order: Vec<String> = Vec::new();
    let mut seen: HashMap<String, String> = HashMap::new();
    if let Ok(existing) = fs::read_to_string(path) {
        for raw in existing.lines() {
            let line = raw.trim_end_matches('\r');
            let mut parts = line.split('\t');
            let k = parts.next().unwrap_or("");
            if parts.next().is_some() {
                if !seen.contains_key(k) {
                    order.push(k.to_string());
                }
                seen.insert(k.to_string(), line.to_string());
            }
        }
    }
    for (k, v) in updates {
        if !seen.contains_key(k) {
            order.push(k.clone());
        }
        seen.insert(k.clone(), format!("{k}\t{v}"));
    }
    let mut out = String::with_capacity(order.len() * 32);
    for k in &order {
        if let Some(line) = seen.get(k) {
            out.push_str(line);
            out.push('\n');
        }
    }
    atomic_write(path, &out)
}

/// Subcommand: `restore-post-install-refresh <pkg> <facts_tsv> <installed_pkgs> <pkg_uid> <pkg_ver>`
/// Replaces 8 awk + sort + cut + 2 mv forks per installed app with a single native pass.
pub fn cmd_post_install_refresh(args: &[String]) -> i32 {
    if args.len() != 5 {
        eprintln!("Usage: restore-post-install-refresh PKG FACTS_TSV INSTALLED_PKGS PKG_UID PKG_VER");
        return 2;
    }
    let pkg = &args[0];
    let facts_path = Path::new(&args[1]);
    let installed_path = Path::new(&args[2]);
    let uid_path = Path::new(&args[3]);
    let ver_path = Path::new(&args[4]);

    let facts_raw = match fs::read_to_string(facts_path) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("restore-post-install-refresh read facts failed: {e}");
            return 1;
        }
    };

    let mut ok = false;
    let mut installed_add: Vec<String> = Vec::new();
    let mut uid_updates: Vec<(String, String)> = Vec::new();
    let mut ver_updates: Vec<(String, String)> = Vec::new();
    let mut matched_row: Option<(String, String, String, String, String, String, String, String)> =
        None;

    for raw in facts_raw.lines() {
        let line = raw.trim_end_matches('\r');
        let cols: Vec<&str> = line.split('\t').collect();
        let c0 = cols.first().copied().unwrap_or("");
        let c1 = cols.get(1).copied().unwrap_or("");
        let c2 = cols.get(2).copied().unwrap_or("");
        let c3 = cols.get(3).copied().unwrap_or("");
        let c4 = cols.get(4).copied().unwrap_or("");

        if c0 == "OK" && c2 == "true" && !c1.is_empty() {
            if c1 == pkg {
                ok = true;
            }
            installed_add.push(c1.to_string());
            if all_digits(c3) {
                uid_updates.push((c1.to_string(), c3.to_string()));
            }
            if all_digits(c4) {
                ver_updates.push((c1.to_string(), c4.to_string()));
            }
        }
        if matched_row.is_none() && c1 == pkg {
            let ud = cols.get(18).copied().unwrap_or("").to_string();
            let de = cols.get(19).copied().unwrap_or("").to_string();
            let why = cols.get(20).copied().unwrap_or("").to_string();
            let flat: String = line.chars().take(500).collect();
            matched_row = Some((
                c0.to_string(),
                c2.to_string(),
                c3.to_string(),
                c4.to_string(),
                ud,
                de,
                why,
                flat,
            ));
        }
    }

    // Update .installed_pkgs (sorted unique)
    let mut installed_set: BTreeSet<String> = BTreeSet::new();
    if let Ok(existing) = fs::read_to_string(installed_path) {
        for raw in existing.lines() {
            let l = raw.trim_end_matches('\r');
            if !l.is_empty() {
                installed_set.insert(l.to_string());
            }
        }
    }
    for p in installed_add {
        installed_set.insert(p);
    }
    let mut installed_out = String::with_capacity(installed_set.len() * 28);
    for p in &installed_set {
        installed_out.push_str(p);
        installed_out.push('\n');
    }
    if let Err(e) = atomic_write(installed_path, &installed_out) {
        eprintln!("restore-post-install-refresh write installed failed: {e}");
        return 1;
    }

    if let Err(e) = update_kv_dedup(uid_path, &uid_updates) {
        eprintln!("restore-post-install-refresh write pkg_uid failed: {e}");
        return 1;
    }
    if let Err(e) = update_kv_dedup(ver_path, &ver_updates) {
        eprintln!("restore-post-install-refresh write pkg_ver failed: {e}");
        return 1;
    }

    let ok_flag = if ok { "1" } else { "0" };
    // Use ASCII Unit Separator (0x1F, non-whitespace) so POSIX/mksh `IFS=... read` never collapses empty fields.
    if let Some((status, inst, uid, ver, ud, de, why, flat)) = matched_row {
        println!(
            "{ok_flag}\x1f{status}\x1f{inst}\x1f{uid}\x1f{ver}\x1f{ud}\x1f{de}\x1f{why}\x1f{}",
            flat.replace('\x1f', " ")
        );
    } else {
        println!("{ok_flag}\x1f\x1f\x1f\x1f\x1f\x1f\x1f\x1f");
    }
    0
}

fn has_remote(rf: &HashSet<String>, label: &str, stem: &str) -> bool {
    rf.contains(&format!("{label}/{stem}.tar.zst")) || rf.contains(&format!("{label}/{stem}.tar"))
}

fn is_pos_int(s: &str) -> bool {
    all_digits(s) && s.parse::<u128>().is_ok_and(|v| v > 0)
}

fn parse_u128(s: &str) -> Option<u128> {
    if all_digits(s) {
        s.parse::<u128>().ok()
    } else {
        None
    }
}

fn role_hint(pkg: &str, label: &str) -> &'static str {
    if pkg == "com.android.launcher3" || label.contains("Launcher") || label.contains("桌面") {
        "default_home_or_launcher"
    } else if pkg == "com.google.android.inputmethod.latin"
        || label.contains("Gboard")
        || label.contains("鍵盤")
        || label.contains("键盘")
        || label.contains("输入法")
        || label.contains("輸入法")
    {
        "default_ime_candidate"
    } else if pkg == "com.google.android.dialer"
        || label.contains("電話")
        || label.contains("电话")
        || label.contains("拨号")
        || label.contains("撥號")
        || label.contains("Dialer")
    {
        "default_dialer_candidate"
    } else {
        "normal"
    }
}

struct FactRow {
    inst: String,
    uid: String,
    ver: String,
    enabled: String,
    sys_flag: String,
    upd: String,
    src: String,
    data_dir: String,
    de_dir: String,
}

/// Subcommand: `restore-package-compare <facts_tsv> <summary_tsv> <remote_files> <propfind_raw> <out_tsv> <summary_out> <remote_out>`
/// Replaces 14 awk + 2 sort forks in `_restore_package_compare_build` with a single native pass.
pub fn cmd_package_compare(args: &[String]) -> i32 {
    if args.len() != 7 {
        eprintln!("Usage: restore-package-compare FACTS SUMMARY REMOTE_FILES PROPFIND_RAW OUT_TSV SUMMARY_OUT REMOTE_OUT");
        return 2;
    }
    let facts_path = Path::new(&args[0]);
    let summary_path = Path::new(&args[1]);
    let remote_files_path = if args[2] == "-" { None } else { Some(Path::new(&args[2])) };
    let propfind_path = if args[3] == "-" { None } else { Some(Path::new(&args[3])) };
    let out_path = Path::new(&args[4]);
    let summary_out_path = Path::new(&args[5]);
    let remote_out_path = Path::new(&args[6]);

    let summary_raw = match fs::read_to_string(summary_path) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("restore-package-compare read summary failed: {e}");
            return 1;
        }
    };
    let facts_raw = match fs::read_to_string(facts_path) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("restore-package-compare read facts failed: {e}");
            return 1;
        }
    };

    // Build sorted 7-column meta rows matching `awk ... | LC_ALL=C sort`
    let mut meta_lines: Vec<String> = Vec::new();
    for raw in summary_raw.lines() {
        let cols: Vec<&str> = raw.split('\t').collect();
        if cols.len() >= 7 && !cols[1].is_empty() {
            let c0 = cols[0].replace('\r', " ");
            let c6 = cols[6].trim_end_matches('\r');
            meta_lines.push(format!(
                "{}\t{}\t{}\t{}\t{}\t{}\t{}",
                c0, cols[1], cols[2], cols[3], cols[4], cols[5], c6
            ));
        }
    }
    if meta_lines.is_empty() {
        return 1;
    }
    meta_lines.sort();

    // Collect deduplicated remote paths
    let mut remote_sorted: BTreeSet<String> = BTreeSet::new();
    if let Some(p) = remote_files_path {
        if let Ok(s) = fs::read_to_string(p) {
            for raw in s.lines() {
                let cleaned = raw.replace('\r', "");
                if cleaned.split_whitespace().next().is_some() {
                    remote_sorted.insert(cleaned);
                }
            }
        }
    }
    if let Some(p) = propfind_path {
        if let Ok(s) = fs::read_to_string(p) {
            for raw in s.lines() {
                let cols: Vec<&str> = raw.split('\t').collect();
                if cols.first().copied() == Some("APP_PAYLOAD") {
                    if let Some(c1) = cols.get(1) {
                        let cleaned = c1.replace('\r', "");
                        if !cleaned.is_empty() {
                            remote_sorted.insert(cleaned);
                        }
                    }
                }
            }
        }
    }

    let mut remote_out_buf = String::new();
    let mut rf: HashSet<String> = HashSet::new();
    for line in &remote_sorted {
        remote_out_buf.push_str(line);
        remote_out_buf.push('\n');
        let mut rr = line.as_str();
        let mut split_tab = rr.split('\t');
        let _ = split_tab.next();
        if let Some(second) = split_tab.next() {
            if !second.is_empty() {
                rr = second;
            }
        }
        rf.insert(rr.to_string());
        let segs: Vec<&str> = rr.split('/').collect();
        if segs.len() >= 2 {
            rf.insert(format!("{}/{}", segs[segs.len() - 2], segs[segs.len() - 1]));
        }
    }
    if let Err(e) = atomic_write(remote_out_path, &remote_out_buf) {
        eprintln!("restore-package-compare write remote_out failed: {e}");
        return 1;
    }

    // Parse facts_tsv keyed by package name (cols[1])
    let mut facts: HashMap<String, FactRow> = HashMap::new();
    for raw in facts_raw.lines() {
        let line = raw.trim_end_matches('\r');
        let cols: Vec<&str> = line.split('\t').collect();
        let c0 = cols.first().copied().unwrap_or("");
        if c0.starts_with('#') {
            continue;
        }
        let pkg = cols.get(1).copied().unwrap_or("");
        if pkg.is_empty() {
            continue;
        }
        facts.insert(
            pkg.to_string(),
            FactRow {
                inst: cols.get(2).copied().unwrap_or("").to_string(),
                uid: cols.get(3).copied().unwrap_or("").to_string(),
                ver: cols.get(4).copied().unwrap_or("").to_string(),
                enabled: cols.get(6).copied().unwrap_or("").to_string(),
                sys_flag: cols.get(7).copied().unwrap_or("").to_string(),
                upd: cols.get(8).copied().unwrap_or("").to_string(),
                src: cols.get(12).copied().unwrap_or("").to_string(),
                data_dir: cols.get(16).copied().unwrap_or("").to_string(),
                de_dir: cols.get(17).copied().unwrap_or("").to_string(),
            },
        );
    }

    let mut out_buf = String::with_capacity(meta_lines.len() * 192 + 256);
    out_buf.push_str("idx\tlabel\tpackage\tremoteVersion\tlocalInstalled\tlocalVersion\tlocalUid\tlocalEnabled\tlocalSystem\tlocalUpdatedSystem\tlocalSourceDir\tlocalDataDir\tlocalDeDataDir\tremoteHasApk\tremoteHasUser\tremoteHasUserDe\tremoteHasData\tremoteHasObb\tremoteExpectUser\tremoteExpectUserDe\tremoteExpectData\tremoteExpectObb\troleHint\tcompareStatus\tapkAction\tapkReason\n");

    let mut total = 0usize;
    let mut installed = 0usize;
    let mut missing = 0usize;
    let mut remote_newer = 0usize;
    let mut local_newer = 0usize;
    let mut same_or_unknown = 0usize;
    let mut payload_missing = 0usize;
    let mut system_or_updated = 0usize;
    let mut default_home_hints = 0usize;
    let mut default_ime_hints = 0usize;

    for (i, line) in meta_lines.iter().enumerate() {
        let cols: Vec<&str> = line.split('\t').collect();
        let idx = i + 1;
        let label = cols[0].replace(['\t', '\r', '\n'], " ");
        let pkg = cols[1];
        let rver = cols[2];
        let exp_user = is_pos_int(cols[3]);
        let exp_user_de = is_pos_int(cols[4]);
        let exp_data = is_pos_int(cols[5]);
        let exp_obb = is_pos_int(cols[6]);

        let f = facts.get(pkg);
        let li = f.map(|x| x.inst.as_str()).filter(|s| !s.is_empty()).unwrap_or("false");
        let lv = f.map(|x| x.ver.as_str()).unwrap_or("");
        let luid = f.map(|x| x.uid.as_str()).unwrap_or("");
        let len = f.map(|x| x.enabled.as_str()).unwrap_or("");
        let lsys = f.map(|x| x.sys_flag.as_str()).filter(|s| !s.is_empty()).unwrap_or("false");
        let lupd = f.map(|x| x.upd.as_str()).filter(|s| !s.is_empty()).unwrap_or("false");
        let lsrc = f.map(|x| x.src.as_str()).unwrap_or("");
        let ldata = f.map(|x| x.data_dir.as_str()).unwrap_or("");
        let lde = f.map(|x| x.de_dir.as_str()).unwrap_or("");

        let apk = has_remote(&rf, &label, "apk");
        let user = has_remote(&rf, &label, "user");
        let userde = has_remote(&rf, &label, "user_de");
        let datahas = has_remote(&rf, &label, "data");
        let obb = has_remote(&rf, &label, "obb");

        let role = role_hint(pkg, &label);
        let rv_num = parse_u128(rver);
        let lv_num = parse_u128(lv);

        let mut cmp = if li != "true" {
            String::from("local_missing")
        } else if let (Some(rn), Some(ln)) = (rv_num, lv_num) {
            if rn > ln {
                String::from("remote_newer")
            } else if ln > rn {
                String::from("local_newer")
            } else {
                String::from("same_or_unknown")
            }
        } else {
            String::from("same_or_unknown")
        };
        if !apk {
            cmp.push_str("+remote_apk_missing");
        }

        let (apk_action, apk_reason) = if !apk {
            ("missing", "remote_apk_missing")
        } else if li != "true" {
            ("install", "not_installed")
        } else if let (Some(rn), Some(ln)) = (rv_num, lv_num) {
            if rn > ln {
                ("install", "remote_newer")
            } else if ln > rn {
                ("skip_newer_local", "local_newer")
            } else {
                ("skip_same_version", "installed_version_sufficient")
            }
        } else {
            ("skip_installed_uncomparable", "installed_backup_version_uncomparable")
        };

        if exp_user && !user {
            cmp.push_str("+remote_user_missing");
        }
        if exp_user_de && !userde {
            cmp.push_str("+remote_user_de_missing");
        }
        if exp_data && !datahas {
            cmp.push_str("+remote_data_missing");
        }
        if exp_obb && !obb {
            cmp.push_str("+remote_obb_missing");
        }

        total += 1;
        if li == "true" {
            installed += 1;
        } else {
            missing += 1;
        }
        if cmp.contains("remote_newer") {
            remote_newer += 1;
        }
        if cmp.contains("local_newer") {
            local_newer += 1;
        }
        if cmp.contains("same_or_unknown") {
            same_or_unknown += 1;
        }
        if cmp.contains("remote_") && cmp.contains("_missing") {
            payload_missing += 1;
        }
        if lsys == "true" || lupd == "true" {
            system_or_updated += 1;
        }
        if role.contains("launcher") {
            default_home_hints += 1;
        }
        if role.contains("ime") {
            default_ime_hints += 1;
        }

        let b = |v: bool| if v { "true" } else { "false" };
        out_buf.push_str(&format!(
            "{idx}\t{label}\t{pkg}\t{rver}\t{li}\t{lv}\t{luid}\t{len}\t{lsys}\t{lupd}\t{lsrc}\t{ldata}\t{lde}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{role}\t{cmp}\t{apk_action}\t{apk_reason}\n",
            b(apk), b(user), b(userde), b(datahas), b(obb),
            b(exp_user), b(exp_user_de), b(exp_data), b(exp_obb)
        ));
    }

    if let Err(e) = atomic_write(out_path, &out_buf) {
        eprintln!("restore-package-compare write out failed: {e}");
        return 1;
    }

    let summary_text = format!(
        "total={total}\ninstalled={installed}\nmissing={missing}\nremoteNewer={remote_newer}\nlocalNewer={local_newer}\nsameOrUnknown={same_or_unknown}\npayloadMissing={payload_missing}\nsystemOrUpdated={system_or_updated}\ndefaultHomeHints={default_home_hints}\ndefaultImeHints={default_ime_hints}\n"
    );
    let _ = atomic_write(summary_out_path, &summary_text);

    println!(
        "{total}\t{installed}\t{missing}\t{remote_newer}\t{local_newer}\t{payload_missing}\t{system_or_updated}\t{default_home_hints}\t{default_ime_hints}"
    );
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp_dir(tag: &str) -> std::path::PathBuf {
        let base = if cfg!(target_os = "android") {
            std::path::PathBuf::from("/data/local/tmp")
        } else {
            std::env::temp_dir()
        };
        let dir = base.join(format!(
            "sb-{tag}-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn post_install_refresh_updates_caches_atomically() {
        let d = tmp_dir("post-inst");
        let facts = d.join("facts.tsv");
        let inst = d.join("installed");
        let uid = d.join("uid");
        let ver = d.join("ver");

        fs::write(&inst, "com.old.app\ncom.new.app\n").unwrap();
        fs::write(&uid, "com.old.app\t10001\ncom.new.app\t10002\n").unwrap();
        fs::write(&ver, "com.old.app\t10\ncom.new.app\t20\n").unwrap();

        let mut cols = vec![""; 21];
        cols[0] = "OK";
        cols[1] = "com.new.app";
        cols[2] = "true";
        cols[3] = "10555";
        cols[4] = "99";
        cols[18] = "true";
        cols[19] = "false";
        cols[20] = "fresh";
        fs::write(&facts, format!("{}\n", cols.join("\t"))).unwrap();

        let rc = cmd_post_install_refresh(&[
            "com.new.app".into(),
            facts.to_string_lossy().into(),
            inst.to_string_lossy().into(),
            uid.to_string_lossy().into(),
            ver.to_string_lossy().into(),
        ]);
        assert_eq!(rc, 0);
        assert_eq!(fs::read_to_string(&inst).unwrap(), "com.new.app\ncom.old.app\n");
        assert_eq!(fs::read_to_string(&uid).unwrap(), "com.old.app\t10001\ncom.new.app\t10555\n");
        assert_eq!(fs::read_to_string(&ver).unwrap(), "com.old.app\t10\ncom.new.app\t99\n");
        fs::remove_dir_all(&d).unwrap();
    }

    #[test]
    fn package_compare_builds_exact_schema_and_summary() {
        let d = tmp_dir("pkg-cmp");
        let facts = d.join("facts.tsv");
        let summary = d.join("summary.tsv");
        let remote = d.join("remote.txt");
        let out = d.join("out.tsv");
        let sum_out = d.join("summary.txt");
        let rem_out = d.join("remote_out.tsv");

        let mut fcols = vec![""; 21];
        fcols[0] = "OK";
        fcols[1] = "com.example.a";
        fcols[2] = "true";
        fcols[3] = "10123";
        fcols[4] = "10";
        fcols[6] = "true";
        fcols[7] = "false";
        fcols[8] = "false";
        fcols[12] = "/data/app/a";
        fcols[16] = "/data/user/0/com.example.a";
        fcols[17] = "/data/user_de/0/com.example.a";
        fs::write(&facts, format!("{}\n", fcols.join("\t"))).unwrap();

        fs::write(
            &summary,
            "AppA\tcom.example.a\t20\t1024\t0\t0\t0\t0\t1\nGboard\tcom.google.android.inputmethod.latin\t5\t0\t0\t0\t0\t0\t1\n",
        )
        .unwrap();
        fs::write(&remote, "Backup/AppA/apk.tar.zst\nBackup/AppA/user.tar.zst\n").unwrap();

        let rc = cmd_package_compare(&[
            facts.to_string_lossy().into(),
            summary.to_string_lossy().into(),
            remote.to_string_lossy().into(),
            "-".into(),
            out.to_string_lossy().into(),
            sum_out.to_string_lossy().into(),
            rem_out.to_string_lossy().into(),
        ]);
        assert_eq!(rc, 0);
        let out_text = fs::read_to_string(&out).unwrap();
        assert!(out_text.contains("AppA\tcom.example.a\t20\ttrue\t10\t10123"));
        assert!(out_text.contains("\tremote_newer\tinstall\tremote_newer\n"));
        assert!(out_text.contains("\tdefault_ime_candidate\tlocal_missing+remote_apk_missing\tmissing\tremote_apk_missing\n"));
        let sum_text = fs::read_to_string(&sum_out).unwrap();
        assert!(sum_text.contains("total=2\ninstalled=1\nmissing=1\nremoteNewer=1\n"));
        assert!(sum_text.contains("defaultImeHints=1\n"));
        fs::remove_dir_all(&d).unwrap();
    }
}
