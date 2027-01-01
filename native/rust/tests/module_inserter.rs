//! Tes integrasi Rev F — `module_inserter` lewat kontrak JSON JNI.
//!
//! Semua tes memakai berkas nyata di direktori temp: fixture ZIP/APK minimal
//! ditulis dengan crate `zip`, lalu hasil sisip dibuka ulang dan dibaca penuh
//! (membaca sampai EOF memverifikasi ukuran + CRC tiap entry).

use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use tinker_native::module_inserter::insert_module_unsigned_json;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

const ALIGN: u64 = 16 * 1024;
const SO_ENTRY: &str = "lib/arm64-v8a/libtinker_opt.so";
const JSON_ENTRY: &str = "assets/tinker_modules/opt/module.json";

static COUNTER: AtomicU64 = AtomicU64::new(0);

struct TempDir {
    path: PathBuf,
}

impl TempDir {
    fn new(tag: &str) -> Self {
        let n = COUNTER.fetch_add(1, Ordering::SeqCst);
        let path = std::env::temp_dir().join(format!(
            "tinker-mi-{tag}-{}-{n}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0)
        ));
        fs::create_dir_all(&path).expect("buat direktori temp");
        Self { path }
    }

    fn path(&self) -> &Path {
        &self.path
    }

    fn join(&self, name: &str) -> PathBuf {
        self.path.join(name)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

fn write_zip(path: &Path, entries: &[(&str, &[u8], CompressionMethod)]) {
    let file = File::create(path).expect("buat fixture zip");
    let mut writer = ZipWriter::new(file);
    for (name, data, method) in entries {
        let options = SimpleFileOptions::default()
            .compression_method(*method)
            .unix_permissions(0o644);
        writer.start_file(*name, options).expect("start_file");
        writer.write_all(data).expect("tulis entry fixture");
    }
    writer.finish().expect("finish fixture zip");
}

struct ModuleFixture {
    so_path: PathBuf,
    json_path: PathBuf,
    so_bytes: Vec<u8>,
    json_bytes: Vec<u8>,
}

fn write_module(dir: &Path) -> ModuleFixture {
    let so_path = dir.join("libtinker_opt.so");
    let json_path = dir.join("module.json");
    let mut so_bytes = b"\x7fELF".to_vec();
    so_bytes.extend_from_slice(b"tinker_opt-fixture-payload-0123456789");
    let json_bytes = br#"{"id":"opt","name":"Optimization helper","version":"0.1.0","abi":"arm64-v8a","size":42,"sha256":"00"}"#.to_vec();
    fs::write(&so_path, &so_bytes).expect("tulis .so fixture");
    fs::write(&json_path, &json_bytes).expect("tulis module.json fixture");
    ModuleFixture {
        so_path,
        json_path,
        so_bytes,
        json_bytes,
    }
}

fn call_opt(apk: &Path, module: &ModuleFixture) -> serde_json::Value {
    raw_to_json(&insert_module_unsigned_json(
        apk.to_str().expect("apk utf8"),
        "opt",
        module.so_path.to_str().expect("so utf8"),
        module.json_path.to_str().expect("json utf8"),
    ))
}

fn raw_to_json(raw: &str) -> serde_json::Value {
    serde_json::from_str(raw).unwrap_or_else(|e| panic!("JSON tidak valid: {e} — {raw}"))
}

fn unsigned_apks(dir: &Path) -> Vec<PathBuf> {
    let mut files: Vec<PathBuf> = fs::read_dir(dir)
        .expect("baca dir")
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| {
            p.is_file()
                && p.file_name()
                    .map(|n| n.to_string_lossy().starts_with("unsigned-") && n.to_string_lossy().ends_with(".apk"))
                    .unwrap_or(false)
        })
        .collect();
    files.sort();
    files
}

fn part_files(dir: &Path) -> Vec<PathBuf> {
    fs::read_dir(dir)
        .expect("baca dir")
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| p.file_name().map(|n| n.to_string_lossy().ends_with(".part")).unwrap_or(false))
        .collect()
}

fn read_all_entries(path: &Path) -> BTreeMap<String, (CompressionMethod, Vec<u8>)> {
    let file = File::open(path).expect("buka output zip");
    let mut archive = ZipArchive::new(file).expect("output harus ZIP valid");
    let mut map = BTreeMap::new();
    for idx in 0..archive.len() {
        let mut entry = archive.by_index(idx).expect("entry output bisa dibuka");
        let name = entry.name().to_string();
        let method = entry.compression();
        let declared = entry.size();
        let mut data = Vec::new();
        entry.read_to_end(&mut data).expect("baca entry sampai EOF (CRC valid)");
        assert_eq!(data.len() as u64, declared, "ukuran entry {name}");
        assert!(map.insert(name.clone(), (method, data)).is_none(), "entry duplikat: {name}");
    }
    map
}

