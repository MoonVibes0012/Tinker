//! Rev F — Module Inserter: sisipkan modul Rust prebuilt (`opt`) ke APK target.
//!
//! Alur:
//! 1. Baca APK (ZIP) — validasi magic `PK`; bukan ZIP → `not_apk`; ZIP rusak →
//!    `invalid_archive`.
//! 2. Baca asset modul yang sudah disalin Kotlin ke cache: `libtinker_opt.so`
//!    + `module.json` (dua path absolut); hilang/tidak valid → `module_missing`.
//! 3. Scan `lib/<abi>/...`; ada ABI selain `arm64-v8a` TANPA `arm64-v8a` →
//!    `abi_unsupported` (cegah campuran ABI yang bisa crash). Tanpa native lib
//!    sama sekali → boleh (menambah `lib/arm64-v8a/`).
//! 4. Tulis ZIP baru di folder yang sama dengan APK input:
//!    `unsigned-<ts>.apk` (tulis ke `.part` lalu rename; `.part` dihapus bila
//!    error). Entri APK asli disalin dengan method kompresi + metadata yang
//!    sama, KECUALI entri signature lama (`META-INF/*.SF`, `*.RSA`, `*.DSA`,
//!    `*.EC`, `MANIFEST.MF`) yang dibuang. Entri baru:
//!    - `lib/arm64-v8a/libtinker_opt.so` — STORED, data offset di-align
//!      16384 byte (16 KB page, aman untuk Android 15) lewat extra field.
//!      Semua entri STORED lain juga di-align 16384 byte supaya .so bawaan
//!      APK target tidak kehilangan alignment.
//!    - `assets/tinker_modules/opt/module.json` — Deflated.
//!
//!    Bila entri dengan nama sama sudah ada → yang lama di-replace dan
//!    `warnings` berisi `replaced_existing`.
//!    Batas ukuran output: `input + 64 MiB`.
//!
//! Kontrak JSON (dipanggil JNI `TinkerNative.insertModuleUnsigned`):
//! - sukses: `{"ok":true,"unsigned_path","module","abi","input_bytes",
//!   "output_bytes","warnings":[...]}`
//! - gagal:  `{"ok":false,"code","message","detail"?,"location"?}` dengan code
//!   `not_apk`, `invalid_archive`, `abi_unsupported`, `module_missing`,
//!   `zip_write_failed`, `io_error`, `panic`.

use std::collections::BTreeSet;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::Serialize;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

/// Satu-satunya modul yang dikenal Rev F.
pub const MODULE_ID_OPT: &str = "opt";
/// Rev F hanya mendukung arm64-v8a.
pub const TARGET_ABI: &str = "arm64-v8a";
/// Alignment data untuk entri STORED (16 KB page — Android 15).
pub const ALIGN_BYTES: u16 = 16 * 1024;
/// Batas tambahan ukuran output di atas ukuran input.
pub const MAX_EXTRA_BYTES: u64 = 64 * 1024 * 1024;

pub const CODE_NOT_APK: &str = "not_apk";
pub const CODE_INVALID_ARCHIVE: &str = "invalid_archive";
pub const CODE_ABI_UNSUPPORTED: &str = "abi_unsupported";
pub const CODE_MODULE_MISSING: &str = "module_missing";
pub const CODE_ZIP_WRITE_FAILED: &str = "zip_write_failed";
pub const CODE_IO_ERROR: &str = "io_error";
pub const CODE_PANIC: &str = "panic";

/// Error terstruktur module inserter (kode machine-readable + pesan).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InsertError {
    pub code: &'static str,
    pub message: String,
    pub detail: Option<String>,
}

impl InsertError {
    fn new(code: &'static str, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
            detail: None,
        }
    }

    fn with_detail(code: &'static str, message: impl Into<String>, detail: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
            detail: Some(detail.into()),
        }
    }
}

/// Hasil sukses yang diserialisasi ke JSON output JNI.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct InsertSuccess {
    pub ok: bool,
    pub unsigned_path: String,
    pub module: String,
    pub abi: String,
    pub input_bytes: u64,
    pub output_bytes: u64,
    pub warnings: Vec<String>,
}

