//! Shared literal configuration loader (JSON + legacy .conf) and guarded atomic publication.
use std::{
    fs::{self, OpenOptions},
    io,
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::Path,
};
use super::web_settings::Field;

const KNOWN: &str = "Background_apps_ignore|Backup_Mode|Backup_suffix|Compression_method|Custom_path|Output_path|Shell_LANG|Zstd_level|Zstd_size_hint|Zstd_small_max_bytes|Zstd_small_threads|Zstd_threads|backup_calllogs|backup_location|backup_media|backup_messages|blacklist|blacklist_mode|list_location|local_parallel_apps|low_battery_mode|media_recovery|mount_point|notification_enable|pc_auto_shutdown|recovery_mode|remote_keep_local|remote_stream|remote_address_mode|remote_smb_identity|remote_webdav_identity|remote_type|remote_upload_per_app|restore_allow_low_target_sdk|restore_calllogs|restore_messages|rgb_a|rgb_b|rgb_c|setDisplayPowerMode|smb_remote_pass|smb_remote_user|smb_url|system|user|webdav_remote_pass|webdav_remote_user|webdav_url|whitelist";

pub fn assignments(text: &str, only: &str) -> io::Result<String> {
    Ok(quoted_assignments(&super::web_settings::parse_runtime(text)?, only))
}

pub(super) fn quoted_assignments(fields: &[Field], only: &str) -> String {
    let mut map = std::collections::BTreeMap::new();
    for f in fields {
        if !KNOWN.split('|').any(|k| k == f.key)
            || (!only.is_empty() && !only.split('|').any(|k| k == f.key))
        {
            continue;
        }
        map.insert(f.key.as_str(), f.value.as_str());
    }
    let mut out = String::new();
    for (k, v) in map {
        out.push_str(k);
        out.push_str("='");
        out.push_str(&v.replace('\'', "'\\''"));
        out.push_str("'\n");
    }
    out
}

pub fn merge_import_text(before: &str, incoming: &str, restore_only: bool) -> io::Result<String> {
    let src_fields = super::web_settings::parse_runtime(incoming)?;
    let mut dst_fields = super::web_settings::parse_runtime(before)?;
    for dest in &mut dst_fields {
        // Keep current device's Android user and local output path.
        if matches!(dest.key.as_str(), "user" | "Output_path") {
            continue;
        }
        if restore_only
            && !matches!(
                dest.key.as_str(),
                "restore_messages"
                    | "restore_calllogs"
                    | "restore_allow_low_target_sdk"
                    | "recovery_mode"
                    | "media_recovery"
            )
        {
            continue;
        }
        if KNOWN.split('|').any(|key| key == dest.key) {
            if let Some(value) = src_fields.iter().rev().find(|f| f.key == dest.key) {
                dest.value = value.value.clone();
            }
        }
    }
    let serialized = super::web_settings::serialize_fields(&dst_fields)?;
    migrate(&serialized, !restore_only)
}

/// Replace a complete configuration namespace, including absent and formerly exported keys.
pub fn snapshot(text: &str) -> io::Result<String> {
    let values = assignments(text, "")?;
    Ok(with_unset_header(&values))
}

pub(super) fn with_unset_header(values: &str) -> String {
    format!("unset {} background_execution\n{}", KNOWN.replace('|', " "), values)
}

pub(super) fn read(path: &Path) -> io::Result<String> {
    use std::io::Read;
    let f = OpenOptions::new()
        .read(true)
        .custom_flags(speedbackup_native_rs::O_NOFOLLOW_NATIVE)
        .open(path)?;
    if !f.metadata()?.is_file() {
        return Err(io::Error::other("configuration must be regular"));
    }
    let mut s = String::new();
    f.take(262145).read_to_string(&mut s)?;
    if s.len() > 262144 {
        return Err(io::Error::other("configuration limit"));
    }
    Ok(s)
}

pub fn commit(source: &Path, target: &Path) -> io::Result<()> {
    let output = read(source)?;
    let before = read(target)?;
    publish(target, &before, &output)
}

fn publish(target: &Path, before: &str, output: &str) -> io::Result<()> {
    let output = super::web_settings::compact(output)?;
    let m = fs::symlink_metadata(target)?;
    if before == output {
        return Ok(());
    }
    let preserve = super::publish_file::auto_preserve(target)?;
    super::publish_file::publish_bytes_guarded(
        output.as_bytes(),
        target,
        Some(m.mode() & 0o777),
        preserve,
        &mut || {
            let now = fs::symlink_metadata(target)?;
            if (now.dev(), now.ino(), now.mode(), now.uid(), now.gid())
                != (m.dev(), m.ino(), m.mode(), m.uid(), m.gid())
                || read(target)? != before
            {
                return Err(io::Error::other("configuration changed concurrently"));
            }
            Ok(())
        },
    )?;
    Ok(())
}

