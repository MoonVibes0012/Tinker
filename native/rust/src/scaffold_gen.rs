//! Rustify T2 — Scaffold Generator (rev E).
//!
//! Menghasilkan **stub/SCAFFOLD** (bukan transpile penuh): dari APK + daftar
//! class pilihan user, generate blueprint ZIP berisi crate Rust (stub fn per
//! method dengan signature cocok dari id-table DEX), kotlin-shell, dan docs —
//! siap di-compile manual dengan `cargo-ndk` + Gradle. Body method KOSONG;
//! implementasi manual atau menunggu T3.
//!
//! Sumber metadata: parser `dex.rs` + id-table di `apk_analyzer.rs` (Rev B.1)
//! — parser DEX TIDAK ditulis ulang di sini.
//!
//! Format `classesCsv`: descriptor class dipisah **newline** (bukan `;`,
//! karena `;` adalah bagian descriptor). Nama dotted (`com.foo.Bar`) juga
//! diterima dan dinormalisasi ke descriptor.
//!
//! Error JSON T2 (beda envelope dari T1, sesuai kontrak rev E):
//! `{"ok":false,"code":"...","message":"...","detail":"...","location":"..."}`

use serde::Serialize;
use std::collections::{BTreeMap, BTreeSet};
use std::io::Cursor;
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};
use zip::CompressionMethod;
use zip::write::SimpleFileOptions;

use crate::apk_analyzer::{self, DexData};

/// Batas jumlah class yang boleh dipilih sekali generate.
pub const MAX_SELECTED_CLASSES: usize = 50;

/// Batas ukuran ZIP blueprint (jaga cache tidak meledak).
pub const MAX_ZIP_BYTES: u64 = 64 * 1024 * 1024;

/// Batas method yang di-stub per class (class raksasa tetap menghasilkan file).
pub const MAX_METHODS_PER_CLASS: usize = 64;

/// Nama crate + lib name yang di-generate → `libscaffold_native.so`.
pub const CRATE_NAME: &str = "scaffold_native";

// ── Metadata per class dari id-table ────────────────────────────────────────

/// Metadata satu method hasil resolusi `method_ids` + `proto_ids`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct MethodMeta {
    pub name: String,
    /// Shorty descriptor (mis. `II`); kosong bila info proto tidak terbaca.
    pub shorty: String,
    /// Descriptor return (mis. `I`); kosong bila info proto tidak terbaca.
    pub ret_desc: String,
    /// Descriptor parameter (urut); kosong bila info proto tidak terbaca.
    pub param_descs: Vec<String>,
    /// False bila proto/parameter tidak lengkap (obfuscated / parsing terbatas).
    pub proto_known: bool,
}

/// Metadata satu class app hasil id-table DEX.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ClassMeta {
    /// Descriptor asli `Lcom/foo/Bar;`.
    pub descriptor: String,
    pub full_name: String,
    pub package: String,
    pub superclass: Option<String>,
    pub source_file: Option<String>,
    pub methods: Vec<MethodMeta>,
}

/// Indeks class → metadata, dari semua DEX di APK (dedup lintas dex).
pub(crate) fn collect_class_index(dexes: &[DexData]) -> BTreeMap<String, ClassMeta> {
    let mut index: BTreeMap<String, ClassMeta> = BTreeMap::new();

    for data in dexes {
        for &(class_idx, super_idx, source_idx, ref _ifaces) in &data.classes {
            let Some(desc) = data.descriptor(class_idx) else {
                continue;
            };
            let entry = index.entry(desc.to_string()).or_insert_with(|| ClassMeta {
                full_name: apk_analyzer::full_class_name(desc),
                package: String::new(),
                descriptor: desc.to_string(),
                superclass: None,
                source_file: None,
                methods: Vec::new(),
            });
            entry.package = apk_analyzer::package_of(&entry.full_name);
            entry.superclass = data
                .descriptor(super_idx)
                .map(apk_analyzer::full_class_name);
            entry.source_file = source_idx
                .and_then(|i| data.strings.get(i as usize))
                .filter(|s| !s.is_empty())
                .cloned();
        }
    }

    for data in dexes {
        for row in &data.methods {
            let Some(desc) = data.descriptor(u32::from(row.class_idx)) else {
                continue;
            };
            let Some(meta) = index.get_mut(desc) else {
                continue; // method milik class yang tidak punya class_def
            };
            let name = data
                .strings
                .get(row.name_idx as usize)
                .map(|s| s.as_str())
                .unwrap_or("")
                .to_string();
            if name.is_empty() || name == "<init>" || name == "<clinit>" {
                continue;
            }
            let (shorty, ret_desc, param_descs, proto_known) = match data.protos.get(row.proto_idx as usize) {
                Some(proto) => {
                    let shorty = data
                        .strings
                        .get(proto.shorty_string_idx as usize)
                        .cloned()
                        .unwrap_or_default();
                    let ret = data
                        .descriptor(proto.return_type_idx)
                        .unwrap_or("")
                        .to_string();
                    let params: Vec<String> = data
                        .proto_params
                        .get(row.proto_idx as usize)
                        .map(|list| {
                            list.iter()
                                .filter_map(|t| data.descriptor(u32::from(*t)))
                                .map(String::from)
                                .collect()
                        })
                        .unwrap_or_default();
                    let known = !shorty.is_empty() && !ret.is_empty();
                    (shorty, ret, params, known)
                }
                None => (String::new(), String::new(), Vec::new(), false),
            };
            if meta
                .methods
                .iter()
                .any(|m| m.name == name && m.shorty == shorty)
            {
                continue; // dedup lintas dex
            }
            meta.methods.push(MethodMeta {
                name,
                shorty,
                ret_desc,
                param_descs,
                proto_known,
            });
        }
    }

    index
}

// ── CSV pilihan + normalisasi ───────────────────────────────────────────────

/// Parse CSV pilihan: pisah newline, trim, buang kosong, normalisasi dotted →
/// descriptor. Duplikat dibuang (urutan pertahankan).
pub fn parse_selection(csv: &str) -> Vec<String> {
    let mut seen = BTreeSet::new();
    csv.lines()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(normalize_to_descriptor)
        .filter(|d| seen.insert(d.clone()))
        .collect()
}

/// `com.foo.Bar` → `Lcom/foo/Bar;`; descriptor asli diteruskan apa adanya.
/// Descriptor tanpa slash (class di default package, mis. `LLoader;`) juga
/// dikenali sebagai descriptor (rev E.1) — jangan sampai jadi `LLLoader;;`.
pub fn normalize_to_descriptor(name: &str) -> String {
    let trimmed = name.trim();
    if trimmed.starts_with('L') && trimmed.ends_with(';') && trimmed.len() > 2 {
        return trimmed.to_string();
    }
    format!("L{};", trimmed.replace('.', "/"))
}

