//! Rev G.1 — **Modbridge injector**: "Suntik SDK (paksa)" ke APK target.
//!
//! Dua mode:
//! - **Mode A — Stub Provider** ([`inject_stub`]): sisipkan `<provider>` +
//!   `<meta-data>` schema stub ke `AndroidManifest.xml` (AXML), tambah
//!   `classes(N+1).dex` berisi provider suntikan (`InjectedModbridgeProvider`),
//!   buang signature lama, tulis APK baru (unsigned — di-sign Kotlin dengan
//!   p12 Tinker). Toggle tersimpan di SharedPreferences provider; TIDAK
//!   mengubah perilaku app (mode stub, jujur di UI).
//! - **Mode B — LSPatch Hook** ([`inject_lspatch`]): replikasi format patch
//!   LSPatch v0.6 (release 398) untuk modul embedded ("local mode"):
//!   - outer APK: `classes.dex` = metaloader LSPatch, `AndroidManifest.xml`
//!     dengan `appComponentFactory=LSPAppComponentFactoryStub`,
//!     `debuggable=false`, `minSdkVersion>=28`, meta-data `lspatch=<base64
//!     config>`, meta-data schema Modbridge, `<provider>` Modbridge;
//!     `assets/lspatch/{config.json, loader.dex, so/<abi>/liblspatch.so,
//!     modules/<pkg>.apk, origin.apk}`; `assets/tinker_modbridge/rules.json`.
//!   - origin.apk: salinan APK asli (nested zip STORED) + `classes(N+1).dex`
//!     (provider) + `assets/tinker_modbridge/rules.json` — inilah APK yang
//!     di-extract LSPatch dan dipakai app sebagai sourceDir (class loader +
//!     assets).
//!
//! Kontrak JSON (dipanggil JNI `TinkerNative.injectStubProvider` /
//! `TinkerNative.injectLspatch`):
//!   sukses Mode A: {"ok":true,"mode":"stub","unsigned_path","package","authority",
//!                   "dex_entry","schema_json","toggles":1,"input_bytes","output_bytes","warnings":[]}
//!   sukses Mode B: {"ok":true,"mode":"lspatch","unsigned_path","package","authority",
//!                   "module":"TinkerHookModule","module_package","rules_applied":N,
//!                   "hooks_active":M,"provider_real":true,"android_min":28,
//!                   "dex_entry","input_bytes","output_bytes","warnings":[]}
//!   gagal: {"ok":false,"code","message","detail"?}
//!   kode: not_apk, invalid_archive, already_injected, authority_conflict,
//!         manifest_parse_error, dex_inject_failed, rules_invalid,
//!         module_missing, lspatch_assets_missing, zip_write_failed, io_error, panic
//!   (`sign_failed` dibentuk Kotlin saat re-sign gagal.)

use std::fs::{self, File};
use std::io::{Read, Seek, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

use crate::axml::{self, AttrValue, Document};

pub const ALIGN_BYTES: u16 = 16 * 1024;
/// Header ID extra field padding ala `zipalign` Android.
pub const ZIPALIGN_PAD_ID: u16 = 0xD935;
/// Header ID padding yang ditulis zip-rs lewat `with_alignment` (tidak dikenal apksig).
const ZIP_RS_PAD_ID: u16 = 0xa11e;

/// zip-rs menulis padding alignment entry STORED dengan header 0xa11e. apksig
/// hanya mengenal 0xD935 (format zipalign) dan memotong 0xa11e saat re-sign
/// (extra field jadi rusak). Konversi header ID 0xa11e → 0xD935 di local +
/// central directory secara in-place (panjang sama, offset tidak berubah).
/// Mengembalikan jumlah entry yang dikonversi.
pub fn normalize_alignment_extra(apk: &Path) -> Result<usize, InjectError> {
    let mut data = fs::read(apk).map_err(|e| io_err("APK output tidak bisa dibaca ulang.", format!("{apk:?}: {e}")))?;
    let fail = |what: &str| InjectError::new(CODE_ZIP_WRITE_FAILED, format!("Struktur ZIP output tidak terduga saat normalisasi padding: {what}."));
    // EOCD: cari dari belakang (komentar EOCD maks 65535 byte).
    let tail_start = data.len().saturating_sub(22 + 0xFFFF);
    let eocd = (tail_start..data.len().saturating_sub(3))
        .rev()
        .find(|&i| data.get(i..i + 4) == Some(b"PK\x05\x06"))
        .ok_or_else(|| fail("EOCD tidak ada"))?;
    if eocd + 22 > data.len() {
        return Err(fail("EOCD terpotong"));
    }
    let total = u16::from_le_bytes([data[eocd + 10], data[eocd + 11]]) as usize;
    let cd_offset = u32::from_le_bytes([data[eocd + 16], data[eocd + 17], data[eocd + 18], data[eocd + 19]]) as usize;
    let mut p = cd_offset;
    let mut patched = 0usize;
    for _ in 0..total {
        if data.get(p..p + 4) != Some(b"PK\x01\x02") {
            return Err(fail("central directory rusak"));
        }
        let name_len = u16::from_le_bytes([data[p + 28], data[p + 29]]) as usize;
        let extra_len = u16::from_le_bytes([data[p + 30], data[p + 31]]) as usize;
        let comment_len = u16::from_le_bytes([data[p + 32], data[p + 33]]) as usize;
        let local_off = u32::from_le_bytes([data[p + 42], data[p + 43], data[p + 44], data[p + 45]]) as usize;
        let cd_extra = p + 46 + name_len;
        if extra_len >= 6 && cd_extra + 4 <= data.len() && data[cd_extra..cd_extra + 2] == ZIP_RS_PAD_ID.to_le_bytes() {
            let tlv_len = u16::from_le_bytes([data[cd_extra + 2], data[cd_extra + 3]]) as usize;
            if tlv_len + 4 != extra_len {
                return Err(fail("panjang TLV padding tidak konsisten"));
            }
            // Local header entry yang sama.
            if data.get(local_off..local_off + 4) != Some(b"PK\x03\x04") {
                return Err(fail("local header tidak ada"));
            }
            let l_name = u16::from_le_bytes([data[local_off + 26], data[local_off + 27]]) as usize;
            let l_extra = u16::from_le_bytes([data[local_off + 28], data[local_off + 29]]) as usize;
            let loc_extra = local_off + 30 + l_name;
            if l_extra != extra_len || loc_extra + 4 > data.len() || data[loc_extra..loc_extra + 2] != ZIP_RS_PAD_ID.to_le_bytes() {
                return Err(fail("extra field local header tidak cocok"));
            }
            data[cd_extra..cd_extra + 2].copy_from_slice(&ZIPALIGN_PAD_ID.to_le_bytes());
            data[loc_extra..loc_extra + 2].copy_from_slice(&ZIPALIGN_PAD_ID.to_le_bytes());
            patched += 1;
        }
        p = cd_extra + extra_len + comment_len;
    }
    if patched > 0 {
        fs::write(apk, &data).map_err(|e| io_err("APK output tidak bisa ditulis ulang.", format!("{apk:?}: {e}")))?;
    }
    Ok(patched)
}


pub const MODE_STUB: &str = "stub";
pub const MODE_LSPATCH: &str = "lspatch";

pub const PROVIDER_CLASS: &str = "com.tinker.modbridge.inject.InjectedModbridgeProvider";
pub const META_DATA_SCHEMA: &str = "com.tinker.modbridge.schema";
pub const AUTHORITY_SUFFIX: &str = ".tinker.modbridge";
pub const STUB_TOGGLE_ID: &str = "injected_flag";

pub const RULES_ASSET: &str = "assets/tinker_modbridge/rules.json";
pub const LSPATCH_CONFIG_ASSET: &str = "assets/lspatch/config.json";
pub const LSPATCH_LOADER_ASSET: &str = "assets/lspatch/loader.dex";
pub const LSPATCH_ORIGIN_ASSET: &str = "assets/lspatch/origin.apk";
pub const LSPATCH_MODULES_PREFIX: &str = "assets/lspatch/modules/";
pub const LSPATCH_SO_PREFIX: &str = "assets/lspatch/so/";
pub const LSPATCH_METALOADER_CLASS: &str = "org.lsposed.lspatch.metaloader.LSPAppComponentFactoryStub";
pub const LSPATCH_MODULE_NAME: &str = "TinkerHookModule";

/// Konstanta `org.lsposed.lspatch.share.LSPConfig` v0.6 (release 398) —
/// diverifikasi dari jar resmi (`javap -c LSPConfig`).
pub const LSPATCH_API_CODE: i32 = 93;
pub const LSPATCH_VERSION_CODE: i32 = 398;
pub const LSPATCH_VERSION_NAME: &str = "0.6";
pub const LSPATCH_CORE_VERSION_CODE: i32 = 7024;
pub const LSPATCH_CORE_VERSION_NAME: &str = "1.9.2";
pub const LSPATCH_ANDROID_MIN: i32 = 28;

pub const CODE_NOT_APK: &str = "not_apk";
pub const CODE_INVALID_ARCHIVE: &str = "invalid_archive";
pub const CODE_ALREADY_INJECTED: &str = "already_injected";
pub const CODE_AUTHORITY_CONFLICT: &str = "authority_conflict";
pub const CODE_MANIFEST_PARSE_ERROR: &str = "manifest_parse_error";
pub const CODE_DEX_INJECT_FAILED: &str = "dex_inject_failed";
pub const CODE_RULES_INVALID: &str = "rules_invalid";
pub const CODE_MODULE_MISSING: &str = "module_missing";
pub const CODE_LSPATCH_ASSETS_MISSING: &str = "lspatch_assets_missing";
pub const CODE_ZIP_WRITE_FAILED: &str = "zip_write_failed";
pub const CODE_IO_ERROR: &str = "io_error";
pub const CODE_INVALID_ARGUMENT: &str = "invalid_argument";
/// Rev G.2 — Mode C (Dex Patch): patch bytecode gagal / tidak ada rule terpatch.
pub const CODE_DEX_PATCH_FAILED: &str = "dex_patch_failed";
/// Rev G.2 — Mode C: checksum SHA-1/Adler32 DEX hasil patch tidak valid.
pub const CODE_DEX_CHECKSUM_FAILED: &str = "dex_checksum_recompute_failed";

const MAX_SMALL_ENTRY: u64 = 16 * 1024 * 1024;
/// Rev G.2.1 fix: `classes*.dex` app nyata (mis. APK debug Tinker ~17 MB) bisa
/// melebihi batas entry kecil — Mode C butuh batas khusus dex (128 MiB/entry).
const MAX_DEX_ENTRY: u64 = 128 * 1024 * 1024;
const LSPATCH_ABIS: [&str; 4] = ["arm64-v8a", "armeabi-v7a", "x86", "x86_64"];

// ── Error & JSON ─────────────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq)]
pub struct InjectError {
    pub code: &'static str,
    pub message: String,
    pub detail: Option<String>,
}

impl InjectError {
    fn new(code: &'static str, message: impl Into<String>) -> Self {
        InjectError { code, message: message.into(), detail: None }
    }

    fn with_detail(code: &'static str, message: impl Into<String>, detail: impl Into<String>) -> Self {
        InjectError { code, message: message.into(), detail: Some(detail.into()) }
    }
}

pub fn error_json(err: &InjectError) -> String {
    let mut obj = json!({"ok": false, "code": err.code, "message": err.message});
    if let Some(d) = &err.detail {
        obj["detail"] = Value::String(d.clone());
    }
    obj.to_string()
}

pub fn argument_error_json(detail: &str) -> String {
    error_json(&InjectError::new(CODE_INVALID_ARGUMENT, format!("Argumen tidak valid: {detail}")))
}

fn io_err(message: impl Into<String>, detail: impl Into<String>) -> InjectError {
    InjectError::with_detail(CODE_IO_ERROR, message, detail)
}

fn zip_err(message: impl Into<String>, detail: impl Into<String>) -> InjectError {
    InjectError::with_detail(CODE_ZIP_WRITE_FAILED, message, detail)
}

fn invalid_archive(message: impl Into<String>, detail: impl Into<String>) -> InjectError {
    InjectError::with_detail(CODE_INVALID_ARCHIVE, message, detail)
}

fn manifest_err(message: impl Into<String>, detail: impl Into<String>) -> InjectError {
    InjectError::with_detail(CODE_MANIFEST_PARSE_ERROR, message, detail)
}

// ── Hasil ────────────────────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq)]
pub struct StubSuccess {
    pub unsigned_path: String,
    pub package: String,
    pub authority: String,
    pub dex_entry: String,
    pub schema_json: String,
    pub input_bytes: u64,
    pub output_bytes: u64,
    pub warnings: Vec<String>,
}

impl StubSuccess {
    pub fn to_json(&self) -> String {
        json!({
            "ok": true,
            "mode": MODE_STUB,
            "unsigned_path": self.unsigned_path,
            "package": self.package,
            "authority": self.authority,
            "dex_entry": self.dex_entry,
            "schema_json": self.schema_json,
            "toggles": 1,
            "input_bytes": self.input_bytes,
            "output_bytes": self.output_bytes,
            "warnings": self.warnings,
        })
        .to_string()
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct LspatchSuccess {
    pub unsigned_path: String,
    pub package: String,
    pub authority: String,
    pub module_package: String,
    pub rules_applied: usize,
    pub hooks_active: usize,
    pub dex_entry: String,
    pub input_bytes: u64,
    pub output_bytes: u64,
    pub warnings: Vec<String>,
}

impl LspatchSuccess {
    pub fn to_json(&self) -> String {
        json!({
            "ok": true,
            "mode": MODE_LSPATCH,
            "unsigned_path": self.unsigned_path,
            "package": self.package,
            "authority": self.authority,
            "module": LSPATCH_MODULE_NAME,
            "module_package": self.module_package,
            "rules_applied": self.rules_applied,
            "hooks_active": self.hooks_active,
            "provider_real": true,
            "android_min": LSPATCH_ANDROID_MIN,
            "dex_entry": self.dex_entry,
            "input_bytes": self.input_bytes,
            "output_bytes": self.output_bytes,
            "warnings": self.warnings,
        })
        .to_string()
    }
}

/// Rev G.2 — hasil Mode C "Dex Patch" (Android 8–8.1).
#[derive(Debug, Clone, PartialEq)]
pub struct DexPatchSuccess {
    pub unsigned_path: String,
    pub package: String,
    pub authority: String,
    pub rules_total: usize,
    pub rules_patched: usize,
    pub rules_skipped: usize,
    pub skipped_reasons: Vec<String>,
    pub patched_methods: usize,
    pub dex_patched: Vec<String>,
    pub dex_entry: String,
    pub schema_json: String,
    pub toggles: usize,
    pub input_bytes: u64,
    pub output_bytes: u64,
    pub warnings: Vec<String>,
}

impl DexPatchSuccess {
    pub fn to_json(&self) -> String {
        json!({
            "ok": true,
            "mode": crate::dex_patch::MODE_DEX_PATCH,
            "unsigned_path": self.unsigned_path,
            "package": self.package,
            "authority": self.authority,
            "rules_total": self.rules_total,
            "rules_patched": self.rules_patched,
            "rules_skipped": self.rules_skipped,
            "skipped_reasons": self.skipped_reasons,
            "patched_methods": self.patched_methods,
            "dex_patched": self.dex_patched,
            "dex_entry": self.dex_entry,
            "toggles": self.toggles,
            "schema_json": self.schema_json,
            "input_bytes": self.input_bytes,
            "output_bytes": self.output_bytes,
            "warnings": self.warnings,
        })
        .to_string()
    }
}

// ── Util kecil ───────────────────────────────────────────────────────────────

fn timestamp_millis() -> u128 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0)
}

fn unique_output_path(parent: &Path, ts: u128) -> Result<PathBuf, InjectError> {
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
    Err(InjectError::new(CODE_IO_ERROR, "Tidak bisa menentukan nama berkas output yang unik."))
}

/// Base64 standar (RFC 4648, dengan padding) — tanpa dependency tambahan.
pub fn base64_encode(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    for chunk in input.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = *chunk.get(1).unwrap_or(&0) as u32;
        let b2 = *chunk.get(2).unwrap_or(&0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 { TABLE[((n >> 6) & 63) as usize] as char } else { '=' });
        out.push(if chunk.len() > 2 { TABLE[(n & 63) as usize] as char } else { '=' });
    }
    out
}

