//! Native Rust OpenCC s2twp/tw2sp + SpeedBackup product glossary engine.
//! Eliminates DEX ART JVM startup overhead when converting large scripts or UI text.
use std::collections::HashMap;
use std::io::{self, BufRead, BufReader, BufWriter, Write};
use std::sync::OnceLock;

#[path = "opencc_tables.rs"]
mod tables;
#[path = "opencc_roundtrip.rs"]
mod roundtrip;

static COMPRESSED_TRIES: &[u8] = include_bytes!("opencc_phrases.zlib");

#[link(name = "z")]
unsafe extern "C" {
    fn uncompress(
        dest: *mut u8,
        dest_len: *mut std::ffi::c_ulong,
        src: *const u8,
        src_len: std::ffi::c_ulong,
    ) -> std::ffi::c_int;
}

const TW_POLISH_PHRASES: &[(&str, &str)] = &[
    ("隻能", "只能"),
    ("配置檔案", "設定檔"),
    ("設定檔案", "設定檔"),
    ("資料包", "封包"),
    ("歸檔", "封存"),
    ("文件", "文檔"),
    ("流式", "串流"),
    ("列表", "清單"),
    ("超時", "逾時"),
    ("預掃描", "預掃"),
    ("快閃記憶體", "硬碟"),
    ("幹淨", "乾淨"),
    ("幹擾", "干擾"),
    ("上遊", "上游"),
    ("下遊", "下游"),
    ("遞回", "遞迴"),
    ("一並", "一併"),
    ("並發數", "併發數"),
    ("並發執行", "併發執行"),
    ("並發請求", "併發請求"),
    ("並發連線", "併發連線"),
    ("並發上限", "併發上限"),
    ("並發下載", "併發下載"),
    ("並發處理", "併發處理"),
    ("並發寫入", "併發寫入"),
    ("並發讀取", "併發讀取"),
    ("並發安裝", "併發安裝"),
    ("並發任務", "併發任務"),
    ("匯整", "彙整"),
    ("匯總", "彙總"),
    ("復制", "複製"),
    ("代碼復用", "程式碼複用"),
    ("可復用", "可複用"),
    ("復用快取", "複用快取"),
    ("自籤", "自簽"),
    ("籤名", "簽名"),
    ("籤章", "簽章"),
    ("衝刷", "沖刷"),
    ("重復", "重複"),
    ("合並", "合併"),
    ("配置文件", "設定檔"),
    ("設定文件", "設定檔"),
    ("壓縮包", "壓縮檔"),
    ("配置詳細", "設定詳細"),
    ("配置遺失", "設定遺失"),
    ("配置丟失", "設定遺失"),
    ("設定丟失", "設定遺失"),
    ("自定義", "自訂"),
    ("程序", "程式"),
    ("支持", "支援"),
    ("當前", "目前"),
    ("後臺", "後台"),
    ("意誌", "意志"),
    ("配置", "設定"),
];

const T2S_PHRASES: &[(&str, &str)] = &[
    ("认证使用者名称", "认证用户名"),
    ("配置文件", "配置文件"),
    ("设定档", "配置文件"),
    ("設定檔", "配置文件"),
    ("设置档", "配置文件"),
    ("资料夹", "文件夹"),
    ("壓縮檔", "压缩包"),
    ("压缩档", "压缩包"),
    ("资料库", "数据库"),
    ("设置详细", "配置详细"),
    ("设定详细", "配置详细"),
    ("设置遗失", "配置丢失"),
    ("设置丢失", "配置丢失"),
    ("设定遗失", "配置丢失"),
    ("預設", "默认"),
    ("预设", "默认"),
    ("资料", "数据"),
    ("档案", "文件"),
    ("远端", "远程"),
    ("自訂", "自定义"),
    ("自订", "自定义"),
    ("变数", "变量"),
    ("载入", "加载"),
    ("网路", "网络"),
    ("软体", "软件"),
    ("硬体", "硬件"),
    ("萤幕", "屏幕"),
    ("储存", "保存"),
    ("目前", "当前"),
    ("连结", "链接"),
    ("回圈", "循环"),
    ("設定", "配置"),
    ("设定", "配置"),
];

