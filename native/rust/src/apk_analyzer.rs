//! Rustify T1 — analisis APK offline di dalam app (Rust).
//!
//! Yang diukur T1 (jujur, lihat `README.md` §Rustify T1):
//! - ukuran berkas APK dan jumlah/ukuran `classes*.dex`;
//! - header DEX (magic, versi, ukuran tiap id-table);
//! - jumlah native lib `lib/<abi>/*.so` + total ukuran + daftar nama;
//! - total `class_defs_size` (jumlah class pada level definisi).
//!
//! Yang TIDAK dikerjakan T1:
//! - tidak membaca bytecode/instruction (code item DEX);
//! - tidak deobfuscation/R8 mapping;
//! - T2 (scaffold generator) dan T3 (transpile penuh) masih rev C/D.
//!
//! Heuristik (kandidat hot-path + skor portabilitas) ditandai jelas sebagai
//! perkiraan nama, bukan ukuran akurat.

use serde::Serialize;
use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::io::Read as _;
use std::path::Path;
use zip::ZipArchive;

use crate::dex::{parse_dex_header, DexHeader};

// ── JSON shapes (dikonsumsi JVM via JNI string) ─────────────────────────────

#[derive(Serialize)]
pub struct DexInfoJson {
    pub name: String,
    pub version: String,
    pub header_size: u32,
    pub file_size: u32,
    pub string_ids: u32,
    pub type_ids: u32,
    pub proto_ids: u32,
    pub field_ids: u32,
    pub method_ids: u32,
    pub class_defs: u32,
}

#[derive(Serialize)]
pub struct CandidateJson {
    pub class_name: String,
    pub method_name: String,
    pub score: u8,
    pub reason: String,
}

#[derive(Serialize)]
pub struct PortabilityJson {
    pub class_name: String,
    pub score: u8,
    pub note: String,
}

#[derive(Serialize)]
pub struct ReportJson {
    pub ok: bool,
    pub error: Option<ErrorPayload>,
    pub file_name: String,
    pub file_size_bytes: u64,
    pub dex_count: u32,
    pub dex_total_size_bytes: u64,
    pub dexes: Vec<DexInfoJson>,
    pub native_lib_count: u32,
    pub native_total_size_bytes: u64,
    pub native_libs: Vec<String>,
    pub class_count: u32,
    pub candidates: Vec<CandidateJson>,
    pub portability: Vec<PortabilityJson>,
}

#[derive(Serialize)]
pub struct ErrorPayload {
    pub code: String,
    pub message: String,
}

#[derive(Serialize)]
pub struct ErrorEnvelope {
    pub ok: bool,
    pub error: ErrorPayload,
}

// ── Error terstruktur (tidak pernah panic ke JVM) ──────────────────────────

#[derive(Debug)]
pub enum AnalyzeError {
    /// Path kosong/whitespace.
    EmptyPath,
    /// Bukan arsip ZIP (bukan APK valid).
    NotApk,
    /// Arsip valid tapi tidak ada `classes*.dex`.
    NoDex,
    /// I/O / pembacaan entry gagal.
    Unreadable(String),
    /// Dipakai oleh `catch_unwind` JNI saat panic tak terduga.
    Panic,
}

impl AnalyzeError {
    pub fn code(&self) -> &'static str {
        match self {
            AnalyzeError::EmptyPath => "empty_path",
            AnalyzeError::NotApk => "not_apk",
            AnalyzeError::NoDex => "no_dex",
            AnalyzeError::Unreadable(_) => "unreadable",
            AnalyzeError::Panic => "panic",
        }
    }

    pub fn message(&self) -> String {
        match self {
            AnalyzeError::EmptyPath => "Path APK kosong.".to_string(),
            AnalyzeError::NotApk => "Bukan APK valid: berkas bukan arsip ZIP.".to_string(),
            AnalyzeError::NoDex => "Tidak ada DEX (classes*.dex) di dalam berkas.".to_string(),
            AnalyzeError::Unreadable(detail) => format!("Tidak bisa baca file: {detail}"),
            AnalyzeError::Panic => "Analisis gagal di native (panic) — periksa log.".to_string(),
        }
    }
}

