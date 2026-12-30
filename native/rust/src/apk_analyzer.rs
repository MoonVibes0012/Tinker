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
use std::io::Read;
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

#[derive(Serialize, Debug)]
pub struct CandidateJson {
    /// Simple name (kompatibel rev B/C).
    pub class_name: String,
    pub method_name: String,
    pub score: u8,
    pub reason: String,
    /// Package dotted (mis. `com.example.app`); kosong bila class tanpa package.
    pub package: String,
    /// Nama lengkap dotted (mis. `com.example.app.Calc`).
    pub full_name: String,
    /// True bila package termasuk prefix framework/library (lihat [FRAMEWORK_PREFIXES]).
    pub is_framework: bool,
    /// Descriptor DEX asli `Lcom/foo/Bar;` (rev E.1) — kunci seleksi kanonik
    /// yang sama dengan `app_classes[].descriptor` dan CSV `generateBlueprint`.
    pub descriptor: String,
}

#[derive(Serialize, Debug)]
pub struct PortabilityJson {
    /// Simple name (kompatibel rev B/C).
    pub class_name: String,
    pub score: u8,
    pub note: String,
    /// Package dotted (mis. `com.example.app`).
    pub package: String,
    /// Nama lengkap dotted (mis. `com.example.app.Calc`).
    pub full_name: String,
    /// True bila package termasuk prefix framework/library.
    pub is_framework: bool,
    /// `plain` | `android` | `framework` — kategori heuristik.
    pub category: String,
    /// Descriptor DEX asli `Lcom/foo/Bar;` (rev E.1) — kunci seleksi kanonik.
    pub descriptor: String,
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
    /// Semua class non-framework yang ditemukan (rev E, T2): bahan daftar
    /// "Semua kandidat app" di UI. Dibatasi [MAX_APP_CLASS_ENTRIES].
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub app_classes: Vec<AppClassJson>,
}

/// Satu class app (non-framework) untuk daftar pilihan T2.
#[derive(Serialize, Debug, Clone, PartialEq, Eq)]
pub struct AppClassJson {
    /// Descriptor asli `Lcom/foo/Bar;` — format yang dipakai CSV T2.
    pub descriptor: String,
    /// Nama lengkap dotted `com.foo.Bar`.
    pub full_name: String,
    pub package: String,
    /// Proksi ukuran logic: jumlah method milik class di `method_ids`.
    pub method_count: u32,
    /// `plain` | `android` — heuristik ketergantungan Android.
    pub category: String,
}

/// Batas daftar app class pada laporan T1 (UI bisa scroll; batas pemilihan
/// saat generate dibatasi terpisah oleh `scaffold_gen::MAX_SELECTED_CLASSES`).
pub const MAX_APP_CLASS_ENTRIES: usize = 200;

#[derive(Serialize)]
pub struct ErrorPayload {
    pub code: String,
    pub message: String,
    /// Detail teknis (penyebab I/O, nama tabel DEX, panic payload).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub detail: Option<String>,
    /// Lokasi panic `file:line` (hanya untuk `panic`).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub location: Option<String>,
    /// Konteks panggilan (mis. `analyze_apk: /cache/.../picked.apk`).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub context: Option<String>,
}

#[derive(Serialize)]
pub struct ErrorEnvelope {
    pub ok: bool,
    pub error: ErrorPayload,
}

// ── Error terstruktur (tidak pernah panic ke JVM) ──────────────────────────

/// Batas ukuran satu entry DEX setelah dekompresi (anti decompression bomb).
pub const MAX_DEX_BYTES: u64 = 128 * 1024 * 1024;

/// Panjang maksimum string yang dibaca dari string_data (cukup untuk nama
/// class/method; bukan untuk menyalin seluruh isi string).
const MAX_STRING_BYTES: usize = 1024;

/// Batas jumlah entri per id-table yang benar-benar diproses.
const MAX_TABLE_ENTRIES: usize = 65_536;

#[derive(Debug)]
pub enum AnalyzeError {
    /// Path kosong/whitespace.
    EmptyPath,
    /// Bukan arsip ZIP (bukan APK valid).
    NotApk,
    /// Arsip valid tapi tidak ada `classes*.dex`.
    NoDex,
    /// ZIP rusak / entry gagal dibaca / kompresi tak didukung.
    InvalidArchive(String),
    /// Header atau id-table DEX tidak valid / terpotong / di luar batas.
    DexParseError(String),
    /// Entry DEX melebihi batas dekompresi yang diizinkan.
    DexTooLarge(String),
    /// I/O / pembacaan berkas gagal.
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
            AnalyzeError::InvalidArchive(_) => "invalid_archive",
            AnalyzeError::DexParseError(_) => "dex_parse_error",
            AnalyzeError::DexTooLarge(_) => "dex_too_large",
            AnalyzeError::Unreadable(_) => "unreadable",
            AnalyzeError::Panic => "panic",
        }
    }

    pub fn message(&self) -> String {
        match self {
            AnalyzeError::EmptyPath => "Path APK kosong.".to_string(),
            AnalyzeError::NotApk => "Bukan APK valid: berkas bukan arsip ZIP.".to_string(),
            AnalyzeError::NoDex => "Tidak ada DEX (classes*.dex) di dalam berkas.".to_string(),
            AnalyzeError::InvalidArchive(detail) => {
                format!("Arsip APK rusak atau tidak didukung: {detail}")
            }
            AnalyzeError::DexParseError(detail) => {
                format!("DEX tidak bisa dibaca (header/id-table tidak valid): {detail}")
            }
            AnalyzeError::DexTooLarge(detail) => {
                format!("Entry DEX melebihi batas {MAX_DEX_BYTES} byte: {detail}")
            }
            AnalyzeError::Unreadable(detail) => format!("Tidak bisa baca file: {detail}"),
            AnalyzeError::Panic => "Analisis gagal di native (panic).".to_string(),
        }
    }

    /// Detail teknis tambahan (untuk ditampilkan/disalin user dari HP).
    pub fn detail(&self) -> Option<String> {
        match self {
            AnalyzeError::InvalidArchive(d) | AnalyzeError::DexParseError(d)
            | AnalyzeError::DexTooLarge(d) | AnalyzeError::Unreadable(d) => Some(d.clone()),
            _ => None,
        }
    }
}