/// Indeks DEX di root APK: `classes.dex`→1, `classes2.dex`→2, dst.
fn dex_index(name: &str) -> Option<u32> {
    let rest = name.strip_prefix("classes")?.strip_suffix(".dex")?;
    if rest.is_empty() {
        return Some(1);
    }
    if !rest.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let n: u32 = rest.parse().ok()?;
    if n >= 2 {
        Some(n)
    } else {
        None
    }
}

fn next_dex_name(names: &[String]) -> String {
    let max = names.iter().filter_map(|n| dex_index(n)).max().unwrap_or(0);
    let next = max + 1;
    if next == 1 {
        "classes.dex".to_string()
    } else {
        format!("classes{next}.dex")
    }
}

/// Entri signature JAR v1 lama: `META-INF/MANIFEST.MF`, `*.SF/.RSA/.DSA/.EC`
/// langsung di bawah `META-INF/`.
pub fn is_signature_entry(name: &str) -> bool {
    let Some(rest) = name.strip_prefix("META-INF/") else {
        return false;
    };
    if rest.is_empty() || rest.contains('/') {
        return false;
    }
    let upper = rest.to_ascii_uppercase();
    upper == "MANIFEST.MF" || upper.ends_with(".SF") || upper.ends_with(".RSA") || upper.ends_with(".DSA") || upper.ends_with(".EC")
}

/// Buka APK: cek magic ZIP (→ `not_apk`) lalu buka arsip (→ `invalid_archive`).
fn open_apk(path: &Path) -> Result<(ZipArchive<File>, u64), InjectError> {
    let meta = fs::metadata(path).map_err(|e| io_err("APK tidak bisa dibaca.", format!("{path:?}: {e}")))?;
    let size = meta.len();
    if size < 22 {
        return Err(InjectError::new(CODE_NOT_APK, "Berkas bukan APK/ZIP (terlalu pendek)."));
    }
    let mut file = File::open(path).map_err(|e| io_err("APK tidak bisa dibuka.", format!("{path:?}: {e}")))?;
    let mut magic = [0u8; 4];
    file.read_exact(&mut magic).map_err(|e| io_err("APK tidak bisa dibaca.", e.to_string()))?;
    if &magic[0..2] != b"PK" {
        return Err(InjectError::new(CODE_NOT_APK, "Berkas bukan APK/ZIP (magic bukan 'PK')."));
    }
    let archive = ZipArchive::new(file)
        .map_err(|e| invalid_archive("Arsip APK rusak / bukan ZIP yang valid.", e.to_string()))?;
    Ok((archive, size))
}

fn entry_names(archive: &mut ZipArchive<File>) -> Result<Vec<String>, InjectError> {
    let mut names = Vec::with_capacity(archive.len());
    for i in 0..archive.len() {
        let entry = archive
            .by_index(i)
            .map_err(|e| invalid_archive("Entry ZIP rusak saat dibaca.", format!("entry #{i}: {e}")))?;
        names.push(entry.name().to_string());
    }
    Ok(names)
}

fn read_small_entry(archive: &mut ZipArchive<File>, name: &str) -> Result<Option<Vec<u8>>, InjectError> {
    read_entry_limited(archive, name, MAX_SMALL_ENTRY)
}

/// Rev G.2.1: baca entry `classes*.dex` dengan batas [MAX_DEX_ENTRY].
fn read_dex_entry(archive: &mut ZipArchive<File>, name: &str) -> Result<Option<Vec<u8>>, InjectError> {
    read_entry_limited(archive, name, MAX_DEX_ENTRY)
}

fn read_entry_limited(archive: &mut ZipArchive<File>, name: &str, limit: u64) -> Result<Option<Vec<u8>>, InjectError> {
    let mut entry = match archive.by_name(name) {
        Ok(e) => e,
        Err(zip::result::ZipError::FileNotFound) => return Ok(None),
        Err(e) => return Err(invalid_archive(format!("Entry {name} rusak."), e.to_string())),
    };
    let declared = entry.size();
    if declared > limit {
        return Err(invalid_archive(format!("Entry {name} terlalu besar."), format!("{declared} byte (maks {limit})")));
    }
    let mut buf = Vec::with_capacity(declared as usize);
    entry
        .read_to_end(&mut buf)
        .map_err(|e| invalid_archive(format!("Gagal membaca entry {name}."), e.to_string()))?;
    if buf.len() as u64 != declared {
        return Err(invalid_archive(
            format!("Ukuran entry {name} tidak cocok dengan deklarasi."),
            format!("{} != {declared}", buf.len()),
        ));
    }
    Ok(Some(buf))
}

fn read_required_file(path: &Path, what: &str, code: &'static str) -> Result<Vec<u8>, InjectError> {
    let meta = fs::metadata(path).map_err(|e| InjectError::with_detail(code, format!("{what} tidak ada."), format!("{path:?}: {e}")))?;
    if meta.len() > MAX_SMALL_ENTRY {
        return Err(InjectError::with_detail(code, format!("{what} terlalu besar."), format!("{} byte", meta.len())));
    }
    fs::read(path).map_err(|e| io_err(format!("{what} tidak bisa dibaca."), format!("{path:?}: {e}")))
}

/// Salin satu entry dari arsip asli ke writer output (kompresi dipertahankan;
/// STORED → 16 KB aligned; ukuran aktual diverifikasi terhadap deklarasi).
fn copy_entry<W: Write + Seek>(
    archive: &mut ZipArchive<File>,
    idx: usize,
    writer: &mut ZipWriter<W>,
) -> Result<(), InjectError> {
    let mut entry = archive
        .by_index(idx)
        .map_err(|e| invalid_archive("Entry ZIP rusak saat dibaca ulang.", format!("entry #{idx}: {e}")))?;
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
        writer
            .add_directory(name.clone(), options)
            .map_err(|e| zip_err(format!("Gagal menulis direktori {name}."), e.to_string()))?;
        return Ok(());
    }
    match method {
        CompressionMethod::Stored | CompressionMethod::Deflated => {}
        other => {
            return Err(invalid_archive(
                format!("Kompresi entry {name} tidak didukung."),
                format!("{other:?}"),
            ));
        }
    }
    if method == CompressionMethod::Stored {
        options = options.with_alignment(ALIGN_BYTES);
    }
    writer
        .start_file(name.clone(), options)
        .map_err(|e| zip_err(format!("Gagal memulai entry {name}."), e.to_string()))?;
    let mut buf = [0u8; 64 * 1024];
    let mut written: u64 = 0;
    loop {
        let n = entry
            .read(&mut buf)
            .map_err(|e| invalid_archive(format!("Gagal membaca data entry {name}."), e.to_string()))?;
        if n == 0 {
            break;
        }
        written = written.saturating_add(n as u64);
        if written > declared {
            return Err(invalid_archive(
                format!("Data entry {name} melebihi ukuran yang dideklarasikan."),
                format!(">{declared} byte"),
            ));
        }
        writer
            .write_all(&buf[..n])
            .map_err(|e| zip_err(format!("Gagal menulis data entry {name}."), e.to_string()))?;
    }
    if written != declared {
        return Err(invalid_archive(
            format!("Ukuran data entry {name} tidak cocok dengan deklarasi."),
            format!("{written} != {declared}"),
        ));
    }
    Ok(())
}

fn add_bytes<W: Write + Seek>(
    writer: &mut ZipWriter<W>,
    name: &str,
    bytes: &[u8],
    method: CompressionMethod,
    align: bool,
) -> Result<(), InjectError> {
    let mut options = SimpleFileOptions::default().compression_method(method).unix_permissions(0o644);
    if align {
        options = options.with_alignment(ALIGN_BYTES);
    }
    writer
        .start_file(name.to_string(), options)
        .map_err(|e| zip_err(format!("Gagal memulai entry {name}."), e.to_string()))?;
    writer
        .write_all(bytes)
        .map_err(|e| zip_err(format!("Gagal menulis entry {name}."), e.to_string()))?;
    Ok(())
}

fn add_file_stream<W: Write + Seek>(
    writer: &mut ZipWriter<W>,
    name: &str,
    src: &Path,
    method: CompressionMethod,
    align: bool,
) -> Result<u64, InjectError> {
    let mut options = SimpleFileOptions::default().compression_method(method).unix_permissions(0o644);
    if align {
        options = options.with_alignment(ALIGN_BYTES);
    }
    writer
        .start_file(name.to_string(), options)
        .map_err(|e| zip_err(format!("Gagal memulai entry {name}."), e.to_string()))?;
    let mut file = File::open(src).map_err(|e| io_err("Berkas sumber tidak bisa dibuka.", format!("{src:?}: {e}")))?;
    let copied = std::io::copy(&mut file, writer)
        .map_err(|e| zip_err(format!("Gagal menyalin data ke entry {name}."), e.to_string()))?;
    Ok(copied)
}

// ── Manifest helpers ─────────────────────────────────────────────────────────

/// Provider Modbridge asli milik target terintegrasi (mis. Tinker sendiri):
/// manifest sudah punya `<provider>` dengan authority `<pkg>.tinker.modbridge`
/// dan `<meta-data com.tinker.modbridge.schema>`. Mode B boleh menggantinya
/// (provider + schema → versi suntikan); Mode A (stub) tetap menolak.
#[derive(Debug, Clone, PartialEq)]
struct IntegratedProvider {
    provider_idx: usize,
    provider_class: String,
    meta_idx: usize,
}

/// Hasil analisa manifest sebelum injeksi (dipakai kedua mode).
struct PreparedManifest {
    doc: Document,
    info: axml::ManifestInfo,
    authority: String,
    application_idx: usize,
    /// `Some` bila target sudah punya provider Modbridge asli (bukan hasil suntikan).
    integrated: Option<IntegratedProvider>,
}

fn load_manifest(archive: &mut ZipArchive<File>) -> Result<(Vec<u8>, Document, axml::ManifestInfo), InjectError> {
    let raw = read_small_entry(archive, "AndroidManifest.xml")?
        .ok_or_else(|| manifest_err("AndroidManifest.xml tidak ada di APK.", "entry hilang"))?;
    let doc = axml::parse(&raw)
        .map_err(|e| manifest_err("AndroidManifest.xml bukan AXML yang valid.", e))?;
    let info = axml::inspect(&doc).map_err(|e| manifest_err("Manifest Android tidak dikenali.", e))?;
    Ok((raw, doc, info))
}

fn prepare_manifest(archive: &mut ZipArchive<File>) -> Result<PreparedManifest, InjectError> {
    let (_raw, doc, info) = load_manifest(archive)?;
    let authority = format!("{}{}", info.package, AUTHORITY_SUFFIX);
    if !is_plausible_package(&info.package) {
        return Err(manifest_err(
            "Nama paket di manifest tidak valid.",
            format!("package={:?}", info.package),
        ));
    }
    let application_idx = doc
        .find_start("application")
        .ok_or_else(|| manifest_err("Elemen <application> tidak ada di manifest.", "application hilang"))?;
    if info.has_lspatch_meta {
        return Err(InjectError::new(
            CODE_ALREADY_INJECTED,
            "APK ini sudah pernah disuntik Modbridge/LSPatch (meta-data injeksi sudah ada).",
        ));
    }
    // Cari provider dengan authority Modbridge + meta-data schema di <application>.
    let mut provider: Option<(usize, String)> = None;
    let mut meta_idx: Option<usize> = None;
    for (start, _end, name) in doc.children_of(application_idx) {
        match name.as_str() {
            "provider" if provider.is_none() => {
                let has_auth = doc
                    .attr_str(start, Some(axml::ANDROID_NS), "authorities")
                    .map(|a| a.split(';').any(|p| p.trim() == authority))
                    .unwrap_or(false);
                if has_auth {
                    let class = doc.attr_str(start, Some(axml::ANDROID_NS), "name").unwrap_or_default();
                    provider = Some((start, class));
                }
            }
            "meta-data"
                if meta_idx.is_none()
                    && doc.attr_str(start, Some(axml::ANDROID_NS), "name").as_deref() == Some(META_DATA_SCHEMA) =>
            {
                meta_idx = Some(start);
            }
            _ => {}
        }
    }
    let integrated = match (provider, meta_idx) {
        (Some((idx, class)), Some(meta)) => {
            if class == PROVIDER_CLASS {
                // Provider suntikan kita sendiri (hasil Mode A) → sudah pernah disuntik.
                return Err(InjectError::new(
                    CODE_ALREADY_INJECTED,
                    "APK ini sudah pernah disuntik Modbridge (provider suntikan sudah ada).",
                ));
            }
            Some(IntegratedProvider { provider_idx: idx, provider_class: class, meta_idx: meta })
        }
        (Some((_, class)), None) => {
            return Err(InjectError::with_detail(
                CODE_AUTHORITY_CONFLICT,
                format!("APK sudah punya provider dengan authority {authority}."),
                format!("authority_conflict; provider={class}"),
            ));
        }
        (None, Some(_)) => {
            return Err(InjectError::new(
                CODE_ALREADY_INJECTED,
                "APK ini sudah pernah disuntik Modbridge/LSPatch (meta-data injeksi sudah ada).",
            ));
        }
        (None, None) => None,
    };
    Ok(PreparedManifest { doc, info, authority, application_idx, integrated })
}

fn is_plausible_package(pkg: &str) -> bool {
    pkg.len() >= 3
        && pkg.len() <= 255
        && pkg.contains('.')
        && pkg.split('.').all(|seg| {
            !seg.is_empty()
                && seg.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
                && seg.chars().next().map(|c| c.is_ascii_alphabetic() || c == '_').unwrap_or(false)
        })
}

/// Tambahkan `<provider>` Modbridge + `<meta-data>` schema ke `<application>`.
fn add_provider_and_schema(doc: &mut Document, app_idx: usize, authority: &str, schema_json: &str) {
    doc.add_child(
        app_idx,
        "provider",
        vec![
            axml::android_attr("name", AttrValue::Str(PROVIDER_CLASS.to_string())),
            axml::android_attr("authorities", AttrValue::Str(authority.to_string())),
            axml::android_attr("exported", AttrValue::Bool(true)),
        ],
        0,
    );
    doc.add_child(
        app_idx,
        "meta-data",
        vec![
            axml::android_attr("name", AttrValue::Str(META_DATA_SCHEMA.to_string())),
            axml::android_attr("value", AttrValue::Str(schema_json.to_string())),
        ],
        0,
    );
}

/// Ganti provider Modbridge asli target terintegrasi dengan provider suntikan
/// (class → `InjectedModbridgeProvider`, exported=true, permission dilepas)
/// dan schema meta-data → schema rules. Dipakai Mode B untuk self-demo Tinker.
fn replace_provider_and_schema(doc: &mut Document, provider_idx: usize, meta_idx: usize, schema_json: &str) {
    doc.set_attr(provider_idx, Some(axml::ANDROID_NS), "name", AttrValue::Str(PROVIDER_CLASS.to_string()));
    doc.set_attr(provider_idx, Some(axml::ANDROID_NS), "exported", AttrValue::Bool(true));
    doc.remove_attr(provider_idx, Some(axml::ANDROID_NS), "permission");
    doc.set_attr(meta_idx, Some(axml::ANDROID_NS), "value", AttrValue::Str(schema_json.to_string()));
}