#[derive(Serialize)]
struct ErrorJson<'a> {
    ok: bool,
    code: &'a str,
    message: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    detail: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    location: Option<&'a str>,
}

/// JSON error flat: `{"ok":false,"code","message","detail"?}`.
pub fn error_json(err: &InsertError) -> String {
    let payload = ErrorJson {
        ok: false,
        code: err.code,
        message: &err.message,
        detail: err.detail.as_deref(),
        location: None,
    };
    serde_json::to_string(&payload)
        .unwrap_or_else(|_| r#"{"ok":false,"code":"io_error","message":"serializer JSON gagal"}"#.into())
}

/// JSON error untuk argumen JNI yang tidak terbaca (mis. bukan String).
pub fn argument_error_json(detail: &str) -> String {
    error_json(&InsertError::with_detail(
        CODE_PANIC,
        "Argumen JNI insertModuleUnsigned tidak terbaca.",
        detail,
    ))
}

fn panic_error_json(context: &str) -> String {
    let record = crate::take_last_panic();
    let detail = match record.as_ref() {
        Some(rec) => format!("{} [context: {context}]", rec.payload),
        None => format!("payload panic tidak tertangkap hook [context: {context}]"),
    };
    let location = record
        .as_ref()
        .map(|rec| rec.location.clone())
        .unwrap_or_else(|| "unknown".to_string());
    let payload = ErrorJson {
        ok: false,
        code: CODE_PANIC,
        message: "Sisip modul gagal di native (panic).",
        detail: Some(&detail),
        location: Some(&location),
    };
    serde_json::to_string(&payload)
        .unwrap_or_else(|_| r#"{"ok":false,"code":"panic","message":"panic"}"#.into())
}

/// Entry point JNI: selalu mengembalikan String JSON. Panic ditangkap dan
/// diubah menjadi error `panic` (hook global Rev B.1 menyimpan payload +
/// lokasi).
pub fn insert_module_unsigned_json(
    apk_path: &str,
    module_id: &str,
    module_so_path: &str,
    module_json_path: &str,
) -> String {
    crate::install_panic_hook();
    let _ = crate::take_last_panic();
    let context = "insertModuleUnsigned";
    let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        insert_module_unsigned_impl(apk_path, module_id, module_so_path, module_json_path)
    }));
    match outcome {
        Ok(Ok(success)) => serde_json::to_string(&success).unwrap_or_else(|e| {
            error_json(&InsertError::with_detail(
                CODE_IO_ERROR,
                "Serializer JSON hasil sisip gagal.",
                e.to_string(),
            ))
        }),
        Ok(Err(err)) => error_json(&err),
        Err(_) => panic_error_json(context),
    }
}