pub fn command(args: &[String]) -> i32 {
    let result = (|| -> io::Result<()> {
        match args.first().map(String::as_str) {
            Some("snapshot") if args.len() == 2 => {
                print!("{}", snapshot(&read(Path::new(&args[1]))?)?);
                Ok(())
            }
            Some("load") if matches!(args.len(), 2 | 3) => {
                print!(
                    "{}",
                    assignments(
                        &read(Path::new(&args[1]))?,
                        args.get(2).map(String::as_str).unwrap_or("")
                    )?
                );
                Ok(())
            }
            Some("commit") if args.len() == 3 => commit(Path::new(&args[1]), Path::new(&args[2])),
            Some("import") if args.len() == 3 => {
                let source = Path::new(&args[1]);
                let target = Path::new(&args[2]);
                let restore = match source.file_name().and_then(|n| n.to_str()) {
                    Some("restore_settings.conf") => true,
                    Some("backup_settings.conf" | "backup_settings.json") => false,
                    _ => return Err(io::Error::other("unsupported configuration")),
                };
                let before = read(target)?;
                let legacy = read(source)?;
                let src_fields = super::web_settings::parse_runtime(&legacy)?;
                let mut dst_fields = super::web_settings::parse_runtime(&before)?;
                for dest in &mut dst_fields {
                    // The APK's chosen Android user and destination belong to this device.
                    if matches!(dest.key.as_str(), "user" | "Output_path") {
                        continue;
                    }
                    if restore
                        && !matches!(
                            dest.key.as_str(),
                            "restore_messages"
                                | "restore_calllogs"
                                | "restore_allow_low_target_sdk"
                                | "recovery_mode"
                                | "media_recovery"
                        )
                    {
                        continue;
                    }
                    if KNOWN.split('|').any(|key| key == dest.key) {
                        if let Some(value) = src_fields.iter().rev().find(|f| f.key == dest.key) {
                            dest.value = value.value.clone();
                        }
                    }
                }
                let merged = super::web_settings::serialize_fields(&dst_fields)?;
                publish(target, &before, &merged)
            }
            Some("migrate") if args.len() == 2 => transform_file(Path::new(&args[1]), false),
            Some("sanitize") if args.len() == 2 => transform_file(Path::new(&args[1]), true),
            Some("migrate-to-json") if args.len() == 3 => {
                let source = Path::new(&args[1]);
                let target = Path::new(&args[2]);
                let raw = read(source)?;
                let migrated = migrate(&raw, true)?;
                super::publish_file::publish_bytes_guarded(
                    migrated.as_bytes(),
                    target,
                    Some(0o600),
                    false,
                    &mut || Ok(()),
                )?;
                Ok(())
            }
            Some("set-user") if args.len() == 3 => {
                let target = Path::new(&args[1]);
                let before = read(target)?;
                let updated = super::web_settings::set_user(&before, &args[2])?;
                publish(target, &before, &updated)
            }
            _ => Err(io::Error::other("conf command arguments")),
        }
    })();
    match result {
        Ok(()) => 0,
        Err(e) => {
            eprintln!("CONF_FAILED {e}");
            1
        }
    }
}

const BACKUP_INSERTS: &[(&str, &str, &str)] = &[
    ("Backup_Mode", "local_parallel_apps", "1"),
    ("low_battery_mode", "notification_enable", "1"),
    ("notification_enable", "pc_auto_shutdown", "0"),
    ("Compression_method", "Zstd_level", "6"),
    ("Zstd_level", "Zstd_threads", "0"),
    ("Zstd_threads", "Zstd_small_max_bytes", "1048576"),
    ("Zstd_small_max_bytes", "Zstd_small_threads", "1"),
    ("Zstd_small_threads", "Zstd_size_hint", "1"),
    ("Compression_method", "rgb_a", "220"),
    ("rgb_a", "rgb_b", "51"),
    ("rgb_b", "rgb_c", "213"),
    ("rgb_c", "remote_type", ""),
    ("remote_type", "remote_address_mode", "manual"),
    ("remote_address_mode", "remote_smb_identity", ""),
    ("remote_smb_identity", "remote_webdav_identity", ""),
    ("remote_type", "smb_url", ""),
    ("smb_url", "smb_remote_user", ""),
    ("smb_remote_user", "smb_remote_pass", ""),
    ("smb_remote_pass", "webdav_url", ""),
    ("webdav_url", "webdav_remote_user", ""),
    ("webdav_remote_user", "webdav_remote_pass", ""),
    ("webdav_remote_pass", "remote_stream", "0"),
    ("remote_stream", "remote_keep_local", "0"),
    ("remote_keep_local", "remote_upload_per_app", "0"),
];