/// Baca local file header di `header_start`; kembalikan (data_start, extra_len).
fn local_header_data_start(path: &Path, header_start: u64, expected_name: &str) -> (u64, u16) {
    let mut file = File::open(path).expect("buka output");
    file.seek(SeekFrom::Start(header_start)).expect("seek local header");
    let mut hdr = [0u8; 30];
    file.read_exact(&mut hdr).expect("baca local header");
    assert_eq!(&hdr[0..4], b"PK\x03\x04", "signature local header");
    let name_len = u16::from_le_bytes([hdr[26], hdr[27]]);
    let extra_len = u16::from_le_bytes([hdr[28], hdr[29]]);
    let mut name = vec![0u8; usize::from(name_len)];
    file.read_exact(&mut name).expect("baca nama local header");
    assert_eq!(String::from_utf8_lossy(&name), expected_name);
    let data_start = header_start + 30 + u64::from(name_len) + u64::from(extra_len);
    (data_start, extra_len)
}

fn base_apk_entries() -> Vec<(&'static str, &'static [u8], CompressionMethod)> {
    vec![
        ("AndroidManifest.xml", b"<manifest/>".as_slice(), CompressionMethod::Deflated),
        ("classes.dex", b"dex-bytes".as_slice(), CompressionMethod::Deflated),
        ("resources.arsc", b"arsc-bytes".as_slice(), CompressionMethod::Stored),
        ("lib/arm64-v8a/liborig.so", b"\x7fELForig".as_slice(), CompressionMethod::Stored),
        ("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n".as_slice(), CompressionMethod::Deflated),
        ("META-INF/CERT.SF", b"Signature-Version: 1.0\n".as_slice(), CompressionMethod::Deflated),
        ("META-INF/CERT.RSA", b"junk-rsa".as_slice(), CompressionMethod::Stored),
        ("META-INF/services/foo.Bar", b"Impl".as_slice(), CompressionMethod::Deflated),
    ]
}

// ── 1. Happy path: sisip sukses, entri baru ada, .so STORED + aligned ───────

#[test]
fn insert_success_adds_so_stored_aligned_and_metadata() {
    let dir = TempDir::new("ok");
    let apk = dir.join("picked.apk");
    write_zip(&apk, &base_apk_entries());
    let module = write_module(dir.path());
    let input_len = fs::metadata(&apk).expect("metadata input").len();

    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], true, "hasil: {value}");
    assert_eq!(value["module"], "opt");
    assert_eq!(value["abi"], "arm64-v8a");
    assert_eq!(value["input_bytes"].as_u64(), Some(input_len));
    assert_eq!(value["warnings"].as_array().map(|a| a.len()), Some(0));

    let out_path = PathBuf::from(value["unsigned_path"].as_str().expect("unsigned_path"));
    assert!(out_path.is_file(), "berkas output harus ada");
    assert_eq!(out_path.parent(), Some(dir.path()));
    let out_name = out_path.file_name().expect("nama output").to_string_lossy().to_string();
    assert!(out_name.starts_with("unsigned-") && out_name.ends_with(".apk"), "nama: {out_name}");
    let out_len = fs::metadata(&out_path).expect("metadata output").len();
    assert_eq!(value["output_bytes"].as_u64(), Some(out_len));

    // Buka ulang output dan baca SEMUA entry sampai EOF → CRC + ukuran valid.
    let entries = read_all_entries(&out_path);
    assert_eq!(entries[SO_ENTRY].0, CompressionMethod::Stored, ".so wajib STORED");
    assert_eq!(entries[SO_ENTRY].1, module.so_bytes);
    assert_eq!(entries[JSON_ENTRY].1, module.json_bytes);

    // Entri asli non-signature selamat, method kompresi dipertahankan.
    let original = base_apk_entries();
    for (name, data, method) in &original {
        if name.starts_with("META-INF/") && *name != "META-INF/services/foo.Bar" {
            continue; // signature lama memang dibuang
        }
        let (got_method, got_data) = entries.get(*name).unwrap_or_else(|| panic!("entry hilang: {name}"));
        assert_eq!(*got_method, *method, "metode kompresi {name}");
        assert_eq!(got_data.as_slice(), *data, "isi {name}");
    }

    // Offset data .so di-align 16384 dan konsisten dengan local header.
    let file = File::open(&out_path).expect("buka output");
    let mut archive = ZipArchive::new(file).expect("zip valid");
    {
        let entry = archive.by_name(SO_ENTRY).expect("entry .so");
        let header_start = entry.header_start();
        let data_start = entry.data_start();
        let (raw_start, extra_len) = local_header_data_start(&out_path, header_start, SO_ENTRY);
        assert_eq!(raw_start, data_start, "data_start dari local header");
        assert_eq!(data_start % ALIGN, 0, "data offset .so harus 16 KB aligned");
        assert!(extra_len > 0, "butuh extra field padding untuk alignment");
    }
    // Entri STORED asli juga ikut ter-align (aman untuk halaman 16 KB).
    for name in ["resources.arsc", "lib/arm64-v8a/liborig.so"] {
        let entry = archive.by_name(name).expect("entry stored asli");
        assert_eq!(entry.compression(), CompressionMethod::Stored);
        let (raw_start, _) = local_header_data_start(&out_path, entry.header_start(), name);
        assert_eq!(raw_start % ALIGN, 0, "alignment entry {name}");
    }
    // Entry Deflated tidak perlu (dan tidak dipaksa) aligned.
    let dex = archive.by_name("classes.dex").expect("classes.dex");
    assert_eq!(dex.compression(), CompressionMethod::Deflated);
}

