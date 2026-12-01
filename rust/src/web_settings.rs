//! Settings codec: canonical JSON persistence with backward-compatible legacy .conf reader.
use super::applist_web::{err, json};
use std::{collections::BTreeSet, io};

pub const SETTINGS_SCHEMA: &str = "speedbackup.settings.v1";

pub struct Field {
    pub key: String,
    pub value: String,
    #[allow(dead_code)]
    pub(super) start: usize,
    #[allow(dead_code)]
    pub(super) end: usize,
}

fn internal_setting(key: &str) -> bool {
    // Legacy data-scope switches are accepted on read, never exposed or edited.
    matches!(
        key,
        "backup_calllogs" | "backup_messages" | "backup_media" | "restore_calllogs" | "restore_messages" | "update"
            | "cdn"
            | "background_execution"
            | "Backup_user_data"
            | "Backup_obb_data"
            | "diagnostic_mode"
            | "webdav_stream_heartbeat_sec"
            | "webdav_stream_progress_step_mb"
            | "webdav_stream_idle_warn_sec"
            | "webdav_stream_stall_abort_sec"
            | "webdav_stream_verbose"
            | "webdav_stream_post_body_timeout_sec"
            | "webdav_stream_finalize_timeout_sec"
            | "stream_background_boost"
            | "stream_background_boost_mode"
            | "stream_background_boost_target"
            | "stream_background_boost_interval_sec"
            | "stream_background_boost_burst_interval_sec"
            | "stream_background_boost_burst_sec"
            | "stream_background_boost_idle_ms"
            | "stream_background_boost_verbose"
    )
}

fn valid_key(key: &str) -> bool {
    !key.is_empty()
        && key.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
        && !key.as_bytes()[0].is_ascii_digit()
}

fn list_array_setting(key: &str) -> bool {
    matches!(key, "blacklist" | "whitelist" | "Custom_path")
}

fn normalize_list_lines(raw: &str) -> Vec<String> {
    raw.lines()
        .map(|l| l.trim_end_matches('\r'))
        .filter(|l| !l.trim().is_empty())
        .map(|l| l.to_string())
        .collect()
}

pub fn parse(text: &str) -> io::Result<Vec<Field>> {
    parse_mode(text, false)
}

pub fn parse_runtime(text: &str) -> io::Result<Vec<Field>> {
    parse_mode(text, true)
}

fn parse_json(text: &str) -> io::Result<Vec<Field>> {
    let val: serde_json::Value =
        serde_json::from_str(text).map_err(|_| err("JSON 設定檔格式錯誤"))?;
    let root = val.as_object().ok_or_else(|| err("JSON 設定檔根節點須為物件"))?;
    let map = if let Some(schema) = root.get("schema") {
        let s = schema.as_str().ok_or_else(|| err("JSON 設定檔 schema 無效"))?;
        if s != SETTINGS_SCHEMA {
            return Err(err("不支援的 JSON 設定檔版本"));
        }
        root.get("settings")
            .and_then(|v| v.as_object())
            .ok_or_else(|| err("JSON 設定檔缺少 settings 物件"))?
    } else {
        root
    };
    if map.len() > 256 {
        return Err(err("設定欄位過多"));
    }
    let mut out = Vec::with_capacity(map.len());
    for (k, v) in map {
        if !valid_key(k) {
            return Err(err("設定名稱無效"));
        }
        let s = match v {
            serde_json::Value::String(s) => s.clone(),
            serde_json::Value::Bool(b) => if *b { "1" } else { "0" }.to_string(),
            serde_json::Value::Number(n) => n.to_string(),
            serde_json::Value::Array(items) if list_array_setting(k) && items.len() <= 4096 => {
                let mut lines = Vec::with_capacity(items.len());
                for item in items {
                    let elem = item.as_str().ok_or_else(|| err("JSON 清單元素須為字串"))?;
                    if elem.contains('\0') || elem.contains('\n') || elem.contains('\r') {
                        return Err(err("JSON 清單元素含無效字元"));
                    }
                    if !elem.trim().is_empty() {
                        lines.push(elem.to_string());
                    }
                }
                lines.join("\n")
            }
            _ => return Err(err("JSON 設定值型別不支援")),
        };
        if s.contains('\0') {
            return Err(err("設定值含無效字元"));
        }
        out.push(Field {
            key: k.clone(),
            value: s,
            start: 0,
            end: 0,
        });
    }
    Ok(out)
}