// ── Sanitasi nama (anti path traversal + identifier valid) ─────────────────

/// Descriptor/full name → nama modul Rust snake_case yang valid:
/// hanya `[a-z0-9_]`, tak diawali digit, bukan keyword, maks 96 char.
pub fn sanitize_module_name(name: &str) -> String {
    let mut out = String::with_capacity(name.len());
    for c in name.chars() {
        if c.is_ascii_uppercase() {
            // camelCase → snake_case.
            if !out.ends_with('_') && !out.is_empty() {
                out.push('_');
            }
            out.push(c.to_ascii_lowercase());
        } else if c.is_ascii_alphanumeric() {
            out.push(c);
        } else if !out.ends_with('_') && !out.is_empty() {
            out.push('_');
        }
    }
    let mut out = out.trim_matches('_').to_string();
    if out.is_empty() {
        return "unnamed".to_string();
    }
    if out.chars().next().is_some_and(|c| c.is_ascii_digit()) {
        out = format!("c_{out}");
    }
    if is_rust_keyword(&out) {
        out = format!("t_{out}");
    }
    out.truncate(96);
    out
}

/// Nama method → identifier aman untuk JNI (`Java_...`): `[a-zA-Z0-9_]`,
/// tak diawali digit, maks 96 char.
pub fn sanitize_jni_name(name: &str) -> String {
    let mut out = String::with_capacity(name.len());
    for c in name.chars() {
        if c.is_ascii_alphanumeric() || c == '_' {
            out.push(c);
        } else if !out.ends_with('_') && !out.is_empty() {
            out.push('_');
        }
    }
    if out.is_empty() {
        return "unnamed".to_string();
    }
    if out.chars().next().is_some_and(|c| c.is_ascii_digit()) {
        out = format!("m_{out}");
    }
    out.truncate(96);
    out
}

fn is_rust_keyword(word: &str) -> bool {
    matches!(
        word,
        "as" | "break" | "const" | "continue" | "crate" | "dyn" | "else" | "enum" | "extern"
            | "false" | "fn" | "for" | "if" | "impl" | "in" | "let" | "loop" | "match" | "mod"
            | "move" | "mut" | "pub" | "ref" | "return" | "self" | "static" | "struct"
            | "super" | "trait" | "true" | "type" | "unsafe" | "use" | "where" | "while"
            | "async" | "await" | "abstract" | "become" | "box" | "do" | "final" | "macro"
            | "override" | "priv" | "typeof" | "unsized" | "virtual" | "yield" | "try"
    )
}

/// Amankan teks DEX untuk baris komentar `///`: buang control char + newline
/// agar nama class/method aneh tidak merusak struktur file.
pub fn sanitize_comment(text: &str) -> String {
    text.chars()
        .filter(|c| !c.is_control())
        .take(200)
        .collect()
}

// ── Mapping tipe DEX ↔ Rust/Kotlin ─────────────────────────────────────────

/// Hasil mapping satu descriptor tipe.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MappedType {
    pub rust: String,
    pub kotlin: String,
    /// Descriptor asli bila tipe tidak dikenal (dicatat ke `unknown_types`).
    pub unknown: Option<String>,
}

/// Nilai default Rust per tipe (stub boleh compile, tanpa `todo!()` di signature).
pub(crate) fn rust_default(t: &MappedType) -> String {
    match t.rust.as_str() {
        "()" => String::new(),
        "bool" => "false".to_string(),
        "String" => "String::new()".to_string(),
        "jni::sys::jobject" => "std::ptr::null_mut()".to_string(),
        "i8" | "i16" | "i32" | "i64" | "u16" | "f32" | "f64" => "0".to_string(),
        _ if t.rust.starts_with("Vec<") => "Vec::new()".to_string(),
        _ => "Default::default()".to_string(),
    }
}

/// Mapping descriptor DEX → (Rust, Kotlin). Tipe tidak dikenal jatuh ke
/// `jobject`/`Any?` + dicatat sebagai unknown (compile tetap aman).
/// Array dibatasi kedalaman 2 — lebih dalam dari itu → fallback jobject.
pub fn map_type(desc: &str) -> MappedType {
    map_type_depth(desc, 0)
}

fn map_type_depth(desc: &str, depth: usize) -> MappedType {
    let fallback = MappedType {
        rust: "jni::sys::jobject".into(),
        kotlin: "Any?".into(),
        unknown: Some(desc.to_string()),
    };
    if depth > 2 {
        return fallback;
    }
    let no = MappedType { rust: String::new(), kotlin: String::new(), unknown: None };
    match desc {
        "Z" => MappedType { rust: "bool".into(), kotlin: "Boolean".into(), ..no },
        "B" => MappedType { rust: "i8".into(), kotlin: "Byte".into(), ..no },
        "S" => MappedType { rust: "i16".into(), kotlin: "Short".into(), ..no },
        "I" => MappedType { rust: "i32".into(), kotlin: "Int".into(), ..no },
        "J" => MappedType { rust: "i64".into(), kotlin: "Long".into(), ..no },
        "F" => MappedType { rust: "f32".into(), kotlin: "Float".into(), ..no },
        "D" => MappedType { rust: "f64".into(), kotlin: "Double".into(), ..no },
        "C" => MappedType { rust: "u16".into(), kotlin: "Char".into(), ..no },
        "V" => MappedType { rust: "()".into(), kotlin: "Unit".into(), ..no },
        "Ljava/lang/String;" => {
            MappedType { rust: "String".into(), kotlin: "String".into(), ..no }
        }
        "Ljava/lang/Object;" | "Ljava/lang/Class;" => {
            MappedType { rust: "jni::sys::jobject".into(), kotlin: "Any?".into(), ..no }
        }
        "Ljava/lang/Integer;" => MappedType { rust: "i32".into(), kotlin: "Int".into(), ..no },
        "Ljava/lang/Long;" => MappedType { rust: "i64".into(), kotlin: "Long".into(), ..no },
        "Ljava/lang/Boolean;" => {
            MappedType { rust: "bool".into(), kotlin: "Boolean".into(), ..no }
        }
        other => {
            if let Some(inner) = other.strip_prefix('[') {
                let mapped = map_type_depth(inner, depth + 1);
                MappedType {
                    rust: format!("Vec<{}>", mapped.rust),
                    kotlin: format!("kotlin.Array<{}>", mapped.kotlin),
                    unknown: mapped.unknown.map(|u| format!("[{u}")),
                }
            } else if other.starts_with('L') && other.ends_with(';') {
                fallback
            } else {
                // Descriptor rusak: fallback paling aman.
                fallback
            }
        }
    }
}