fn insert_module_unsigned_impl(
    apk_path: &str,
    module_id: &str,
    module_so_path: &str,
    module_json_path: &str,
) -> Result<InsertSuccess, InsertError> {
    // ── 1. APK: path, magic PK, ZIP ──────────────────────────────────────────
    if apk_path.is_empty() {
        return Err(InsertError::new(CODE_NOT_APK, "Path APK kosong."));
    }
    let apk_file_path = Path::new(apk_path);
    let apk_meta = fs::metadata(apk_file_path).map_err(|e| {
        InsertError::with_detail(
            CODE_IO_ERROR,
            "Tidak bisa membaca metadata APK.",
            format!("{apk_path}: {e}"),
        )
    })?;
    if !apk_meta.is_file() {
        return Err(InsertError::with_detail(
            CODE_IO_ERROR,
            "Path APK bukan berkas.",
            apk_path,
        ));
    }
    let input_bytes = apk_meta.len();
    if input_bytes == 0 {
        return Err(InsertError::new(CODE_NOT_APK, "Berkas APK kosong (bukan ZIP)."));
    }
    if !has_zip_magic(apk_file_path)? {
        return Err(InsertError::new(
            CODE_NOT_APK,
            "Berkas bukan APK/ZIP: magic PK tidak ditemukan.",
        ));
    }
    let apk_file = File::open(apk_file_path).map_err(|e| {
        InsertError::with_detail(CODE_IO_ERROR, "Tidak bisa membuka APK.", format!("{apk_path}: {e}"))
    })?;
    let mut archive = ZipArchive::new(apk_file).map_err(|e| {
        InsertError::with_detail(
            CODE_INVALID_ARCHIVE,
            "Arsip APK rusak atau tidak bisa dibaca sebagai ZIP.",
            e.to_string(),
        )
    })?;

    // ── 2. Asset modul (path dari Kotlin, sudah di cache) ────────────────────
    if module_id != MODULE_ID_OPT {
        return Err(InsertError::with_detail(
            CODE_MODULE_MISSING,
            "Modul tidak dikenal.",
            format!("module_id='{module_id}' (hanya tersedia '{MODULE_ID_OPT}')"),
        ));
    }
    let so_bytes = read_module_asset(module_so_path, "berkas .so modul")?;
    let json_bytes = read_module_asset(module_json_path, "module.json")?;
    validate_module_so(&so_bytes)?;
    validate_module_json(&json_bytes, module_id)?;

    let so_entry = format!("lib/{TARGET_ABI}/libtinker_{MODULE_ID_OPT}.so");
    let json_entry = format!("assets/tinker_modules/{MODULE_ID_OPT}/module.json");

    // ── 3. Scan entry: set ABI, signature lama, duplikat ─────────────────────
    let mut abis: BTreeSet<String> = BTreeSet::new();
    let mut copy_indices: Vec<usize> = Vec::new();
    let mut declared_total = (so_bytes.len() as u64).saturating_add(json_bytes.len() as u64);
    let mut replaced_existing = false;

    for idx in 0..archive.len() {
        let entry = archive.by_index_raw(idx).map_err(|e| {
            InsertError::with_detail(
                CODE_INVALID_ARCHIVE,
                "Entry ZIP rusak di central directory.",
                format!("entry #{idx}: {e}"),
            )
        })?;
        let name = entry.name().to_string();
        let size = entry.size();
        if let Some(abi) = abi_of_lib_entry(&name) {
            abis.insert(abi.to_string());
        }
        if is_signature_entry(&name) {
            continue; // signature lama dibuang — APK akan di-re-sign Kotlin
        }
        if name == so_entry || name == json_entry {
            replaced_existing = true;
            continue; // diganti entri baru di bagian akhir
        }
        declared_total = declared_total.saturating_add(size);
        copy_indices.push(idx);
    }

    let has_target_abi = abis.contains(TARGET_ABI);
    let other_abis: Vec<String> = abis
        .iter()
        .filter(|abi| abi.as_str() != TARGET_ABI)
        .cloned()
        .collect();
    if !other_abis.is_empty() && !has_target_abi {
        return Err(InsertError::with_detail(
            CODE_ABI_UNSUPPORTED,
            format!("APK hanya punya native lib ABI {} — Rev F butuh {TARGET_ABI}.", other_abis.join(", ")),
            "Tidak ada .so yang disisipkan; campuran ABI bisa crash.",
        ));
    }

    let cap = input_bytes.saturating_add(MAX_EXTRA_BYTES);
    if declared_total > cap {
        return Err(InsertError::with_detail(
            CODE_ZIP_WRITE_FAILED,
            "Perkiraan ukuran output melebihi batas.",
            format!("{declared_total} byte > batas {cap} byte (input + 64 MiB)"),
        ));
    }

    // ── 4. Tulis ZIP baru di folder yang sama dengan APK input ───────────────
    let parent = apk_file_path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let final_path = unique_output_path(parent)?;
    let tmp_path = parent.join(format!(
        ".unsigned-{}-{}.apk.part",
        std::process::id(),
        timestamp_millis()
    ));
    let tmp_file = File::create(&tmp_path).map_err(|e| {
        InsertError::with_detail(
            CODE_IO_ERROR,
            "Tidak bisa membuat berkas sementara output.",
            format!("{}: {e}", tmp_path.display()),
        )
    })?;

    let written = write_zip_output(
        &mut archive,
        &copy_indices,
        &so_entry,
        &so_bytes,
        &json_entry,
        &json_bytes,
        tmp_file,
        cap,
    );
    let output_bytes = match written {
        Ok(bytes) => bytes,
        Err(err) => {
            let _ = fs::remove_file(&tmp_path);
            return Err(err);
        }
    };

    if let Err(e) = fs::rename(&tmp_path, &final_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(InsertError::with_detail(
            CODE_IO_ERROR,
            "Tidak bisa memindahkan hasil sisip ke nama akhir.",
            format!("{}: {e}", final_path.display()),
        ));
    }

    let mut warnings = Vec::new();
    if replaced_existing {
        warnings.push("replaced_existing".to_string());
    }
    Ok(InsertSuccess {
        ok: true,
        unsigned_path: final_path.to_string_lossy().into_owned(),
        module: MODULE_ID_OPT.to_string(),
        abi: TARGET_ABI.to_string(),
        input_bytes,
        output_bytes,
        warnings,
    })
}