fn parse_mode(text: &str, runtime: bool) -> io::Result<Vec<Field>> {
    if text.len() > 262144 || text.contains('\0') || text.starts_with('\u{feff}') {
        return Err(err("設定檔格式或大小不支援"));
    }
    if text.trim_start().starts_with('{') {
        return parse_json(text);
    }
    let b = text.as_bytes();
    let mut i = 0;
    let mut out = Vec::new();
    let mut seen = BTreeSet::new();
    while i < b.len() {
        let line_end = text[i..].find('\n').map(|n| i + n).unwrap_or(b.len());
        let line = text[i..line_end]
            .strip_suffix('\r')
            .unwrap_or(&text[i..line_end]);
        let trimmed = line.trim_start();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            i = (line_end + 1).min(b.len());
            continue;
        }
        let eq = line
            .find('=')
            .ok_or_else(|| err("設定檔含非指定格式內容，請用文字入口確認"))?;
        let key = line[..eq].trim();
        if !valid_key(key) || (!seen.insert(key.to_string()) && !runtime) {
            return Err(err("設定名稱無效或重複，未開放表單編輯"));
        }
        let start = i + eq + 1;
        let mut end = i + line.len();
        let value;
        if matches!(b.get(start), Some(b'"' | b'\'')) {
            let quote = b[start];
            let mut at = start + 1;
            let mut raw = Vec::new();
            let mut closed = false;
            while at < b.len() {
                if at == line_end && quote == b'"' && line.ends_with("\\\"") {
                    if runtime {
                        raw = b[start + 1..line_end - 1].to_vec();
                        end = line_end;
                        closed = true;
                        break;
                    }
                    return Err(err(
                        "此多行引號與舊設定解碼規則衝突，請調整第一行或使用文字入口",
                    ));
                }
                if at + 1 == line_end && b[at] == b'\r' {
                    at += 1;
                    continue;
                }
                if b[at] == quote {
                    end = at + 1;
                    closed = true;
                    break;
                }
                if quote == b'"'
                    && b[at] == b'\\'
                    && at + 1 < b.len()
                    && b"\\\"$`".contains(&b[at + 1])
                {
                    at += 1;
                }
                raw.push(b[at]);
                at += 1;
            }
            if !closed {
                return Err(err("設定值引號未結束，請用文字入口確認"));
            }
            let tail_end = text[end..].find('\n').map(|n| end + n).unwrap_or(b.len());
            let tail = text[end..tail_end].trim_matches(|c: char| c.is_ascii_whitespace());
            if !tail.is_empty() && !tail.starts_with('#') {
                return Err(err("設定值後有非註解內容"));
            }
            value = String::from_utf8(raw).map_err(|_| err("設定值編碼錯誤"))?;
            i = (tail_end + 1).min(b.len());
        } else {
            value = text[start..end].to_string();
            i = (line_end + 1).min(b.len());
        }
        out.push(Field {
            key: key.to_string(),
            value,
            start,
            end,
        });
        if out.len() > 256 {
            return Err(err("設定欄位過多"));
        }
    }
    Ok(out)
}