pub fn error_json(err: &AnalyzeError) -> String {
    let envelope = ErrorEnvelope {
        ok: false,
        error: ErrorPayload {
            code: err.code().to_string(),
            message: err.message(),
        },
    };
    serde_json::to_string(&envelope).unwrap_or_else(|_| {
        r#"{"ok":false,"error":{"code":"panic","message":"serializer JSON gagal"}}"#.to_string()
    })
}

pub fn panic_error_json() -> String {
    error_json(&AnalyzeError::Panic)
}

/// Entry point JNI: selalu mengembalikan String JSON; kegagalan jadi
/// `{ok:false,error:{code,message}}`, bukan panic yang menyeberang ke JVM.
pub fn analyze_apk(path: &str) -> String {
    match analyze_apk_impl(path) {
        Ok(report) => serde_json::to_string(&report).unwrap_or_else(|_| panic_error_json()),
        Err(err) => error_json(&err),
    }
}

// ── Predikat entry ZIP ─────────────────────────────────────────────────────

/// `classes.dex`, `classes2.dex`, … di root arsip (bukan di subfolder).
fn is_dex_entry(name: &str) -> bool {
    if name.contains('/') {
        return false;
    }
    match name.strip_prefix("classes") {
        Some(rest) => match rest.strip_suffix(".dex") {
            Some("") => true,
            Some(digits) => !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()),
            None => false,
        },
        None => false,
    }
}

/// Native library: `lib/<abi>/lib*.so`.
fn is_native_lib(name: &str) -> bool {
    name.strip_prefix("lib/")
        .is_some_and(|rest| rest.ends_with(".so") && !rest.ends_with('/'))
}

// ── Parser ringan id-table (string/type/method/class_def) — TIDAK ada
// ── pembacaan code item/bytecode. Semua best-effort: rusak → kosong.

/// class_def: (class_type_idx, super_type_idx, source_string_idx, interface_type_idx).
type ClassDefRow = (u32, u32, Option<u32>, Vec<u16>);

struct DexData {
    strings: Vec<String>,
    /// type_ids → index ke `strings` (descriptor `Lcom/foo/Bar;`).
    types: Vec<u32>,
    /// method_id: (class_type_idx, name_string_idx).
    methods: Vec<(u16, u32)>,
    classes: Vec<ClassDefRow>,
}

fn u32_at(b: &[u8], off: u32) -> Option<u32> {
    let o = off as usize;
    if off == 0 || o + 4 > b.len() {
        return None;
    }
    Some(u32::from_le_bytes(b[o..o + 4].try_into().ok()?))
}

fn u16_at(b: &[u8], off: u32) -> Option<u16> {
    let o = off as usize;
    if off == 0 || o + 2 > b.len() {
        return None;
    }
    Some(u16::from_le_bytes([b[o], b[o + 1]]))
}

fn uleb128(b: &[u8], pos: &mut usize) -> Option<u32> {
    let mut value: u32 = 0;
    for shift in (0..=28).step_by(7) {
        if *pos >= b.len() {
            return None;
        }
        let byte = b[*pos];
        *pos += 1;
        value |= ((byte & 0x7f) as u32) << shift;
        if byte & 0x80 == 0 {
            return Some(value);
        }
    }
    None
}

fn parse_strings(b: &[u8], off: u32, count: u32) -> Vec<String> {
    let mut out = Vec::new();
    let Some(list_base) = u32_at(b, off) else {
        return out;
    };
    for i in 0..count as usize {
        let Some(abs) = list_base.checked_add(4 * i as u32) else {
            break;
        };
        let Some(str_off) = u32_at(b, abs) else {
            break;
        };
        let mut pos = str_off as usize;
        let _len = uleb128(b, &mut pos);
        let start = pos;
        let mut end = start;
        while end < b.len() && b[end] != 0 {
            end += 1;
        }
        out.push(String::from_utf8_lossy(&b[start..end]).into_owned());
    }
    out
}