const TW_TERMS: &[(&str, &str)] = &[
    ("設定檔案", "配置文件"),
    ("檔案名稱", "文件名"),
    ("伺服端", "服务端"),
    ("壓縮檔", "压缩包"),
    ("映像檔", "镜像"),
    ("正規化", "规范化"),
    ("用戶端", "客户端"),
    ("設定檔", "配置文件"),
    ("串流", "流式"),
    ("套件", "软件包"),
    ("封包", "数据包"),
    ("封存", "归档"),
    ("文檔", "文档"),
    ("檔名", "文件名"),
    ("檔案", "文件"),
    ("清單", "列表"),
    ("紀錄", "记录"),
    ("逾時", "超时"),
    ("預掃描", "预扫描"),
    ("預掃", "预扫描"),
    ("檔位", "档位"),
    ("檔次", "档次"),
    ("檔期", "档期"),
    ("換檔", "换挡"),
    ("掛檔", "挂挡"),
    ("排檔", "排挡"),
    ("檔", "文件"),
];

#[inline]
fn read_u32_be(data: &[u8], off: usize) -> u32 {
    u32::from_be_bytes([data[off], data[off + 1], data[off + 2], data[off + 3]])
}

#[inline]
fn read_u16_be(data: &[u8], off: usize) -> u16 {
    u16::from_be_bytes([data[off], data[off + 1]])
}

struct Trie {
    nodes: usize,
    edges: usize,
    strings: usize,
    first: Box<[u32; 65536]>,
}

impl Trie {
    fn load(data: &[u8], offset: usize) -> Self {
        let num_nodes = read_u32_be(data, offset) as usize;
        let num_edges = read_u32_be(data, offset + 4) as usize;
        let nodes = offset + 12;
        let edges = nodes + num_nodes * 12;
        let strings = edges + num_edges * 8;
        let mut first: Box<[u32; 65536]> = vec![0u32; 65536].into_boxed_slice().try_into().unwrap();
        let root_edge = read_u32_be(data, nodes) as usize;
        let count = read_u16_be(data, nodes + 4) as usize;
        for i in 0..count {
            let edge = edges + (root_edge + i) * 8;
            let unit = read_u32_be(data, edge) as usize;
            let target = read_u32_be(data, edge + 4);
            if unit < 65536 {
                first[unit] = target;
            }
        }
        Self { nodes, edges, strings, first }
    }

    #[inline]
    fn next(&self, data: &[u8], node: usize, unit: u16) -> u32 {
        let record = self.nodes + node * 12;
        let mut low = read_u32_be(data, record) as usize;
        let count = read_u16_be(data, record + 4) as usize;
        if count == 0 {
            return 0;
        }
        let mut high = low + count - 1;
        let target_u = unit as u32;
        while low <= high {
            let mid = (low + high) >> 1;
            let edge = self.edges + mid * 8;
            let key = read_u32_be(data, edge);
            if key == target_u {
                return read_u32_be(data, edge + 4);
            }
            if key < target_u {
                low = mid + 1;
            } else {
                if mid == 0 {
                    break;
                }
                high = mid - 1;
            }
        }
        0
    }

    fn append(&self, data: &[u8], units: &[u16], start: usize, out: &mut String) -> usize {
        let mut node = self.first[units[start] as usize] as usize;
        if node == 0 {
            return start;
        }
        let mut best = 0usize;
        let mut end = start;
        let mut i = start;
        while node != 0 {
            i += 1;
            if read_u16_be(data, self.nodes + node * 12 + 6) != 0 {
                best = node;
                end = i;
            }
            if i == units.len() {
                break;
            }
            node = self.next(data, node, units[i]) as usize;
        }
        if best != 0 {
            let record = self.nodes + best * 12;
            let str_len = read_u16_be(data, record + 6) as usize;
            let str_off = self.strings + read_u32_be(data, record + 8) as usize;
            if let Ok(s) = std::str::from_utf8(&data[str_off..str_off + str_len]) {
                out.push_str(s);
            }
        }
        end
    }
}

