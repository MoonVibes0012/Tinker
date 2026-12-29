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
        candidates: Vec::new(),
        portability: Vec::new(),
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
}