const RESTORE_INSERTS: &[(&str, &str, &str)] = &[
    ("low_battery_mode", "notification_enable", "1"),
    ("notification_enable", "pc_auto_shutdown", "0"),
    ("Compression_method", "rgb_a", "220"),
    ("rgb_a", "rgb_b", "51"),
    ("rgb_b", "rgb_c", "213"),
];

fn migrate(text: &str, backup: bool) -> io::Result<String> {
    let mut fields = super::web_settings::parse_runtime(text)?;
    let common = [
        "update",
        "cdn",
        "background_execution",
        "log_max_size_mb",
        "webdav_stream_heartbeat_sec",
        "webdav_stream_progress_step_mb",
        "webdav_stream_idle_warn_sec",
        "webdav_stream_stall_abort_sec",
        "webdav_stream_verbose",
    ];
    let extra = [
        "smbd_share_path",
        "diagnostic_mode",
        "stream_background_boost",
        "stream_background_boost_mode",
        "stream_background_boost_target",
        "stream_background_boost_interval_sec",
        "stream_background_boost_burst_interval_sec",
        "stream_background_boost_burst_sec",
        "stream_background_boost_idle_ms",
        "stream_background_boost_verbose",
    ];
    let legacy = [
        ("hybrid_urls", "${hybrid_urls:-}"),
        ("hybrid_get_mode", "${hybrid_get_mode:-assist}"),
        ("hybrid_get_lead_chunks", "${hybrid_get_lead_chunks:-32}"),
        ("hybrid_get_assist_stride", "${hybrid_get_assist_stride:-5}"),
    ];
    fields.retain(|f| {
        !(common.contains(&f.key.as_str())
            || (backup && extra.contains(&f.key.as_str()))
            || legacy.iter().any(|(k, v)| *k == f.key && *v == f.value))
    });
    for &(anchor, key, default_val) in if backup {
        BACKUP_INSERTS
    } else {
        RESTORE_INSERTS
    } {
        if fields.iter().any(|f| f.key == key) {
            continue;
        }
        let item = Field {
            key: key.to_string(),
            value: default_val.to_string(),
        };
        if let Some(pos) = fields.iter().position(|f| f.key == anchor) {
            fields.insert(pos + 1, item);
        } else {
            fields.push(item);
        }
    }
    super::web_settings::serialize_fields(&fields)
}