struct OpenCcEngine {
    data: Vec<u8>,
    tries: Vec<Trie>,
}

impl OpenCcEngine {
    fn get() -> &'static Self {
        static ENGINE: OnceLock<OpenCcEngine> = OnceLock::new();
        ENGINE.get_or_init(|| {
            let mut data = vec![0u8; tables::UNCOMPRESSED_BYTES];
            let mut dest_len = data.len() as std::ffi::c_ulong;
            let rc = unsafe {
                uncompress(
                    data.as_mut_ptr(),
                    &mut dest_len,
                    COMPRESSED_TRIES.as_ptr(),
                    COMPRESSED_TRIES.len() as std::ffi::c_ulong,
                )
            };
            assert!(
                rc == 0 && dest_len as usize == tables::UNCOMPRESSED_BYTES,
                "opencc zlib uncompress failed: rc={rc} len={dest_len}"
            );
            assert!(data.len() >= 8 && read_u32_be(&data, 0) == 0x53424332);
            let count = read_u32_be(&data, 4) as usize;
            let mut offset = 8 + count * 4;
            let mut tries = Vec::with_capacity(count);
            for i in 0..count {
                let sz = read_u32_be(&data, 8 + i * 4) as usize;
                tries.push(Trie::load(&data, offset));
                offset += sz;
            }
            OpenCcEngine { data, tries }
        })
    }

    fn append_group(&self, units: &[u16], start: usize, out: &mut String, group: &[usize]) -> usize {
        for &index in group {
            let end = self.tries[index].append(&self.data, units, start, out);
            if end > start {
                return end;
            }
        }
        start
    }

    fn convert_group(&self, text: &str, group: &[usize]) -> String {
        if text.is_ascii() {
            return text.to_owned();
        }
        let units: Vec<u16> = text.encode_utf16().collect();
        let mut out = String::with_capacity(text.len());
        let mut start = 0;
        while start < units.len() {
            let end = self.append_group(&units, start, &mut out, group);
            if end == start {
                let (ch, step) = decode_utf16_unit(&units, start);
                out.push(ch);
                start += step;
            } else {
                start = end;
            }
        }
        out
    }

    fn convert_segment(
        &self,
        units: &[u16],
        start: usize,
        end: usize,
        chain: &[&[usize]],
        out: &mut String,
    ) {
        let mut seg = String::from_utf16_lossy(&units[start..end]);
        for group in chain {
            seg = self.convert_group(&seg, group);
        }
        out.push_str(&seg);
    }

    fn convert(&self, text: &str, to_traditional: bool) -> String {
        if text.is_ascii() {
            return text.to_owned();
        }
        let (norm, seg, chain) = if to_traditional {
            (tables::S2TWP_NORMALIZE, tables::S2TWP_SEGMENT, tables::S2TWP_CHAIN)
        } else {
            (tables::TW2SP_NORMALIZE, tables::TW2SP_SEGMENT, tables::TW2SP_CHAIN)
        };
        let mut cur = text.to_owned();
        for group in norm {
            cur = self.convert_group(&cur, group);
        }
        let units: Vec<u16> = cur.encode_utf16().collect();
        let mut out = String::with_capacity(cur.len());
        let mut ignored = String::new();
        let mut pending = 0usize;
        let mut i = 0usize;
        while i < units.len() {
            ignored.clear();
            let end = self.append_group(&units, i, &mut ignored, seg);
            if end > i {
                if pending < i {
                    self.convert_segment(&units, pending, i, chain, &mut out);
                }
                self.convert_segment(&units, i, end, chain, &mut out);
                pending = end;
                i = end;
            } else {
                let (_, step) = decode_utf16_unit(&units, i);
                i += step;
            }
        }
        if pending < units.len() {
            self.convert_segment(&units, pending, units.len(), chain, &mut out);
        }
        out
    }
}