// ── Error terstruktur T2 ────────────────────────────────────────────────────

#[derive(Debug)]
pub enum BlueprintError {
    /// CSV pilihan kosong.
    NoSelection,
    /// Jumlah class melebihi [MAX_SELECTED_CLASSES].
    TooManyClasses(usize),
    /// APK tidak bisa dibaca / bukan APK (detail = kode error T1).
    InvalidApk(String),
    /// Semua class pilihan tidak ditemukan di APK.
    UnknownClasses(Vec<String>),
    /// Gagal membuat ZIP / menulis file.
    GenerateFailed(String),
    /// ZIP melebihi [MAX_ZIP_BYTES].
    ZipTooLarge(u64),
}

impl BlueprintError {
    pub fn code(&self) -> &'static str {
        match self {
            BlueprintError::NoSelection => "no_selection",
            BlueprintError::TooManyClasses(_) => "too_many_classes",
            BlueprintError::InvalidApk(_) => "invalid_apk",
            BlueprintError::UnknownClasses(_) => "unknown_class",
            BlueprintError::GenerateFailed(_) => "generate_failed",
            BlueprintError::ZipTooLarge(_) => "zip_too_large",
        }
    }

    pub fn message(&self) -> String {
        match self {
            BlueprintError::NoSelection => "Belum ada class yang dipilih.".to_string(),
            BlueprintError::TooManyClasses(n) => format!(
                "Terlalu banyak class dipilih ({n}); maksimal {MAX_SELECTED_CLASSES} per generate."
            ),
            BlueprintError::InvalidApk(_) => {
                "APK tidak valid atau tidak bisa dibaca untuk generate blueprint.".to_string()
            }
            BlueprintError::UnknownClasses(names) => format!(
                "Tidak ada satu pun class pilihan yang ditemukan di APK: {}",
                names.join(", ")
            ),
            BlueprintError::GenerateFailed(_) => "Gagal menyusun blueprint ZIP.".to_string(),
            BlueprintError::ZipTooLarge(cap) => {
                format!("Blueprint ZIP melebihi batas {cap} byte.")
            }
        }
    }

    pub fn detail(&self) -> Option<String> {
        match self {
            BlueprintError::InvalidApk(d) | BlueprintError::GenerateFailed(d) => Some(d.clone()),
            BlueprintError::UnknownClasses(names) => Some(names.join(", ")),
            BlueprintError::TooManyClasses(n) => Some(format!("{n} class dipilih")),
            BlueprintError::ZipTooLarge(cap) => Some(format!("cap = {cap}")),
            BlueprintError::NoSelection => None,
        }
    }
}

/// JSON error T2: `{"ok":false,"code","message","detail","location"}`.
pub fn error_json(err: &BlueprintError) -> String {
    let mut obj = serde_json::Map::new();
    obj.insert("ok".into(), serde_json::Value::Bool(false));
    obj.insert("code".into(), serde_json::Value::String(err.code().into()));
    obj.insert("message".into(), serde_json::Value::String(err.message()));
    if let Some(detail) = err.detail() {
        obj.insert("detail".into(), serde_json::Value::String(detail));
    }
    if let Some(record) = crate::take_last_panic() {
        obj.insert("location".into(), serde_json::Value::String(record.location));
        obj.insert("detail".into(), serde_json::Value::String(record.payload));
    }
    serde_json::to_string(&serde_json::Value::Object(obj)).unwrap_or_else(|_| {
        r#"{"ok":false,"code":"generate_failed","message":"serializer JSON gagal"}"#.to_string()
    })
}

// ── Hasil sukses ────────────────────────────────────────────────────────────

#[derive(Serialize)]
pub struct BlueprintSuccess {
    pub ok: bool,
    pub zip_path: String,
    pub files: Vec<String>,
    pub classes_included: usize,
    pub methods_stubbed: usize,
    pub warnings: Vec<String>,
    pub unknown_types: Vec<String>,
}

/// Entry point JNI: selalu String JSON, panic diubah jadi error `panic`.
pub fn generate_blueprint_json(path: &str, classes_csv: &str) -> String {
    crate::install_panic_hook();
    let _ = crate::take_last_panic();
    let _context = format!("generateBlueprint: {path}");
    let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        generate_blueprint_impl(path, classes_csv)
    }));
    match outcome {
        Ok(Ok(success)) => serde_json::to_string(&success).unwrap_or_else(|e| {
            error_json(&BlueprintError::GenerateFailed(format!("serializer: {e}")))
        }),
        Ok(Err(err)) => error_json(&err),
        Err(_) => {
            let mut obj = serde_json::Map::new();
            obj.insert("ok".into(), serde_json::Value::Bool(false));
            obj.insert("code".into(), serde_json::Value::String("panic".into()));
            obj.insert(
                "message".into(),
                serde_json::Value::String("Generate blueprint gagal di native (panic).".into()),
            );
            let record = crate::take_last_panic();
            obj.insert(
                "detail".into(),
                serde_json::Value::String(
                    record
                        .as_ref()
                        .map(|r| r.payload.clone())
                        .unwrap_or_else(|| "payload panic tidak tertangkap hook".into()),
                ),
            );
            obj.insert(
                "location".into(),
                serde_json::Value::String(
                    record
                        .map(|r| r.location)
                        .unwrap_or_else(|| "unknown".into()),
                ),
            );
            serde_json::to_string(&serde_json::Value::Object(obj))
                .unwrap_or_else(|_| r#"{"ok":false,"code":"panic"}"#.to_string())
        }
    }
}

// ── Implementasi ────────────────────────────────────────────────────────────

/// Satu method yang bisa dijembatani JNI (param + return primitif/String/void).
#[derive(Debug, Clone)]
pub(crate) struct BridgeFn {
    pub rust_name: String,
    pub jni_name: String,
    pub kotlin_name: String,
    pub params: Vec<MappedType>,
    pub ret: MappedType,
}

struct GeneratedClass {
    module: String,
    descriptor: String,
    file_name: String,
    method_count: usize,
    source: String,
    bridge: Vec<BridgeFn>,
}