fn parse_types(b: &[u8], off: u32, count: u32) -> Vec<u32> {
    let mut out = Vec::new();
    for i in 0..count as usize {
        let base = u32_at(b, off)
            .and_then(|v| u32_at(b, v.checked_add(4 * i as u32)?))
            .unwrap_or(0);
        out.push(base);
    }
    out
}

fn parse_methods(b: &[u8], off: u32, count: u32) -> Option<Vec<(u16, u32)>> {
    let mut out = Vec::new();
    for i in 0..count as usize {
        let base = off.checked_add(8 * i as u32)?;
        let class_idx = u16_at(b, base)?;
        let name_idx = u32_at(b, base.checked_add(4)?)?;
        out.push((class_idx, name_idx));
    }
    Some(out)
}

fn parse_classes(b: &[u8], off: u32, count: u32) -> Option<Vec<ClassDefRow>> {
    let mut out = Vec::new();
    for i in 0..count as usize {
        let base = off.checked_add(32 * i as u32)?;
        let class_idx = u32_at(b, base)?;
        let super_idx = u32_at(b, base.checked_add(8)?)?;
        let ifaces_off = u32_at(b, base.checked_add(12)?)?;
        let source_raw = u32_at(b, base.checked_add(16)?)?;
        let source = (source_raw != 0xffff_ffff).then_some(source_raw);
        let mut interfaces = Vec::new();
        if ifaces_off != 0 {
            let count_if = u32_at(b, ifaces_off).unwrap_or(0);
            for j in 0..count_if as usize {
                let entry = u16_at(b, ifaces_off.checked_add(4 + 2 * j as u32)?)?;
                interfaces.push(entry);
            }
        }
        out.push((class_idx, super_idx, source, interfaces));
    }
    Some(out)
}

fn dex_data(bytes: &[u8], header: &DexHeader) -> DexData {
    DexData {
        strings: parse_strings(bytes, header.string_ids_off, header.string_ids_size),
        types: parse_types(bytes, header.type_ids_off, header.type_ids_size),
        methods: parse_methods(bytes, header.method_ids_off, header.method_ids_size)
            .unwrap_or_default(),
        classes: parse_classes(bytes, header.class_defs_off, header.class_defs_size)
            .unwrap_or_default(),
    }
}

fn descriptor(data: &DexData, type_idx: u32) -> Option<&str> {
    let string_idx = *data.types.get(type_idx as usize)?;
    data.strings.get(string_idx as usize).map(String::as_str)
}

/// `Lcom/foo/Bar;` → `Bar` (heuristik nama, bukan resolusi paket penuh).
fn simple_class_name(descriptor: &str) -> String {
    let stripped = descriptor.strip_prefix('L').unwrap_or(descriptor);
    let stripped = stripped.strip_suffix(';').unwrap_or(stripped);
    let base = stripped.rsplit('/').next().unwrap_or(stripped);
    base.chars()
        .filter(|c| c.is_alphanumeric() || *c == '_')
        .collect()
}

// ── Heuristik kandidat hot-path (lihat rumus di README) ─────────────────────

/// Pola nama method yang umum di jalur panas (heuristik nama, bukan profil runtime).
const HOT_KEYWORDS: [&str; 15] = [
    "parse", "load", "query", "render", "format", "tokenize", "process", "compute", "decode",
    "encode", "serialize", "read", "write", "scan", "filter",
];