fn transform_file(path: &Path, only_sanitize: bool) -> io::Result<()> {
    let before = read(path)?;
    let output = if only_sanitize {
        super::web_settings::compact(&before)?
    } else {
        match path.file_name().and_then(|n| n.to_str()) {
            Some("backup_settings.conf" | "backup_settings.json") => migrate(&before, true)?,
            _ => return Ok(()),
        }
    };
    publish(path, &before, &output)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_import_preserves_device_destination_and_user() {
        let dir = std::env::temp_dir().join(format!(
            "sb-conf-import-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir(&dir).unwrap();
        let source = dir.join("backup_settings.conf");
        let target = dir.join("backup_settings.json");
        fs::write(&source, "user=0\nOutput_path=''\nZstd_level=9\n").unwrap();
        fs::write(
            &target,
            "{\"schema\":\"speedbackup.settings.v1\",\"settings\":{\"user\":\"15\",\"Output_path\":\"/storage/emulated/15/backup\",\"Zstd_level\":\"3\"}}\n",
        )
        .unwrap();
        assert_eq!(
            command(&[
                "import".into(),
                source.to_str().unwrap().into(),
                target.to_str().unwrap().into()
            ]),
            0
        );
        let raw = fs::read_to_string(&target).unwrap();
        assert!(raw.contains("\"schema\": \"speedbackup.settings.v1\""));
        let result = assignments(&raw, "user|Output_path|Zstd_level").unwrap();
        assert!(result.contains("user='15'"));
        assert!(result.contains("Output_path='/storage/emulated/15/backup'"));
        assert!(result.contains("Zstd_level='9'"));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn retired_background_setting_preserves_multiline_data() {
        let input = "background_execution=1\nuser=0\nCustom_path='/sdcard/example\nbackground_execution=keep'\n";
        let compact = super::super::web_settings::compact(input).unwrap();
        assert!(compact.contains("\"schema\": \"speedbackup.settings.v1\""));
        assert!(!super::super::web_settings::parse(&compact)
            .unwrap()
            .iter()
            .any(|f| f.key == "background_execution"));
        for backup in [true, false] {
            let out = migrate(input, backup).unwrap();
            let parsed = super::super::web_settings::parse_runtime(&out).unwrap();
            assert!(!parsed.iter().any(|f| f.key == "background_execution"));
            assert_eq!(
                parsed.iter().find(|f| f.key == "Custom_path").unwrap().value,
                "/sdcard/example\nbackground_execution=keep"
            );
            assert_eq!(
                parsed.iter().find(|f| f.key == "notification_enable").unwrap().value,
                "1"
            );
        }
        assert_eq!(assignments("background_execution=1\nuser=0\n", "").unwrap(), "user='0'\n");
        assert!(snapshot(input)
            .unwrap()
            .lines()
            .next()
            .unwrap()
            .split_whitespace()
            .any(|v| v == "background_execution"));
        assert!(!super::super::web_settings::data(input)
            .unwrap()
            .contains("\"key\":\"background_execution\""));
    }

    #[test]
    fn retired_local_log_setting_is_removed_without_changing_values() {
        let input = "log_max_size_mb=1\nCustom_path='/sdcard/log\nlog_max_size_mb=99'\nwebdav_remote_pass='keep#value'\n";
        for backup in [true, false] {
            let out = migrate(input, backup).unwrap();
            let parsed = super::super::web_settings::parse_runtime(&out).unwrap();
            assert!(!parsed.iter().any(|f| f.key == "log_max_size_mb"));
            assert_eq!(
                parsed.iter().find(|f| f.key == "Custom_path").unwrap().value,
                "/sdcard/log\nlog_max_size_mb=99"
            );
            assert_eq!(
                parsed.iter().find(|f| f.key == "webdav_remote_pass").unwrap().value,
                "keep#value"
            );
            assert_eq!(migrate(&out, backup).unwrap(), out);
        }
        assert!(!assignments("log_max_size_mb=1\nuser=0\n", "")
            .unwrap()
            .contains("log_max_size_mb"));
    }

    #[test]
    fn both_migrations_keep_values_without_conf_comments() {
        let input = "# user note\nShell_LANG='0' # language\nwebdav_remote_pass='secret # value'\nCustom_path='/sdcard/資料 #1\n# /sdcard/disabled'\n";
        for backup in [true, false] {
            let out = migrate(input, backup).unwrap();
            assert!(!out.contains("# user note") && !out.contains("# language"));
            assert_eq!(migrate(&out, backup).unwrap(), out);
            let keys = "Shell_LANG|webdav_remote_pass|Custom_path";
            assert_eq!(assignments(input, keys).unwrap(), assignments(&out, keys).unwrap());
        }
    }

    #[test]
    fn literal_and_selection() {
        let a = assignments(
            "webdav_remote_pass=\"$(touch /bad)\"\nZstd_level=9\nPATH=/bad\n",
            "",
        )
        .unwrap();
        assert!(a.contains("webdav_remote_pass='$(touch /bad)'"));
        assert!(!a.contains("PATH="));
        assert_eq!(
            assignments("Zstd_level=9\nuser=0\n", "user").unwrap(),
            "user='0'\n"
        );
    }

    #[test]
    fn complete_snapshot_clears_absent_and_exported_keys() {
        let value = snapshot("rgb_a=0\nwebdav_remote_pass=\"a'b\"\n").unwrap();
        assert!(value.starts_with("unset "));
        assert!(value
            .lines()
            .next()
            .unwrap()
            .split_whitespace()
            .any(|k| k == "smb_remote_pass"));
        assert!(value.contains("rgb_a='0'"));
        assert!(value.contains("webdav_remote_pass='a'\\''b'"));
        assert!(snapshot("rgb_a=\"unterminated").is_err());
    }

    #[test]
    fn apostrophe() {
        assert_eq!(
            assignments("webdav_remote_pass=\"a'b\"\n", "").unwrap(),
            "webdav_remote_pass='a'\\''b'\n"
        );
    }
}