fn generate_blueprint_impl(path: &str, classes_csv: &str) -> Result<BlueprintSuccess, BlueprintError> {
    let selected = parse_selection(classes_csv);
    if selected.is_empty() {
        return Err(BlueprintError::NoSelection);
    }
    if selected.len() > MAX_SELECTED_CLASSES {
        return Err(BlueprintError::TooManyClasses(selected.len()));
    }

    let loaded = apk_analyzer::load_apk(path)
        .map_err(|err| BlueprintError::InvalidApk(format!("{}: {}", err.code(), err.message())))?;
    let index = collect_class_index(&loaded.dex_tables);

    let mut warnings: Vec<String> = Vec::new();
    let mut unknown_types: BTreeSet<String> = BTreeSet::new();
    let mut missing: Vec<String> = Vec::new();
    let mut generated: Vec<GeneratedClass> = Vec::new();

    for descriptor in &selected {
        let full = apk_analyzer::full_class_name(descriptor);
        if apk_analyzer::is_framework_name(&full) {
            // Defense in depth: UI menolak framework, Rust menolak lagi.
            warnings.push(format!("framework class skipped: {full}"));
            continue;
        }
        match index.get(descriptor.as_str()) {
            Some(meta) => {
                let module = sanitize_module_name(&meta.full_name);
                let (source, method_count) = render_class_module(meta, &mut unknown_types, &mut warnings);
                let bridge = bridgeable_methods(meta);
                generated.push(GeneratedClass {
                    file_name: format!("{module}.rs"),
                    module,
                    descriptor: meta.descriptor.clone(),
                    method_count,
                    source,
                    bridge,
                });
            }
            None => {
                warnings.push(format!("class tidak ditemukan di APK (dilewati): {full}"));
                missing.push(full);
            }
        }
    }

    if generated.is_empty() {
        if !missing.is_empty() {
            return Err(BlueprintError::UnknownClasses(missing));
        }
        return Err(BlueprintError::GenerateFailed(format!(
            "tidak ada class yang bisa di-generate (semua dilewati): {}",
            warnings.join("; ")
        )));
    }

    let methods_stubbed: usize = generated.iter().map(|g| g.method_count).sum();

    // Susun semua file blueprint.
    let mut entries: Vec<(String, Vec<u8>)> = Vec::new();
    let mut file_list: Vec<String> = Vec::new();
    let push = |entries: &mut Vec<(String, Vec<u8>)>,
                    file_list: &mut Vec<String>,
                    name: &str,
                    body: String| {
        file_list.push(name.to_string());
        entries.push((name.to_string(), body.into_bytes()));
    };

    push(&mut entries, &mut file_list, "blueprint/README.md", render_readme());
    push(
        &mut entries,
        &mut file_list,
        "blueprint/BLUEPRINT.md",
        render_blueprint_md(&loaded.file_name, &generated, &warnings),
    );
    push(
        &mut entries,
        &mut file_list,
        "blueprint/blueprint_meta.json",
        render_meta_json(&loaded.file_name, &generated, &methods_stubbed, &warnings, &unknown_types),
    );
    push(
        &mut entries,
        &mut file_list,
        "blueprint/rust/Cargo.toml",
        render_cargo_toml(),
    );
    push(
        &mut entries,
        &mut file_list,
        "blueprint/rust/.cargo/config.toml",
        render_cargo_config(),
    );
    push(&mut entries, &mut file_list, "blueprint/rust/src/lib.rs", render_lib_rs(&generated));
    push(
        &mut entries,
        &mut file_list,
        "blueprint/rust/src/classes/mod.rs",
        render_classes_mod_rs(&generated),
    );
    push(
        &mut entries,
        &mut file_list,
        "blueprint/rust/src/jni_bridge.rs",
        render_jni_bridge(&generated),
    );
    push(&mut entries, &mut file_list, "blueprint/rust/src/errors.rs", render_errors_rs());
    for class in &generated {
        push(
            &mut entries,
            &mut file_list,
            &format!("blueprint/rust/src/classes/{}", class.file_name),
            class.source.clone(),
        );
    }
    for (name, body) in kotlin_shell_files(&generated) {
        push(&mut entries, &mut file_list, &name, body);
    }
    push(&mut entries, &mut file_list, "blueprint/docs/BUILD.md", render_build_md());

    let zip_path = write_zip(path, &entries, MAX_ZIP_BYTES)?;

    Ok(BlueprintSuccess {
        ok: true,
        zip_path,
        files: file_list,
        classes_included: generated.len(),
        methods_stubbed,
        warnings,
        unknown_types: unknown_types.into_iter().collect(),
    })
}

/// Tulis ZIP ke memori (cek cap) lalu ke `blueprint-<ts>.zip` di folder APK;
/// hapus ZIP lama dulu (pola cleanup Rev B.1).
fn write_zip(
    apk_path: &str,
    entries: &[(String, Vec<u8>)],
    cap: u64,
) -> Result<String, BlueprintError> {
    let apk_dir = Path::new(apk_path)
        .parent()
        .ok_or_else(|| BlueprintError::GenerateFailed("path APK tanpa folder induk".into()))?;

    // Cleanup: hapus blueprint lama sebelum generate baru.
    if let Ok(dir_iter) = std::fs::read_dir(apk_dir) {
        for entry in dir_iter.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.starts_with("blueprint-") && name.ends_with(".zip") {
                let _ = std::fs::remove_file(entry.path());
            }
        }
    }

    let mut buf = Cursor::new(Vec::new());
    {
        let mut writer = zip::ZipWriter::new(&mut buf);
        let options =
            SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
        for (name, body) in entries {
            writer
                .start_file(name.as_str(), options)
                .map_err(|e| BlueprintError::GenerateFailed(format!("zip start_file {name}: {e}")))?;
            std::io::Write::write_all(&mut writer, body)
                .map_err(|e| BlueprintError::GenerateFailed(format!("zip write {name}: {e}")))?;
        }
        writer
            .finish()
            .map_err(|e| BlueprintError::GenerateFailed(format!("zip finish: {e}")))?;
    }

    let bytes = buf.into_inner();
    if bytes.len() as u64 > cap {
        return Err(BlueprintError::ZipTooLarge(cap));
    }

    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let out_path = apk_dir.join(format!("blueprint-{ts}.zip"));
    std::fs::write(&out_path, &bytes)
        .map_err(|e| BlueprintError::GenerateFailed(format!("tulis {out_path:?}: {e}")))?;
    Ok(out_path.to_string_lossy().into_owned())
}

// ── Render: class module ────────────────────────────────────────────────────