pub fn error_json(err: &AnalyzeError) -> String {
    let envelope = ErrorEnvelope {
        ok: false,
        error: ErrorPayload {
            code: err.code().to_string(),
            message: err.message(),
            detail: err.detail(),
            location: None,
            context: None,
        },
    };
    serde_json::to_string(&envelope).unwrap_or_else(|_| {
        r#"{"ok":false,"error":{"code":"panic","message":"serializer JSON gagal"}}"#.to_string()
    })
}

/// JSON error untuk panic: `code=panic` + `detail` (payload panic),
/// `location` (`file:line`), dan `context` — semuanya bisa dibaca user
/// langsung dari HP tanpa `adb logcat`.
pub fn panic_error_json() -> String {
    panic_error_json_with("analyze_apk")
}

pub fn panic_error_json_with(context: &str) -> String {
    let record = crate::take_last_panic();
    let envelope = ErrorEnvelope {
        ok: false,
        error: ErrorPayload {
            code: AnalyzeError::Panic.code().to_string(),
            message: AnalyzeError::Panic.message(),
            detail: Some(
                record
                    .as_ref()
                    .map(|r| r.payload.clone())
                    .unwrap_or_else(|| "payload panic tidak tertangkap hook".to_string()),
            ),
            location: Some(
                record
                    .as_ref()
                    .map(|r| r.location.clone())
                    .unwrap_or_else(|| "unknown".to_string()),
            ),
            context: Some(context.to_string()),
        },
    };
    serde_json::to_string(&envelope).unwrap_or_else(|_| {
        r#"{"ok":false,"error":{"code":"panic","message":"serializer JSON gagal"}}"#.to_string()
    })
}

/// Entry point JNI: selalu mengembalikan String JSON; kegagalan jadi
/// `{ok:false,error:{code,message,...}}`, bukan panic yang menyeberang ke JVM.
/// Badan analisis dibungkus `catch_unwind` di sini (lapis kedua setelah
/// `catch_unwind` di `jni_bridge`), jadi pemanggil host pun tidak pernah panic.
pub fn analyze_apk(path: &str) -> String {
    crate::install_panic_hook();
    let _ = crate::take_last_panic();
    let context = format!("analyze_apk: {path}");

    let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| analyze_apk_impl(path)));
    match outcome {
        Ok(Ok(report)) => serde_json::to_string(&report).unwrap_or_else(|e| {
            error_json(&AnalyzeError::Unreadable(format!("serializer: {e}")))
        }),
        Ok(Err(err)) => error_json(&err),
        Err(_) => panic_error_json_with(&context),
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

/// Native library: tepat `lib/<abi>/<nama>.so` (bukan subfolder lebih dalam).
fn is_native_lib(name: &str) -> bool {
    let mut parts = name.split('/');
    match (parts.next(), parts.next(), parts.next(), parts.next()) {
        (Some("lib"), Some(abi), Some(file), None) => {
            !abi.is_empty() && file.len() > 3 && file.ends_with(".so")
        }
        _ => false,
    }
}

// ── Parser ringan id-table (string/type/method/class_def) — TIDAK ada
// ── pembacaan code item/bytecode. Semua akses byte lewat batas terperiksa.

/// class_def: (class_type_idx, super_type_idx, source_string_idx, interface_type_idx).
type ClassDefRow = (u32, u32, Option<u32>, Vec<u16>);

/// Satu baris `proto_ids` (12 byte): shorty_idx, return_type_idx, parameters_off.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct ProtoRow {
    pub shorty_string_idx: u32,
    pub return_type_idx: u32,
    pub parameters_off: u32,
}

/// Satu baris `method_ids` (8 byte).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct MethodIdRow {
    pub class_idx: u16,
    pub proto_idx: u16,
    pub name_idx: u32,
}

/// Tabel id DEX yang sudah diparing (dipakai T1 dan T2 scaffold generator).
#[derive(Debug, Default)]
pub(crate) struct DexData {
    pub strings: Vec<String>,
    /// type_ids → index ke `strings` (descriptor `Lcom/foo/Bar;`).
    pub types: Vec<u32>,
    pub methods: Vec<MethodIdRow>,
    /// proto_ids (rev E: dibutuhkan T2 untuk signature stub).
    pub protos: Vec<ProtoRow>,
    /// type_idx parameter per proto (index sejajar `protos`).
    pub proto_params: Vec<Vec<u16>>,
    pub classes: Vec<ClassDefRow>,
}

impl DexData {
    /// Descriptor type index → string descriptor, mis. `Lcom/foo/Bar;`.
    pub(crate) fn descriptor(&self, type_idx: u32) -> Option<&str> {
        let string_idx = *self.types.get(type_idx as usize)?;
        self.strings.get(string_idx as usize).map(String::as_str)
    }
}

/// Baca u32 little-endian di `off`; `None` kalau di luar batas buffer.
fn u32_at(b: &[u8], off: usize) -> Option<u32> {
    let end = off.checked_add(4)?;
    if end > b.len() {
        return None;
    }
    Some(u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]]))
}

/// Baca u16 little-endian di `off`; `None` kalau di luar batas buffer.
fn u16_at(b: &[u8], off: usize) -> Option<u16> {
    let end = off.checked_add(2)?;
    if end > b.len() {
        return None;
    }
    Some(u16::from_le_bytes([b[off], b[off + 1]]))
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

/// Jumlah entri tabel yang benar-benar muat di buffer: `(base, n)`.
/// `base` adalah offset tabel itu sendiri (bukan nilai elemen pertama).
fn table_span(b: &[u8], off: u32, count: u32, entry_size: usize) -> (usize, usize) {
    if off == 0 || count == 0 || entry_size == 0 {
        return (0, 0);
    }
    let base = off as usize;
    let Some(avail) = b.len().checked_sub(base) else {
        return (base, 0);
    };
    let fit = avail / entry_size;
    let n = (count as usize).min(fit).min(MAX_TABLE_ENTRIES);
    (base, n)
}

/// Isi `string_data_item` di `start`: uleb128 panjang + byte MUTF-8 + NUL.
/// `None` kalau offset di luar buffer; string selalu dibatasi [MAX_STRING_BYTES].
fn read_string_data(b: &[u8], start: usize) -> Option<String> {
    if start >= b.len() {
        return None;
    }
    let mut pos = start;
    let _utf16_len = uleb128(b, &mut pos)?;
    let from = pos.min(b.len());
    let limit = from.saturating_add(MAX_STRING_BYTES).min(b.len());
    let mut to = from;
    while to < limit && b[to] != 0 {
        to += 1;
    }
    Some(String::from_utf8_lossy(&b[from..to]).into_owned())
}

/// `string_ids` = array u32 offset `string_data_item`, mulai di `off`.
/// Indeks yang tidak valid diisi string kosong supaya posisi tetap sejajar
/// dengan `type_ids`/`method_ids` yang merujuk indeks string.
fn parse_strings(b: &[u8], off: u32, count: u32) -> Vec<String> {
    let (base, n) = table_span(b, off, count, 4);
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        let value = u32_at(b, base + 4 * i)
            .and_then(|str_off| read_string_data(b, str_off as usize))
            .unwrap_or_default();
        out.push(value);
    }
    out
}