#[inline]
fn decode_utf16_unit(units: &[u16], idx: usize) -> (char, usize) {
    let u = units[idx];
    if (0xD800..=0xDBFF).contains(&u) && idx + 1 < units.len() {
        let lo = units[idx + 1];
        if (0xDC00..=0xDFFF).contains(&lo) {
            let cp = 0x10000 + (((u as u32 - 0xD800) << 10) | (lo as u32 - 0xDC00));
            return (char::from_u32(cp).unwrap_or(char::REPLACEMENT_CHARACTER), 2);
        }
    }
    (char::from_u32(u as u32).unwrap_or(char::REPLACEMENT_CHARACTER), 1)
}

#[derive(Default)]
struct PhraseNode {
    next: HashMap<char, PhraseNode>,
    value: Option<&'static str>,
}

fn build_phrase_trie(phrases: &[(&'static str, &'static str)]) -> PhraseNode {
    let mut root = PhraseNode::default();
    let mut insert = |key: &str, val: &'static str| {
        if key.is_empty() {
            return;
        }
        let mut node = &mut root;
        for ch in key.chars() {
            node = node.next.entry(ch).or_default();
        }
        node.value = Some(val);
    };
    for &(_, dst) in phrases {
        insert(dst, dst);
    }
    for &(src, dst) in phrases {
        insert(src, dst);
    }
    root
}

fn apply_phrase_trie(text: &str, root: &PhraseNode) -> String {
    if text.is_empty() || text.is_ascii() {
        return text.to_owned();
    }
    let chars: Vec<char> = text.chars().collect();
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < chars.len() {
        let mut node = root;
        let mut replacement: Option<&'static str> = None;
        let mut end = i;
        let mut j = i;
        while j < chars.len() {
            match node.next.get(&chars[j]) {
                Some(next) => {
                    node = next;
                    j += 1;
                    if let Some(val) = node.value {
                        replacement = Some(val);
                        end = j;
                    }
                }
                None => break,
            }
        }
        if let Some(rep) = replacement {
            out.push_str(rep);
            i = end;
        } else {
            out.push(chars[i]);
            i += 1;
        }
    }
    out
}

fn tw_polish_trie() -> &'static PhraseNode {
    static T: OnceLock<PhraseNode> = OnceLock::new();
    T.get_or_init(|| build_phrase_trie(TW_POLISH_PHRASES))
}

fn t2s_phrases_trie() -> &'static PhraseNode {
    static T: OnceLock<PhraseNode> = OnceLock::new();
    T.get_or_init(|| build_phrase_trie(T2S_PHRASES))
}

fn tw_terms_trie() -> &'static PhraseNode {
    static T: OnceLock<PhraseNode> = OnceLock::new();
    T.get_or_init(|| build_phrase_trie(TW_TERMS))
}

fn storage_label(text: &str) -> bool {
    matches!(text, "閃存" | "闪存" | "快閃記憶體" | "硬碟" | "硬盘" | "存儲" | "存储")
}

fn repair_repeated_algorithm(text: &str) -> std::borrow::Cow<'_, str> {
    if !text.contains("演演") {
        return std::borrow::Cow::Borrowed(text);
    }
    let chars: Vec<char> = text.chars().collect();
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == '演' {
            let mut j = i;
            while j < chars.len() && chars[j] == '演' {
                j += 1;
            }
            if j - i >= 2 && j + 1 < chars.len() && chars[j] == '算' && chars[j + 1] == '法' {
                out.push_str("演算法");
                i = j + 2;
                continue;
            }
        }
        out.push(chars[i]);
        i += 1;
    }
    std::borrow::Cow::Owned(out)
}

pub fn tw_polish(text: &str) -> String {
    if storage_label(text) {
        return "硬碟".into();
    }
    if text.is_empty() || text.is_ascii() {
        return text.to_owned();
    }
    let repaired = repair_repeated_algorithm(text);
    let converted = OpenCcEngine::get().convert(&repaired, true);
    apply_phrase_trie(&converted, tw_polish_trie())
}

pub fn s2t(text: &str) -> String {
    tw_polish(text)
}

fn roundtrip_map() -> &'static HashMap<&'static str, &'static str> {
    static MAP: OnceLock<HashMap<&'static str, &'static str>> = OnceLock::new();
    MAP.get_or_init(|| roundtrip::RULES.iter().copied().collect())
}