/// Render isi `classes/<module>.rs` untuk satu class: komentar header (descriptor,
/// package, superclass, source file, kategori + skor T1) + stub fn per method.
/// Mengembalikan (sumber file, jumlah method di-stub) dan mengisi
/// `unknown_types` / `warnings` yang ditemukan.
pub(crate) fn render_class_module(
    meta: &ClassMeta,
    unknown_types: &mut BTreeSet<String>,
    warnings: &mut Vec<String>,
) -> (String, usize) {
    let mut out = String::new();

    // Kategori + skor pakai aturan yang sama dengan T1 (portability_eval).
    let (score, category, _note) = crate::apk_analyzer::portability_eval(
        &apk_analyzer::simple_class_name(&meta.descriptor),
        meta.superclass.as_deref(),
        &[],
    );

    out.push_str("//! Stub class hasil Rustify T2 (SCAFFOLD — BUKAN transpile penuh).\n");
    out.push_str("#![allow(unused_variables)]\n\n");
    out.push_str(&format!("//! DEX: {}\n", sanitize_comment(&meta.descriptor)));
    out.push_str(&format!("//! Package: {}\n", sanitize_comment(&meta.package)));
    if let Some(sup) = &meta.superclass {
        out.push_str(&format!("//! Superclass: {}\n", sanitize_comment(sup)));
    }
    if let Some(src) = &meta.source_file {
        out.push_str(&format!("//! Source: {}\n", sanitize_comment(src)));
    }
    out.push_str(&format!(
        "//! T1: kategori {category}, skor portabilitas {score}/100 (heuristik, lihat README §Rustify T1)\n"
    ));
    out.push_str("//! TODO: isi body manual — T2 hanya stub signature.\n\n");

    if meta.methods.is_empty() {
        out.push_str("/// Tidak ada method terbaca di id-table (kemungkinan obfuscated).\n");
        out.push_str("/// TODO: tambahkan signature manual dari dekompiler bila perlu.\n");
        out.push_str("pub fn stub_placeholder() {}\n");
        warnings.push(format!(
            "class {}: tidak ada method terbaca — hanya placeholder",
            meta.full_name
        ));
        return (out, 0);
    }

    let methods = &meta.methods[..meta.methods.len().min(MAX_METHODS_PER_CLASS)];
    if meta.methods.len() > MAX_METHODS_PER_CLASS {
        warnings.push(format!(
            "class {}: hanya {} dari {} method di-stub (batas {MAX_METHODS_PER_CLASS})",
            meta.full_name,
            methods.len(),
            meta.methods.len()
        ));
    }

    for method in methods {
        let mut unknown_in_method = false;
        let mut param_parts: Vec<String> = Vec::new();
        for (i, desc) in method.param_descs.iter().enumerate() {
            let mapped = map_type(desc);
            if let Some(unknown) = mapped.unknown {
                unknown_types.insert(unknown);
                unknown_in_method = true;
            }
            param_parts.push(format!("_arg{i}: {}", mapped.rust));
        }
        let ret = if method.ret_desc == "V" || method.ret_desc.is_empty() {
            "()".to_string()
        } else {
            let mapped = map_type(&method.ret_desc);
            if let Some(unknown) = mapped.unknown {
                unknown_types.insert(unknown);
                unknown_in_method = true;
            }
            mapped.rust
        };

        let dex_sig = format!(
            "{}{} -> {}",
            method.name,
            if method.param_descs.is_empty() { "()" } else { "(...)" },
            if method.ret_desc.is_empty() { "?" } else { &method.ret_desc },
        );
        out.push_str(&format!(
            "/// DEX: {} -> {} (shorty: {})\n",
            sanitize_comment(&meta.descriptor),
            sanitize_comment(&dex_sig),
            if method.shorty.is_empty() { "?" } else { &method.shorty },
        ));
        if !method.proto_known {
            out.push_str("/// CATATAN: info proto tidak lengkap — parameter/return generik.\n");
            warnings.push(format!(
                "method tanpa info proto lengkap: {}.{}",
                meta.full_name, method.name
            ));
        }
        if unknown_in_method {
            out.push_str("/// CATATAN: ada tipe tidak dikenal → jobject (lihat unknown_types).\n");
        }
        out.push_str("/// TODO: implementasi manual (T2 = stub).\n");
        let fn_name = sanitize_module_name(&method.name);
        out.push_str(&format!("pub fn {fn_name}({}) -> {} {{\n", param_parts.join(", "), ret));
        if ret == "()" {
            out.push_str("    // placeholder — isi sesuai logika asli\n");
        } else {
            let default = if method.ret_desc == "V" || method.ret_desc.is_empty() {
                "()".to_string()
            } else {
                rust_default(&map_type(&method.ret_desc))
            };
            out.push_str(&format!(
                "    // placeholder — isi sesuai logika asli\n    {default}\n"
            ));
        }
        out.push_str("}\n\n");
    }

    (out, methods.len())
}

// ── Render: crate Rust ──────────────────────────────────────────────────────

fn render_cargo_toml() -> String {
    format!(
        r#"[package]
name = "{CRATE_NAME}"
version = "0.1.0"
edition = "2021"
description = "Blueprint scaffold Rustify T2 — stub method, isi body manual"

[lib]
name = "{CRATE_NAME}"
crate-type = ["cdylib"]

[dependencies]
jni = "0.21"

[profile.release]
# catch_unwind di JNI butuh unwind.
panic = "unwind"
"#
    )
}

fn render_cargo_config() -> String {
    r#"# Target Android default (arm64-v8a). Linker diatur via cargo-ndk:
#   cargo ndk -t arm64-v8a build --release
[build]
target = "aarch64-linux-android"
"#
    .to_string()
}

fn render_lib_rs(generated: &[GeneratedClass]) -> String {
    let mut out = String::new();
    out.push_str("//! Blueprint scaffold Rustify T2 — stub per class.\n");
    out.push_str("//! Semua fn adalah stub: body kosong, isi manual (lihat BLUEPRINT.md).\n\n");
    out.push_str("pub mod jni_bridge;\n");
    for class in generated {
        out.push_str(&format!("pub mod classes::{};\n", class.module));
    }
    // `pub mod classes::x` tidak valid — pakai modul classes dengan re-export.
    out.clear();
    out.push_str("//! Blueprint scaffold Rustify T2 — stub per class.\n");
    out.push_str("//! Semua fn adalah stub: body kosong, isi manual (lihat BLUEPRINT.md).\n\n");
    out.push_str("pub mod classes;\npub mod errors;\npub mod jni_bridge;\n");
    for class in generated {
        out.push_str(&format!("pub use classes::{};\n", class.module));
    }
    out
}

fn render_classes_mod_rs(generated: &[GeneratedClass]) -> String {
    let mut out = String::new();
    out.push_str("//! Stub class per class terpilih — isi body manual.\n\n");
    for class in generated {
        out.push_str(&format!("pub mod {};\n", class.module));
    }
    out
}