// ── 2. Signature lama dihapus semua ──────────────────────────────────────────

#[test]
fn old_signature_entries_are_removed() {
    let dir = TempDir::new("sig");
    let apk = dir.join("picked.apk");
    write_zip(
        &apk,
        &[
            ("AndroidManifest.xml", b"<manifest/>", CompressionMethod::Deflated),
            ("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n", CompressionMethod::Deflated),
            ("META-INF/CERT.SF", b"sig", CompressionMethod::Deflated),
            ("META-INF/CERT.RSA", b"rsa", CompressionMethod::Stored),
            ("META-INF/CERT.DSA", b"dsa", CompressionMethod::Stored),
            ("META-INF/CERT.EC", b"ec", CompressionMethod::Stored),
            ("META-INF/services/foo.Bar", b"Impl", CompressionMethod::Deflated),
        ],
    );
    let module = write_module(dir.path());
    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], true, "hasil: {value}");
    let out_path = PathBuf::from(value["unsigned_path"].as_str().expect("unsigned_path"));
    let entries = read_all_entries(&out_path);
    for name in [
        "META-INF/MANIFEST.MF",
        "META-INF/CERT.SF",
        "META-INF/CERT.RSA",
        "META-INF/CERT.DSA",
        "META-INF/CERT.EC",
    ] {
        assert!(!entries.contains_key(name), "signature lama harus hilang: {name}");
    }
    assert!(entries.contains_key("META-INF/services/foo.Bar"), "subfolder META-INF lain dipertahankan");
    assert!(entries.contains_key("AndroidManifest.xml"));
}

// ── 3. Hanya armeabi-v7a → abi_unsupported, tanpa output tersisa ─────────────

#[test]
fn armeabi_v7a_only_is_rejected_as_abi_unsupported() {
    let dir = TempDir::new("abi");
    let apk = dir.join("picked.apk");
    write_zip(
        &apk,
        &[
            ("AndroidManifest.xml", b"<manifest/>", CompressionMethod::Deflated),
            ("lib/armeabi-v7a/libfoo.so", b"\x7fELFfoo", CompressionMethod::Stored),
            ("lib/x86/libbar.so", b"\x7fELFbar", CompressionMethod::Stored),
        ],
    );
    let module = write_module(dir.path());
    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "abi_unsupported");
    let message = value["message"].as_str().unwrap_or("");
    assert!(message.contains("armeabi-v7a"), "pesan: {message}");
    assert!(unsigned_apks(dir.path()).is_empty(), "tidak boleh ada output");
    assert!(part_files(dir.path()).is_empty(), "tidak boleh ada file sementara");
}