pub fn serialize_fields(fields: &[Field]) -> io::Result<String> {
    // Deduplicate keeping last value (matching shell runtime semantics) in canonical sorted key order.
    let mut vals: std::collections::BTreeMap<String, String> = std::collections::BTreeMap::new();
    for f in fields {
        if f.key == "background_execution" {
            continue;
        }
        if !valid_key(&f.key) || f.value.contains('\0') {
            return Err(err("設定欄位無效"));
        }
        let normalized = if list_array_setting(&f.key) {
            normalize_list_lines(&f.value).join("\n")
        } else {
            f.value.clone()
        };
        vals.insert(f.key.clone(), normalized);
    }
    let mut out = String::with_capacity(2048);
    out.push_str("{\n  \"schema\": \"");
    out.push_str(SETTINGS_SCHEMA);
    out.push_str("\",\n  \"settings\": {");
    if !vals.is_empty() {
        out.push('\n');
        let total = vals.len();
        for (idx, (key, val)) in vals.iter().enumerate() {
            out.push_str("    ");
            out.push_str(&serde_json::to_string(key).map_err(|_| err("JSON 編碼失敗"))?);
            out.push_str(": ");
            if list_array_setting(key) {
                let items = normalize_list_lines(val);
                out.push_str(&serde_json::to_string(&items).map_err(|_| err("JSON 編碼失敗"))?);
            } else {
                out.push_str(&serde_json::to_string(val).map_err(|_| err("JSON 編碼失敗"))?);
            }
            if idx + 1 < total {
                out.push(',');
            }
            out.push('\n');
        }
        out.push_str("  }\n}\n");
    } else {
        out.push_str("}\n}\n");
    }
    let after = parse(&out)?;
    if after.len() != vals.len()
        || after.iter().any(|f| vals.get(&f.key) != Some(&f.value))
    {
        return Err(err("設定整理驗證不符"));
    }
    Ok(out)
}

/// Normalize any supported settings document (JSON or legacy .conf) into canonical JSON.
pub fn compact(text: &str) -> io::Result<String> {
    let fields = parse_runtime(text)?;
    serialize_fields(&fields)
}

pub fn data(text: &str) -> io::Result<String> {
    Ok(format!(
        "[{}]",
        parse(text)?
            .iter()
            .filter(|f| !internal_setting(&f.key))
            .map(|f| format!(
                "{{\"key\":{},\"value\":{}}}",
                json(&f.key),
                json(&f.value)
            ))
            .collect::<Vec<_>>()
            .join(",")
    ))
}