/// `type_ids` = array u32 indeks string (descriptor `Lcom/foo/Bar;`).
fn parse_types(b: &[u8], off: u32, count: u32) -> Vec<u32> {
    let (base, n) = table_span(b, off, count, 4);
    (0..n)
        .map(|i| u32_at(b, base + 4 * i).unwrap_or(0))
        .collect()
}

/// `method_ids` = array 8 byte: class_idx u16, proto_idx u16, name_idx u32.
fn parse_methods(b: &[u8], off: u32, count: u32) -> Vec<MethodIdRow> {
    let (base, n) = table_span(b, off, count, 8);
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        let entry = base + 8 * i;
        out.push(MethodIdRow {
            class_idx: u16_at(b, entry).unwrap_or(0),
            proto_idx: u16_at(b, entry + 2).unwrap_or(0),
            name_idx: u32_at(b, entry + 4).unwrap_or(0),
        });
    }
    out
}

/// `proto_ids` = array 12 byte: shorty_idx u32, return_type_idx u32,
/// parameters_off u32 (offset `type_list` parameter, 0 = tanpa parameter).
fn parse_protos(b: &[u8], off: u32, count: u32) -> Vec<ProtoRow> {
    let (base, n) = table_span(b, off, count, 12);
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        let entry = base + 12 * i;
        out.push(ProtoRow {
            shorty_string_idx: u32_at(b, entry).unwrap_or(0),
            return_type_idx: u32_at(b, entry + 4).unwrap_or(0),
            parameters_off: u32_at(b, entry + 8).unwrap_or(0),
        });
    }
    out
}

/// `type_list` di `off`: u32 size + u16 type_idx per entri → daftar type_idx.
/// `None` bila offset 0 / di luar batas; dibatasi [MAX_TABLE_ENTRIES] entri.
pub(crate) fn read_type_list(b: &[u8], off: u32) -> Option<Vec<u16>> {
    if off == 0 {
        return None;
    }
    let base = off as usize;
    let count = u32_at(b, base)? as usize;
    if count > MAX_TABLE_ENTRIES {
        return None;
    }
    let mut out = Vec::with_capacity(count);
    for j in 0..count {
        out.push(u16_at(b, base + 4 + 2 * j)?);
    }
    Some(out)
}

/// `class_defs` = array 32 byte; T1 hanya membaca class_idx, superclass_idx,
/// interfaces_off, source_file_idx.
fn parse_classes(b: &[u8], off: u32, count: u32) -> Vec<ClassDefRow> {
    let (base, n) = table_span(b, off, count, 32);
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        let entry = base + 32 * i;
        let Some(class_idx) = u32_at(b, entry) else {
            continue;
        };
        let super_idx = u32_at(b, entry + 8).unwrap_or(0xffff_ffff);
        let ifaces_off = u32_at(b, entry + 12).unwrap_or(0);
        let source_raw = u32_at(b, entry + 16).unwrap_or(0xffff_ffff);
        let source = (source_raw != 0xffff_ffff).then_some(source_raw);
        let mut interfaces = Vec::new();
        if ifaces_off != 0 {
            let if_base = ifaces_off as usize;
            if let Some(if_count) = u32_at(b, if_base) {
                let Some(avail) = b.len().checked_sub(if_base.saturating_add(4)) else {
                    out.push((class_idx, super_idx, source, interfaces));
                    continue;
                };
                let n_if = (if_count as usize).min(avail / 2).min(MAX_TABLE_ENTRIES);
                for j in 0..n_if {
                    if let Some(t) = u16_at(b, if_base + 4 + 2 * j) {
                        interfaces.push(t);
                    }
                }
            }
        }
        out.push((class_idx, super_idx, source, interfaces));
    }
    out
}

/// Validasi header: ukuran header, `file_size`, dan tabel yang akan dibaca
/// harus muat di dalam buffer. Gagal → `DexParseError` (bukan panic).
fn validate_dex_layout(header: &DexHeader, len: usize) -> Result<(), String> {
    if header.header_size < 0x70 {
        return Err(format!("header_size {} < 0x70", header.header_size));
    }
    if header.file_size as usize > len {
        return Err(format!(
            "file_size {} melebihi isi entry {len} byte",
            header.file_size
        ));
    }
    let tables: [(&str, u32, u32, usize); 4] = [
        ("string_ids", header.string_ids_off, header.string_ids_size, 4),
        ("type_ids", header.type_ids_off, header.type_ids_size, 4),
        ("method_ids", header.method_ids_off, header.method_ids_size, 8),
        ("class_defs", header.class_defs_off, header.class_defs_size, 32),
    ];
    for (name, off, count, entry_size) in tables {
        if count == 0 {
            continue;
        }
        let Some(need) = (count as usize).checked_mul(entry_size) else {
            return Err(format!("{name}: ukuran tabel overflow"));
        };
        let Some(end) = (off as usize).checked_add(need) else {
            return Err(format!("{name}: offset overflow"));
        };
        if off == 0 || end > len {
            return Err(format!(
                "{name}: tabel di luar batas berkas (off={off}, count={count}, len={len})"
            ));
        }
    }
    Ok(())
}

fn dex_data(bytes: &[u8], header: &DexHeader) -> DexData {
    let mut data = DexData {
        strings: parse_strings(bytes, header.string_ids_off, header.string_ids_size),
        types: parse_types(bytes, header.type_ids_off, header.type_ids_size),
        methods: parse_methods(bytes, header.method_ids_off, header.method_ids_size),
        protos: parse_protos(bytes, header.proto_ids_off, header.proto_ids_size),
        classes: parse_classes(bytes, header.class_defs_off, header.class_defs_size),
        proto_params: Vec::new(),
    };
    // Resolusi parameter proto (type_list per proto) dilakukan di sini karena
    // butuh byte mentah; disimpan sebagai daftar type_idx per proto.
    data.proto_params = data
        .protos
        .iter()
        .map(|proto| read_type_list(bytes, proto.parameters_off).unwrap_or_default())
        .collect();
    data
}