#[test]
fn mixed_abi_with_arm64_v8a_is_allowed() {
    let dir = TempDir::new("mix");
    let apk = dir.join("picked.apk");
    write_zip(
        &apk,
        &[
            ("AndroidManifest.xml", b"<manifest/>", CompressionMethod::Deflated),
            ("lib/arm64-v8a/liborig.so", b"\x7fELForig", CompressionMethod::Stored),
            ("lib/armeabi-v7a/libfoo.so", b"\x7fELFfoo", CompressionMethod::Stored),
        ],
    );
    let module = write_module(dir.path());
    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], true, "hasil: {value}");
    let out_path = PathBuf::from(value["unsigned_path"].as_str().expect("unsigned_path"));
    let entries = read_all_entries(&out_path);
    assert!(entries.contains_key("lib/armeabi-v7a/libfoo.so"));
    assert!(entries.contains_key(SO_ENTRY));
}

// ── 4. APK tanpa native lib → sukses (tambah arm64-v8a) ─────────────────────

#[test]
fn apk_without_native_libs_succeeds_and_adds_arm64_dir() {
    let dir = TempDir::new("nonative");
    let apk = dir.join("picked.apk");
    write_zip(
        &apk,
        &[
            ("AndroidManifest.xml", b"<manifest/>", CompressionMethod::Deflated),
            ("classes.dex", b"dex", CompressionMethod::Deflated),
        ],
    );
    let module = write_module(dir.path());
    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], true, "hasil: {value}");
    let out_path = PathBuf::from(value["unsigned_path"].as_str().expect("unsigned_path"));
    let entries = read_all_entries(&out_path);
    assert_eq!(entries[SO_ENTRY].1, module.so_bytes);
    assert_eq!(entries[SO_ENTRY].0, CompressionMethod::Stored);
    assert!(entries.contains_key(JSON_ENTRY));
}

// ── 5. Module file hilang → module_missing ───────────────────────────────────

#[test]
fn missing_module_files_return_module_missing_and_no_output() {
    let dir = TempDir::new("missing");
    let apk = dir.join("picked.apk");
    write_zip(&apk, &base_apk_entries());
    let module = write_module(dir.path());

    // .so hilang
    let mut value = call_opt(
        &apk,
        &ModuleFixture {
            so_path: dir.join("tidak-ada.so"),
            json_path: module.json_path.clone(),
            so_bytes: module.so_bytes.clone(),
            json_bytes: module.json_bytes.clone(),
        },
    );
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "module_missing");
    assert_eq!(value["ok"].as_bool(), Some(false));

    // module.json hilang
    value = call_opt(
        &apk,
        &ModuleFixture {
            so_path: module.so_path.clone(),
            json_path: dir.join("tidak-ada.json"),
            so_bytes: module.so_bytes.clone(),
            json_bytes: module.json_bytes.clone(),
        },
    );
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "module_missing");

    // path kosong
    value = raw_to_json(&insert_module_unsigned_json(
        apk.to_str().expect("apk utf8"),
        "opt",
        "",
        module.json_path.to_str().expect("json utf8"),
    ));
    assert_eq!(value["code"], "module_missing");

    assert!(unsigned_apks(dir.path()).is_empty());
    assert!(part_files(dir.path()).is_empty());
}

#[test]
fn invalid_module_payloads_return_module_missing() {
    let dir = TempDir::new("badmin");
    let apk = dir.join("picked.apk");
    write_zip(&apk, &base_apk_entries());
    let module = write_module(dir.path());

    // .so bukan ELF
    let not_elf = dir.join("not-elf.so");
    fs::write(&not_elf, b"bukan elf").expect("tulis");
    let value = call_opt(
        &apk,
        &ModuleFixture {
            so_path: not_elf,
            json_path: module.json_path.clone(),
            so_bytes: vec![],
            json_bytes: vec![],
        },
    );
    assert_eq!(value["code"], "module_missing");

    // module.json id tidak cocok
    let wrong_id = dir.join("wrong-id.json");
    fs::write(&wrong_id, br#"{"id":"lain","version":"0.1.0"}"#).expect("tulis");
    let value = call_opt(
        &apk,
        &ModuleFixture {
            so_path: module.so_path.clone(),
            json_path: wrong_id,
            so_bytes: vec![],
            json_bytes: vec![],
        },
    );
    assert_eq!(value["code"], "module_missing");

    // module.json bukan JSON
    let bad_json = dir.join("bad.json");
    fs::write(&bad_json, b"{bukan json").expect("tulis");
    let value = call_opt(
        &apk,
        &ModuleFixture {
            so_path: module.so_path.clone(),
            json_path: bad_json,
            so_bytes: vec![],
            json_bytes: vec![],
        },
    );
    assert_eq!(value["code"], "module_missing");

    // module id tak dikenal
    let value = raw_to_json(&insert_module_unsigned_json(
        apk.to_str().expect("apk utf8"),
        "lain",
        module.so_path.to_str().expect("so utf8"),
        module.json_path.to_str().expect("json utf8"),
    ));
    assert_eq!(value["code"], "module_missing");

    assert!(unsigned_apks(dir.path()).is_empty());
}

// ── 6. Input bukan zip → not_apk ─────────────────────────────────────────────

#[test]
fn non_zip_input_returns_not_apk() {
    let dir = TempDir::new("notzip");
    let apk = dir.join("picked.apk");
    fs::write(&apk, b"ini teks biasa, bukan zip sama sekali").expect("tulis");
    let module = write_module(dir.path());

    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "not_apk");
    assert!(unsigned_apks(dir.path()).is_empty());
    assert!(part_files(dir.path()).is_empty());
}