fn has_zip_magic(path: &Path) -> Result<bool, InsertError> {
    let mut file = File::open(path).map_err(|e| {
        InsertError::with_detail(CODE_IO_ERROR, "Tidak bisa membuka APK.", format!("{}: {e}", path.display()))
    })?;
    let mut magic = [0u8; 2];
    match file.read_exact(&mut magic) {
        Ok(()) => Ok(&magic == b"PK"),
        Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => Ok(false),
        Err(e) => Err(InsertError::with_detail(
            CODE_IO_ERROR,
            "Tidak bisa membaca APK.",
            format!("{}: {e}", path.display()),
        )),
    }
}

fn read_module_asset(path: &str, label: &str) -> Result<Vec<u8>, InsertError> {
    if path.is_empty() {
        return Err(InsertError::new(CODE_MODULE_MISSING, format!("{label} tidak diberikan.")));
    }
    let meta = fs::metadata(path).map_err(|e| {
        InsertError::with_detail(CODE_MODULE_MISSING, format!("{label} tidak ditemukan."), format!("{path}: {e}"))
    })?;
    if !meta.is_file() {
        return Err(InsertError::with_detail(CODE_MODULE_MISSING, format!("{label} bukan berkas."), path));
    }
    if meta.len() > MAX_EXTRA_BYTES {
        return Err(InsertError::with_detail(
            CODE_ZIP_WRITE_FAILED,
            format!("{label} terlalu besar."),
            format!("{} byte > batas tambahan {MAX_EXTRA_BYTES} byte", meta.len()),
        ));
    }
    fs::read(path).map_err(|e| {
        InsertError::with_detail(CODE_MODULE_MISSING, format!("{label} tidak bisa dibaca."), format!("{path}: {e}"))
    })
}

fn validate_module_so(bytes: &[u8]) -> Result<(), InsertError> {
    if bytes.is_empty() {
        return Err(InsertError::new(CODE_MODULE_MISSING, "Berkas .so modul kosong."));
    }
    if !bytes.starts_with(b"\x7fELF") {
        return Err(InsertError::new(CODE_MODULE_MISSING, "Berkas .so modul bukan ELF yang valid."));
    }
    Ok(())
}

fn validate_module_json(bytes: &[u8], module_id: &str) -> Result<(), InsertError> {
    let value: serde_json::Value = serde_json::from_slice(bytes).map_err(|e| {
        InsertError::with_detail(CODE_MODULE_MISSING, "module.json bukan JSON valid.", e.to_string())
    })?;
    let Some(obj) = value.as_object() else {
        return Err(InsertError::new(CODE_MODULE_MISSING, "module.json harus berupa objek JSON."));
    };
    match obj.get("id").and_then(|v| v.as_str()) {
        Some(id) if id == module_id => Ok(()),
        Some(other) => Err(InsertError::with_detail(
            CODE_MODULE_MISSING,
            "id module.json tidak cocok dengan modul yang diminta.",
            format!("id='{other}', diminta='{module_id}'"),
        )),
        None => Err(InsertError::new(CODE_MODULE_MISSING, "module.json tidak punya field 'id'.")),
    }
}