fn build_candidates(dexes: &[DexData]) -> Vec<CandidateJson> {
    let mut frequency: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
    let mut rows: Vec<(String, String, String)> = Vec::new();

    for data in dexes {
        for &(class_type, name_idx) in &data.methods {
            let Some(class_desc) = descriptor(data, class_type as u32) else {
                continue;
            };
            let Some(method) = data.strings.get(name_idx as usize) else {
                continue;
            };
            let lower = method.to_lowercase();
            frequency
                .entry(lower.clone())
                .or_default()
                .insert(class_desc.to_string());
            rows.push((class_desc.to_string(), method.clone(), lower));
        }
    }

    let mut out = Vec::new();
    for (class_desc, method, lower) in rows {
        let mut score: u32 = 0;
        let mut reason = String::new();
        if let Some(kw) = HOT_KEYWORDS.iter().find(|k| lower.contains(**k)) {
            score += 55;
            reason = format!("keyword: {kw}");
        }
        let classes_with_name = frequency.get(&lower).map(BTreeSet::len).unwrap_or(0);
        let popularity_bonus = (classes_with_name.min(6) as u32) * 5;
        score += popularity_bonus;
        if popularity_bonus > 0 && reason.is_empty() {
            reason = format!("muncul di {classes_with_name} kelas");
        }
        if score < 40 {
            continue;
        }
        out.push(CandidateJson {
            class_name: simple_class_name(&class_desc),
            method_name: method,
            score: score.min(100) as u8,
            reason,
        });
    }

    out.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| a.class_name.cmp(&b.class_name))
            .then_with(|| a.method_name.cmp(&b.method_name))
    });
    out.dedup_by(|a, b| a.class_name == b.class_name && a.method_name == b.method_name);
    out.truncate(5);
    out
}

// ── Heuristik skor portabilitas Rust 0–100 (lihat rumus di README) ──────────

/// Substring nama yang khas komponen UI/framework Android (skor rendah).
const ANDROID_NAME_HINTS: [&str; 7] = [
    "Activity",
    "Fragment",
    "View",
    "Adapter",
    "Service",
    "Receiver",
    "Provider",
];

fn build_portability(dexes: &[DexData]) -> Vec<PortabilityJson> {
    let mut seen = BTreeSet::new();
    let mut rows = Vec::new();

    for data in dexes {
        for &(class_idx, super_idx, _source, ref interfaces) in &data.classes {
            let Some(desc) = descriptor(data, class_idx) else {
                continue;
            };
            if !seen.insert(desc.to_string()) {
                continue;
            }
            let simple = simple_class_name(desc);
            let mut penalty: u32 = 0;
            let mut notes: Vec<String> = Vec::new();

            for hint in ANDROID_NAME_HINTS {
                if simple.contains(hint) {
                    let tag = hint.to_lowercase();
                    if !notes.contains(&tag) {
                        penalty += 18;
                        notes.push(tag);
                    }
                }
            }
            if descriptor(data, super_idx).is_some_and(|s| s.starts_with("Landroid/")) {
                penalty += 35;
                notes.push("extends android.*".to_string());
            }
            let android_iface = interfaces.iter().any(|&t| {
                descriptor(data, t as u32).is_some_and(|s| s.starts_with("Landroid/"))
            });
            if android_iface {
                penalty += 15;
                notes.push("implements android.*".to_string());
            }

            let score = 100u32.saturating_sub(penalty.min(100)) as u8;
            let note = if notes.is_empty() {
                "plain class — kandidat portabel".to_string()
            } else {
                notes.join(", ")
            };
            rows.push(PortabilityJson {
                class_name: simple,
                score,
                note,
            });
        }
    }

    rows.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| a.class_name.cmp(&b.class_name))
    });
    rows.truncate(5);
    rows
}

// ── Implementasi ────────────────────────────────────────────────────────────