fn render_errors_rs() -> String {
    r#"//! Helper JSON error untuk JNI bridge blueprint (pola Rev B.1/C/D).
//! Tanpa dependensi serde: escaping manual cukup untuk pesan error.

/// Escape string untuk JSON (aman untuk kutip/backslash/control char).
pub fn json_escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

/// Bangun JSON error `{"ok":false,"error":{...}}` untuk sinyal JNI non-primitif.
pub fn error_json(code: &str, message: &str) -> String {
    format!(
        "{{\"ok\":false,\"error\":{{\"code\":\"{}\",\"message\":\"{}\"}}}}",
        json_escape(code),
        json_escape(message)
    )
}
"#
    .to_string()
}

/// Pilih method yang bridgeable: semua param primitif/String dan return
/// primitif/String/void — punya padanan JNI langsung. Minimal tetap ada
/// `nativeHello` di bridge (di-generate terpisah).
fn bridgeable_methods(meta: &ClassMeta) -> Vec<BridgeFn> {
    let mut out = Vec::new();
    let mut bridge_jni_names: BTreeSet<String> = BTreeSet::new();
    for method in &meta.methods {
        if out.len() >= MAX_METHODS_PER_CLASS {
            break;
        }
        let params: Vec<MappedType> = method
            .param_descs
            .iter()
            .map(|d| map_type(d))
            .collect();
        let ret = if method.ret_desc.is_empty() || method.ret_desc == "V" {
            MappedType { rust: "()".into(), kotlin: "Unit".into(), unknown: None }
        } else {
            map_type(&method.ret_desc)
        };
        let bridgeable = params.iter().chain(std::iter::once(&ret)).all(|t| {
            matches!(
                t.rust.as_str(),
                "bool" | "i8" | "i16" | "i32" | "i64" | "f32" | "f64" | "u16" | "String" | "()"
            )
        });
        if !bridgeable || params.iter().any(|t| t.unknown.is_some()) {
            continue;
        }
        let jni_name = format!(
            "Java_com_tinker_blueprint_shell_NativeBridge_{}_{}",
            sanitize_jni_name(&sanitize_module_name(&meta.full_name)),
            sanitize_jni_name(&method.name)
        );
        if !bridge_jni_names.insert(jni_name.clone()) {
            continue;
        }
        out.push(BridgeFn {
            rust_name: sanitize_module_name(&method.name),
            jni_name,
            kotlin_name: sanitize_jni_name(&method.name),
            params,
            ret,
        });
    }
    out
}

fn jni_type(t: &MappedType) -> &'static str {
    match t.rust.as_str() {
        "bool" => "jboolean",
        "i8" => "jbyte",
        "i16" => "jshort",
        "i32" => "jint",
        "i64" => "jlong",
        "f32" => "jfloat",
        "f64" => "jdouble",
        "u16" => "jchar",
        _ => "jstring",
    }
}