/// ABI dari nama entry `lib/<abi>/...` (termasuk entri direktori `lib/<abi>/`).
fn abi_of_lib_entry(name: &str) -> Option<&str> {
    let rest = name.strip_prefix("lib/")?;
    let (abi, _tail) = rest.split_once('/')?;
    if abi.is_empty() {
        return None;
    }
    Some(abi)
}

/// Entri signature JAR v1 lama yang harus dibuang sebelum re-sign:
/// `META-INF/MANIFEST.MF`, `META-INF/*.SF`, `*.RSA`, `*.DSA`, `*.EC`
/// (langsung di bawah META-INF, bukan subfolder seperti `META-INF/services/`).
fn is_signature_entry(name: &str) -> bool {
    let Some(rest) = name.strip_prefix("META-INF/") else {
        return false;
    };
    if rest.is_empty() || rest.contains('/') {
        return false;
    }
    let upper = rest.to_ascii_uppercase();
    upper == "MANIFEST.MF"
        || upper.ends_with(".SF")
        || upper.ends_with(".RSA")
        || upper.ends_with(".DSA")
        || upper.ends_with(".EC")
}

fn unique_output_path(parent: &Path) -> Result<PathBuf, InsertError> {
    let ts = timestamp_millis();
    for attempt in 0..1000u32 {
        let name = if attempt == 0 {
            format!("unsigned-{ts}.apk")
        } else {
            format!("unsigned-{ts}-{attempt}.apk")
        };
        let candidate = parent.join(name);
        if !candidate.exists() {
            return Ok(candidate);
        }
    }
    Err(InsertError::new(
        CODE_IO_ERROR,
        "Tidak bisa menentukan nama berkas output yang unik.",
    ))
}

fn timestamp_millis() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

fn zip_write_error(message: impl Into<String>, detail: impl Into<String>) -> InsertError {
    InsertError::with_detail(CODE_ZIP_WRITE_FAILED, message, detail)
}

#[allow(clippy::too_many_arguments)]
fn write_zip_output(
    archive: &mut ZipArchive<File>,
    copy_indices: &[usize],
    so_entry: &str,
    so_bytes: &[u8],
    json_entry: &str,
    json_bytes: &[u8],
    sink: File,
    cap: u64,
) -> Result<u64, InsertError> {
    let mut writer = ZipWriter::new(sink);

    for &idx in copy_indices {
        let mut entry = archive.by_index(idx).map_err(|e| {
            InsertError::with_detail(
                CODE_INVALID_ARCHIVE,
                "Entry ZIP rusak saat dibaca ulang.",
                format!("entry #{idx}: {e}"),
            )
        })?;
        let name = entry.name().to_string();
        let method = entry.compression();
        let declared = entry.size();
        let mut options = SimpleFileOptions::default().compression_method(method);
        if let Some(modified) = entry.last_modified() {
            options = options.last_modified_time(modified);
        }
        if let Some(mode) = entry.unix_mode() {
            options = options.unix_permissions(mode);
        }
        if entry.is_dir() {
            writer.add_directory(name.clone(), options).map_err(|e| {
                zip_write_error(format!("Gagal menulis direktori {name}."), e.to_string())
            })?;
            continue;
        }
        match method {
            CompressionMethod::Stored | CompressionMethod::Deflated => {}
            other => {
                return Err(InsertError::with_detail(
                    CODE_INVALID_ARCHIVE,
                    format!("Kompresi entry {name} tidak didukung."),
                    format!("{other:?}"),
                ));
            }
        }
        if method == CompressionMethod::Stored {
            // .so / resources.arsc yang tidak dikompresi tetap 16 KB-aligned
            // setelah re-pack (syarat halaman 16 KB Android 15).
            options = options.with_alignment(ALIGN_BYTES);
        }
        writer.start_file(name.clone(), options).map_err(|e| {
            zip_write_error(format!("Gagal memulai entry {name}."), e.to_string())
        })?;
        copy_entry_data(&mut entry, &mut writer, declared, &name)?;
    }

    let so_options = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Stored)
        .unix_permissions(0o644)
        .with_alignment(ALIGN_BYTES);
    writer.start_file(so_entry, so_options).map_err(|e| {
        zip_write_error("Gagal memulai entry .so modul.", e.to_string())
    })?;
    writer.write_all(so_bytes).map_err(|e| {
        zip_write_error("Gagal menulis data .so modul.", e.to_string())
    })?;

    let json_options = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Deflated)
        .unix_permissions(0o644);
    writer.start_file(json_entry, json_options).map_err(|e| {
        zip_write_error("Gagal memulai entry module.json.", e.to_string())
    })?;
    writer.write_all(json_bytes).map_err(|e| {
        zip_write_error("Gagal menulis module.json.", e.to_string())
    })?;

    let file = writer.finish().map_err(|e| {
        zip_write_error("Gagal menyelesaikan arsip ZIP output.", e.to_string())
    })?;
    let output_bytes = file
        .metadata()
        .map_err(|e| InsertError::with_detail(CODE_IO_ERROR, "Metadata output gagal dibaca.", e.to_string()))?
        .len();
    if output_bytes > cap {
        return Err(zip_write_error(
            "Ukuran output melebihi batas.",
            format!("{output_bytes} byte > batas {cap} byte"),
        ));
    }
    Ok(output_bytes)
}