/// `Lcom/foo/Bar;` → `Bar` (heuristik nama, bukan resolusi paket penuh).
pub(crate) fn simple_class_name(descriptor: &str) -> String {
    let stripped = descriptor.strip_prefix('L').unwrap_or(descriptor);
    let stripped = stripped.strip_suffix(';').unwrap_or(stripped);
    let base = stripped.rsplit('/').next().unwrap_or(stripped);
    base.chars()
        .filter(|c| c.is_alphanumeric() || *c == '_')
        .collect()
}

/// `Lcom/foo/Bar;` → `com.foo.Bar` (nama lengkap dotted, termasuk `$` inner).
pub(crate) fn full_class_name(descriptor: &str) -> String {
    let stripped = descriptor.strip_prefix('L').unwrap_or(descriptor);
    let stripped = stripped.strip_suffix(';').unwrap_or(stripped);
    stripped.replace('/', ".")
}

/// `com.foo.Bar` → `com.foo`; class tanpa package → string kosong.
pub(crate) fn package_of(full_name: &str) -> String {
    match full_name.rfind('.') {
        Some(idx) => full_name[..idx].to_string(),
        None => String::new(),
    }
}

/// Prefix package framework/library (dotted) — rev D. Class dengan prefix ini
/// BUKAN kandidat logic app: tidak diberi skor 100, tidak diprioritaskan di
/// top-5. Daftar ini sengaja eksplisit dan didokumentasikan di README §Rustify T1.
pub const FRAMEWORK_PREFIXES: [&str; 15] = [
    "android.",
    "androidx.",
    "java.",
    "javax.",
    "kotlin.",
    "kotlinx.",
    "dalvik.",
    "org.jetbrains.",
    "com.google.android.",
    "com.android.",
    "sun.",
    "org.xmlpull.",
    "org.xml.",
    "org.json.",
    "org.apache.",
];

/// True bila nama lengkap class berpackage framework/library.
pub(crate) fn is_framework_name(full_name: &str) -> bool {
    FRAMEWORK_PREFIXES
        .iter()
        .any(|prefix| full_name.starts_with(prefix))
}

/// Jumlah method per class (dari `method_ids`), sebagai tie-break bermakna.
fn method_counts(dexes: &[DexData]) -> BTreeMap<String, u32> {
    let mut counts: BTreeMap<String, u32> = BTreeMap::new();
    for data in dexes {
        for row in &data.methods {
            let class_type = row.class_idx;
            if let Some(desc) = data.descriptor(class_type as u32) {
                *counts.entry(desc.to_string()).or_insert(0) += 1;
            }
        }
    }
    counts
}

// ── Heuristik kandidat hot-path (lihat rumus di README) ─────────────────────

/// Pola nama method yang umum di jalur panas (heuristik nama, bukan profil runtime).
const HOT_KEYWORDS: [&str; 15] = [
    "parse", "load", "query", "render", "format", "tokenize", "process", "compute", "decode",
    "encode", "serialize", "read", "write", "scan", "filter",
];