pub fn edit(text: &str, body: &str) -> io::Result<String> {
    let mut fields = parse(text)?;
    let mut values = std::collections::BTreeMap::new();
    for line in body.lines() {
        let (key, hex) = line
            .split_once('\t')
            .ok_or_else(|| err("設定請求格式錯誤"))?;
        if hex.len() % 2 != 0 || hex.len() > 524288 || !hex.bytes().all(|c| c.is_ascii_hexdigit()) {
            return Err(err("設定值編碼錯誤"));
        }
        let raw: Vec<u8> = (0..hex.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
            .collect();
        let value = String::from_utf8(raw).map_err(|_| err("設定值不是UTF-8"))?;
        if value.contains('\0') || values.insert(key.to_string(), value).is_some() {
            return Err(err("設定值無效或重複"));
        }
    }
    let public: Vec<&str> = fields
        .iter()
        .filter(|f| !internal_setting(&f.key))
        .map(|f| f.key.as_str())
        .collect();
    if values.len() != public.len() || public.iter().any(|k| !values.contains_key(*k)) {
        return Err(err("設定欄位不完整或含未知名稱"));
    }
    for f in &mut fields {
        if internal_setting(&f.key) {
            continue;
        }
        let v = &values[&f.key];
        if v != &f.value {
            if v.contains('\r') {
                return Err(err("新設定值不可含CR字元"));
            }
            f.value = v.clone();
        }
    }
    serialize_fields(&fields)
}

/// Mode is independent of the configured transport; old configurations infer it.
pub fn backup_location(text: &str) -> io::Result<String> {
    let fields = parse(text)?;
    let get = |key: &str| {
        fields
            .iter()
            .find(|f| f.key == key)
            .map(|f| f.value.as_str())
            .unwrap_or("")
    };
    match get("backup_location") {
        "local" => Ok("local".into()),
        "remote" => Ok("remote".into()),
        "" => Ok(if get("remote_type").is_empty() {
            "local"
        } else {
            "remote"
        }
        .into()),
        _ => Err(err("備份位置設定無效")),
    }
}

pub fn set_backup_location(text: &str, value: &str) -> io::Result<String> {
    if !matches!(value, "local" | "remote") {
        return Err(err("備份位置無效"));
    }
    let mut fields = parse(text)?;
    if value == "remote"
        && !fields
            .iter()
            .any(|f| f.key == "remote_type" && matches!(f.value.as_str(), "smb" | "webdav"))
    {
        return Err(err("請先在配置選項選擇 SMB 或 WebDAV，再切換遠端備份"));
    }
    if let Some(f) = fields.iter_mut().find(|f| f.key == "backup_location") {
        f.value = value.to_string();
    } else {
        fields.push(Field {
            key: "backup_location".into(),
            value: value.into(),
            start: 0,
            end: 0,
        });
    }
    serialize_fields(&fields)
}

pub fn set_local_destination(text: &str, path: &std::path::Path) -> io::Result<String> {
    let value = path.to_str().ok_or_else(|| err("目錄名稱編碼不支援"))?;
    if !path.is_absolute() || !path.is_dir() || value.chars().any(char::is_control) {
        return Err(err("請選擇現有目錄"));
    }
    let mut fields = parse(text)?;
    let field = fields
        .iter_mut()
        .find(|f| f.key == "Output_path")
        .ok_or_else(|| err("配置缺少 Output_path"))?;
    field.value = value.to_string();
    serialize_fields(&fields)
}

pub fn set_user(text: &str, uid: &str) -> io::Result<String> {
    if uid.is_empty() || !uid.bytes().all(|c| c.is_ascii_digit()) {
        return Err(err("使用者編號無效"));
    }
    let mut fields = parse_runtime(text)?;
    if let Some(f) = fields.iter_mut().find(|f| f.key == "user") {
        f.value = uid.to_string();
    } else {
        fields.push(Field {
            key: "user".into(),
            value: uid.into(),
            start: 0,
            end: 0,
        });
    }
    serialize_fields(&fields)
}

pub fn language(text: &str, lang: &str) -> io::Result<String> {
    let code = match lang {
        "zh-Hant" => "0",
        "zh-Hans" => "1",
        _ => return Err(err("invalid language")),
    };
    let mut fields = parse(text)?;
    let field = fields
        .iter_mut()
        .find(|f| f.key == "Shell_LANG")
        .ok_or_else(|| err("設定缺少 Shell_LANG"))?;
    field.value = code.to_string();
    serialize_fields(&fields)
}

pub fn tracked_address(
    text: &str,
    protocol: &str,
    identity: &str,
    expected: &str,
    next: &str,
) -> io::Result<String> {
    if !matches!(protocol, "smb" | "webdav") {
        return Err(err("追蹤協定無效"));
    }
    let mut fields = parse(text)?;
    let value = |key: &str| {
        fields
            .iter()
            .find(|f| f.key == key)
            .map(|f| f.value.as_str())
    };
    let url_key = format!("{protocol}_url");
    let id_key = format!("remote_{protocol}_identity");
    if value("remote_address_mode") != Some("auto")
        || value("remote_type") != Some(protocol)
        || value(&id_key) != Some(identity)
        || value(&url_key) != Some(expected)
    {
        return Err(err("追蹤設定已變更，未更新地址"));
    }
    if next != expected {
        if let Some(f) = fields.iter_mut().find(|f| f.key == url_key) {
            f.value = next.to_string();
        }
    }
    serialize_fields(&fields)
}

#[cfg(test)]
mod backup_location_tests {
    #[test]
    fn retired_data_switches_are_not_editable_or_runtime_inputs() {
        let text = "Backup_Mode=1\nBackup_user_data=0\nBackup_obb_data=0\n";
        let form = super::data(text).unwrap();
        assert!(!form.contains("Backup_user_data") && !form.contains("Backup_obb_data"));
        assert_eq!(
            super::super::runtime_conf::assignments(text, "").unwrap(),
            "Backup_Mode='1'\n"
        );
    }

    #[test]
    fn toggle_preserves_protocol_credentials_and_writes_json() {
        let source = "# keep\nremote_type='smb'\nsmb_remote_pass='secret $ value'\nBackup_Mode=1\n";
        assert_eq!(super::backup_location(source).unwrap(), "remote");
        let local = super::set_backup_location(source, "local").unwrap();
        assert!(local.trim_start().starts_with('{'));
        assert!(!local.contains("# keep"));
        assert_eq!(super::backup_location(&local).unwrap(), "local");
        let remote = super::set_backup_location(&local, "remote").unwrap();
        assert_eq!(super::backup_location(&remote).unwrap(), "remote");
        let parsed = super::parse(&remote).unwrap();
        assert_eq!(
            parsed.iter().find(|f| f.key == "smb_remote_pass").unwrap().value,
            "secret $ value"
        );
        assert!(super::set_backup_location(source, "invalid").is_err());
        assert!(super::set_backup_location("remote_type=''\n", "remote").is_err());
        assert_eq!(super::backup_location("remote_type=''\n").unwrap(), "local");
    }
}

#[cfg(test)]
mod review_tests {
    use super::*;

    #[test]
    fn compact_converts_legacy_conf_to_json_preserving_hashes_and_multiline() {
        let input = "# header\n\nShell_LANG=\"0\" # inline\nwebdav_remote_pass='a#b\n#literal line' # tail\nCustom_path=\"/sdcard/測試 #1\n# /sdcard/disabled\"\nRaw=a#b #literal\n  # footer\n";
        let out = compact(input).unwrap();
        assert!(out.contains("\"schema\": \"speedbackup.settings.v1\""));
        assert!(!out.contains("# header"));
        assert_eq!(compact(&out).unwrap(), out);
        assert_eq!(
            super::super::runtime_conf::assignments(input, "").unwrap(),
            super::super::runtime_conf::assignments(&out, "").unwrap()
        );
        let fields = parse(&out).unwrap();
        assert_eq!(
            fields.iter().find(|f| f.key == "webdav_remote_pass").unwrap().value,
            "a#b\n#literal line"
        );
        assert_eq!(
            fields.iter().find(|f| f.key == "Custom_path").unwrap().value,
            "/sdcard/測試 #1\n# /sdcard/disabled"
        );
    }

    #[test]
    fn compact_deduplicates_runtime_order_and_rejects_malformed() {
        let out = compact("# header\n  Key =one\nKey='two' #tail\n").unwrap();
        let fields = parse(&out).unwrap();
        assert_eq!(fields.len(), 1);
        assert_eq!(fields[0].value, "two");
        let empty = compact("# only comments\n\n").unwrap();
        assert!(parse(&empty).unwrap().is_empty());
        for input in [
            "Key='unterminated",
            "Key=\"x\" trailing",
            "\u{feff}Key=1",
            "Key=\"\0\"",
            "{\"schema\":\"wrong\",\"settings\":{}}",
            "{\"Key\":[1,2]}",
        ] {
            assert!(compact(input).is_err(), "expected err for {input:?}");
        }
    }

    #[test]
    fn tracked_url_only_changes_matching_field() {
        let text = "remote_type=smb\nremote_address_mode=auto\nremote_smb_identity=id\nsmb_url=old\nsmb_remote_pass='secret $ x'\n# comment\n";
        assert_eq!(
            tracked_address(text, "smb", "id", "old", "old").unwrap(),
            compact(text).unwrap()
        );
        let output = tracked_address(text, "smb", "id", "old", "new").unwrap();
        let fields = parse(&output).unwrap();
        assert_eq!(fields.iter().find(|f| f.key == "smb_url").unwrap().value, "new");
        assert_eq!(
            fields.iter().find(|f| f.key == "smb_remote_pass").unwrap().value,
            "secret $ x"
        );
        assert!(tracked_address(text, "smb", "other", "old", "new").is_err());
        assert!(tracked_address(text, "smb", "id", "changed", "new").is_err());
        assert!(tracked_address(&text.replace("=auto", "=manual"), "smb", "id", "old", "new").is_err());
    }

    #[test]
    fn internal_fields_are_hidden_and_not_editable() {
        let text = "# keep\nwebdav_stream_verbose=1\nShell_LANG=0\nCustom_path='/sdcard/a\n# /sdcard/disabled'\n";
        assert!(!data(text).unwrap().contains("webdav_stream_verbose"));
        let body = "Shell_LANG\t30\nCustom_path\t2f7364636172642f610a23202f7364636172642f64697361626c6564";
        assert_eq!(edit(text, body).unwrap(), compact(text).unwrap());
        assert!(edit(text, &format!("{body}\nwebdav_stream_verbose\t30")).is_err());
        let changed = edit(text, &body.replace("Shell_LANG\t30", "Shell_LANG\t31")).unwrap();
        assert_eq!(
            parse(&changed).unwrap().iter().find(|f| f.key == "Shell_LANG").unwrap().value,
            "1"
        );
    }

    #[test]
    fn non_ascii_tail_is_rejected() {
        assert!(parse("Key=\"x\"\u{3000}#comment\n").is_err());
        assert!(parse("Key=\"x\" \t#comment\n").is_ok());
    }

    #[test]
    fn language_outputs_json_and_keeps_paths() {
        let text = "# 使用者註釋 /sdcard/資料夾\nShell_LANG=\"0\" # 保留\nCustom_path=\"/sdcard/測試\"\n#Disabled=/sdcard/應用\n";
        let out = language(text, "zh-Hans").unwrap();
        let fields = parse(&out).unwrap();
        assert_eq!(fields.iter().find(|f| f.key == "Shell_LANG").unwrap().value, "1");
        assert_eq!(fields.iter().find(|f| f.key == "Custom_path").unwrap().value, "/sdcard/測試");
    }

    #[test]
    fn list_settings_serialize_as_json_arrays_and_accept_legacy_strings() {
        let legacy = "{\"schema\":\"speedbackup.settings.v1\",\"settings\":{\"blacklist\":\"com.a\\n\\ncom.b\\r\\n\",\"whitelist\":\"\",\"Custom_path\":\"/sdcard/A\\n/sdcard/B\"}}";
        let out = compact(legacy).unwrap();
        assert!(out.contains("\"blacklist\": [\"com.a\",\"com.b\"]"), "got: {out}");
        assert!(out.contains("\"whitelist\": []"), "got: {out}");
        assert!(out.contains("\"Custom_path\": [\"/sdcard/A\",\"/sdcard/B\"]"), "got: {out}");
        let parsed = parse(&out).unwrap();
        assert_eq!(parsed.iter().find(|f| f.key == "blacklist").unwrap().value, "com.a\ncom.b");
        assert_eq!(parsed.iter().find(|f| f.key == "whitelist").unwrap().value, "");
        assert_eq!(parsed.iter().find(|f| f.key == "Custom_path").unwrap().value, "/sdcard/A\n/sdcard/B");
        assert!(parse("{\"schema\":\"speedbackup.settings.v1\",\"settings\":{\"blacklist\":[\"ok\",\"bad\\nline\"]}}").is_err());
        assert!(parse("{\"schema\":\"speedbackup.settings.v1\",\"settings\":{\"Shell_LANG\":[\"0\"]}}").is_err());
    }
}