/// Pastikan `<uses-sdk android:minSdkVersion>=28`; tambah `<uses-sdk>` bila belum ada.
fn ensure_min_sdk_28(doc: &mut Document, info: &axml::ManifestInfo) -> Result<(), InjectError> {
    if let Some(idx) = doc.find_start("uses-sdk") {
        let current = match doc.attr(idx, Some(axml::ANDROID_NS), "minSdkVersion").map(|a| &a.value) {
            Some(AttrValue::Int(n)) => Some(*n),
            _ => None,
        };
        if current.is_some_and(|n| n >= LSPATCH_ANDROID_MIN) {
            return Ok(()); // sudah >= 28: jangan diturunkan
        }
        doc.set_attr(idx, Some(axml::ANDROID_NS), "minSdkVersion", AttrValue::Int(LSPATCH_ANDROID_MIN));
        return Ok(());
    }
    let manifest_idx = doc
        .find_start("manifest")
        .ok_or_else(|| manifest_err("Elemen <manifest> tidak ada.", "manifest hilang"))?;
    let _ = info;
    let line = 0;
    doc.nodes.insert(
        manifest_idx + 1,
        axml::Node::StartElement {
            line,
            ns: None,
            name: "uses-sdk".to_string(),
            attrs: vec![axml::android_attr("minSdkVersion", AttrValue::Int(LSPATCH_ANDROID_MIN))],
        },
    );
    doc.nodes.insert(
        manifest_idx + 2,
        axml::Node::EndElement { line, ns: None, name: "uses-sdk".to_string() },
    );
    Ok(())
}

// ── Mode A — Stub Provider ───────────────────────────────────────────────────

/// Schema stub Modbridge (lihat README §Suntik SDK): satu toggle `injected_flag`
/// bool default false, flag `injected:true, stubs:true`.
pub fn stub_schema_json(label: &str) -> String {
    json!({
        "v": 1,
        "name": label,
        "injected": true,
        "stubs": true,
        "toggles": [{
            "id": STUB_TOGGLE_ID,
            "type": "bool",
            "label": "Injected flag (stub)",
            "default": false,
        }],
    })
    .to_string()
}

pub fn inject_stub(apk_path: &Path, label: &str, provider_dex_path: &Path) -> Result<StubSuccess, InjectError> {
    let (mut archive, input_bytes) = open_apk(apk_path)?;
    let names = entry_names(&mut archive)?;
    let prepared = prepare_manifest(&mut archive)?;
    if let Some(int) = &prepared.integrated {
        // Target terintegrasi (mis. Tinker sendiri): Mode A (stub) tidak berlaku —
        // provider asli tidak boleh ditimpa stub. Mode B (LSPatch) menggantinya.
        return Err(InjectError::with_detail(
            CODE_AUTHORITY_CONFLICT,
            format!(
                "APK sudah punya provider Modbridge asli ({}) — Mode A (stub) hanya untuk app tanpa SDK; pakai Mode B (LSPatch).",
                int.provider_class
            ),
            "authority_conflict",
        ));
    }
    let provider_dex = read_required_file(provider_dex_path, "DEX provider suntikan", CODE_DEX_INJECT_FAILED)?;
    if provider_dex.len() < 8 || &provider_dex[0..4] != b"dex\n" {
        return Err(InjectError::with_detail(
            CODE_DEX_INJECT_FAILED,
            "Berkas provider bukan DEX yang valid.",
            format!("{} byte, magic bukan 'dex\\n'", provider_dex.len()),
        ));
    }

    let new_dex = next_dex_name(&names);
    if names.iter().any(|n| n == &new_dex) {
        return Err(InjectError::with_detail(
            CODE_DEX_INJECT_FAILED,
            format!("Entry {new_dex} sudah ada di APK."),
            "dex_conflict",
        ));
    }

    let schema_json = stub_schema_json(label);
    let mut doc = prepared.doc;
    add_provider_and_schema(&mut doc, prepared.application_idx, &prepared.authority, &schema_json);
    let manifest_bytes = axml::serialize(&doc);

    let parent = apk_path.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or_else(|| Path::new("."));
    let ts = timestamp_millis();
    let out_path = unique_output_path(parent, ts)?;
    let out_file = File::create(&out_path).map_err(|e| io_err("Output APK tidak bisa dibuat.", format!("{out_path:?}: {e}")))?;
    let mut writer = ZipWriter::new(out_file);

    add_bytes(&mut writer, "AndroidManifest.xml", &manifest_bytes, CompressionMethod::Deflated, false)?;

    let mut warnings: Vec<String> = Vec::new();
    let mut stripped_sig = 0usize;
    for (idx, name) in names.iter().enumerate() {
        if name == "AndroidManifest.xml" || name == &new_dex {
            continue;
        }
        if is_signature_entry(name) {
            stripped_sig += 1;
            continue;
        }
        copy_entry(&mut archive, idx, &mut writer)?;
    }
    add_bytes(&mut writer, &new_dex, &provider_dex, CompressionMethod::Deflated, false)?;

    let file = writer.finish().map_err(|e| zip_err("Gagal menyelesaikan arsip ZIP output.", e.to_string()))?;
    let output_bytes = file
        .metadata()
        .map_err(|e| io_err("Metadata output gagal dibaca.", e.to_string()))?
        .len();
    drop(file);
    normalize_alignment_extra(&out_path)?;
    if stripped_sig == 0 {
        warnings.push("APK input tidak punya signature v1 JAR — tidak ada yang dibuang.".to_string());
    }
    if prepared.info.min_sdk.is_some_and(|m| m < 26) {
        warnings.push(format!(
            "minSdkVersion target {} < 26 — provider disuntik dengan target API 26, bisa gagal di perangkat lama.",
            prepared.info.min_sdk.unwrap_or(0)
        ));
    }

    Ok(StubSuccess {
        unsigned_path: out_path.to_string_lossy().into_owned(),
        package: prepared.info.package,
        authority: prepared.authority,
        dex_entry: new_dex,
        schema_json,
        input_bytes,
        output_bytes,
        warnings,
    })
}

pub fn inject_stub_json(apk_path: &str, label: &str, provider_dex_path: &str) -> String {
    match inject_stub(Path::new(apk_path), label, Path::new(provider_dex_path)) {
        Ok(s) => s.to_json(),
        Err(e) => error_json(&e),
    }
}

// ── Mode B — LSPatch Hook ────────────────────────────────────────────────────

/// Isi `rules.json` yang tervalidasi (ditulis Kotlin; modul + injector memakainya).
struct ParsedRules {
    raw: Vec<u8>,
    schema_json: String,
    rules_applied: usize,
    hooks_active: usize,
}

fn parse_rules(raw: Vec<u8>) -> Result<ParsedRules, InjectError> {
    let value: Value = serde_json::from_slice(&raw)
        .map_err(|e| InjectError::with_detail(CODE_RULES_INVALID, "rules.json bukan JSON valid.", e.to_string()))?;
    let rules = value
        .get("rules")
        .and_then(|r| r.as_array())
        .ok_or_else(|| InjectError::new(CODE_RULES_INVALID, "rules.json tidak punya array 'rules'."))?;
    if rules.is_empty() {
        return Err(InjectError::new(
            CODE_RULES_INVALID,
            "rules.json kosong — Mode B butuh minimal 1 rule hook.",
        ));
    }
    let mut hooks_active = 0usize;
    for (i, rule) in rules.iter().enumerate() {
        let ok = rule.get("id").and_then(|v| v.as_str()).is_some_and(|s| !s.is_empty())
            && rule.get("class").and_then(|v| v.as_str()).is_some_and(|s| !s.is_empty())
            && rule.get("member").and_then(|v| v.as_str()).is_some_and(|s| !s.is_empty())
            && rule
                .get("kind")
                .and_then(|v| v.as_str())
                .is_some_and(|k| k == "method_return" || k == "field_set")
            && rule
                .get("value_type")
                .and_then(|v| v.as_str())
                .is_some_and(|t| matches!(t, "bool" | "int" | "float" | "string"));
        if !ok {
            return Err(InjectError::with_detail(
                CODE_RULES_INVALID,
                format!("Rule #{i} di rules.json tidak lengkap/tidak valid."),
                format!("rule={rule}"),
            ));
        }
        hooks_active += 1;
    }
    let schema = value
        .get("schema")
        .filter(|s| s.is_object())
        .ok_or_else(|| InjectError::new(CODE_RULES_INVALID, "rules.json tidak punya object 'schema'."))?;
    let schema_json = serde_json::to_string(schema)
        .map_err(|e| InjectError::with_detail(CODE_RULES_INVALID, "schema tidak bisa diserialisasi.", e.to_string()))?;
    Ok(ParsedRules { raw, schema_json, rules_applied: rules.len(), hooks_active })
}

/// Config JSON LSPatch v0.6 (field sama dengan `PatchConfig` Gson; field null
/// diomit seperti Gson).
pub fn lspatch_config_json(original_component_factory: Option<&str>) -> String {
    let mut cfg = json!({
        "useManager": false,
        "debuggable": false,
        "overrideVersionCode": false,
        "sigBypassLevel": 0,
    });
    if let Some(factory) = original_component_factory {
        cfg["appComponentFactory"] = Value::String(factory.to_string());
    }
    cfg["lspConfig"] = json!({
        "API_CODE": LSPATCH_API_CODE,
        "VERSION_CODE": LSPATCH_VERSION_CODE,
        "VERSION_NAME": LSPATCH_VERSION_NAME,
        "CORE_VERSION_CODE": LSPATCH_CORE_VERSION_CODE,
        "CORE_VERSION_NAME": LSPATCH_CORE_VERSION_NAME,
    });
    cfg.to_string()
}

struct LspatchAssets {
    metaloader_dex: Vec<u8>,
    loader_dex: Vec<u8>,
    sos: Vec<(String, PathBuf)>, // (abi, path)
}

fn load_lspatch_assets(dir: &Path) -> Result<LspatchAssets, InjectError> {
    let metaloader = read_required_file(&dir.join("metaloader.dex"), "metaloader.dex LSPatch", CODE_LSPATCH_ASSETS_MISSING)?;
    let loader = read_required_file(&dir.join("loader.dex"), "loader.dex LSPatch", CODE_LSPATCH_ASSETS_MISSING)?;
    if metaloader.len() < 8 || &metaloader[0..4] != b"dex\n" {
        return Err(InjectError::with_detail(CODE_LSPATCH_ASSETS_MISSING, "metaloader.dex bukan DEX valid.", format!("{} byte", metaloader.len())));
    }
    if loader.len() < 8 || &loader[0..4] != b"dex\n" {
        return Err(InjectError::with_detail(CODE_LSPATCH_ASSETS_MISSING, "loader.dex bukan DEX valid.", format!("{} byte", loader.len())));
    }
    let mut sos = Vec::new();
    for abi in LSPATCH_ABIS {
        let p = dir.join("so").join(abi).join("liblspatch.so");
        if p.is_file() {
            sos.push((abi.to_string(), p));
        }
    }
    if !sos.iter().any(|(abi, _)| abi == "arm64-v8a") {
        return Err(InjectError::new(
            CODE_LSPATCH_ASSETS_MISSING,
            "liblspatch.so arm64-v8a tidak ada di aset LSPatch.",
        ));
    }
    Ok(LspatchAssets { metaloader_dex: metaloader, loader_dex: loader, sos })
}

struct ModuleApk {
    bytes: Vec<u8>,
    package: String,
}

fn load_module_apk(path: &Path) -> Result<ModuleApk, InjectError> {
    let bytes = fs::read(path).map_err(|e| {
        InjectError::with_detail(CODE_MODULE_MISSING, "APK modul TinkerHookModule tidak ada.", format!("{path:?}: {e}"))
    })?;
    if bytes.len() as u64 > MAX_SMALL_ENTRY || bytes.len() < 22 {
        return Err(InjectError::with_detail(CODE_MODULE_MISSING, "APK modul tidak valid (ukuran).", format!("{} byte", bytes.len())));
    }
    let mut zip = ZipArchive::new(std::io::Cursor::new(bytes.as_slice()))
        .map_err(|e| InjectError::with_detail(CODE_MODULE_MISSING, "APK modul bukan ZIP valid.", e.to_string()))?;
    let manifest = {
        let mut entry = zip
            .by_name("AndroidManifest.xml")
            .map_err(|e| InjectError::with_detail(CODE_MODULE_MISSING, "Modul tanpa AndroidManifest.xml.", e.to_string()))?;
        let mut buf = Vec::new();
        entry
            .read_to_end(&mut buf)
            .map_err(|e| InjectError::with_detail(CODE_MODULE_MISSING, "Manifest modul tidak terbaca.", e.to_string()))?;
        buf
    };
    let doc = axml::parse(&manifest)
        .map_err(|e| InjectError::with_detail(CODE_MODULE_MISSING, "Manifest modul bukan AXML valid.", e))?;
    let info = axml::inspect(&doc)
        .map_err(|e| InjectError::with_detail(CODE_MODULE_MISSING, "Manifest modul tidak dikenali.", e))?;
    let has_dex = zip.by_name("classes.dex").is_ok();
    let has_init = zip.by_name("assets/xposed_init").is_ok();
    if !has_dex || !has_init {
        return Err(InjectError::with_detail(
            CODE_MODULE_MISSING,
            "APK modul tidak lengkap (butuh classes.dex + assets/xposed_init).",
            format!("classes.dex={has_dex}, assets/xposed_init={has_init}"),
        ));
    }
    Ok(ModuleApk { bytes, package: info.package })
}

/// Bangun origin.apk (APK asli + provider dex + rules.json) ke berkas sementara.
fn build_origin_apk(
    archive: &mut ZipArchive<File>,
    names: &[String],
    provider_dex: &[u8],
    rules_raw: &[u8],
    new_dex: &str,
    out_path: &Path,
) -> Result<(), InjectError> {
    let file = File::create(out_path).map_err(|e| io_err("origin.apk sementara tidak bisa dibuat.", format!("{out_path:?}: {e}")))?;
    let mut writer = ZipWriter::new(file);
    for (idx, name) in names.iter().enumerate() {
        if name == new_dex || name == RULES_ASSET {
            continue;
        }
        copy_entry(archive, idx, &mut writer)?;
    }
    add_bytes(&mut writer, new_dex, provider_dex, CompressionMethod::Deflated, false)?;
    add_bytes(&mut writer, RULES_ASSET, rules_raw, CompressionMethod::Deflated, false)?;
    let file = writer.finish().map_err(|e| zip_err("Gagal menyelesaikan origin.apk.", e.to_string()))?;
    file.sync_all().map_err(|e| io_err("origin.apk gagal di-flush.", e.to_string()))?;
    drop(file);
    normalize_alignment_extra(out_path)?;
    Ok(())
}