fn analyze_apk_impl(path: &str) -> Result<ReportJson, AnalyzeError> {
    let trimmed = path.trim();
    if trimmed.is_empty() {
        return Err(AnalyzeError::EmptyPath);
    }

    let meta = fs::metadata(trimmed)
        .map_err(|e| AnalyzeError::Unreadable(format!("metadata gagal: {e}")))?;
    if !meta.is_file() {
        return Err(AnalyzeError::Unreadable("path bukan berkas".to_string()));
    }

    let file = fs::File::open(trimmed)
        .map_err(|e| AnalyzeError::Unreadable(format!("buka berkas gagal: {e}")))?;
    let mut archive = ZipArchive::new(file).map_err(|err| match err {
        zip::result::ZipError::Io(io_err) => AnalyzeError::Unreadable(format!("I/O ZIP: {io_err}")),
        _ => AnalyzeError::NotApk,
    })?;

    let file_name = Path::new(trimmed)
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| trimmed.to_string());

    let mut dex_names: Vec<(String, u64)> = Vec::new();
    let mut native_libs: Vec<String> = Vec::new();
    let mut native_total: u64 = 0;
    let mut dex_total: u64 = 0;

    for index in 0..archive.len() {
        let entry = archive
            .by_index(index)
            .map_err(|e| AnalyzeError::Unreadable(format!("entry #{index}: {e}")))?;
        let name = entry.name().to_string();
        let size = entry.size();
        if is_dex_entry(&name) {
            dex_total += size;
            dex_names.push((name, size));
        } else if is_native_lib(&name) {
            native_total += size;
            native_libs.push(name);
        }
    }

    if dex_names.is_empty() {
        return Err(AnalyzeError::NoDex);
    }

    let mut dexes: Vec<DexInfoJson> = Vec::new();
    let mut dex_tables: Vec<DexData> = Vec::new();
    let mut class_count: u32 = 0;

    for (name, _size) in &dex_names {
        let mut entry = archive
            .by_name(name)
            .map_err(|e| AnalyzeError::Unreadable(format!("buka {name}: {e}")))?;
        let mut buf = Vec::new();
        entry
            .read_to_end(&mut buf)
            .map_err(|e| AnalyzeError::Unreadable(format!("baca {name}: {e}")))?;
        let header: DexHeader = parse_dex_header(&buf)
            .map_err(|e| AnalyzeError::Unreadable(format!("header {name}: {e}")))?;
        class_count += header.class_defs_size;
        dex_tables.push(dex_data(&buf, &header));
        dexes.push(DexInfoJson {
            name: name.clone(),
            version: header.version,
            header_size: header.header_size,
            file_size: header.file_size,
            string_ids: header.string_ids_size,
            type_ids: header.type_ids_size,
            proto_ids: header.proto_ids_size,
            field_ids: header.field_ids_size,
            method_ids: header.method_ids_size,
            class_defs: header.class_defs_size,
        });
    }

    let candidates = build_candidates(&dex_tables);
    let portability = build_portability(&dex_tables);

    Ok(ReportJson {
        ok: true,
        error: None,
        file_name,
        file_size_bytes: meta.len(),
        dex_count: dexes.len() as u32,
        dex_total_size_bytes: dex_total,
        dexes,
        native_lib_count: native_libs.len() as u32,
        native_total_size_bytes: native_total,
        native_libs,
        class_count,
        candidates,
        portability,
    })
}