#[test]
fn empty_file_returns_not_apk() {
    let dir = TempDir::new("empty");
    let apk = dir.join("picked.apk");
    fs::write(&apk, b"").expect("tulis");
    let module = write_module(dir.path());
    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "not_apk");
}

#[test]
fn corrupt_pk_zip_returns_invalid_archive() {
    let dir = TempDir::new("corrupt");
    let apk = dir.join("picked.apk");
    fs::write(&apk, b"PK\x03\x04 ini bukan central directory yang valid").expect("tulis");
    let module = write_module(dir.path());
    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "invalid_archive");
    assert!(unsigned_apks(dir.path()).is_empty());
    assert!(part_files(dir.path()).is_empty());
}

#[test]
fn missing_input_file_returns_io_error() {
    let dir = TempDir::new("noinput");
    let apk = dir.join("tidak-ada.apk");
    let module = write_module(dir.path());
    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "io_error");
}

// ── 7. Duplikat lib yang sudah ada → replaced + warning ─────────────────────

#[test]
fn existing_module_entries_are_replaced_with_warning() {
    let dir = TempDir::new("replace");
    let apk = dir.join("picked.apk");
    write_zip(
        &apk,
        &[
            ("AndroidManifest.xml", b"<manifest/>", CompressionMethod::Deflated),
            ("lib/arm64-v8a/liborig.so", b"\x7fELForig", CompressionMethod::Stored),
            (SO_ENTRY, b"\x7fELF-SO-LAMA", CompressionMethod::Stored),
            (JSON_ENTRY, b"{\"id\":\"lama\"}", CompressionMethod::Deflated),
        ],
    );
    let module = write_module(dir.path());
    let value = call_opt(&apk, &module);
    assert_eq!(value["ok"], true, "hasil: {value}");
    let warnings: Vec<String> = value["warnings"]
        .as_array()
        .expect("warnings array")
        .iter()
        .filter_map(|w| w.as_str().map(String::from))
        .collect();
    assert_eq!(warnings, vec!["replaced_existing".to_string()]);

    let out_path = PathBuf::from(value["unsigned_path"].as_str().expect("unsigned_path"));
    let entries = read_all_entries(&out_path); // map insert asserts tidak ada duplikat
    assert_eq!(entries.len(), 4, "entry: {:?}", entries.keys().collect::<Vec<_>>());
    assert_eq!(entries[SO_ENTRY].1, module.so_bytes, ".so baru menggantikan yang lama");
    assert_eq!(entries[JSON_ENTRY].1, module.json_bytes);
    assert_eq!(entries["lib/arm64-v8a/liborig.so"].1, b"\x7fELForig");
}

// ── 8. Output unik antar panggilan & tidak ada file sementara tersisa ───────

#[test]
fn successive_inserts_produce_unique_outputs_without_part_files() {
    let dir = TempDir::new("unique");
    let apk = dir.join("picked.apk");
    write_zip(&apk, &base_apk_entries());
    let module = write_module(dir.path());

    let first = call_opt(&apk, &module);
    let second = call_opt(&apk, &module);
    assert_eq!(first["ok"], true, "hasil 1: {first}");
    assert_eq!(second["ok"], true, "hasil 2: {second}");
    let p1 = first["unsigned_path"].as_str().expect("path 1");
    let p2 = second["unsigned_path"].as_str().expect("path 2");
    assert_ne!(p1, p2, "nama output harus unik");
    assert!(Path::new(p1).is_file());
    assert!(Path::new(p2).is_file());
    assert!(part_files(dir.path()).is_empty(), ".part harus sudah di-rename");

    // Kedua output tetap ZIP valid & bisa dibaca penuh.
    for p in [p1, p2] {
        let entries = read_all_entries(Path::new(p));
        assert!(entries.contains_key(SO_ENTRY));
    }
}