#[allow(clippy::too_many_arguments)]
pub fn inject_lspatch(
    apk_path: &Path,
    module_apk_path: &Path,
    rules_json_path: &Path,
    lspatch_dir: &Path,
    provider_dex_path: &Path,
) -> Result<LspatchSuccess, InjectError> {
    let (mut archive, input_bytes) = open_apk(apk_path)?;
    let names = entry_names(&mut archive)?;
    let prepared = prepare_manifest(&mut archive)?;
    let provider_dex = read_required_file(provider_dex_path, "DEX provider suntikan", CODE_DEX_INJECT_FAILED)?;
    if provider_dex.len() < 8 || &provider_dex[0..4] != b"dex\n" {
        return Err(InjectError::with_detail(
            CODE_DEX_INJECT_FAILED,
            "Berkas provider bukan DEX yang valid.",
            format!("{} byte, magic bukan 'dex\\n'", provider_dex.len()),
        ));
    }
    let rules_raw = read_required_file(rules_json_path, "rules.json", CODE_RULES_INVALID)?;
    let rules = parse_rules(rules_raw)?;
    let module = load_module_apk(module_apk_path)?;
    let lspatch = load_lspatch_assets(lspatch_dir)?;

    let new_dex = next_dex_name(&names);
    if names.iter().any(|n| n == &new_dex) {
        return Err(InjectError::with_detail(
            CODE_DEX_INJECT_FAILED,
            format!("Entry {new_dex} sudah ada di APK."),
            "dex_conflict",
        ));
    }

    let mut warnings: Vec<String> = Vec::new();
    if let Some(int) = &prepared.integrated {
        warnings.push(format!(
            "Target sudah punya Modbridge SDK asli ({}): provider diganti provider suntikan + schema diganti schema rules (self-demo).",
            int.provider_class
        ));
    }
    let original_factory = prepared.info.app_component_factory.clone();
    if let Some(factory) = &original_factory {
        warnings.push(format!(
            "appComponentFactory asli ({factory}) diganti stub LSPatch lalu dipulihkan loader."
        ));
    }
    if prepared.info.min_sdk.map(|m| m < LSPATCH_ANDROID_MIN).unwrap_or(true) {
        warnings.push(format!(
            "minSdkVersion target {} dinaikkan ke {} (syarat LSPatch).",
            prepared.info.min_sdk.map(|m| m.to_string()).unwrap_or_else(|| "tidak ada".to_string()),
            LSPATCH_ANDROID_MIN
        ));
    }

    // 1. Manifest outer: stub LSPatch + provider + schema + meta-data lspatch.
    let config_json = lspatch_config_json(original_factory.as_deref());
    let config_b64 = base64_encode(config_json.as_bytes());
    let mut doc = prepared.doc;
    doc.set_attr(
        prepared.application_idx,
        Some(axml::ANDROID_NS),
        "appComponentFactory",
        AttrValue::Str(LSPATCH_METALOADER_CLASS.to_string()),
    );
    doc.set_attr(prepared.application_idx, Some(axml::ANDROID_NS), "debuggable", AttrValue::Bool(false));
    ensure_min_sdk_28(&mut doc, &prepared.info)?;
    if let Some(int) = &prepared.integrated {
        replace_provider_and_schema(&mut doc, int.provider_idx, int.meta_idx, &rules.schema_json);
    } else {
        add_provider_and_schema(&mut doc, prepared.application_idx, &prepared.authority, &rules.schema_json);
    }
    doc.add_child(
        prepared.application_idx,
        "meta-data",
        vec![
            axml::android_attr("name", AttrValue::Str("lspatch".to_string())),
            axml::android_attr("value", AttrValue::Str(config_b64)),
        ],
        0,
    );
    let manifest_bytes = axml::serialize(&doc);

    // 2. origin.apk (nested) — APK asli + provider dex + rules.json.
    let parent = apk_path.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or_else(|| Path::new("."));
    let ts = timestamp_millis();
    let origin_path = parent.join(format!("origin-{ts}.apk"));
    let origin_result = build_origin_apk(&mut archive, &names, &provider_dex, &rules.raw, &new_dex, &origin_path);
    if let Err(e) = origin_result {
        let _ = fs::remove_file(&origin_path);
        return Err(e);
    }

    // 3. Outer APK.
    let out_path = unique_output_path(parent, ts)?;
    let write_result: Result<u64, InjectError> = (|| {
        let out_file = File::create(&out_path).map_err(|e| io_err("Output APK tidak bisa dibuat.", format!("{out_path:?}: {e}")))?;
        let mut writer = ZipWriter::new(out_file);

        add_bytes(&mut writer, "AndroidManifest.xml", &manifest_bytes, CompressionMethod::Deflated, false)?;

        for (idx, name) in names.iter().enumerate() {
            if name == "AndroidManifest.xml" || name == RULES_ASSET || name == LSPATCH_CONFIG_ASSET || name == LSPATCH_LOADER_ASSET || name == LSPATCH_ORIGIN_ASSET {
                continue;
            }
            if dex_index(name).is_some() {
                continue; // semua dex asli masuk ke origin.apk; classes.dex = metaloader
            }
            if is_signature_entry(name) {
                continue;
            }
            if name == "classes.dex" {
                continue;
            }
            if name.starts_with(LSPATCH_SO_PREFIX) || name.starts_with(LSPATCH_MODULES_PREFIX) {
                continue; // aset LSPatch milik APK asli tidak boleh menimpa aset LSPatch kita
            }
            copy_entry(&mut archive, idx, &mut writer)?;
        }

        add_bytes(&mut writer, "classes.dex", &lspatch.metaloader_dex, CompressionMethod::Deflated, false)?;
        add_bytes(&mut writer, LSPATCH_CONFIG_ASSET, config_json.as_bytes(), CompressionMethod::Deflated, false)?;
        add_bytes(&mut writer, LSPATCH_LOADER_ASSET, &lspatch.loader_dex, CompressionMethod::Deflated, false)?;
        let module_entry = format!("{LSPATCH_MODULES_PREFIX}{}.apk", module.package);
        add_bytes(&mut writer, &module_entry, &module.bytes, CompressionMethod::Deflated, false)?;
        add_file_stream(&mut writer, LSPATCH_ORIGIN_ASSET, &origin_path, CompressionMethod::Stored, true)?;
        for (abi, so_path) in &lspatch.sos {
            let entry = format!("{LSPATCH_SO_PREFIX}{abi}/liblspatch.so");
            add_file_stream(&mut writer, &entry, so_path, CompressionMethod::Stored, true)?;
        }
        add_bytes(&mut writer, RULES_ASSET, &rules.raw, CompressionMethod::Deflated, false)?;

        let file = writer.finish().map_err(|e| zip_err("Gagal menyelesaikan arsip ZIP output.", e.to_string()))?;
        let len = file
            .metadata()
            .map_err(|e| io_err("Metadata output gagal dibaca.", e.to_string()))?
            .len();
        Ok(len)
    })();
    let _ = fs::remove_file(&origin_path);
    let output_bytes = write_result?;
    normalize_alignment_extra(&out_path)?;

    Ok(LspatchSuccess {
        unsigned_path: out_path.to_string_lossy().into_owned(),
        package: prepared.info.package,
        authority: prepared.authority,
        module_package: module.package,
        rules_applied: rules.rules_applied,
        hooks_active: rules.hooks_active,
        dex_entry: new_dex,
        input_bytes,
        output_bytes,
        warnings,
    })
}

pub fn inject_lspatch_json(
    apk_path: &str,
    module_apk_path: &str,
    rules_json_path: &str,
    lspatch_dir: &str,
    provider_dex_path: &str,
) -> String {
    match inject_lspatch(
        Path::new(apk_path),
        Path::new(module_apk_path),
        Path::new(rules_json_path),
        Path::new(lspatch_dir),
        Path::new(provider_dex_path),
    ) {
        Ok(s) => s.to_json(),
        Err(e) => error_json(&e),
    }
}

// ── Mode C — Dex Patch (Android 8–8.1) ──────────────────────────────────────

/// `rules.json` untuk Mode C: rule + label (untuk toggle schema).
struct DexPatchRules {
    rules: Vec<crate::dex_patch::PatchRule>,
    labels: Vec<String>,
}

fn default_rule_label(class_name: &str, member: &str) -> String {
    let simple = class_name.rsplit('.').next().unwrap_or(class_name);
    let text = format!("{simple}.{member}");
    if text.chars().count() <= 96 {
        text
    } else {
        let mut t: String = text.chars().take(95).collect();
        t.push('…');
        t
    }
}

fn truncate_label(text: &str) -> String {
    if text.chars().count() <= 96 {
        text.to_string()
    } else {
        let mut t: String = text.chars().take(95).collect();
        t.push('…');
        t
    }
}

/// Parse + validasi `rules.json` untuk Mode C. Menerima `method_return` dan
/// `field_set` (field_set tidak dipatch → skip + warning dari dex_patch).
fn parse_dex_patch_rules(raw: &[u8]) -> Result<DexPatchRules, InjectError> {
    let value: Value = serde_json::from_slice(raw)
        .map_err(|e| InjectError::with_detail(CODE_RULES_INVALID, "rules.json bukan JSON valid.", e.to_string()))?;
    let arr = value
        .get("rules")
        .and_then(|r| r.as_array())
        .ok_or_else(|| InjectError::new(CODE_RULES_INVALID, "rules.json tidak punya array 'rules'."))?;
    if arr.is_empty() {
        return Err(InjectError::new(
            CODE_RULES_INVALID,
            "rules.json kosong — Mode C butuh minimal 1 rule hook.",
        ));
    }
    if arr.len() > 16 {
        return Err(InjectError::new(CODE_RULES_INVALID, "rules.json melebihi 16 rule."));
    }
    let mut rules = Vec::with_capacity(arr.len());
    let mut labels = Vec::with_capacity(arr.len());
    for (i, rule) in arr.iter().enumerate() {
        let field = |k: &str| rule.get(k).and_then(|v| v.as_str()).map(|s| s.to_string());
        let (Some(id), Some(kind), Some(class), Some(member), Some(value_type)) =
            (field("id"), field("kind"), field("class"), field("member"), field("value_type"))
        else {
            return Err(InjectError::with_detail(
                CODE_RULES_INVALID,
                format!("Rule #{i} di rules.json tidak lengkap."),
                format!("rule={rule}"),
            ));
        };
        if id.is_empty() || class.is_empty() || member.is_empty() {
            return Err(InjectError::with_detail(
                CODE_RULES_INVALID,
                format!("Rule #{i} di rules.json punya id/class/member kosong."),
                format!("rule={rule}"),
            ));
        }
        if kind != "method_return" && kind != "field_set" {
            return Err(InjectError::with_detail(
                CODE_RULES_INVALID,
                format!("Rule #{i} punya kind tidak dikenal: {kind}"),
                format!("rule={rule}"),
            ));
        }
        if !matches!(value_type.as_str(), "bool" | "int" | "long" | "float" | "string") {
            return Err(InjectError::with_detail(
                CODE_RULES_INVALID,
                format!("Rule #{i} punya value_type tidak dikenal: {value_type}"),
                format!("rule={rule}"),
            ));
        }
        let value_json = rule.get("value").cloned().unwrap_or(Value::Null);
        if value_json.is_null() && kind == "method_return" {
            return Err(InjectError::with_detail(
                CODE_RULES_INVALID,
                format!("Rule #{i} tidak punya nilai 'value'."),
                format!("rule={rule}"),
            ));
        }
        if value_type == "string" && kind == "method_return" {
            let ok = value_json.as_str().is_some_and(|s| !s.is_empty());
            if !ok {
                return Err(InjectError::with_detail(
                    CODE_RULES_INVALID,
                    format!("Rule #{i}: nilai string harus string tidak kosong."),
                    format!("rule={rule}"),
                ));
            }
        }
        let label = field("label").filter(|l| !l.trim().is_empty()).unwrap_or_else(|| default_rule_label(&class, &member));
        rules.push(crate::dex_patch::PatchRule {
            id,
            kind,
            class_name: class,
            member,
            value_type,
            value: value_json,
        });
        labels.push(label);
    }
    Ok(DexPatchRules { rules, labels })
}

/// Schema Modbridge Mode C: toggle untuk rule yang dipatch, toggle "stub"
/// (`stub: true`, `skip_reason`) untuk rule yang dilewati, plus `mode: dex_patch`.
fn dex_patch_schema_json(label: &str, parsed: &DexPatchRules, outcomes: &[crate::dex_patch::RuleOutcome]) -> String {
    let clean: String = {
        let t = label.trim();
        if t.is_empty() {
            "Tinker".to_string()
        } else {
            t.chars().take(48).collect()
        }
    };
    let mut toggles: Vec<Value> = Vec::with_capacity(parsed.rules.len());
    let mut active = 0usize;
    for (i, rule) in parsed.rules.iter().enumerate() {
        let oc = outcomes.get(i);
        let patched = oc.map(|o| o.patched).unwrap_or(false);
        let reason = oc.and_then(|o| o.reason.clone());
        let base = parsed.labels.get(i).cloned().unwrap_or_else(|| default_rule_label(&rule.class_name, &rule.member));
        let label_text = if patched {
            truncate_label(&base)
        } else {
            truncate_label(&format!("{base} (skip: {})", reason.clone().unwrap_or_else(|| "?".to_string())))
        };
        let mut t = serde_json::Map::new();
        t.insert("id".to_string(), json!(rule.id));
        t.insert("label".to_string(), json!(label_text));
        match rule.value_type.as_str() {
            "bool" => {
                t.insert("type".to_string(), json!("bool"));
                t.insert("default".to_string(), json!(rule.value.as_bool().unwrap_or(false)));
            }
            "int" | "long" => {
                let def = rule
                    .value
                    .as_i64()
                    .or_else(|| rule.value.as_f64().map(|f| f as i64))
                    .unwrap_or(0)
                    .clamp(i32::MIN as i64, i32::MAX as i64) as i32;
                let lo = (def as i64 - 16).clamp(i32::MIN as i64, i32::MAX as i64) as i32;
                let hi = (def as i64 + 16).clamp(i32::MIN as i64, i32::MAX as i64) as i32;
                t.insert("type".to_string(), json!("int"));
                t.insert("default".to_string(), json!(def));
                t.insert("min".to_string(), json!(lo));
                t.insert("max".to_string(), json!(hi));
            }
            "float" => {
                let d = rule.value.as_f64().unwrap_or(0.0);
                t.insert("type".to_string(), json!("float"));
                t.insert("default".to_string(), json!(d));
                t.insert("min".to_string(), json!(d - 1.0));
                t.insert("max".to_string(), json!(d + 1.0));
            }
            _ => {
                let s = rule.value.as_str().unwrap_or("").to_string();
                t.insert("type".to_string(), json!("enum"));
                t.insert("default".to_string(), json!(s));
                t.insert("values".to_string(), json!([s]));
            }
        }
        if patched {
            active += 1;
        } else {
            t.insert("stub".to_string(), json!(true));
            if let Some(r) = &reason {
                t.insert("skip_reason".to_string(), json!(r));
            }
        }
        toggles.push(Value::Object(t));
    }
    json!({
        "v": 1,
        "name": clean,
        "injected": true,
        "stubs": false,
        "hooks_active": active,
        "mode": crate::dex_patch::MODE_DEX_PATCH,
        "toggles": toggles,
    })
    .to_string()
}