pub fn s2t_script(line: &str) -> String {
    let converted = s2t(line);
    if let Some(&orig) = roundtrip_map().get(converted.as_str()) {
        orig.to_owned()
    } else {
        converted
    }
}

pub fn t2s(text: &str) -> String {
    if storage_label(text) {
        return "存储".into();
    }
    if text.is_empty() || text.is_ascii() {
        return text.to_owned();
    }
    let repaired = repair_repeated_algorithm(text);
    let normed = apply_phrase_trie(&repaired, tw_terms_trie());
    let engine = OpenCcEngine::get();
    if !normed.contains("文件") {
        return apply_phrase_trie(&engine.convert(&normed, false), t2s_phrases_trie());
    }
    let mut out = String::with_capacity(normed.len());
    let mut rest = normed.as_str();
    while let Some(pos) = rest.find("文件") {
        out.push_str(&engine.convert(&rest[..pos], false));
        out.push_str("文件");
        rest = &rest[pos + "文件".len()..];
    }
    out.push_str(&engine.convert(rest, false));
    apply_phrase_trie(&out, t2s_phrases_trie())
}

pub fn run_cli(args: &[String]) -> i32 {
    let mode = args.first().map(String::as_str).unwrap_or("");
    if mode == "selftest" {
        let cases = [
            ("s2t", "闪存", "硬碟"),
            ("t2s", "硬碟", "存储"),
            ("s2t", "默认", "預設"),
            ("s2t", "文件夹", "資料夾"),
            ("s2t", "认证用户名", "認證使用者名稱"),
            ("s2t", "日志", "日誌"),
            ("s2t", "重复", "重複"),
            ("s2t", "合并", "合併"),
            ("t2s", "資料夾", "文件夹"),
            ("t2s", "使用者", "用户"),
            ("t2s", "迴圈", "循环"),
            ("t2s", "重複", "重复"),
            ("t2s", "合併", "合并"),
            ("t2s", "設定檔", "配置文件"),
            ("t2s", "壓縮檔", "压缩包"),
        ];
        let mut failed = 0;
        for (m, inp, exp) in cases {
            let got = if m == "s2t" { s2t(inp) } else { t2s(inp) };
            if got != exp {
                eprintln!("opencc selftest FAIL [{m}] {inp:?}: expected {exp:?}, got {got:?}");
                failed += 1;
            }
        }
        return if failed == 0 { 0 } else { 1 };
    }
    if !matches!(mode, "t2s" | "s2t" | "s2t-script" | "twpolish") {
        eprintln!("usage: speednative opencc <t2s|s2t|s2t-script|twpolish|selftest> [text...]");
        return 2;
    }
    let convert_fn: fn(&str) -> String = match mode {
        "t2s" => t2s,
        "s2t" => s2t,
        "s2t-script" => s2t_script,
        _ => tw_polish,
    };
    let stdout = io::stdout();
    let mut out = BufWriter::with_capacity(65536, stdout.lock());
    if args.len() > 1 {
        for arg in &args[1..] {
            if writeln!(out, "{}", convert_fn(arg)).is_err() {
                return 1;
            }
        }
        return if out.flush().is_ok() { 0 } else { 1 };
    }
    let stdin = io::stdin();
    let mut reader = BufReader::with_capacity(65536, stdin.lock());
    let mut buf = Vec::with_capacity(1024);
    loop {
        buf.clear();
        match reader.read_until(b'\n', &mut buf) {
            Ok(0) => break,
            Ok(_) => {
                let has_nl = buf.last() == Some(&b'\n');
                let slice = if has_nl { &buf[..buf.len() - 1] } else { &buf[..] };
                let ok = if slice.is_ascii() {
                    out.write_all(slice).is_ok()
                } else {
                    let line = String::from_utf8_lossy(slice);
                    out.write_all(convert_fn(&line).as_bytes()).is_ok()
                };
                if !ok || (has_nl && out.write_all(b"\n").is_err()) {
                    return 1;
                }
            }
            Err(_) => return 1,
        }
    }
    if out.flush().is_ok() { 0 } else { 1 }
}