/// Render `src/jni_bridge.rs` crate blueprint: `nativeHello` + JNI fn per
/// method bridgeable. Semua dibungkus catch_unwind (panic → default/error JSON).
fn render_jni_bridge(generated: &[GeneratedClass]) -> String {
    let mut out = String::new();
    out.push_str("#![allow(unused_variables)]\n#![allow(unused_mut)]\n");
    out.push_str("//! JNI bridge untuk NativeBridge.kt (kotlin-shell).
");
    out.push_str("//! nativeHello membuktikan bridge hidup; method class = stub default.
");
    out.push_str("//! Semua fn dibungkus catch_unwind: panic tidak menyeberang ke JVM.

");
    out.push_str("#[allow(unused_imports)]\nuse jni::objects::{JClass, JString};\n");
    out.push_str("#[allow(unused_imports)]\nuse jni::sys::{jboolean, jbyte, jchar, jdouble, jfloat, jint, jlong, jshort, jstring};\n");
    out.push_str("use jni::JNIEnv;\n\n");

    out.push_str(r#"/// `NativeBridge.nativeHello(): String` — smoke JNI, selalu "ok".
#[no_mangle]
pub extern "system" fn Java_com_tinker_blueprint_shell_NativeBridge_nativeHello(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let text = std::panic::catch_unwind(|| "ok".to_string())
        .unwrap_or_else(|_| "panic".to_string());
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

"#);

    for class in generated {
        if class.bridge.is_empty() {
            out.push_str(&format!(
                "// Class {}: tanpa method bridgeable (tipe objek) — stub dipanggil manual dari Rust.

",
                class.descriptor
            ));
            continue;
        }
        out.push_str(&format!(
            "// Class {} — {} JNI fn stub (panic → nilai default).

",
            class.descriptor,
            class.bridge.len()
        ));
        for bridge in &class.bridge {
            // Parameter JNI + argumen pemanggilan stub Rust.
            let mut jni_params: Vec<String> = Vec::new();
            let mut call_args: Vec<String> = Vec::new();
            for (i, t) in bridge.params.iter().enumerate() {
                if t.rust == "String" {
                    jni_params.push(format!("arg{i}: JString"));
                    call_args.push(format!(
                        "env.get_string(&arg{i}).map(String::from).unwrap_or_default()"
                    ));
                } else {
                    jni_params.push(format!("arg{i}: {}", jni_type(t)));
                    call_args.push(format!("{{ let _ = &arg{i}; {} }}", rust_default(t)));
                }
            }

            let callee = format!(
                "crate::classes::{}::{}({})",
                class.module,
                bridge.rust_name,
                call_args.join(", ")
            );

            let (jni_ret, body) = if bridge.ret.rust == "()" {
                (
                    "()".to_string(),
                    format!(
                        "    let _ = &mut env;\n    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {{\n        {callee};\n    }}));\n"
                    ),
                )
            } else if bridge.ret.rust == "String" {
                (
                    "jstring".to_string(),
                    format!(
                        "    let text = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {callee}))\n        .unwrap_or_default();\n    match env.new_string(text) {{\n        Ok(s) => s.into_raw(),\n        Err(_) => std::ptr::null_mut(),\n    }}\n"
                    ),
                )
            } else {
                (
                    jni_type(&bridge.ret).to_string(),
                    format!(
                        "    let _ = &mut env;\n    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {callee}))\n        .unwrap_or({})\n",
                        rust_default(&bridge.ret)
                    ),
                )
            };

            out.push_str(&format!(
                "#[no_mangle]\npub extern \"system\" fn {}(\n    mut env: JNIEnv,\n    _class: JClass,\n    {}\n) -> {} {{\n{}}}\n\n",
                bridge.jni_name,
                jni_params.join(",\n    "),
                jni_ret,
                body,
            ));
        }
    }
    out
}

// ── Render: kotlin-shell ────────────────────────────────────────────────────

const SHELL_PACKAGE: &str = "com.tinker.blueprint.shell";
const SHELL_DIR: &str = "blueprint/kotlin-shell/src/main/java/com/tinker/blueprint/shell";

fn kotlin_shell_files(generated: &[GeneratedClass]) -> Vec<(String, String)> {
    let mut files = Vec::new();

    files.push((
        "blueprint/kotlin-shell/AndroidManifest.xml".to_string(),
        r#"<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <application
        android:label="Blueprint Shell"
        android:theme="@android:style/Theme.Material.Light">
        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>

</manifest>
"#
        .to_string(),
    ));

    files.push((
        "blueprint/kotlin-shell/build.gradle.kts".to_string(),
        r#"// Shell minimal untuk memuat libscaffold_native.so (hasil cargo-ndk).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tinker.blueprint.shell"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tinker.blueprint.shell"
        minSdk = 26
        targetSdk = 35
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
}
"#
        .to_string(),
    ));

    files.push((
        format!("{SHELL_DIR}/TinkerBlueprintApp.kt"),
        format!(
            "package {SHELL_PACKAGE}\n\nimport android.app.Application\n\nclass TinkerBlueprintApp : Application()\n"
        ),
    ));

    files.push((
        format!("{SHELL_DIR}/MainActivity.kt"),
        format!(
            "package {SHELL_PACKAGE}\n\nimport android.app.Activity\nimport android.os.Bundle\nimport android.widget.TextView\n\n/// Layar placeholder: membuktikan shell hidup + bridge native terpasang.\nclass MainActivity : Activity() {{\n    override fun onCreate(savedInstanceState: Bundle?) {{\n        super.onCreate(savedInstanceState)\n        val text = TextView(this)\n        text.text = \"Blueprint shell — scaffold Rustify T2\\n\" +\n            \"nativeHello() = \" + runCatching {{ NativeBridge.nativeHello() }}\n                .getOrElse {{ \"gagal: ${{it.message}}\" }}\n        setContentView(text)\n    }}\n}}\n"
        ),
    ));

    // NativeBridge.kt: nativeHello + external fun per method bridgeable.
    let mut bridge = String::new();
    bridge.push_str(&format!("package {SHELL_PACKAGE}\n\n"));
    bridge.push_str("/// Bridge JNI ke libscaffold_native.so. Method di bawah = stub:\n");
    bridge.push_str("/// native mengembalikan nilai default sampai body diisi manual.\n");
    bridge.push_str("object NativeBridge {\n    init {\n        System.loadLibrary(\"scaffold_native\")\n    }\n\n");
    bridge.push_str("    external fun nativeHello(): String\n");
    for class in generated {
        if class.bridge.is_empty() {
            bridge.push_str(&format!(
                "\n    // class {}: tanpa method bridgeable (tipe objek) — lihat rust/src/classes/{}\n",
                class.descriptor, class.file_name
            ));
            continue;
        }
        bridge.push_str(&format!(
            "\n    // class {} (stub — lihat rust/src/classes/{})\n",
            class.descriptor, class.file_name
        ));
        for b in &class.bridge {
            let params = b
                .params
                .iter()
                .enumerate()
                .map(|(i, t)| format!("arg{i}: {}", t.kotlin))
                .collect::<Vec<_>>()
                .join(", ");
            bridge.push_str(&format!(
                "    external fun {}({}): {}\n",
                b.kotlin_name, params, b.ret.kotlin
            ));
        }
    }
    bridge.push_str("}\n");
    files.push((format!("{SHELL_DIR}/NativeBridge.kt"), bridge));

    files
}

// ── Render: docs + meta ─────────────────────────────────────────────────────

fn render_readme() -> String {
    format!(
        r#"# Blueprint Rustify T2 (scaffold, bukan transpile penuh)

Blueprint ini dihasilkan otomatis dari APK oleh Tinker T2. Semua method Rust
adalah **stub**: signature cocok dengan DEX, body kosong (nilai default) —
isi logika secara manual.

## Struktur

- `rust/` — crate `{CRATE_NAME}` (cdylib), stub per class di `src/classes/`
- `kotlin-shell/` — shell Android minimal yang memuat `libscaffold_native.so`
- `BLUEPRINT.md` — ringkasan class + limitasi
- `blueprint_meta.json` — mesin-readable (class, method, warning)

## Mapping tipe DEX ↔ Rust/Kotlin

| DEX | Rust (stub) | Kotlin |
|---|---|---|
| `Z` | `bool` | `Boolean` |
| `B` | `i8` | `Byte` |
| `S` | `i16` | `Short` |
| `I` | `i32` | `Int` |
| `J` | `i64` | `Long` |
| `F` | `f32` | `Float` |
| `D` | `f64` | `Double` |
| `C` | `u16` | `Char` |
| `V` | `()` | `Unit` |
| `Ljava/lang/String;` | `String` | `String` |
| `[X` | `Vec<...>` | `kotlin.Array<...>` |
| tipe lain / tidak dikenal | `jni::sys::jobject` | `Any?` (+ warning) |

## Build

Lihat `docs/BUILD.md`. Ringkas:

1. `cargo ndk -t arm64-v8a build --release`
2. salin `.so` ke `kotlin-shell/src/main/jniLibs/arm64-v8a/`
3. `./gradlew assembleDebug`

## Limitasi (jujur)

- Method body kosong — T2 hanya scaffold; transpile = T3.
- Info proto bisa tidak lengkap pada APK obfuscated → stub generik + warning.
- Class framework/library ditolak (UI + generator).
- Tipe tidak dikenal dipetakan ke `jobject`/`Any?` + dicatat di `unknown_types`.
"#
    )
}

fn render_blueprint_md(
    apk_name: &str,
    generated: &[GeneratedClass],
    warnings: &[String],
) -> String {
    let mut out = String::new();
    out.push_str("# Blueprint\n\n");
    out.push_str(&format!("- APK asal: {apk_name}\n"));
    out.push_str(&format!("- Class di-stub: {}\n", generated.len()));
    out.push_str(&format!(
        "- Method di-stub: {}\n\n",
        generated.iter().map(|g| g.method_count).sum::<usize>()
    ));
    out.push_str("## Class\n\n");
    for class in generated {
        out.push_str(&format!(
            "- `{}` → `rust/src/classes/{}` ({} method)\n",
            class.descriptor, class.file_name, class.method_count
        ));
    }
    if !warnings.is_empty() {
        out.push_str("\n## Peringatan / limitasi\n\n");
        for warning in warnings {
            out.push_str(&format!("- {warning}\n"));
        }
    }
    out
}

fn render_meta_json(
    apk_name: &str,
    generated: &[GeneratedClass],
    methods_stubbed: &usize,
    warnings: &[String],
    unknown_types: &BTreeSet<String>,
) -> String {
    let classes: Vec<serde_json::Value> = generated
        .iter()
        .map(|class| {
            serde_json::json!({
                "descriptor": class.descriptor,
                "module": class.module,
                "file": format!("rust/src/classes/{}", class.file_name),
                "methods_stubbed": class.method_count,
            })
        })
        .collect();
    let value = serde_json::json!({
        "format_version": 1,
        "generator": format!("tinker-t2 ({CRATE_NAME})"),
        "source_apk": apk_name,
        "generated_at_unix": SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0),
        "classes": classes,
        "methods_stubbed": methods_stubbed,
        "warnings": warnings,
        "unknown_types": unknown_types.iter().collect::<Vec<_>>(),
    });
    serde_json::to_string_pretty(&value).unwrap_or_else(|_| "{}".to_string())
}

fn render_build_md() -> String {
    r#"# Build Blueprint

## 1. Build native (arm64-v8a)

```bash
cd rust
cargo ndk -t arm64-v8a build --release
```

Hasil: `target/aarch64-linux-android/release/libscaffold_native.so`

## 2. Salin .so ke shell

```bash
mkdir -p kotlin-shell/src/main/jniLibs/arm64-v8a
cp target/aarch64-linux-android/release/libscaffold_native.so \
   kotlin-shell/src/main/jniLibs/arm64-v8a/
```

## 3. Build shell

```bash
cd kotlin-shell
./gradlew assembleDebug
```

## Catatan

- Method stub mengembalikan nilai default — isi body di `rust/src/classes/`.
- `nativeHello()` di `NativeBridge.kt` membuktikan bridge hidup.
- Tambah `jni = "0.21"` sudah ada di Cargo.toml; cargo-ndk mengatur linker.
"#
    .to_string()
}

// ── Tes unit (host) ─────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_module_name_handles_weird_names() {
        assert_eq!(sanitize_module_name("com.example.app.Calc"), "com_example_app_calc");
        assert_eq!(sanitize_module_name("com.example.app.Inner$Nested"), "com_example_app_inner_nested");
        assert_eq!(sanitize_module_name("1Weird-Name"), "c_1_weird_name");
        // Path traversal must never survive.
        assert!(!sanitize_module_name("../../etc/passwd").contains('/'));
        assert!(!sanitize_module_name("../../etc/passwd").contains(".."));
        assert_eq!(sanitize_module_name("///"), "unnamed");
        assert_eq!(sanitize_module_name("mod"), "t_mod"); // keyword
    }

    #[test]
    fn sanitize_jni_name_strips_unsafe_chars() {
        assert_eq!(sanitize_jni_name("calc-total"), "calc_total");
        assert_eq!(sanitize_jni_name("9lives"), "m_9lives");
        assert_eq!(sanitize_jni_name("$$$"), "unnamed");
    }

    #[test]
    fn normalize_accepts_dotted_and_descriptor() {
        assert_eq!(normalize_to_descriptor("com.foo.Bar"), "Lcom/foo/Bar;");
        assert_eq!(normalize_to_descriptor("Lcom/foo/Bar;"), "Lcom/foo/Bar;");
        // rev E.1: descriptor class default-package (tanpa slash) tidak boleh di-mangle.
        assert_eq!(normalize_to_descriptor("LLoader;"), "LLoader;");
        assert_eq!(parse_selection("LLoader;"), vec!["LLoader;"]);
        assert_eq!(parse_selection(" com.foo.Bar \n\nLcom/foo/Baz;"), vec!["Lcom/foo/Bar;", "Lcom/foo/Baz;"]);
        assert_eq!(parse_selection("com.foo.Bar\ncom.foo.Bar"), vec!["Lcom/foo/Bar;"]);
    }

    #[test]
    fn map_type_table() {
        assert_eq!(map_type("Z").rust, "bool");
        assert_eq!(map_type("I").kotlin, "Int");
        assert_eq!(map_type("V").rust, "()");
        assert_eq!(map_type("Ljava/lang/String;").rust, "String");
        assert_eq!(map_type("[B").rust, "Vec<i8>");
        assert_eq!(map_type("[[I").rust, "Vec<Vec<i32>>");
        let unknown = map_type("Lcom/foo/Custom;");
        assert_eq!(unknown.rust, "jni::sys::jobject");
        assert_eq!(unknown.unknown.as_deref(), Some("Lcom/foo/Custom;"));
    }

    #[test]
    fn rust_default_never_todo() {
        for desc in ["Z", "B", "S", "I", "J", "F", "D", "C", "V", "Ljava/lang/String;", "Ljava/lang/Object;", "[B"] {
            let mapped = map_type(desc);
            let default = rust_default(&mapped);
            assert!(!default.contains("todo"), "{desc}: {default}");
        }
    }

    #[test]
    fn comment_sanitizer_removes_newlines() {
        let dirty = "Lcom/evil\n/*inject*/X;";
        let clean = sanitize_comment(dirty);
        assert!(!clean.contains('\n'));
        assert!(!sanitize_comment("a\r\nb").contains('\r'));
    }

    #[test]
    fn collect_class_index_resolves_protos() {
        use crate::apk_analyzer::{MethodIdRow, ProtoRow};
        let data = DexData {
            strings: vec![
                "Lcom/e/Calc;".to_string(),
                "calc".to_string(),
                "II".to_string(),
                "I".to_string(),
            ],
            types: vec![0, 3],
            methods: vec![MethodIdRow { class_idx: 0, proto_idx: 0, name_idx: 1 }],
            protos: vec![ProtoRow { shorty_string_idx: 2, return_type_idx: 1, parameters_off: 0 }],
            proto_params: vec![vec![1]], // param type_idx 1 = "I"
            classes: vec![(0u32, 0xffff_ffff, None, vec![])],
        };
        let index = collect_class_index(&[data]);
        let meta = index.get("Lcom/e/Calc;").expect("class ada");
        assert_eq!(meta.methods.len(), 1);
        let m = &meta.methods[0];
        assert!(m.proto_known, "proto harus terbaca");
        assert_eq!(m.shorty, "II");
        assert_eq!(m.ret_desc, "I");
        assert_eq!(m.param_descs, vec!["I"]);
    }

    #[test]
    fn write_zip_respects_cap() {
        let entries = vec![("blueprint/a.txt".to_string(), vec![0u8; 64])];
        let err = write_zip("/tmp/tinker-cap-test.apk", &entries, 1).expect_err("harus gagal");
        assert!(matches!(err, BlueprintError::ZipTooLarge(1)));
    }
}