fn build_candidates(dexes: &[DexData]) -> Vec<CandidateJson> {
    let mut frequency: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
    let counts = method_counts(dexes);
    let mut rows: Vec<(String, String, String, u32)> = Vec::new();

    for data in dexes {
        for row in &data.methods {
            let class_type = row.class_idx;
            let name_idx = row.name_idx;
            let Some(class_desc) = data.descriptor(class_type as u32) else {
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
            let class_methods = counts.get(class_desc).copied().unwrap_or(0);
            rows.push((class_desc.to_string(), method.clone(), lower, class_methods));
        }
    }

    let mut out: Vec<(CandidateJson, u32)> = Vec::new();
    for (class_desc, method, lower, class_methods) in rows {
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
        let full_name = full_class_name(&class_desc);
        let is_framework = is_framework_name(&full_name);
        // Framework/library bukan kandidat logic app: skor ditahan ≤ 30 dan
        // label eksplisit, sehingga kandidat app selalu di atasnya.
        if is_framework {
            score = score.min(30);
            reason = if reason.is_empty() {
                "framework/library".to_string()
            } else {
                format!("framework/library · {reason}")
            };
        }
        out.push((
            CandidateJson {
                class_name: simple_class_name(&class_desc),
                method_name: method,
                score: score.min(100) as u8,
                reason,
                package: package_of(&full_name),
                full_name,
                is_framework,
                descriptor: class_desc,
            },
            class_methods,
        ));
    }

    // Tie-break bermakna: skor → kandidat app sebelum framework → jumlah
    // method class (proksi ukuran logic) → nama method → nama lengkap.
    out.sort_by(|(a, ma), (b, mb)| {
        b.score
            .cmp(&a.score)
            .then_with(|| a.is_framework.cmp(&b.is_framework))
            .then_with(|| mb.cmp(ma))
            .then_with(|| a.method_name.cmp(&b.method_name))
            .then_with(|| a.full_name.cmp(&b.full_name))
    });
    out.dedup_by(|(a, _), (b, _)| a.full_name == b.full_name && a.method_name == b.method_name);
    out.truncate(5);
    out.into_iter().map(|(candidate, _)| candidate).collect()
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
    let counts = method_counts(dexes);
    // (entry, jumlah method class) — jumlah method hanya untuk tie-break.
    let mut rows: Vec<(PortabilityJson, u32)> = Vec::new();

    for data in dexes {
        for &(class_idx, super_idx, _source, ref interfaces) in &data.classes {
            let Some(desc) = data.descriptor(class_idx) else {
                continue;
            };
            if !seen.insert(desc.to_string()) {
                continue;
            }
            let simple = simple_class_name(desc);
            let full_name = full_class_name(desc);
            let package = package_of(&full_name);
            let class_methods = counts.get(desc).copied().unwrap_or(0);

            // Framework/library: bukan kode app. Skor 0 (bukan 100) + label
            // eksplisit; tetap muncul hanya bila tidak ada cukup kandidat app.
            if is_framework_name(&full_name) {
                rows.push((
                    PortabilityJson {
                        class_name: simple,
                        score: 0,
                        note: "framework/library — bukan kode app".to_string(),
                        package,
                        full_name,
                        is_framework: true,
                        category: "framework".to_string(),
                        descriptor: desc.to_string(),
                    },
                    class_methods,
                ));
                continue;
            }

            let super_desc = data.descriptor(super_idx);
            let iface_descs: Vec<&str> = interfaces
                .iter()
                .filter_map(|&t| data.descriptor(u32::from(t)))
                .collect();
            let (score, category, note) = portability_eval(&simple, super_desc, &iface_descs);
            rows.push((
                PortabilityJson {
                    class_name: simple,
                    score,
                    note,
                    package,
                    full_name,
                    is_framework: false,
                    category: category.to_string(),
                    descriptor: desc.to_string(),
                },
                class_methods,
            ));
        }
    }

    // Tie-break bermakna: skor → app sebelum framework → jumlah method class
    // → nama lengkap (bukan alfabetis murni).
    rows.sort_by(|(a, ma), (b, mb)| {
        b.score
            .cmp(&a.score)
            .then_with(|| a.is_framework.cmp(&b.is_framework))
            .then_with(|| mb.cmp(ma))
            .then_with(|| a.full_name.cmp(&b.full_name))
    });
    rows.truncate(5);
    rows.into_iter().map(|(entry, _)| entry).collect()
}

// ── Implementasi ────────────────────────────────────────────────────────────

/// Cek 4 byte awal: tanda tangan lokal ZIP (`PK\x03\x04`), EOCD kosong
/// (`PK\x05\x06`), atau spanned (`PK\x07\x08`). Bukan ZIP → `not_apk`,
/// bukan `invalid_archive`.
fn has_zip_magic(path: &str) -> bool {
    let Ok(mut file) = fs::File::open(path) else {
        return false;
    };
    let mut magic = [0u8; 4];
    let mut read = 0;
    while read < magic.len() {
        match file.read(&mut magic[read..]) {
            Ok(0) | Err(_) => return false,
            Ok(n) => read += n,
        }
    }
    &magic[0..2] == b"PK" && matches!(magic[2..4], [3, 4] | [5, 6] | [7, 8])
}

/// Gagal membaca entry dex dengan batas ukuran.
#[derive(Debug)]
enum BoundedReadError {
    Io(std::io::Error),
    TooLarge(u64),
}

/// Baca seluruh isi entry tapi berhenti di `max + 1` byte: ukuran deklarasi
/// header ZIP bisa berbohong, jadi batas dicek pada ukuran deklarasi **dan**
/// pada byte yang benar-benar terbaca.
fn read_bounded<R: Read>(mut reader: R, declared_size: u64, max: u64) -> Result<Vec<u8>, BoundedReadError> {
    if declared_size > max {
        return Err(BoundedReadError::TooLarge(declared_size));
    }
    let mut buf = Vec::new();
    reader
        .by_ref()
        .take(max.saturating_add(1))
        .read_to_end(&mut buf)
        .map_err(BoundedReadError::Io)?;
    if buf.len() as u64 > max {
        return Err(BoundedReadError::TooLarge(buf.len() as u64));
    }
    Ok(buf)
}

/// Hasil pemuatan APK: nama berkas + tabel id DEX + statistik ringkas.
/// Dipakai T1 ([analyze_apk_impl]) dan T2 (`scaffold_gen::load_apk_tables`).
pub(crate) struct LoadedApk {
    pub file_name: String,
    pub file_size_bytes: u64,
    pub dexes: Vec<DexInfoJson>,
    pub dex_tables: Vec<DexData>,
    pub dex_total: u64,
    pub class_count: u32,
    pub native_libs: Vec<String>,
    pub native_total: u64,
}

/// Buka APK dan paring semua id-table DEX (dipakai ulang T1 + T2).
pub(crate) fn load_apk(path: &str) -> Result<LoadedApk, AnalyzeError> {
    let trimmed = path.trim();
    if trimmed.is_empty() {
        return Err(AnalyzeError::EmptyPath);
    }

    let meta = fs::metadata(trimmed)
        .map_err(|e| AnalyzeError::Unreadable(format!("metadata gagal: {e}")))?;
    if !meta.is_file() {
        return Err(AnalyzeError::Unreadable("path bukan berkas".to_string()));
    }

    if !has_zip_magic(trimmed) {
        return Err(AnalyzeError::NotApk);
    }

    let file = fs::File::open(trimmed)
        .map_err(|e| AnalyzeError::Unreadable(format!("buka berkas gagal: {e}")))?;
    let mut archive = ZipArchive::new(file).map_err(|err| match err {
        zip::result::ZipError::Io(io_err) => AnalyzeError::Unreadable(format!("I/O ZIP: {io_err}")),
        other => AnalyzeError::InvalidArchive(other.to_string()),
    })?;

    let file_name = Path::new(trimmed)
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| trimmed.to_string());

    // (index entry, nama, ukuran deklarasi)
    let mut dex_entries: Vec<(usize, String, u64)> = Vec::new();
    let mut native_libs: Vec<String> = Vec::new();
    let mut native_total: u64 = 0;
    let mut dex_total: u64 = 0;

    for index in 0..archive.len() {
        let entry = archive
            .by_index(index)
            .map_err(|e| AnalyzeError::InvalidArchive(format!("entry #{index}: {e}")))?;
        let name = entry.name().to_string();
        let size = entry.size();
        if is_dex_entry(&name) {
            dex_total = dex_total.saturating_add(size);
            dex_entries.push((index, name, size));
        } else if is_native_lib(&name) {
            native_total = native_total.saturating_add(size);
            native_libs.push(name);
        }
    }

    if dex_entries.is_empty() {
        return Err(AnalyzeError::NoDex);
    }

    let mut dexes: Vec<DexInfoJson> = Vec::new();
    let mut dex_tables: Vec<DexData> = Vec::new();
    let mut class_count: u32 = 0;

    for (index, name, declared_size) in &dex_entries {
        let entry = archive
            .by_index(*index)
            .map_err(|e| AnalyzeError::InvalidArchive(format!("buka {name}: {e}")))?;
        let buf = read_bounded(entry, *declared_size, MAX_DEX_BYTES).map_err(|e| match e {
            BoundedReadError::Io(io_err) => {
                AnalyzeError::InvalidArchive(format!("baca {name}: {io_err}"))
            }
            BoundedReadError::TooLarge(size) => {
                AnalyzeError::DexTooLarge(format!("{name}: {size} byte"))
            }
        })?;
        let header: DexHeader = parse_dex_header(&buf)
            .map_err(|e| AnalyzeError::DexParseError(format!("{name}: {e}")))?;
        validate_dex_layout(&header, buf.len())
            .map_err(|e| AnalyzeError::DexParseError(format!("{name}: {e}")))?;
        class_count = class_count.saturating_add(header.class_defs_size);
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

    Ok(LoadedApk {
        file_name,
        file_size_bytes: meta.len(),
        dexes,
        dex_tables,
        dex_total,
        class_count,
        native_libs,
        native_total,
    })
}

fn analyze_apk_impl(path: &str) -> Result<ReportJson, AnalyzeError> {
    let loaded = load_apk(path)?;
    let candidates = build_candidates(&loaded.dex_tables);
    let portability = build_portability(&loaded.dex_tables);
    let app_classes = build_app_classes(&loaded.dex_tables);

    Ok(ReportJson {
        ok: true,
        error: None,
        file_name: loaded.file_name,
        file_size_bytes: loaded.file_size_bytes,
        dex_count: loaded.dexes.len() as u32,
        dex_total_size_bytes: loaded.dex_total,
        dexes: loaded.dexes,
        native_lib_count: loaded.native_libs.len() as u32,
        native_total_size_bytes: loaded.native_total,
        native_libs: loaded.native_libs,
        class_count: loaded.class_count,
        candidates,
        portability,
        app_classes,
    })
}

/// Evaluasi portabilitas satu class (rev E: dipakai ulang T2 untuk komentar
/// skor di stub). Aturan sama dengan [build_portability]: penalti nama hint
/// Android (18/hint), superclass `Landroid/` (35), interface `Landroid/` (15).
pub(crate) fn portability_eval(
    simple_name: &str,
    super_desc: Option<&str>,
    iface_descs: &[&str],
) -> (u8, &'static str, String) {
    let mut penalty: u32 = 0;
    let mut notes: Vec<String> = Vec::new();
    for hint in ANDROID_NAME_HINTS {
        if simple_name.contains(hint) {
            let tag = hint.to_lowercase();
            if !notes.contains(&tag) {
                penalty += 18;
                notes.push(tag);
            }
        }
    }
    if super_desc.is_some_and(|s| s.starts_with("Landroid/") || s.starts_with("android.")) {
        penalty += 35;
        notes.push("extends android.*".to_string());
    }
    if iface_descs.iter().any(|s| s.starts_with("Landroid/")) {
        penalty += 15;
        notes.push("implements android.*".to_string());
    }
    let score = 100u32.saturating_sub(penalty.min(100)) as u8;
    if notes.is_empty() {
        (score, "plain", "plain logic class — kandidat portabel".to_string())
    } else {
        (score, "android", format!("Android-dependent: {}", notes.join(", ")))
    }
}

/// Semua class non-framework di id-table (dedup lintas dex), diurut jumlah
/// method → nama. Framework DILUARAN (UI menampilkan top-5 dengan label).
pub(crate) fn build_app_classes(dexes: &[DexData]) -> Vec<AppClassJson> {
    let counts = method_counts(dexes);
    let mut seen: BTreeSet<String> = BTreeSet::new();
    let mut rows: Vec<(AppClassJson, u32)> = Vec::new();
    for data in dexes {
        for &(class_idx, super_idx, _source, ref interfaces) in &data.classes {
            let Some(desc) = data.descriptor(class_idx) else {
                continue;
            };
            if !seen.insert(desc.to_string()) {
                continue;
            }
            let full_name = full_class_name(desc);
            if is_framework_name(&full_name) {
                continue;
            }
            let simple = simple_class_name(desc);
            let android_dependent = ANDROID_NAME_HINTS.iter().any(|hint| simple.contains(*hint))
                || data.descriptor(super_idx).is_some_and(|s| s.starts_with("Landroid/"))
                || interfaces.iter().any(|&t| {
                    data.descriptor(u32::from(t)).is_some_and(|s| s.starts_with("Landroid/"))
                });
            rows.push((
                AppClassJson {
                    descriptor: desc.to_string(),
                    package: package_of(&full_name),
                    full_name,
                    method_count: counts.get(desc).copied().unwrap_or(0),
                    category: if android_dependent { "android" } else { "plain" }.to_string(),
                },
                counts.get(desc).copied().unwrap_or(0),
            ));
        }
    }
    rows.sort_by(|(a, ma), (b, mb)| mb.cmp(ma).then_with(|| a.full_name.cmp(&b.full_name)));
    rows.truncate(MAX_APP_CLASS_ENTRIES);
    rows.into_iter().map(|(entry, _)| entry).collect()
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

    /// DEX minimal valid untuk parser T1 (bukan bytecode): header 0x70 byte,
    /// tabel `method_ids` (8 byte/entri) dan `class_defs` (32 byte/entri)
    /// yang benar-benar ada di buffer, dengan offset sesuai.
    fn dex_fixture(class_defs: u32, method_ids: u32) -> Vec<u8> {
        let method_off: u32 = 0x70;
        let class_off: u32 = method_off + method_ids * 8;
        let total: u32 = class_off + class_defs * 32;
        let mut buf = vec![0u8; total as usize];
        buf[0..4].copy_from_slice(b"dex\n");
        buf[4..7].copy_from_slice(b"035");
        buf[7] = 0;
        put32(&mut buf, 0x24, 0x70);
        put32(&mut buf, 0x20, total);
        put32(&mut buf, 0x28, 0x1234_5678);
        put32(&mut buf, 0x58, method_ids);
        put32(&mut buf, 0x5c, if method_ids > 0 { method_off } else { 0 });
        put32(&mut buf, 0x60, class_defs);
        put32(&mut buf, 0x64, if class_defs > 0 { class_off } else { 0 });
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
        put32(&mut buf, 0x20, total);
        put32(&mut buf, 0x24, 0x70);
        put32(&mut buf, 0x28, 0x1234_5678);
        // string_ids: 2 entri → offset data string 0 dan 1.
        put32(&mut buf, 0x38, 2);
        put32(&mut buf, 0x3c, 0x70);
        put32(&mut buf, 0x70, 0x9c);
        put32(&mut buf, 0x74, 0xb1);
        // type_ids: 1 entri → string idx 0 ("Lcom/example/Hello;").
        put32(&mut buf, 0x40, 1);
        put32(&mut buf, 0x44, 0x78);
        put32(&mut buf, 0x78, 0);
        // method_ids: 1 entri → class_idx 0, proto 0, name_idx 1 ("parseThing").
        put32(&mut buf, 0x58, 1);
        put32(&mut buf, 0x5c, 0xc0);
        put32(&mut buf, 0xc4, 1);
        // class_defs: 1 entri → class_idx 0, super NO_INDEX, source NO_INDEX.
        put32(&mut buf, 0x60, 1);
        put32(&mut buf, 0x64, 0x7c);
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
        assert_eq!(candidate["descriptor"], "Lcom/example/Hello;");
        assert_eq!(value["portability"][0]["class_name"], "Hello");
        assert_eq!(value["portability"][0]["score"], 100);
        assert_eq!(value["portability"][0]["descriptor"], "Lcom/example/Hello;");
        assert_eq!(value["app_classes"][0]["descriptor"], "Lcom/example/Hello;");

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

    fn analyze_bytes(tag: &str, bytes: &[u8]) -> serde_json::Value {
        let dir = temp_dir(tag);
        let apk = dir.join("case.apk");
        write_zip(&apk, &[("classes.dex", bytes)]);
        let value: serde_json::Value =
            serde_json::from_str(&analyze_apk(apk.to_str().expect("utf8 path")))
                .expect("analyzer selalu mengembalikan JSON valid");
        fs::remove_dir_all(&dir).ok();
        value
    }

    #[test]
    fn truncated_dex_returns_dex_parse_error_not_panic() {
        let mut bytes = realistic_dex_fixture();
        bytes.truncate(0x40);
        let value = analyze_bytes("truncdex", &bytes);

        assert_eq!(value["ok"], false);
        assert_eq!(value["error"]["code"], "dex_parse_error");
    }

    #[test]
    fn out_of_range_table_offset_returns_dex_parse_error() {
        let mut bytes = realistic_dex_fixture();
        put32(&mut bytes, 0x3c, 0xffff_0000); // string_ids_off di luar buffer
        let value = analyze_bytes("badoff", &bytes);

        assert_eq!(value["ok"], false);
        assert_eq!(value["error"]["code"], "dex_parse_error");
        assert!(value["error"]["detail"]
            .as_str()
            .is_some_and(|d| d.contains("string_ids")));
    }

    #[test]
    fn table_count_exceeding_buffer_returns_dex_parse_error() {
        let mut bytes = realistic_dex_fixture();
        put32(&mut bytes, 0x58, 1_000_000); // method_ids_size raksasa
        let value = analyze_bytes("badcount", &bytes);

        assert_eq!(value["error"]["code"], "dex_parse_error");
        assert!(value["error"]["detail"]
            .as_str()
            .is_some_and(|d| d.contains("method_ids")));
    }

    #[test]
    fn garbage_string_offset_is_tolerated_without_panic() {
        let mut bytes = realistic_dex_fixture();
        put32(&mut bytes, 0x70, 0xffff_ff00); // string_ids[0] menunjuk jauh di luar
        let value = analyze_bytes("badstr", &bytes);

        assert_eq!(value["ok"], true);
        assert_eq!(value["class_count"], 1);
    }

    #[test]
    fn read_bounded_rejects_declared_size_over_cap() {
        let data = [0u8; 16];
        let err = read_bounded(&data[..], 64, 32).expect_err("harus error");
        assert!(matches!(err, BoundedReadError::TooLarge(64)));
    }

    #[test]
    fn read_bounded_rejects_lying_declared_size() {
        // Header ZIP bilang 8 byte, isi sebenarnya 64 → tetap ditolak.
        let data = [0u8; 64];
        let err = read_bounded(&data[..], 8, 32).expect_err("harus error");
        assert!(matches!(err, BoundedReadError::TooLarge(_)));
    }

    #[test]
    fn read_bounded_accepts_within_cap() {
        let data = [7u8; 32];
        let out = read_bounded(&data[..], 32, 32).expect("masuk batas");
        assert_eq!(out.len(), 32);
    }

    #[test]
    fn panic_error_json_carries_detail_location_and_context() {
        crate::install_panic_hook();
        let caught = std::panic::catch_unwind(|| panic!("uji payload panik"));
        assert!(caught.is_err());

        let raw = panic_error_json_with("analyze_apk: /cache/picked.apk");
        let value: serde_json::Value = serde_json::from_str(&raw).expect("JSON error valid");
        assert_eq!(value["ok"], false);
        assert_eq!(value["error"]["code"], "panic");
        assert!(value["error"]["message"].as_str().is_some_and(|m| !m.is_empty()));
        assert!(value["error"]["detail"].as_str().is_some_and(|d| !d.is_empty()));
        assert!(value["error"]["location"].as_str().is_some_and(|l| !l.is_empty()));
        assert_eq!(value["error"]["context"], "analyze_apk: /cache/picked.apk");
    }

    #[test]
    fn keyword_method_becomes_candidate() {
        let data = DexData {
            strings: vec!["Lcom/example/Loader;".to_string(), "loadConfig".to_string()],
            types: vec![0],
            methods: vec![MethodIdRow { class_idx: 0u16, proto_idx: 0, name_idx:  1u32 }],
            classes: vec![],
            ..DexData::default()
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
            ..DexData::default()
        };
        let plain = DexData {
            strings: vec![
                "Lcom/example/Model;".to_string(),
                "Lcom/example/Base;".to_string(),
            ],
            types: vec![0, 1],
            methods: vec![],
            classes: vec![(0u32, 1u32, None, vec![])],
            ..DexData::default()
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

    // ── Rev D: framework exclusion + nama lengkap + tie-break bermakna ──────

    #[test]
    fn full_name_package_and_framework_prefix_helpers() {
        assert_eq!(full_class_name("Lcom/example/app/Calc;"), "com.example.app.Calc");
        assert_eq!(package_of("com.example.app.Calc"), "com.example.app");
        assert_eq!(package_of("Calc"), "");
        assert!(is_framework_name("androidx.foo.Bar"));
        assert!(is_framework_name("java.lang.String"));
        assert!(is_framework_name("kotlin.collections.List"));
        assert!(is_framework_name("com.google.android.gms.Common"));
        assert!(!is_framework_name("com.example.app.Calc"));
        assert!(!is_framework_name("com.androidx.foo.Bar"));
    }

    /// n class_def bertipe 0..n (superclass = dirinya sendiri, tanpa interface).
    fn class_rows(n: u32) -> Vec<(u32, u32, Option<u32>, Vec<u16>)> {
        (0..n).map(|i| (i, i, None, Vec::new())).collect()
    }

    #[test]
    fn framework_classes_are_not_prioritised_and_never_score_100() {
        // Metadata sintetis: 2 class framework + 1 class app.
        let mut data = DexData {
            strings: vec![
                "Landroidx/foo/Bar;".to_string(),
                "Ljava/lang/String;".to_string(),
                "Lcom/example/app/Calc;".to_string(),
                "decodeBar".to_string(),
                "formatName".to_string(),
                "computeTotal".to_string(),
            ],
            types: vec![0, 1, 2],
            methods: vec![MethodIdRow { class_idx: 0u16, proto_idx: 0, name_idx:  3u32 }, MethodIdRow { class_idx: 1, proto_idx: 0, name_idx:  4 }, MethodIdRow { class_idx: 2, proto_idx: 0, name_idx:  5 }],
            classes: Vec::new(),
            ..DexData::default()
        };
        data.classes = class_rows(data.types.len() as u32);

        let portability = build_portability(std::slice::from_ref(&data));
        assert_eq!(portability.len(), 3);
        // Kandidat app diprioritaskan di urutan pertama, skor 100, bukan framework.
        assert_eq!(portability[0].full_name, "com.example.app.Calc");
        assert_eq!(portability[0].descriptor, "Lcom/example/app/Calc;");
        assert_eq!(portability[0].class_name, "Calc");
        assert_eq!(portability[0].package, "com.example.app");
        assert!(!portability[0].is_framework);
        assert_eq!(portability[0].category, "plain");
        assert_eq!(portability[0].score, 100);
        // Framework tidak pernah 100 dan diberi label eksplisit.
        for fw in portability.iter().filter(|p| p.is_framework) {
            assert!(fw.score < 100, "framework tidak boleh 100: {fw:?}", fw = fw);
            assert_eq!(fw.score, 0);
            assert_eq!(fw.category, "framework");
            assert!(fw.note.starts_with("framework/library"));
        }
        assert!(portability.iter().any(|p| p.full_name == "androidx.foo.Bar" && p.is_framework));
        assert!(portability.iter().any(|p| p.full_name == "java.lang.String" && p.is_framework));

        let candidates = build_candidates(std::slice::from_ref(&data));
        assert_eq!(candidates[0].full_name, "com.example.app.Calc");
        assert_eq!(candidates[0].descriptor, "Lcom/example/app/Calc;");
        assert_eq!(candidates[0].method_name, "computeTotal");
        assert!(!candidates[0].is_framework);
        for fw in candidates.iter().filter(|c| c.is_framework) {
            assert!(fw.score <= 30, "kandidat framework harus di bawah kandidat app: {fw:?}", fw = fw);
            assert!(fw.reason.starts_with("framework/library"));
        }
    }

    #[test]
    fn framework_only_apk_still_reports_labelled_low_scores() {
        let mut data = DexData {
            strings: vec![
                "Landroidx/foo/Bar;".to_string(),
                "Ljava/lang/String;".to_string(),
            ],
            types: vec![0, 1],
            methods: vec![],
            classes: Vec::new(),
            ..DexData::default()
        };
        data.classes = class_rows(data.types.len() as u32);
        let portability = build_portability(&[data]);
        assert_eq!(portability.len(), 2);
        assert!(portability.iter().all(|p| p.is_framework && p.score == 0));
        assert!(portability.iter().all(|p| p.note.contains("framework/library")));
    }

    #[test]
    fn tie_break_prefers_class_with_more_methods_not_alphabetical() {
        // Dua class app, skor sama; Zeta (alfabetis terakhir) punya 4 method,
        // Alpha hanya 1 → Zeta harus di atas (bukan urut alfabetis murni).
        let mut data = DexData {
            strings: vec![
                "Lcom/example/Zeta;".to_string(),
                "Lcom/example/Alpha;".to_string(),
                "parseZeta".to_string(),
                "parseAlpha".to_string(),
                "helperOne".to_string(),
                "helperTwo".to_string(),
                "helperThree".to_string(),
            ],
            types: vec![0, 1],
            methods: vec![MethodIdRow { class_idx: 0u16, proto_idx: 0, name_idx:  2u32 }, MethodIdRow { class_idx: 0, proto_idx: 0, name_idx:  4 }, MethodIdRow { class_idx: 0, proto_idx: 0, name_idx:  5 }, MethodIdRow { class_idx: 0, proto_idx: 0, name_idx:  6 }, MethodIdRow { class_idx: 1, proto_idx: 0, name_idx:  3 }],
            classes: Vec::new(),
            ..DexData::default()
        };
        data.classes = class_rows(data.types.len() as u32);

        let candidates = build_candidates(std::slice::from_ref(&data));
        assert_eq!(candidates[0].full_name, "com.example.Zeta");
        assert_eq!(candidates[1].full_name, "com.example.Alpha");
        assert_eq!(candidates[0].score, candidates[1].score);

        let portability = build_portability(&[data]);
        assert_eq!(portability[0].full_name, "com.example.Zeta");
        assert_eq!(portability[1].full_name, "com.example.Alpha");
    }

    #[test]
    fn report_json_carries_new_optional_fields() {
        let dir = temp_dir("revd");
        let apk = dir.join("revd.apk");
        write_zip(&apk, &[("classes.dex", &realistic_dex_fixture())]);
        let value: serde_json::Value =
            serde_json::from_str(&analyze_apk(apk.to_str().expect("utf8 path"))).expect("JSON valid");
        assert_eq!(value["portability"][0]["full_name"], "com.example.Hello");
        assert_eq!(value["portability"][0]["package"], "com.example");
        assert_eq!(value["portability"][0]["is_framework"], false);
        assert_eq!(value["portability"][0]["category"], "plain");
        assert_eq!(value["candidates"][0]["full_name"], "com.example.Hello");
        assert_eq!(value["candidates"][0]["package"], "com.example");
        assert_eq!(value["candidates"][0]["is_framework"], false);
        // rev E.1: descriptor kanonik ada di ketiga bagian laporan T1.
        assert_eq!(value["candidates"][0]["descriptor"], "Lcom/example/Hello;");
        assert_eq!(value["portability"][0]["descriptor"], "Lcom/example/Hello;");
        assert_eq!(value["app_classes"][0]["descriptor"], "Lcom/example/Hello;");
        fs::remove_dir_all(&dir).ok();
    }
}