// ── Tes fixture (host) ──────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use zip::CompressionMethod;
    use zip::write::SimpleFileOptions;

    fn put32(buf: &mut [u8], offset: usize, value: u32) {
        buf[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
    }

    /// Header DEX 0x70 byte valid secukupnya untuk parser T1 (bukan bytecode).
    fn dex_fixture(class_defs: u32, method_ids: u32) -> Vec<u8> {
        let mut buf = vec![0u8; 0x70];
        buf[0..4].copy_from_slice(b"dex\n");
        buf[4..7].copy_from_slice(b"035");
        buf[7] = 0;
        let len = buf.len() as u32;
        put32(&mut buf, 0x28, 0x70);
        put32(&mut buf, 0x38, len);
        put32(&mut buf, 0x60, method_ids);
        put32(&mut buf, 0x68, class_defs);
        buf
    }

    /// DEX kecil tapi **berisi tabel nyata** (seperti hasil kompilasi): 2 string,
    /// 1 type, 1 method, 1 class_def. Layout:
    /// `0x00` header · `0x70` string_ids[2] · `0x78` type_ids[1] ·
    /// `0x7c` class_defs[1] · `0x9c` data string 0 · `0xb1` data string 1 ·
    /// `0xc0` method_ids[1].
    fn realistic_dex_fixture() -> Vec<u8> {
        let mut buf = vec![0u8; 0xc8];
        buf[0..4].copy_from_slice(b"dex\n");
        buf[4..7].copy_from_slice(b"035");
        buf[7] = 0;
        put32(&mut buf, 0x28, 0x70);
        let total = buf.len() as u32;
        put32(&mut buf, 0x38, total);
        // string_ids: 2 entri → offset data string 0 dan 1.
        put32(&mut buf, 0x40, 2);
        put32(&mut buf, 0x44, 0x70);
        put32(&mut buf, 0x70, 0x9c);
        put32(&mut buf, 0x74, 0xb1);
        // type_ids: 1 entri → string idx 0 ("Lcom/example/Hello;").
        put32(&mut buf, 0x48, 1);
        put32(&mut buf, 0x4c, 0x78);
        put32(&mut buf, 0x78, 0);
        // method_ids: 1 entri → class_idx 0, proto 0, name_idx 1 ("parseThing").
        put32(&mut buf, 0x60, 1);
        put32(&mut buf, 0x64, 0xc0);
        put32(&mut buf, 0xc4, 1);
        // class_defs: 1 entri → class_idx 0, super NO_INDEX, source NO_INDEX.
        put32(&mut buf, 0x68, 1);
        put32(&mut buf, 0x6c, 0x7c);
        put32(&mut buf, 0x7c, 0);
        put32(&mut buf, 0x80, 1);
        put32(&mut buf, 0x84, 0xffff_ffff);
        put32(&mut buf, 0x88, 0);
        put32(&mut buf, 0x8c, 0xffff_ffff);
        // string_data[0]: uleb128 len 20 + "Lcom/example/Hello;" + NUL.
        buf[0x9c] = 19;
        buf[0x9d..0xb0].copy_from_slice(b"Lcom/example/Hello;");
        // string_data[1]: uleb128 len 10 + "parseThing" + NUL.
        buf[0xb1] = 10;
        buf[0xb2..0xbc].copy_from_slice(b"parseThing");
        buf
    }

    #[test]
    fn dex_with_real_string_table_parses_candidates_without_panic() {
        let dir = temp_dir("real");
        let apk = dir.join("real.apk");
        write_zip(&apk, &[("classes.dex", &realistic_dex_fixture())]);

        let value: serde_json::Value =
            serde_json::from_str(&analyze_apk(apk.to_str().expect("utf8 path")))
                .expect("JSON valid");

        assert_eq!(value["ok"], true);
        assert_eq!(value["class_count"], 1);
        let candidate = &value["candidates"][0];
        assert_eq!(candidate["class_name"], "Hello");
        assert_eq!(candidate["method_name"], "parseThing");
        assert!(candidate["score"].as_u64().is_some_and(|s| s >= 55));
        assert_eq!(value["portability"][0]["class_name"], "Hello");
        assert_eq!(value["portability"][0]["score"], 100);

        fs::remove_dir_all(&dir).ok();
    }

    fn write_zip(path: &Path, entries: &[(&str, &[u8])]) {
        let file = fs::File::create(path).expect("buat fixture");
        let mut writer = zip::ZipWriter::new(file);
        let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        for (name, data) in entries {
            writer.start_file(*name, options).expect("start_file");
            writer.write_all(data).expect("tulis entry");
        }
        writer.finish().expect("finish zip");
    }

    fn temp_dir(tag: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("tinker-{tag}-{}", std::process::id()));
        fs::create_dir_all(&dir).expect("dir fixture");
        dir
    }

    #[test]
    fn minimal_valid_apk_reports_stats_without_panic() {
        let dir = temp_dir("ok");
        let apk = dir.join("minimal.apk");
        write_zip(
            &apk,
            &[
                ("classes.dex", &dex_fixture(3, 12)),
                ("classes2.dex", &dex_fixture(2, 5)),
                ("lib/arm64-v8a/libdemo.so", b"\x7fELFdemo"),
            ],
        );

        let json = analyze_apk(apk.to_str().expect("utf8 path"));
        let value: serde_json::Value = serde_json::from_str(&json).expect("JSON valid");

        assert_eq!(value["ok"], true);
        assert_eq!(value["dex_count"], 2);
        assert_eq!(value["class_count"], 5);
        assert_eq!(value["native_lib_count"], 1);
        assert_eq!(value["dexes"][0]["class_defs"], 3);
        assert!(value["native_libs"][0]
            .as_str()
            .is_some_and(|s| s.ends_with("libdemo.so")));

        fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn non_apk_text_file_returns_not_apk_error_json() {
        let dir = temp_dir("notapk");
        let file = dir.join("catatan.txt");
        fs::write(&file, "ini teks biasa, bukan zip/apk").expect("tulis teks");

        let json = analyze_apk(file.to_str().expect("utf8 path"));
        let value: serde_json::Value = serde_json::from_str(&json).expect("JSON error valid");

        assert_eq!(value["ok"], false);
        assert_eq!(value["error"]["code"], "not_apk");
        assert!(value["error"]["message"].as_str().is_some());

        fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn zip_without_dex_returns_no_dex_error() {
        let dir = temp_dir("nodex");
        let apk = dir.join("nodex.apk");
        write_zip(&apk, &[("AndroidManifest.xml", b"<?xml version=\"1.0\"?>")]);

        let json = analyze_apk(apk.to_str().expect("utf8 path"));
        let value: serde_json::Value = serde_json::from_str(&json).expect("JSON error valid");

        assert_eq!(value["error"]["code"], "no_dex");

        fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn missing_path_returns_unreadable_error_not_panic() {
        let json = analyze_apk("/tidak/ada/tinker-missing.apk");
        let value: serde_json::Value = serde_json::from_str(&json).expect("JSON error valid");
        assert_eq!(value["ok"], false);
        assert_eq!(value["error"]["code"], "unreadable");
    }

    #[test]
    fn empty_path_returns_empty_path_error() {
        let value: serde_json::Value =
            serde_json::from_str(&analyze_apk("   ")).expect("JSON error valid");
        assert_eq!(value["error"]["code"], "empty_path");
    }

    #[test]
    fn keyword_method_becomes_candidate() {
        let data = DexData {
            strings: vec!["Lcom/example/Loader;".to_string(), "loadConfig".to_string()],
            types: vec![0],
            methods: vec![(0u16, 1u32)],
            classes: vec![],
        };
        let out = build_candidates(&[data]);
        assert_eq!(out.len(), 1);
        assert!(out[0].score >= 55);
        assert!(out[0].reason.starts_with("keyword"));
        assert_eq!(out[0].class_name, "Loader");
    }

    #[test]
    fn activity_class_scores_below_plain_class() {
        let activity = DexData {
            strings: vec![
                "Lcom/example/MainActivity;".to_string(),
                "Landroid/app/Activity;".to_string(),
            ],
            types: vec![0, 1],
            methods: vec![],
            classes: vec![(0u32, 1u32, None, vec![])],
        };
        let plain = DexData {
            strings: vec![
                "Lcom/example/Model;".to_string(),
                "Lcom/example/Base;".to_string(),
            ],
            types: vec![0, 1],
            methods: vec![],
            classes: vec![(0u32, 1u32, None, vec![])],
        };
        let out = build_portability(&[activity, plain]);
        let plain_score = out
            .iter()
            .find(|p| p.class_name == "Model")
            .map(|p| p.score)
            .expect("plain class masuk daftar");
        let activity_score = out
            .iter()
            .find(|p| p.class_name == "MainActivity")
            .map(|p| p.score)
            .expect("activity masuk daftar");
        assert!(plain_score > activity_score);
        assert_eq!(plain_score, 100);
    }
}