/// Mode C — "Dex Patch" (Android 8–8.1, API 26–27): patch bytecode
/// `method_return` di `classes*.dex` target agar membaca toggle Modbridge
/// secara real-time lewat helper `TinkerHookRuntime` (ada di dex provider).
///
/// `provider_dex_path` = `modbridge_provider.dex` (provider + helper) yang
/// disuntik sebagai `classes(N+1).dex`. Target terintegrasi (Tinker sendiri)
/// memakai jalur ganti provider+schema di tempat (seperti Mode B).
pub fn inject_dex_patch(
    apk_path: &Path,
    label: &str,
    rules_json_path: &Path,
    provider_dex_path: &Path,
) -> Result<DexPatchSuccess, InjectError> {
    let (mut archive, input_bytes) = open_apk(apk_path)?;
    let names = entry_names(&mut archive)?;
    let prepared = prepare_manifest(&mut archive)?;
    let provider_dex = read_required_file(provider_dex_path, "DEX provider + helper suntikan", CODE_DEX_INJECT_FAILED)?;
    if provider_dex.len() < 8 || &provider_dex[0..4] != b"dex\n" {
        return Err(InjectError::with_detail(
            CODE_DEX_INJECT_FAILED,
            "Berkas provider bukan DEX yang valid.",
            format!("{} byte, magic bukan 'dex\\n'", provider_dex.len()),
        ));
    }
    if !crate::dex_patch::has_helper_class(&provider_dex) {
        return Err(InjectError::with_detail(
            CODE_DEX_INJECT_FAILED,
            "DEX provider tidak memuat helper TinkerHookRuntime (aset inject belum versi G.2).",
            "helper_class_missing",
        ));
    }
    let rules_raw = read_required_file(rules_json_path, "rules.json", CODE_RULES_INVALID)?;
    let parsed = parse_dex_patch_rules(&rules_raw)?;

    // Kumpulkan semua classes*.dex (multi-dex, urut indeks).
    let mut dex_names: Vec<(u32, String)> = names
        .iter()
        .filter_map(|n| dex_index(n).map(|i| (i, n.clone())))
        .collect();
    dex_names.sort_by_key(|(i, _)| *i);
    if dex_names.is_empty() {
        return Err(InjectError::new(CODE_DEX_PATCH_FAILED, "APK tidak punya classes*.dex untuk dipatch."));
    }
    let mut entries: Vec<crate::dex_patch::DexEntry> = Vec::with_capacity(dex_names.len());
    for (_, name) in &dex_names {
        let bytes = read_dex_entry(&mut archive, name)?.ok_or_else(|| {
            invalid_archive(format!("Entry {name} hilang saat dibaca ulang."), "dex_missing")
        })?;
        entries.push((name.clone(), bytes));
    }

    let (patched_entries, report) = crate::dex_patch::patch_dex_entries(&entries, &parsed.rules).map_err(|e| {
        InjectError::with_detail(CODE_DEX_PATCH_FAILED, "Patch bytecode DEX gagal.", e.to_string())
    })?;
    if report.rules_patched == 0 {
        return Err(InjectError::with_detail(
            CODE_DEX_PATCH_FAILED,
            "Mode C tidak berhasil mem-patch satu method pun.",
            format!("skipped={:?}; warnings={:?}", report.skipped_reasons, report.warnings),
        ));
    }
    for (orig, (name, bytes)) in entries.iter().zip(patched_entries.iter()) {
        if orig.1 != *bytes && !crate::dex_patch::verify_dex_checksum(bytes) {
            return Err(InjectError::with_detail(
                CODE_DEX_CHECKSUM_FAILED,
                format!("Checksum DEX {name} tidak valid setelah patch."),
                "sha1/adler32 mismatch",
            ));
        }
    }

    let schema_json = dex_patch_schema_json(label, &parsed, &report.outcomes);
    let new_dex = next_dex_name(&names);
    if names.iter().any(|n| n == &new_dex) {
        return Err(InjectError::with_detail(
            CODE_DEX_INJECT_FAILED,
            format!("Entry {new_dex} sudah ada di APK."),
            "dex_conflict",
        ));
    }

    let mut warnings: Vec<String> = report.warnings.clone();
    let mut doc = prepared.doc;
    if let Some(int) = &prepared.integrated {
        warnings.push(format!(
            "Target sudah punya Modbridge SDK asli ({}): provider diganti provider suntikan + schema diganti schema rules Mode C (self-demo).",
            int.provider_class
        ));
        replace_provider_and_schema(&mut doc, int.provider_idx, int.meta_idx, &schema_json);
    } else {
        add_provider_and_schema(&mut doc, prepared.application_idx, &prepared.authority, &schema_json);
    }
    if prepared.info.min_sdk.is_some_and(|m| m < 26) {
        warnings.push(format!(
            "minSdkVersion target {} < 26 — helper disuntik dengan target API 26, bisa gagal di perangkat lama.",
            prepared.info.min_sdk.unwrap_or(0)
        ));
    }
    let manifest_bytes = axml::serialize(&doc);

    let parent = apk_path.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or_else(|| Path::new("."));
    let ts = timestamp_millis();
    let out_path = unique_output_path(parent, ts)?;
    let out_file = File::create(&out_path).map_err(|e| io_err("Output APK tidak bisa dibuat.", format!("{out_path:?}: {e}")))?;
    let mut writer = ZipWriter::new(out_file);

    add_bytes(&mut writer, "AndroidManifest.xml", &manifest_bytes, CompressionMethod::Deflated, false)?;

    let patched_map: std::collections::HashMap<&str, &Vec<u8>> =
        patched_entries.iter().map(|(n, b)| (n.as_str(), b)).collect();
    let mut stripped_sig = 0usize;
    for (idx, name) in names.iter().enumerate() {
        if name == "AndroidManifest.xml" || name == &new_dex {
            continue;
        }
        if is_signature_entry(name) {
            stripped_sig += 1;
            continue;
        }
        if let Some(bytes) = patched_map.get(name.as_str()) {
            let original = archive.by_name(name).map(|e| e.compression()).unwrap_or(CompressionMethod::Deflated);
            if original == CompressionMethod::Stored {
                add_bytes(&mut writer, name, bytes, CompressionMethod::Stored, true)?;
            } else {
                add_bytes(&mut writer, name, bytes, CompressionMethod::Deflated, false)?;
            }
            continue;
        }
        copy_entry(&mut archive, idx, &mut writer)?;
    }
    add_bytes(&mut writer, &new_dex, &provider_dex, CompressionMethod::Deflated, false)?;

    let file = writer.finish().map_err(|e| zip_err("Gagal menyelesaikan arsip ZIP output.", e.to_string()))?;
    let output_bytes = file
        .metadata()
        .map_err(|e| io_err("Metadata output gagal dibaca.", e.to_string()))?
        .len();
    drop(file);
    normalize_alignment_extra(&out_path)?;
    if stripped_sig == 0 {
        warnings.push("APK input tidak punya signature v1 JAR — tidak ada yang dibuang.".to_string());
    }

    Ok(DexPatchSuccess {
        unsigned_path: out_path.to_string_lossy().into_owned(),
        package: prepared.info.package,
        authority: prepared.authority,
        rules_total: report.rules_total,
        rules_patched: report.rules_patched,
        rules_skipped: report.rules_skipped,
        skipped_reasons: report.skipped_reasons.clone(),
        patched_methods: report.patched_methods,
        dex_patched: report.dex_patched.clone(),
        dex_entry: new_dex,
        toggles: parsed.rules.len(),
        schema_json,
        input_bytes,
        output_bytes,
        warnings,
    })
}

pub fn inject_dex_patch_json(apk_path: &str, label: &str, rules_json_path: &str, provider_dex_path: &str) -> String {
    match inject_dex_patch(Path::new(apk_path), label, Path::new(rules_json_path), Path::new(provider_dex_path)) {
        Ok(s) => s.to_json(),
        Err(e) => error_json(&e),
    }
}