/// Salin isi satu entry: error baca → `invalid_archive`, error tulis →
/// `zip_write_failed`. Jumlah byte aktual harus sama dengan deklarasi
/// (menangkap ZIP bomb / ukuran central directory yang berbohong).
fn copy_entry_data<R: Read, W: Write>(
    reader: &mut R,
    writer: &mut W,
    declared: u64,
    name: &str,
) -> Result<(), InsertError> {
    let mut buf = [0u8; 64 * 1024];
    let mut written: u64 = 0;
    loop {
        let n = reader.read(&mut buf).map_err(|e| {
            InsertError::with_detail(
                CODE_INVALID_ARCHIVE,
                format!("Gagal membaca data entry {name}."),
                e.to_string(),
            )
        })?;
        if n == 0 {
            break;
        }
        written = written.saturating_add(n as u64);
        if written > declared {
            return Err(InsertError::with_detail(
                CODE_INVALID_ARCHIVE,
                format!("Data entry {name} melebihi ukuran yang dideklarasikan."),
                format!(">{declared} byte"),
            ));
        }
        writer.write_all(&buf[..n]).map_err(|e| {
            zip_write_error(format!("Gagal menulis data entry {name}."), e.to_string())
        })?;
    }
    if written != declared {
        return Err(InsertError::with_detail(
            CODE_INVALID_ARCHIVE,
            format!("Ukuran data entry {name} tidak cocok dengan deklarasi."),
            format!("{written} != {declared}"),
        ));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signature_entries_are_recognised_only_directly_under_meta_inf() {
        for name in [
            "META-INF/MANIFEST.MF",
            "META-INF/CERT.SF",
            "META-INF/CERT.RSA",
            "META-INF/CERT.DSA",
            "META-INF/CERT.EC",
            "META-INF/cert.rsa",
        ] {
            assert!(is_signature_entry(name), "{name}");
        }
        for name in [
            "META-INF/services/foo.Bar",
            "META-INF/com/android/build/gradle/app-metadata.properties",
            "assets/MANIFEST.MF",
            "classes.dex",
            "lib/arm64-v8a/libx.so",
        ] {
            assert!(!is_signature_entry(name), "{name}");
        }
    }

    #[test]
    fn abi_is_parsed_from_lib_entries() {
        assert_eq!(abi_of_lib_entry("lib/arm64-v8a/libfoo.so"), Some("arm64-v8a"));
        assert_eq!(abi_of_lib_entry("lib/armeabi-v7a/"), Some("armeabi-v7a"));
        assert_eq!(abi_of_lib_entry("lib/arm64-v8a"), None);
        assert_eq!(abi_of_lib_entry("lib/"), None);
        assert_eq!(abi_of_lib_entry("assets/lib/arm64-v8a/x.so"), None);
    }
}