// ── Tests ────────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;
    use crate::axml::{android_attr, plain_attr, Node, ANDROID_NS};
    use std::io::Cursor;
    use zip::write::SimpleFileOptions;

    fn manifest_doc(pkg: &str, with_uses_sdk: bool) -> Document {
        let mut doc = Document::default();
        doc.nodes.push(Node::StartNamespace { line: 1, prefix: "android".into(), uri: ANDROID_NS.into() });
        doc.nodes.push(Node::StartElement {
            line: 2,
            ns: None,
            name: "manifest".into(),
            attrs: vec![
                plain_attr("package", AttrValue::Str(pkg.into())),
                android_attr("versionCode", AttrValue::Int(7)),
            ],
        });
        if with_uses_sdk {
            doc.nodes.push(Node::StartElement {
                line: 3,
                ns: None,
                name: "uses-sdk".into(),
                attrs: vec![
                    android_attr("minSdkVersion", AttrValue::Int(26)),
                    android_attr("targetSdkVersion", AttrValue::Int(35)),
                ],
            });
            doc.nodes.push(Node::EndElement { line: 3, ns: None, name: "uses-sdk".into() });
        }
        doc.nodes.push(Node::StartElement {
            line: 4,
            ns: None,
            name: "application".into(),
            attrs: vec![
                android_attr("name", AttrValue::Str("com.example.demo.DemoApp".into())),
                android_attr("debuggable", AttrValue::Bool(true)),
            ],
        });
        doc.nodes.push(Node::StartElement {
            line: 5,
            ns: None,
            name: "activity".into(),
            attrs: vec![android_attr("name", AttrValue::Str(".Main".into())), android_attr("exported", AttrValue::Bool(true))],
        });
        doc.nodes.push(Node::EndElement { line: 5, ns: None, name: "activity".into() });
        doc.nodes.push(Node::EndElement { line: 6, ns: None, name: "application".into() });
        doc.nodes.push(Node::EndElement { line: 7, ns: None, name: "manifest".into() });
        doc.nodes.push(Node::EndNamespace { line: 8, prefix: "android".into(), uri: ANDROID_NS.into() });
        doc
    }

    fn write_zip(path: &Path, entries: &[(&str, &[u8], CompressionMethod)]) {
        let f = File::create(path).unwrap();
        let mut w = ZipWriter::new(f);
        for (name, bytes, method) in entries {
            let opts = SimpleFileOptions::default().compression_method(*method);
            w.start_file(name.to_string(), opts).unwrap();
            w.write_all(bytes).unwrap();
        }
        w.finish().unwrap();
    }

    fn fixture_apk(path: &Path, doc: &Document, extra: &[(&str, &[u8])]) {
        let manifest = axml::serialize(doc);
        let mut entries: Vec<(String, Vec<u8>, CompressionMethod)> = vec![
            ("AndroidManifest.xml".into(), manifest, CompressionMethod::Deflated),
            ("classes.dex".into(), b"dex\n035\0original-dex-1".to_vec(), CompressionMethod::Deflated),
            ("resources.arsc".into(), b"ARSC-fixture".to_vec(), CompressionMethod::Stored),
            ("META-INF/MANIFEST.MF".into(), b"Manifest-Version: 1.0\n".to_vec(), CompressionMethod::Deflated),
            ("META-INF/CERT.RSA".into(), b"SIG".to_vec(), CompressionMethod::Deflated),
            ("res/raw/keep.txt".into(), b"keep-me".to_vec(), CompressionMethod::Deflated),
        ];
        for (name, bytes) in extra {
            entries.push((name.to_string(), bytes.to_vec(), CompressionMethod::Deflated));
        }
        let f = File::create(path).unwrap();
        let mut w = ZipWriter::new(f);
        for (name, bytes, method) in entries {
            let opts = SimpleFileOptions::default().compression_method(method);
            w.start_file(name, opts).unwrap();
            w.write_all(&bytes).unwrap();
        }
        w.finish().unwrap();
    }

    fn tmpdir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("tinker-inject-{tag}-{}-{}", std::process::id(), timestamp_millis()));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn provider_dex_bytes() -> Vec<u8> {
        let mut v = b"dex\n035\0".to_vec();
        v.extend_from_slice(&[0xAA; 64]);
        v
    }

    fn read_zip_names(path: &Path) -> Vec<String> {
        let mut z = ZipArchive::new(File::open(path).unwrap()).unwrap();
        (0..z.len()).map(|i| z.by_index(i).unwrap().name().to_string()).collect()
    }

    fn read_zip_entry(path: &Path, name: &str) -> Option<Vec<u8>> {
        let mut z = ZipArchive::new(File::open(path).unwrap()).unwrap();
        let mut e = z.by_name(name).ok()?;
        let mut buf = Vec::new();
        e.read_to_end(&mut buf).unwrap();
        Some(buf)
    }

    fn read_zip_stored(path: &Path, name: &str) -> (CompressionMethod, Vec<u8>) {
        let mut z = ZipArchive::new(File::open(path).unwrap()).unwrap();
        let mut e = z.by_name(name).unwrap();
        let method = e.compression();
        let mut buf = Vec::new();
        e.read_to_end(&mut buf).unwrap();
        (method, buf)
    }

    fn extract_entry_to(path: &Path, name: &str, dest: &Path) {
        let bytes = read_zip_entry(path, name).expect("entry harus ada");
        fs::write(dest, bytes).unwrap();
    }

    fn write_lspatch_dir(dir: &Path) {
        fs::create_dir_all(dir.join("so/arm64-v8a")).unwrap();
        fs::create_dir_all(dir.join("so/armeabi-v7a")).unwrap();
        fs::write(dir.join("metaloader.dex"), b"dex\n035\0METALOADER").unwrap();
        fs::write(dir.join("loader.dex"), b"dex\n035\0LOADER-BYTES").unwrap();
        fs::write(dir.join("so/arm64-v8a/liblspatch.so"), b"\x7fELF-arm64").unwrap();
        fs::write(dir.join("so/armeabi-v7a/liblspatch.so"), b"\x7fELF-arm").unwrap();
    }

    fn write_module_apk(path: &Path) {
        let doc = manifest_doc("com.tinker.modbridge.hook", true);
        let manifest = axml::serialize(&doc);
        write_zip(
            path,
            &[
                ("AndroidManifest.xml", &manifest, CompressionMethod::Deflated),
                ("classes.dex", b"dex\n035\0MODULE-DEX", CompressionMethod::Deflated),
                ("assets/xposed_init", b"com.tinker.modbridge.hook.TinkerHookModule\n", CompressionMethod::Deflated),
            ],
        );
    }

    fn rules_fixture(n: usize) -> Vec<u8> {
        let rules: Vec<Value> = (0..n)
            .map(|i| {
                json!({
                    "id": format!("rule_{}", i + 1),
                    "kind": "method_return",
                    "class": "com.tinker.app.modbridge.ModbridgeSelf",
                    "member": "resolveFastLogMonoDp",
                    "value_type": "int",
                    "value": 16,
                    "label": "rule"
                })
            })
            .collect();
        let schema = json!({
            "v": 1,
            "name": "Demo (LSPatch)",
            "injected": true,
            "stubs": false,
            "hooks_active": n,
            "toggles": [{
                "id": "rule_1", "type": "int", "label": "rule", "default": 16, "min": 0, "max": 32
            }],
        });
        json!({"v": 1, "module": "TinkerHookModule", "rules": rules, "schema": schema}).to_string().into_bytes()
    }

    // ── base64 ──────────────────────────────────────────────────────────────

    #[test]
    fn base64_matches_rfc4648_vectors() {
        assert_eq!(base64_encode(b""), "");
        assert_eq!(base64_encode(b"f"), "Zg==");
        assert_eq!(base64_encode(b"fo"), "Zm8=");
        assert_eq!(base64_encode(b"foo"), "Zm9v");
        assert_eq!(base64_encode(b"foobar"), "Zm9vYmFy");
        assert_eq!(base64_encode(b"{\"a\":1}"), "eyJhIjoxfQ==");
    }

    #[test]
    fn lspatch_config_json_matches_v0_6_fields() {
        let v: Value = serde_json::from_str(&lspatch_config_json(None)).unwrap();
        assert_eq!(v["useManager"], false);
        assert_eq!(v["debuggable"], false);
        assert_eq!(v["overrideVersionCode"], false);
        assert_eq!(v["sigBypassLevel"], 0);
        assert!(v.get("appComponentFactory").is_none(), "field null diomit seperti Gson");
        assert_eq!(v["lspConfig"]["API_CODE"], 93);
        assert_eq!(v["lspConfig"]["VERSION_CODE"], 398);
        assert_eq!(v["lspConfig"]["VERSION_NAME"], "0.6");
        assert_eq!(v["lspConfig"]["CORE_VERSION_CODE"], 7024);
        assert_eq!(v["lspConfig"]["CORE_VERSION_NAME"], "1.9.2");
        let with = serde_json::from_str::<Value>(&lspatch_config_json(Some("com.foo.Factory"))).unwrap();
        assert_eq!(with["appComponentFactory"], "com.foo.Factory");
        // base64 dari config standar = persis yang ditulis LSPatch CLI resmi.
        assert_eq!(
            base64_encode(lspatch_config_json(None).as_bytes()),
            "eyJkZWJ1Z2dhYmxlIjpmYWxzZSwibHNwQ29uZmlnIjp7IkFQSV9DT0RFIjo5MywiQ09SRV9WRVJTSU9OX0NPREUiOjcwMjQsIkNPUkVfVkVSU0lPTl9OQU1FIjoiMS45LjIiLCJWRVJTSU9OX0NPREUiOjM5OCwiVkVSU0lPTl9OQU1FIjoiMC42In0sIm92ZXJyaWRlVmVyc2lvbkNvZGUiOmZhbHNlLCJzaWdCeXBhc3NMZXZlbCI6MCwidXNlTWFuYWdlciI6ZmFsc2V9"
        );
    }

    // ── Mode A ──────────────────────────────────────────────────────────────

    #[test]
    fn stub_inject_success_writes_provider_dex_manifest_and_strips_signature() {
        let dir = tmpdir("stub-ok");
        let apk = dir.join("demo.apk");
        fixture_apk(&apk, &manifest_doc("com.example.demo", true), &[]);
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();

        let ok = inject_stub(&apk, "Demo App", &dex_path).expect("inject stub harus sukses");
        assert_eq!(ok.package, "com.example.demo");
        assert_eq!(ok.authority, "com.example.demo.tinker.modbridge");
        assert_eq!(ok.dex_entry, "classes2.dex");
        assert!(ok.output_bytes > 0 && ok.input_bytes > 0);
        let out = PathBuf::from(&ok.unsigned_path);

        let names = read_zip_names(&out);
        assert!(names.contains(&"AndroidManifest.xml".to_string()));
        assert!(names.contains(&"classes.dex".to_string()));
        assert!(names.contains(&"classes2.dex".to_string()));
        assert!(names.contains(&"resources.arsc".to_string()));
        assert!(names.contains(&"res/raw/keep.txt".to_string()));
        assert!(!names.iter().any(|n| n.starts_with("META-INF/")), "signature lama harus hilang: {names:?}");
        assert_eq!(read_zip_entry(&out, "classes2.dex").unwrap(), provider_dex_bytes());
        assert_eq!(read_zip_entry(&out, "classes.dex").unwrap(), b"dex\n035\0original-dex-1");
        let (method, _) = read_zip_stored(&out, "resources.arsc");
        assert_eq!(method, CompressionMethod::Stored);

        let manifest = read_zip_entry(&out, "AndroidManifest.xml").unwrap();
        let doc = axml::parse(&manifest).unwrap();
        let info = axml::inspect(&doc).unwrap();
        assert_eq!(info.package, "com.example.demo");
        assert_eq!(info.min_sdk, Some(26), "Mode A tidak menaikkan minSdk");
        assert_eq!(info.provider_authorities, vec!["com.example.demo.tinker.modbridge".to_string()]);
        assert!(info.meta_data_names.contains(&META_DATA_SCHEMA.to_string()));
        assert!(!info.has_lspatch_meta);
        assert_eq!(info.app_component_factory, None);
        let app = doc.find_start("application").unwrap();
        let provider = doc.children_of(app).into_iter().find(|(_, _, n)| n == "provider").unwrap();
        assert_eq!(doc.attr_str(provider.0, Some(ANDROID_NS), "name").as_deref(), Some(PROVIDER_CLASS));
        assert_eq!(doc.attr(provider.0, Some(ANDROID_NS), "exported").map(|a| &a.value), Some(&AttrValue::Bool(true)));

        let schema: Value = serde_json::from_str(&ok.schema_json).unwrap();
        assert_eq!(schema["v"], 1);
        assert_eq!(schema["name"], "Demo App");
        assert_eq!(schema["injected"], true);
        assert_eq!(schema["stubs"], true);
        assert_eq!(schema["toggles"][0]["id"], "injected_flag");
        assert_eq!(schema["toggles"][0]["type"], "bool");
        assert_eq!(schema["toggles"][0]["default"], false);
        let meta = doc.children_of(app).into_iter().find(|(s, _, n)| n == "meta-data" && doc.attr_str(*s, Some(ANDROID_NS), "name").as_deref() == Some(META_DATA_SCHEMA)).unwrap();
        assert_eq!(doc.attr_str(meta.0, Some(ANDROID_NS), "value").as_deref(), Some(ok.schema_json.as_str()));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_inject_numbers_dex_after_highest_existing() {
        let dir = tmpdir("stub-dex");
        let apk = dir.join("demo.apk");
        fixture_apk(&apk, &manifest_doc("com.example.demo", true), &[("classes2.dex", b"dex\n035\0second")]);
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let ok = inject_stub(&apk, "Demo", &dex_path).unwrap();
        assert_eq!(ok.dex_entry, "classes3.dex");
        let names = read_zip_names(Path::new(&ok.unsigned_path));
        assert!(names.contains(&"classes3.dex".to_string()));
        assert!(names.contains(&"classes2.dex".to_string()));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_inject_uses_classes_dex_when_apk_has_no_dex() {
        let dir = tmpdir("stub-nodex");
        let apk = dir.join("demo.apk");
        let manifest = axml::serialize(&manifest_doc("com.example.demo", true));
        write_zip(&apk, &[("AndroidManifest.xml", &manifest, CompressionMethod::Deflated)]);
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let ok = inject_stub(&apk, "Demo", &dex_path).unwrap();
        assert_eq!(ok.dex_entry, "classes.dex");
        assert_eq!(read_zip_entry(Path::new(&ok.unsigned_path), "classes.dex").unwrap(), provider_dex_bytes());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_conflict_when_authority_already_exists() {
        let dir = tmpdir("stub-authority");
        let apk = dir.join("demo.apk");
        let mut doc = manifest_doc("com.example.demo", true);
        let app = doc.find_start("application").unwrap();
        doc.add_child(
            app,
            "provider",
            vec![
                android_attr("name", AttrValue::Str("com.example.demo.OwnProvider".into())),
                android_attr("authorities", AttrValue::Str("com.example.demo.tinker.modbridge".into())),
            ],
            4,
        );
        fixture_apk(&apk, &doc, &[]);
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let err = inject_stub(&apk, "Demo", &dex_path).unwrap_err();
        assert_eq!(err.code, CODE_AUTHORITY_CONFLICT);
        assert!(error_json(&err).contains("\"ok\":false"));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_already_injected_when_schema_metadata_exists() {
        let dir = tmpdir("stub-already");
        let apk = dir.join("demo.apk");
        let mut doc = manifest_doc("com.example.demo", true);
        let app = doc.find_start("application").unwrap();
        doc.add_child(
            app,
            "meta-data",
            vec![
                android_attr("name", AttrValue::Str(META_DATA_SCHEMA.into())),
                android_attr("value", AttrValue::Str("{}".into())),
            ],
            4,
        );
        fixture_apk(&apk, &doc, &[]);
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let err = inject_stub(&apk, "Demo", &dex_path).unwrap_err();
        assert_eq!(err.code, CODE_ALREADY_INJECTED);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_rejects_non_apk_text_file() {
        let dir = tmpdir("stub-notapk");
        let apk = dir.join("notes.txt");
        fs::write(&apk, b"ini bukan apk sama sekali, cuma teks panjang sekali....").unwrap();
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let err = inject_stub(&apk, "Demo", &dex_path).unwrap_err();
        assert_eq!(err.code, CODE_NOT_APK);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_rejects_corrupt_zip_with_pk_magic() {
        let dir = tmpdir("stub-corrupt");
        let apk = dir.join("broken.apk");
        fs::write(&apk, b"PK\x03\x04ini-bukan-zip-yang-benar-sama-sekali").unwrap();
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let err = inject_stub(&apk, "Demo", &dex_path).unwrap_err();
        assert_eq!(err.code, CODE_INVALID_ARCHIVE);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_rejects_broken_manifest() {
        let dir = tmpdir("stub-manifest");
        let apk = dir.join("demo.apk");
        write_zip(
            &apk,
            &[
                ("AndroidManifest.xml", b"bukan-axml-sama-sekali", CompressionMethod::Deflated),
                ("classes.dex", b"dex\n035\0", CompressionMethod::Deflated),
            ],
        );
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let err = inject_stub(&apk, "Demo", &dex_path).unwrap_err();
        assert_eq!(err.code, CODE_MANIFEST_PARSE_ERROR);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_rejects_missing_provider_dex() {
        let dir = tmpdir("stub-nodexfile");
        let apk = dir.join("demo.apk");
        fixture_apk(&apk, &manifest_doc("com.example.demo", true), &[]);
        let err = inject_stub(&apk, "Demo", &dir.join("tidak-ada.dex")).unwrap_err();
        assert_eq!(err.code, CODE_DEX_INJECT_FAILED);
        let _ = fs::remove_dir_all(&dir);
    }

    // ── Mode B ──────────────────────────────────────────────────────────────

    /// (extra_len, 8 byte pertama extra, offset data) dari local file header entry `name`.
    fn local_extra_info(apk: &Path, name: &str) -> (usize, Vec<u8>, u64) {
        let data = fs::read(apk).unwrap();
        let mut off = 0usize;
        while let Some(i) = data[off..].iter().position(|b| *b == b'P').map(|p| off + p) {
            if data.get(i..i + 4) == Some(b"PK\x03\x04") {
                let nlen = u16::from_le_bytes([data[i + 26], data[i + 27]]) as usize;
                let elen = u16::from_le_bytes([data[i + 28], data[i + 29]]) as usize;
                if data.get(i + 30..i + 30 + nlen) == Some(name.as_bytes()) {
                    let extra_start = i + 30 + nlen;
                    let head = data[extra_start..extra_start + elen.min(8)].to_vec();
                    return (elen, head, (extra_start + elen) as u64);
                }
            }
            off = i + 1;
        }
        panic!("entry {name} tidak ditemukan di {apk:?}");
    }

    fn lspatch_fixture(tag: &str, doc: &Document, extra: &[(&str, &[u8])]) -> (PathBuf, PathBuf, PathBuf, PathBuf, PathBuf) {
        let dir = tmpdir(tag);
        let apk = dir.join("demo.apk");
        fixture_apk(&apk, doc, extra);
        let module = dir.join("tinker_hook_module.apk");
        write_module_apk(&module);
        let rules = dir.join("rules.json");
        fs::write(&rules, rules_fixture(2)).unwrap();
        let lspatch = dir.join("lspatch");
        write_lspatch_dir(&lspatch);
        let provider = dir.join("provider.dex");
        fs::write(&provider, provider_dex_bytes()).unwrap();
        (dir, apk, module, rules, lspatch.join("..").join("provider.dex"))
    }

    #[test]
    fn lspatch_inject_success_builds_full_outer_and_origin_apk() {
        let (dir, apk, module, rules, provider) = lspatch_fixture("lsp-ok", &manifest_doc("com.example.demo", true), &[]);
        let lspatch_dir = dir.join("lspatch");
        let ok = inject_lspatch(&apk, &module, &rules, &lspatch_dir, &provider).expect("inject LSPatch harus sukses");
        assert_eq!(ok.package, "com.example.demo");
        assert_eq!(ok.authority, "com.example.demo.tinker.modbridge");
        assert_eq!(ok.module_package, "com.tinker.modbridge.hook");
        assert_eq!(ok.rules_applied, 2);
        assert_eq!(ok.hooks_active, 2);
        assert_eq!(ok.dex_entry, "classes2.dex");
        assert!(ok.warnings.iter().any(|w| w.contains("minSdkVersion")));

        let out = PathBuf::from(&ok.unsigned_path);
        let names = read_zip_names(&out);
        // Outer: tanpa dex asli, tanpa signature lama, tanpa resources hilang.
        assert!(names.contains(&"classes.dex".to_string()));
        assert!(!names.contains(&"classes2.dex".to_string()), "dex asli tidak boleh di outer: {names:?}");
        assert!(!names.iter().any(|n| n.starts_with("META-INF/")));
        assert!(names.contains(&"resources.arsc".to_string()));
        assert!(names.contains(&"res/raw/keep.txt".to_string()));
        assert_eq!(read_zip_entry(&out, "classes.dex").unwrap(), b"dex\n035\0METALOADER");
        assert_eq!(read_zip_entry(&out, LSPATCH_LOADER_ASSET).unwrap(), b"dex\n035\0LOADER-BYTES");
        assert_eq!(read_zip_entry(&out, "assets/lspatch/modules/com.tinker.modbridge.hook.apk").unwrap(), fs::read(&module).unwrap());
        assert_eq!(read_zip_entry(&out, RULES_ASSET).unwrap(), fs::read(&rules).unwrap());
        let (cfg_method, cfg_bytes) = read_zip_stored(&out, LSPATCH_CONFIG_ASSET);
        assert_eq!(cfg_method, CompressionMethod::Deflated);
        let cfg: Value = serde_json::from_slice(&cfg_bytes).unwrap();
        assert_eq!(cfg["useManager"], false);
        assert_eq!(cfg["lspConfig"]["VERSION_CODE"], 398);
        // so + origin harus STORED (agar bisa di-mmap / dlopen dari APK).
        for name in ["assets/lspatch/so/arm64-v8a/liblspatch.so", "assets/lspatch/so/armeabi-v7a/liblspatch.so", LSPATCH_ORIGIN_ASSET] {
            let (method, _) = read_zip_stored(&out, name);
            assert_eq!(method, CompressionMethod::Stored, "{name} harus STORED");
        }
        assert_eq!(read_zip_entry(&out, "assets/lspatch/so/arm64-v8a/liblspatch.so").unwrap(), b"\x7fELF-arm64");

        // Entry STORED ter-align 16 KB dengan padding extra field 0xD935 (ala zipalign) —
        // BUKAN 0xa11e milik zip-rs (dipotong apksig saat re-sign).
        for name in ["assets/lspatch/origin.apk", "assets/lspatch/so/arm64-v8a/liblspatch.so", "resources.arsc"] {
            let (extra_len, extra_head, data_offset) = local_extra_info(&out, name);
            assert!(extra_len >= 6, "{name}: harus ada padding, dapat {extra_len}");
            assert_eq!(&extra_head[0..2], &[0x35, 0xD9], "{name}: header padding harus 0xD935");
            let tlv_len = u16::from_le_bytes([extra_head[2], extra_head[3]]) as usize;
            assert_eq!(tlv_len, extra_len - 4, "{name}: panjang TLV harus konsisten dengan extra field");
            assert_eq!(u16::from_le_bytes([extra_head[4], extra_head[5]]), ALIGN_BYTES, "{name}: nilai alignment");
            assert_eq!(data_offset % (ALIGN_BYTES as u64), 0, "{name}: data harus 16 KB aligned");
        }

        // Manifest outer.
        let doc = axml::parse(&read_zip_entry(&out, "AndroidManifest.xml").unwrap()).unwrap();
        let info = axml::inspect(&doc).unwrap();
        assert_eq!(info.min_sdk, Some(28));
        assert_eq!(info.app_component_factory.as_deref(), Some(LSPATCH_METALOADER_CLASS));
        assert!(info.has_lspatch_meta);
        assert!(info.meta_data_names.contains(&META_DATA_SCHEMA.to_string()));
        assert_eq!(info.provider_authorities, vec!["com.example.demo.tinker.modbridge".to_string()]);
        let app = doc.find_start("application").unwrap();
        assert_eq!(doc.attr(app, Some(ANDROID_NS), "debuggable").map(|a| &a.value), Some(&AttrValue::Bool(false)));
        assert_eq!(doc.attr_str(app, Some(ANDROID_NS), "name").as_deref(), Some("com.example.demo.DemoApp"));
        let lsp_meta = doc.children_of(app).into_iter().find(|(s, _, n)| n == "meta-data" && doc.attr_str(*s, Some(ANDROID_NS), "name").as_deref() == Some("lspatch")).unwrap();
        let b64 = doc.attr_str(lsp_meta.0, Some(ANDROID_NS), "value").unwrap();
        assert_eq!(b64, base64_encode(lspatch_config_json(None).as_bytes()));

        // origin.apk: zip valid berisi APK asli + provider dex + rules.json.
        let origin_path = dir.join("origin-extracted.apk");
        extract_entry_to(&out, LSPATCH_ORIGIN_ASSET, &origin_path);
        let origin_names = read_zip_names(&origin_path);
        assert!(origin_names.contains(&"AndroidManifest.xml".to_string()));
        assert!(origin_names.contains(&"classes.dex".to_string()));
        assert!(origin_names.contains(&"classes2.dex".to_string()));
        assert!(origin_names.contains(&"assets/tinker_modbridge/rules.json".to_string()));
        assert!(origin_names.contains(&"META-INF/CERT.RSA".to_string()), "origin = salinan apa adanya");
        assert_eq!(read_zip_entry(&origin_path, "classes2.dex").unwrap(), provider_dex_bytes());
        assert_eq!(read_zip_entry(&origin_path, "classes.dex").unwrap(), b"dex\n035\0original-dex-1");
        let origin_doc = axml::parse(&read_zip_entry(&origin_path, "AndroidManifest.xml").unwrap()).unwrap();
        let origin_info = axml::inspect(&origin_doc).unwrap();
        assert_eq!(origin_info.min_sdk, Some(26), "manifest asli di origin tidak diubah");
        assert!(!origin_info.has_lspatch_meta);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn lspatch_preserves_original_component_factory_in_config() {
        let (dir, apk, module, rules, provider) = lspatch_fixture("lsp-factory", &manifest_doc("com.example.demo", true), &[]);
        // Set appComponentFactory asli lalu tulis ulang fixture.
        let mut doc = manifest_doc("com.example.demo", true);
        let app = doc.find_start("application").unwrap();
        doc.set_attr(app, Some(ANDROID_NS), "appComponentFactory", AttrValue::Str("com.example.demo.MyFactory".into()));
        fixture_apk(&apk, &doc, &[]);
        let ok = inject_lspatch(&apk, &module, &rules, &dir.join("lspatch"), &provider).unwrap();
        assert!(ok.warnings.iter().any(|w| w.contains("appComponentFactory")));
        let out = PathBuf::from(&ok.unsigned_path);
        let cfg: Value = serde_json::from_slice(&read_zip_entry(&out, LSPATCH_CONFIG_ASSET).unwrap()).unwrap();
        assert_eq!(cfg["appComponentFactory"], "com.example.demo.MyFactory");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn lspatch_adds_uses_sdk_when_manifest_has_none_and_keeps_high_min_sdk() {
        // Tanpa uses-sdk → ditambah minSdk 28.
        let (dir, apk, module, rules, provider) = lspatch_fixture("lsp-nosdk", &manifest_doc("com.example.demo", false), &[]);
        let ok = inject_lspatch(&apk, &module, &rules, &dir.join("lspatch"), &provider).unwrap();
        let out = PathBuf::from(&ok.unsigned_path);
        let doc = axml::parse(&read_zip_entry(&out, "AndroidManifest.xml").unwrap()).unwrap();
        let info = axml::inspect(&doc).unwrap();
        assert_eq!(info.min_sdk, Some(28));
        let manifest_idx = doc.find_start("manifest").unwrap();
        let children: Vec<String> = doc.children_of(manifest_idx).into_iter().map(|(_, _, n)| n).collect();
        assert_eq!(children.first().map(|s| s.as_str()), Some("uses-sdk"));
        let _ = fs::remove_dir_all(&dir);

        // minSdk 30 → tidak diturunkan, tanpa warning minSdk.
        let (dir, apk, module, rules, provider) = lspatch_fixture("lsp-high", &manifest_doc("com.example.demo", true), &[]);
        let mut doc = manifest_doc("com.example.demo", true);
        let uses = doc.find_start("uses-sdk").unwrap();
        doc.set_attr(uses, Some(ANDROID_NS), "minSdkVersion", AttrValue::Int(30));
        fixture_apk(&apk, &doc, &[]);
        let ok = inject_lspatch(&apk, &module, &rules, &dir.join("lspatch"), &provider).unwrap();
        assert!(!ok.warnings.iter().any(|w| w.contains("minSdkVersion")));
        let doc = axml::parse(&read_zip_entry(Path::new(&ok.unsigned_path), "AndroidManifest.xml").unwrap()).unwrap();
        assert_eq!(axml::inspect(&doc).unwrap().min_sdk, Some(30));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn lspatch_rejects_already_lspatched_apk() {
        let (dir, apk, module, rules, provider) = lspatch_fixture("lsp-already", &manifest_doc("com.example.demo", true), &[]);
        let mut doc = manifest_doc("com.example.demo", true);
        let app = doc.find_start("application").unwrap();
        doc.add_child(app, "meta-data", vec![android_attr("name", AttrValue::Str("lspatch".into())), android_attr("value", AttrValue::Str("e30=".into()))], 4);
        fixture_apk(&apk, &doc, &[]);
        let err = inject_lspatch(&apk, &module, &rules, &dir.join("lspatch"), &provider).unwrap_err();
        assert_eq!(err.code, CODE_ALREADY_INJECTED);
        let _ = fs::remove_dir_all(&dir);
    }

    /// Manifest ala Tinker sendiri: provider Modbridge asli (nama relatif + permission)
    /// dan meta-data schema asli.
    fn integrated_manifest_doc() -> Document {
        let mut doc = manifest_doc("com.tinker.app", true);
        let app = doc.find_start("application").unwrap();
        doc.add_child(
            app,
            "provider",
            vec![
                android_attr("name", AttrValue::Str(".modbridge.ModbridgeProvider".into())),
                android_attr("authorities", AttrValue::Str("com.tinker.app.tinker.modbridge".into())),
                android_attr("exported", AttrValue::Bool(true)),
                android_attr("permission", AttrValue::Str("com.tinker.permission.MODBRIDGE".into())),
            ],
            4,
        );
        doc.add_child(
            app,
            "meta-data",
            vec![
                android_attr("name", AttrValue::Str(META_DATA_SCHEMA.into())),
                android_attr("value", AttrValue::Str("{\"v\":1,\"name\":\"Tinker\"}".into())),
            ],
            4,
        );
        doc
    }

    #[test]
    fn lspatch_replaces_provider_and_schema_on_integrated_target() {
        let (dir, apk, module, rules, provider) = lspatch_fixture("lsp-integrated", &integrated_manifest_doc(), &[]);
        let ok = inject_lspatch(&apk, &module, &rules, &dir.join("lspatch"), &provider).expect("target terintegrasi harus bisa di-patch Mode B");
        assert_eq!(ok.package, "com.tinker.app");
        assert_eq!(ok.authority, "com.tinker.app.tinker.modbridge");
        assert_eq!(ok.rules_applied, 2);
        assert_eq!(ok.hooks_active, 2);
        assert!(ok.warnings.iter().any(|w| w.contains("provider diganti")), "warnings: {:?}", ok.warnings);

        let out = PathBuf::from(&ok.unsigned_path);
        let doc = axml::parse(&read_zip_entry(&out, "AndroidManifest.xml").unwrap()).unwrap();
        let info = axml::inspect(&doc).unwrap();
        assert_eq!(info.app_component_factory.as_deref(), Some(LSPATCH_METALOADER_CLASS));
        assert!(info.has_lspatch_meta);
        assert_eq!(info.provider_authorities, vec!["com.tinker.app.tinker.modbridge".to_string()], "provider tidak boleh dobel");
        let app = doc.find_start("application").unwrap();
        let providers: Vec<_> = doc.children_of(app).into_iter().filter(|(_, _, n)| n == "provider").collect();
        assert_eq!(providers.len(), 1, "provider asli diganti di tempat, bukan ditambah");
        let p = providers[0].0;
        assert_eq!(doc.attr_str(p, Some(ANDROID_NS), "name").as_deref(), Some(PROVIDER_CLASS));
        assert!(doc.attr(p, Some(ANDROID_NS), "permission").is_none(), "permission provider asli dilepas");
        assert_eq!(doc.attr(p, Some(ANDROID_NS), "exported").map(|a| &a.value), Some(&AttrValue::Bool(true)));
        let metas: Vec<_> = doc
            .children_of(app)
            .into_iter()
            .filter(|(s, _, n)| n == "meta-data" && doc.attr_str(*s, Some(ANDROID_NS), "name").as_deref() == Some(META_DATA_SCHEMA))
            .collect();
        assert_eq!(metas.len(), 1, "meta-data schema diganti di tempat, tidak dobel");
        let schema_raw = doc.attr_str(metas[0].0, Some(ANDROID_NS), "value").unwrap();
        let schema: Value = serde_json::from_str(&schema_raw).unwrap();
        assert_eq!(schema["injected"], true);
        assert_eq!(schema["hooks_active"], 2);
        assert_eq!(schema["toggles"][0]["id"], "rule_1");
        // origin.apk tetap memuat manifest asli (tidak diubah).
        let origin_path = dir.join("origin-integrated.apk");
        extract_entry_to(&out, LSPATCH_ORIGIN_ASSET, &origin_path);
        let origin_doc = axml::parse(&read_zip_entry(&origin_path, "AndroidManifest.xml").unwrap()).unwrap();
        assert_eq!(origin_doc.attr_str(origin_doc.find_start("application").unwrap(), Some(ANDROID_NS), "name").as_deref(), Some("com.example.demo.DemoApp"));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stub_on_integrated_target_returns_authority_conflict() {
        let dir = tmpdir("stub-integrated");
        let apk = dir.join("tinker.apk");
        fixture_apk(&apk, &integrated_manifest_doc(), &[]);
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let err = inject_stub(&apk, "Tinker", &dex_path).unwrap_err();
        assert_eq!(err.code, CODE_AUTHORITY_CONFLICT);
        assert!(err.message.contains("Mode B"), "pesan: {}", err.message);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn own_injected_provider_is_treated_as_already_injected() {
        let dir = tmpdir("integrated-own");
        let apk = dir.join("stub.apk");
        let mut doc = manifest_doc("com.example.demo", true);
        let app = doc.find_start("application").unwrap();
        doc.add_child(
            app,
            "provider",
            vec![
                android_attr("name", AttrValue::Str(PROVIDER_CLASS.into())),
                android_attr("authorities", AttrValue::Str("com.example.demo.tinker.modbridge".into())),
                android_attr("exported", AttrValue::Bool(true)),
            ],
            4,
        );
        doc.add_child(
            app,
            "meta-data",
            vec![
                android_attr("name", AttrValue::Str(META_DATA_SCHEMA.into())),
                android_attr("value", AttrValue::Str("{}".into())),
            ],
            4,
        );
        fixture_apk(&apk, &doc, &[]);
        let dex_path = dir.join("provider.dex");
        fs::write(&dex_path, provider_dex_bytes()).unwrap();
        let err = inject_stub(&apk, "Demo", &dex_path).unwrap_err();
        assert_eq!(err.code, CODE_ALREADY_INJECTED);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn lspatch_rejects_missing_module_and_bad_rules_and_missing_assets() {
        let (dir, apk, module, rules, provider) = lspatch_fixture("lsp-errs", &manifest_doc("com.example.demo", true), &[]);
        let lspatch_dir = dir.join("lspatch");

        let err = inject_lspatch(&apk, &dir.join("tidak-ada.apk"), &rules, &lspatch_dir, &provider).unwrap_err();
        assert_eq!(err.code, CODE_MODULE_MISSING);

        fs::write(&rules, b"{bukan json").unwrap();
        let err = inject_lspatch(&apk, &module, &rules, &lspatch_dir, &provider).unwrap_err();
        assert_eq!(err.code, CODE_RULES_INVALID);

        let empty = json!({"v": 1, "rules": [], "schema": {"v": 1}}).to_string();
        fs::write(&rules, empty).unwrap();
        let err = inject_lspatch(&apk, &module, &rules, &lspatch_dir, &provider).unwrap_err();
        assert_eq!(err.code, CODE_RULES_INVALID);

        let no_schema = json!({"v": 1, "rules": [{"id":"r1","kind":"method_return","class":"a.B","member":"m","value_type":"int","value":1}], "schema": 5}).to_string();
        fs::write(&rules, no_schema).unwrap();
        let err = inject_lspatch(&apk, &module, &rules, &lspatch_dir, &provider).unwrap_err();
        assert_eq!(err.code, CODE_RULES_INVALID);

        fs::write(&rules, rules_fixture(1)).unwrap();
        let err = inject_lspatch(&apk, &module, &rules, &dir.join("lspatch-kosong"), &provider).unwrap_err();
        assert_eq!(err.code, CODE_LSPATCH_ASSETS_MISSING);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn lspatch_json_outputs_structured_summary() {
        let (dir, apk, module, rules, provider) = lspatch_fixture("lsp-json", &manifest_doc("com.example.demo", true), &[]);
        let json_str = inject_lspatch_json(
            apk.to_str().unwrap(),
            module.to_str().unwrap(),
            rules.to_str().unwrap(),
            dir.join("lspatch").to_str().unwrap(),
            provider.to_str().unwrap(),
        );
        let v: Value = serde_json::from_str(&json_str).unwrap();
        assert_eq!(v["ok"], true);
        assert_eq!(v["mode"], "lspatch");
        assert_eq!(v["module"], "TinkerHookModule");
        assert_eq!(v["rules_applied"], 2);
        assert_eq!(v["hooks_active"], 2);
        assert_eq!(v["provider_real"], true);
        assert_eq!(v["android_min"], 28);
        assert!(v["signed_path"].is_null(), "signed_path diisi Kotlin setelah re-sign");
        assert!(v["warnings"].is_array());

        // Error JSON terstruktur.
        let not_apk = dir.join("bukan-apk.txt");
        fs::write(&not_apk, b"halo ini teks biasa yang cukup panjang untuk dicek").unwrap();
        let err_json = inject_stub_json(not_apk.to_str().unwrap(), "X", "/tidak/ada.dex");
        let e: Value = serde_json::from_str(&err_json).unwrap();
        assert_eq!(e["ok"], false);
        assert_eq!(e["code"], CODE_NOT_APK);
        assert!(e["message"].is_string());
        let missing = inject_stub_json("/tidak/ada.apk", "X", "/tidak/ada.dex");
        let e2: Value = serde_json::from_str(&missing).unwrap();
        assert_eq!(e2["ok"], false);
        assert_eq!(e2["code"], CODE_IO_ERROR);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn lspatch_skips_original_lspatch_assets_collision() {
        let (dir, apk, module, rules, provider) = lspatch_fixture(
            "lsp-collide",
            &manifest_doc("com.example.demo", true),
            &[("assets/lspatch/so/x86/liblspatch.so", b"FAKE-OLD-SO")],
        );
        let ok = inject_lspatch(&apk, &module, &rules, &dir.join("lspatch"), &provider).unwrap();
        let out = PathBuf::from(&ok.unsigned_path);
        // Aset so kita (arm64 + armeabi-v7a) yang menang; so x86 palsu milik APK asli tidak boleh ikut.
        let names = read_zip_names(&out);
        assert!(!names.contains(&"assets/lspatch/so/x86/liblspatch.so".to_string()));
        assert!(names.contains(&"assets/lspatch/so/arm64-v8a/liblspatch.so".to_string()));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn dex_index_parsing() {
        assert_eq!(dex_index("classes.dex"), Some(1));
        assert_eq!(dex_index("classes2.dex"), Some(2));
        assert_eq!(dex_index("classes10.dex"), Some(10));
        assert_eq!(dex_index("classes1.dex"), None);
        assert_eq!(dex_index("classes.dex.bak"), None);
        assert_eq!(dex_index("assets/classes2.dex"), None);
        assert_eq!(dex_index("classesx.dex"), None);
        assert_eq!(next_dex_name(&["classes.dex".into(), "classes3.dex".into()]), "classes4.dex");
        assert_eq!(next_dex_name(&[]), "classes.dex");
    }

    #[test]
    fn signature_entry_detection() {
        for n in ["META-INF/MANIFEST.MF", "META-INF/CERT.SF", "META-INF/CERT.RSA", "META-INF/key.EC", "META-INF/x.DSA"] {
            assert!(is_signature_entry(n), "{n}");
        }
        for n in ["META-INF/services/foo.SF", "assets/META-INF/MANIFEST.MF", "META-INF/", "classes.dex"] {
            assert!(!is_signature_entry(n), "{n}");
        }
    }

    // Pastikan helper Cursor tidak mengganggu (dipakai load_module_apk).
    #[test]
    fn module_apk_cursor_zip_is_readable() {
        let dir = tmpdir("mod-cursor");
        let p = dir.join("m.apk");
        write_module_apk(&p);
        let bytes = fs::read(&p).unwrap();
        let mut z = ZipArchive::new(Cursor::new(bytes)).unwrap();
        assert!(z.by_name("classes.dex").is_ok());
        let _ = fs::remove_dir_all(&dir);
    }

    // ── Rev G.2 — Mode C (Dex Patch) ────────────────────────────────────────

    const DEX_TARGET: &[u8] = include_bytes!("../tests/fixtures/dex_patch_target.dex");
    const DEX_OTHER: &[u8] = include_bytes!("../tests/fixtures/dex_patch_other.dex");
    const DEX_PROVIDER: &[u8] = include_bytes!("../tests/fixtures/dex_patch_provider.dex");

    fn dexpatch_rules_json() -> Vec<u8> {
        json!({
            "v": 1,
            "module": "TinkerHookModule",
            "rules": [
                {"id": "rule_1", "kind": "method_return", "class": "com.example.target.Target", "member": "answer",
                 "value_type": "int", "value": 16, "label": "Target.answer → 16"},
                {"id": "rule_2", "kind": "field_set", "class": "com.example.target.Target", "member": "flag",
                 "value_type": "bool", "value": true, "label": "Target.flag = true"}
            ],
            "schema": {"v": 1, "name": "x", "toggles": []}
        })
        .to_string()
        .into_bytes()
    }

    fn dexpatch_fixture(tag: &str, doc: &Document, dex_entries: &[(&str, &[u8])]) -> (PathBuf, PathBuf, PathBuf, PathBuf) {
        let dir = tmpdir(tag);
        let apk = dir.join("target.apk");
        let manifest = axml::serialize(doc);
        let mut entries: Vec<(String, Vec<u8>, CompressionMethod)> = vec![
            ("AndroidManifest.xml".into(), manifest, CompressionMethod::Deflated),
            ("resources.arsc".into(), b"ARSC-fixture".to_vec(), CompressionMethod::Stored),
            ("META-INF/MANIFEST.MF".into(), b"Manifest-Version: 1.0\n".to_vec(), CompressionMethod::Deflated),
            ("META-INF/CERT.RSA".into(), b"SIG".to_vec(), CompressionMethod::Deflated),
            ("lib/arm64-v8a/libdemo.so".into(), b"\x7fELF-arm64".to_vec(), CompressionMethod::Stored),
        ];
        for (name, bytes) in dex_entries {
            entries.push((name.to_string(), bytes.to_vec(), CompressionMethod::Deflated));
        }
        let f = File::create(&apk).unwrap();
        let mut w = ZipWriter::new(f);
        for (name, bytes, method) in entries {
            let opts = SimpleFileOptions::default().compression_method(method);
            w.start_file(name, opts).unwrap();
            w.write_all(&bytes).unwrap();
        }
        w.finish().unwrap();
        let rules = dir.join("rules.json");
        fs::write(&rules, dexpatch_rules_json()).unwrap();
        let provider = dir.join("provider.dex");
        fs::write(&provider, DEX_PROVIDER).unwrap();
        (dir, apk, rules, provider)
    }

    #[test]
    fn dexpatch_mode_c_patches_dex_injects_provider_helper_and_schema() {
        let (dir, apk, rules, provider) =
            dexpatch_fixture("dexp-ok", &manifest_doc("com.example.demo", true), &[("classes.dex", DEX_TARGET)]);
        let ok = inject_dex_patch(&apk, "Demo", &rules, &provider).expect("Mode C harus berhasil");
        assert_eq!(ok.package, "com.example.demo");
        assert_eq!(ok.authority, "com.example.demo.tinker.modbridge");
        assert_eq!(ok.rules_total, 2);
        assert_eq!(ok.rules_patched, 1);
        assert_eq!(ok.rules_skipped, 1);
        assert_eq!(ok.patched_methods, 1);
        assert_eq!(ok.dex_patched, vec!["classes.dex".to_string()]);
        assert_eq!(ok.dex_entry, "classes2.dex");
        assert_eq!(ok.toggles, 2);
        assert_eq!(ok.skipped_reasons, vec!["rule_2: field_set_unsupported".to_string()]);
        assert!(ok.warnings[0].contains("1 field_set rule tidak didukung di Mode C (API 26–27)"), "warnings: {:?}", ok.warnings);
        assert!(ok.warnings.iter().any(|w| w.contains("rule_2") && w.contains("field_set")));
        assert!(!ok.warnings.iter().any(|w| w.contains("signature v1 JAR")), "fixture punya signature v1 → tidak ada warning itu");

        let out = PathBuf::from(&ok.unsigned_path);
        let names = read_zip_names(&out);
        assert!(names.contains(&"classes2.dex".to_string()));
        assert!(!names.contains(&"META-INF/CERT.RSA".to_string()));
        assert!(!names.contains(&"META-INF/MANIFEST.MF".to_string()));
        assert!(names.contains(&"lib/arm64-v8a/libdemo.so".to_string()));

        let patched = read_zip_entry(&out, "classes.dex").unwrap();
        assert_ne!(patched, DEX_TARGET.to_vec());
        assert!(crate::dex_patch::verify_dex_checksum(&patched), "checksum DEX hasil patch harus valid");
        assert_eq!(read_zip_entry(&out, "classes2.dex").unwrap(), DEX_PROVIDER.to_vec());

        // .so tetap STORED (16 KB aligned oleh copy_entry/add_bytes).
        let (method, _) = read_zip_stored(&out, "lib/arm64-v8a/libdemo.so");
        assert_eq!(method, CompressionMethod::Stored);

        let doc = axml::parse(&read_zip_entry(&out, "AndroidManifest.xml").unwrap()).unwrap();
        let info = axml::inspect(&doc).unwrap();
        assert_eq!(info.provider_authorities, vec!["com.example.demo.tinker.modbridge".to_string()]);
        let app = doc.find_start("application").unwrap();
        let provider_node = doc.children_of(app).into_iter().find(|(_, _, n)| n == "provider").unwrap();
        assert_eq!(doc.attr_str(provider_node.0, Some(ANDROID_NS), "name").as_deref(), Some(PROVIDER_CLASS));
        let meta = doc
            .children_of(app)
            .into_iter()
            .find(|(s, _, n)| n == "meta-data" && doc.attr_str(*s, Some(ANDROID_NS), "name").as_deref() == Some(META_DATA_SCHEMA))
            .unwrap();
        let schema_raw = doc.attr_str(meta.0, Some(ANDROID_NS), "value").unwrap();
        assert_eq!(schema_raw, ok.schema_json);
        let schema: Value = serde_json::from_str(&schema_raw).unwrap();
        assert_eq!(schema["mode"], "dex_patch");
        assert_eq!(schema["injected"], true);
        assert_eq!(schema["stubs"], false);
        assert_eq!(schema["hooks_active"], 1);
        let toggles = schema["toggles"].as_array().unwrap();
        assert_eq!(toggles.len(), 2);
        assert_eq!(toggles[0]["id"], "rule_1");
        assert_eq!(toggles[0]["type"], "int");
        assert_eq!(toggles[0]["default"], 16);
        assert_eq!(toggles[0]["min"], 0);
        assert_eq!(toggles[0]["max"], 32);
        assert!(toggles[0].get("stub").is_none(), "rule terpatch bukan stub");
        assert_eq!(toggles[1]["id"], "rule_2");
        assert_eq!(toggles[1]["type"], "bool");
        assert_eq!(toggles[1]["stub"], true);
        assert_eq!(toggles[1]["skip_reason"], "field_set_unsupported");
        assert!(toggles[1]["label"].as_str().unwrap().contains("skip: field_set_unsupported"));

        // JSON report sesuai kontrak.
        let report: Value = serde_json::from_str(&ok.to_json()).unwrap();
        assert_eq!(report["ok"], true);
        assert_eq!(report["mode"], "dex_patch");
        assert_eq!(report["rules_total"], 2);
        assert_eq!(report["rules_patched"], 1);
        assert_eq!(report["rules_skipped"], 1);
        assert_eq!(report["skipped_reasons"][0], "rule_2: field_set_unsupported");
        assert!(report["warnings"].is_array());
        assert_eq!(report["dex_entry"], "classes2.dex");
        assert_eq!(report["unsigned_path"], ok.unsigned_path);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn dexpatch_mode_c_replaces_provider_on_integrated_target_self_demo() {
        let (dir, apk, rules, provider) =
            dexpatch_fixture("dexp-integrated", &integrated_manifest_doc(), &[("classes.dex", DEX_TARGET)]);
        let ok = inject_dex_patch(&apk, "Tinker", &rules, &provider).expect("self-demo Mode C harus jalan");
        assert_eq!(ok.package, "com.tinker.app");
        assert_eq!(ok.rules_patched, 1);
        assert!(ok.warnings.iter().any(|w| w.contains("provider diganti")), "warnings: {:?}", ok.warnings);
        let out = PathBuf::from(&ok.unsigned_path);
        let doc = axml::parse(&read_zip_entry(&out, "AndroidManifest.xml").unwrap()).unwrap();
        let info = axml::inspect(&doc).unwrap();
        assert_eq!(info.provider_authorities, vec!["com.tinker.app.tinker.modbridge".to_string()], "provider tidak boleh dobel");
        let app = doc.find_start("application").unwrap();
        let providers: Vec<_> = doc.children_of(app).into_iter().filter(|(_, _, n)| n == "provider").collect();
        assert_eq!(providers.len(), 1);
        assert_eq!(doc.attr_str(providers[0].0, Some(ANDROID_NS), "name").as_deref(), Some(PROVIDER_CLASS));
        assert!(doc.attr(providers[0].0, Some(ANDROID_NS), "permission").is_none());
        let metas: Vec<_> = doc
            .children_of(app)
            .into_iter()
            .filter(|(s, _, n)| n == "meta-data" && doc.attr_str(*s, Some(ANDROID_NS), "name").as_deref() == Some(META_DATA_SCHEMA))
            .collect();
        assert_eq!(metas.len(), 1);
        let schema: Value = serde_json::from_str(&doc.attr_str(metas[0].0, Some(ANDROID_NS), "value").unwrap()).unwrap();
        assert_eq!(schema["mode"], "dex_patch");
        // Mode C tidak menaikkan minSdk (beda dengan Mode B).
        assert_eq!(info.min_sdk, Some(26));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn dexpatch_mode_c_multidex_patches_class_in_second_dex() {
        let (dir, apk, rules, provider) = dexpatch_fixture(
            "dexp-multidex",
            &manifest_doc("com.example.demo", true),
            &[("classes.dex", DEX_OTHER), ("classes2.dex", DEX_TARGET)],
        );
        let ok = inject_dex_patch(&apk, "Demo", &rules, &provider).unwrap();
        assert_eq!(ok.rules_patched, 1);
        assert_eq!(ok.dex_patched, vec!["classes2.dex".to_string()]);
        assert_eq!(ok.dex_entry, "classes3.dex");
        let out = PathBuf::from(&ok.unsigned_path);
        assert_eq!(read_zip_entry(&out, "classes.dex").unwrap(), DEX_OTHER.to_vec(), "dex tanpa class target tidak berubah");
        let patched = read_zip_entry(&out, "classes2.dex").unwrap();
        assert_ne!(patched, DEX_TARGET.to_vec());
        assert!(crate::dex_patch::verify_dex_checksum(&patched));
        assert_eq!(read_zip_entry(&out, "classes3.dex").unwrap(), DEX_PROVIDER.to_vec());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn dexpatch_mode_c_rejects_invalid_rules_and_missing_helper_and_all_skipped() {
        let (dir, apk, rules, provider) =
            dexpatch_fixture("dexp-err", &manifest_doc("com.example.demo", true), &[("classes.dex", DEX_TARGET)]);

        // rules kosong → rules_invalid
        fs::write(&rules, b"{\"rules\":[]}").unwrap();
        let e = inject_dex_patch(&apk, "Demo", &rules, &provider).unwrap_err();
        assert_eq!(e.code, CODE_RULES_INVALID);

        // rules tidak valid JSON → rules_invalid
        fs::write(&rules, b"bukan json").unwrap();
        let e = inject_dex_patch(&apk, "Demo", &rules, &provider).unwrap_err();
        assert_eq!(e.code, CODE_RULES_INVALID);

        // provider dex tanpa helper class → dex_inject_failed
        fs::write(&rules, dexpatch_rules_json()).unwrap();
        let no_helper = dir.join("nohelper.dex");
        fs::write(&no_helper, DEX_TARGET).unwrap();
        let e = inject_dex_patch(&apk, "Demo", &rules, &no_helper).unwrap_err();
        assert_eq!(e.code, CODE_DEX_INJECT_FAILED);
        assert!(e.detail.as_deref().unwrap_or("").contains("helper_class_missing"));

        // semua rule di-skip (class tidak ada) → dex_patch_failed
        fs::write(&rules, json!({"rules": [{"id": "rule_1", "kind": "method_return", "class": "com.tidak.Ada", "member": "x", "value_type": "int", "value": 1}]}).to_string()).unwrap();
        let e = inject_dex_patch(&apk, "Demo", &rules, &provider).unwrap_err();
        assert_eq!(e.code, CODE_DEX_PATCH_FAILED);
        assert!(e.detail.as_deref().unwrap_or("").contains("class_not_found"));

        // tidak ada classes*.dex → dex_patch_failed
        let (dir2, apk2, rules2, provider2) = dexpatch_fixture("dexp-nodex", &manifest_doc("com.example.demo", true), &[]);
        fs::write(&rules2, dexpatch_rules_json()).unwrap();
        let e = inject_dex_patch(&apk2, "Demo", &rules2, &provider2).unwrap_err();
        assert_eq!(e.code, CODE_DEX_PATCH_FAILED);
        let _ = fs::remove_dir_all(&dir);
        let _ = fs::remove_dir_all(&dir2);
    }

    #[test]
    fn dexpatch_mode_c_json_error_contract_and_self_target_stub_still_refused() {
        let out = inject_dex_patch_json("/tidak/ada.apk", "X", "/tidak/ada.json", "/tidak/ada.dex");
        let e: Value = serde_json::from_str(&out).unwrap();
        assert_eq!(e["ok"], false);
        assert_eq!(e["code"], CODE_IO_ERROR);

        // Mode A tetap menolak target terintegrasi (tidak berubah oleh Rev G.2).
        let (dir, apk, _rules, _provider) = dexpatch_fixture("dexp-stub-refuse", &integrated_manifest_doc(), &[("classes.dex", DEX_TARGET)]);
        let dex = dir.join("provider.dex");
        let e = inject_stub(&apk, "X", &dex).unwrap_err();
        assert_eq!(e.code, CODE_AUTHORITY_CONFLICT);
        let _ = fs::remove_dir_all(&dir);
    }
}
