//! Integrasi Rustify T2 — scaffold generator: APK fixture (DEX dengan
//! proto_ids) → blueprint ZIP → validasi isi + error path.

use std::fs;
use std::io::{Read, Write};
use std::path::PathBuf;
use tinker_native::apk_analyzer::analyze_apk;
use tinker_native::scaffold_gen::{generate_blueprint_json, MAX_SELECTED_CLASSES};

// ── Fixture DEX dengan tabel nyata (string/type/proto/class_def/method) ────

struct MethodSpec {
    class: usize,      // index ke class list
    name: String,
    shorty: String,
    ret: String,       // descriptor
    params: Vec<String>,
}

struct DexSpec {
    classes: Vec<String>,     // descriptor
    methods: Vec<MethodSpec>,
}

fn uleb128_len(len: usize) -> Vec<u8> {
    let mut out = Vec::new();
    let mut value = len as u32;
    loop {
        let mut byte = (value & 0x7f) as u8;
        value >>= 7;
        if value != 0 {
            byte |= 0x80;
        }
        out.push(byte);
        if value == 0 {
            break;
        }
    }
    out
}

fn put32(buf: &mut [u8], offset: usize, value: u32) {
    buf[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}

/// Bangun DEX minimal dengan tabel id lengkap (cukup untuk T2 resolve proto).
fn build_dex(spec: &DexSpec) -> Vec<u8> {
    // Kumpulkan string unik (deskriptor tipe, nama method, shorty) + tabel tipe.
    // type_ids[i] = indeks string descriptor tipe ke-i (format DEX resmi).
    let mut strings: Vec<String> = Vec::new();
    let add_string = |s: &str, strings: &mut Vec<String>| -> usize {
        if let Some(pos) = strings.iter().position(|x| x == s) {
            pos
        } else {
            strings.push(s.to_string());
            strings.len() - 1
        }
    };
    let mut types: Vec<usize> = Vec::new(); // string idx per type_idx
    let type_of = |desc: &str, strings: &mut Vec<String>, types: &mut Vec<usize>| -> usize {
        for (i, existing) in types.iter().enumerate() {
            if strings.get(*existing).map(|x| x.as_str()) == Some(desc) {
                return i;
            }
        }
        types.push(add_string(desc, strings));
        types.len() - 1
    };
    let mut type_indices: Vec<usize> = Vec::new();
    for class in &spec.classes {
        type_indices.push(type_of(class, &mut strings, &mut types));
    }
    let mut protos: Vec<(usize, usize, Vec<usize>)> = Vec::new(); // (shorty_idx, ret_idx, params)
    let mut method_rows: Vec<(usize, usize, usize)> = Vec::new(); // (class_idx, proto_idx, name_str_idx)
    for m in &spec.methods {
        let name_idx = add_string(&m.name, &mut strings);
        let shorty_idx = add_string(&m.shorty, &mut strings);
        let ret_idx = type_of(&m.ret, &mut strings, &mut types);
        let param_types: Vec<usize> = m.params.iter().map(|p| type_of(p, &mut strings, &mut types)).collect();
        let proto_idx = match protos.iter().position(|p| {
            p.0 == shorty_idx && p.1 == ret_idx && p.2 == param_types
        }) {
            Some(i) => i,
            None => {
                protos.push((shorty_idx, ret_idx, param_types));
                protos.len() - 1
            }
        };
        method_rows.push((m.class, proto_idx, name_idx));
    }

    let n_strings = strings.len();
    let n_types = types.len();
    let n_protos = protos.len();
    let n_methods = method_rows.len();
    let n_classes = spec.classes.len();

    // Layout: header | string_ids | type_ids | proto_ids | class_defs |
    //         method_ids | data (string_data + type_lists)
    let mut off = 0x70usize;
    let string_ids_off = off; off += n_strings * 4;
    let type_ids_off = off; off += n_types * 4;
    let proto_ids_off = off; off += n_protos * 12;
    let class_defs_off = off; off += n_classes * 32;
    let method_ids_off = off; off += n_methods * 8;
    let data_off = off;

    let mut data: Vec<u8> = Vec::new();
    let mut string_data_offsets: Vec<u32> = Vec::new();
    for s in &strings {
        string_data_offsets.push(data_off as u32 + data.len() as u32);
        data.extend_from_slice(&uleb128_len(s.len()));
        data.extend_from_slice(s.as_bytes());
        data.push(0);
    }
    // type_list per proto (hanya yang punya parameter).
    let mut type_list_offsets: Vec<u32> = Vec::new();
    for (_, _, params) in &protos {
        if params.is_empty() {
            type_list_offsets.push(0);
        } else {
            type_list_offsets.push(data_off as u32 + data.len() as u32);
            data.extend_from_slice(&(params.len() as u32).to_le_bytes());
            for &t in params {
                data.extend_from_slice(&(t as u16).to_le_bytes());
            }
        }
    }

    let total = data_off + data.len();
    let mut buf = vec![0u8; total];
    buf[0..4].copy_from_slice(b"dex\n");
    buf[4..7].copy_from_slice(b"035");
    buf[7] = 0;
    put32(&mut buf, 0x20, total as u32);
    put32(&mut buf, 0x24, 0x70);
    put32(&mut buf, 0x28, 0x1234_5678);
    put32(&mut buf, 0x38, n_strings as u32);
    put32(&mut buf, 0x3c, string_ids_off as u32);
    put32(&mut buf, 0x40, n_types as u32);
    put32(&mut buf, 0x44, type_ids_off as u32);
    put32(&mut buf, 0x48, n_protos as u32);
    put32(&mut buf, 0x4c, proto_ids_off as u32);
    put32(&mut buf, 0x58, n_methods as u32);
    put32(&mut buf, 0x5c, method_ids_off as u32);
    put32(&mut buf, 0x60, n_classes as u32);
    put32(&mut buf, 0x64, class_defs_off as u32);

    for (i, off_val) in string_data_offsets.iter().enumerate() {
        put32(&mut buf, string_ids_off + 4 * i, *off_val);
    }
    for (i, string_idx) in types.iter().enumerate() {
        put32(&mut buf, type_ids_off + 4 * i, *string_idx as u32);
    }
    for (i, (shorty_idx, ret_idx, _)) in protos.iter().enumerate() {
        let entry = proto_ids_off + 12 * i;
        put32(&mut buf, entry, *shorty_idx as u32);
        put32(&mut buf, entry + 4, *ret_idx as u32);
        put32(&mut buf, entry + 8, type_list_offsets[i]);
    }
    for (i, (class_idx, proto_idx, name_idx)) in method_rows.iter().enumerate() {
        let entry = method_ids_off + 8 * i;
        buf[entry..entry + 2].copy_from_slice(&(*class_idx as u16).to_le_bytes());
        buf[entry + 2..entry + 4].copy_from_slice(&(*proto_idx as u16).to_le_bytes());
        put32(&mut buf, entry + 4, *name_idx as u32);
    }
    for (i, desc_idx) in type_indices.iter().enumerate() {
        let entry = class_defs_off + 32 * i;
        put32(&mut buf, entry, *desc_idx as u32);
        put32(&mut buf, entry + 4, 0xffff_ffff); // super NO_INDEX
        put32(&mut buf, entry + 8, 0xffff_ffff);
        put32(&mut buf, entry + 12, 0); // tanpa interface
        put32(&mut buf, entry + 16, 0xffff_ffff); // source NO_INDEX
        put32(&mut buf, entry + 20, 0);
        put32(&mut buf, entry + 24, 0);
        put32(&mut buf, entry + 28, 0);
    }
    buf[data_off..].copy_from_slice(&data);
    buf
}

// ── Helper APK + ZIP ────────────────────────────────────────────────────────

fn write_zip(path: &std::path::Path, entries: &[(&str, &[u8])]) {
    let file = fs::File::create(path).expect("buat fixture");
    let mut writer = zip::ZipWriter::new(file);
    let options = zip::write::SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Stored);
    for (name, data) in entries {
        writer.start_file(*name, options).expect("start_file");
        writer.write_all(data).expect("tulis entry");
    }
    writer.finish().expect("finish zip");
}

fn fixture_apk(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("tinker-t2-{tag}-{}", std::process::id()));
    fs::create_dir_all(&dir).expect("dir fixture");
    let dex = build_dex(&DexSpec {
        classes: vec!["Lcom/example/Calc;".to_string(), "Lcom/example/Fmt;".to_string()],
        methods: vec![
            MethodSpec { class: 0, name: "calcTotal".into(), shorty: "II".into(), ret: "I".into(), params: vec!["I".into()] },
            MethodSpec { class: 0, name: "reset".into(), shorty: "V".into(), ret: "V".into(), params: vec![] },
            MethodSpec { class: 1, name: "formatName".into(), shorty: "V".into(), ret: "V".into(), params: vec![] },
        ],
    });
    let apk = dir.join("app.apk");
    write_zip(&apk, &[("classes.dex", &dex)]);
    apk
}

fn temp_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("tinker-t2-{tag}-{}", std::process::id()));
    fs::create_dir_all(&dir).expect("dir fixture");
    dir
}

fn json(raw: &str) -> serde_json::Value {
    serde_json::from_str(raw).expect("generateBlueprint selalu mengembalikan JSON valid")
}

fn zip_entries(zip_path: &str) -> Vec<String> {
    let file = fs::File::open(zip_path).expect("buka blueprint zip");
    let mut archive = zip::ZipArchive::new(file).expect("zip valid");
    let mut names: Vec<String> = (0..archive.len())
        .map(|i| archive.by_index(i).expect("entry").name().to_string())
        .collect();
    names.sort();
    names
}

fn read_entry(zip_path: &str, name: &str) -> String {
    let file = fs::File::open(zip_path).expect("buka blueprint zip");
    let mut archive = zip::ZipArchive::new(file).expect("zip valid");
    let mut entry = archive.by_name(name).expect("entry ada");
    let mut text = String::new();
    entry.read_to_string(&mut text).expect("baca entry");
    text
}

// ── Happy path ──────────────────────────────────────────────────────────────

#[test]
fn generates_valid_zip_with_expected_structure() {
    let apk = fixture_apk("happy");
    let csv = "Lcom/example/Calc;\n";
    let value = json(&generate_blueprint_json(apk.to_str().expect("utf8"), csv));

    assert_eq!(value["ok"], true, "{value}");
    assert_eq!(value["classes_included"], 1);
    assert_eq!(value["methods_stubbed"], 2);
    let zip_path = value["zip_path"].as_str().expect("zip_path");
    assert!(zip_path.ends_with(".zip"));

    let names = zip_entries(zip_path);
    for expected in [
        "blueprint/README.md",
        "blueprint/BLUEPRINT.md",
        "blueprint/blueprint_meta.json",
        "blueprint/rust/Cargo.toml",
        "blueprint/rust/.cargo/config.toml",
        "blueprint/rust/src/lib.rs",
        "blueprint/rust/src/jni_bridge.rs",
        "blueprint/rust/src/errors.rs",
        "blueprint/rust/src/classes/com_example_calc.rs",
        "blueprint/kotlin-shell/AndroidManifest.xml",
        "blueprint/kotlin-shell/build.gradle.kts",
        "blueprint/kotlin-shell/src/main/java/com/tinker/blueprint/shell/MainActivity.kt",
        "blueprint/kotlin-shell/src/main/java/com/tinker/blueprint/shell/NativeBridge.kt",
        "blueprint/kotlin-shell/src/main/java/com/tinker/blueprint/shell/TinkerBlueprintApp.kt",
        "blueprint/docs/BUILD.md",
    ] {
        assert!(names.contains(&expected.to_string()), "kurang {expected}: {names:?}");
    }

    let cargo = read_entry(zip_path, "blueprint/rust/Cargo.toml");
    assert!(cargo.contains("scaffold_native"));
    assert!(cargo.contains("crate-type = [\"cdylib\"]"));
    assert!(cargo.contains("jni = \"0.21\""));
    assert!(cargo.contains("panic = \"unwind\""));

    let stub = read_entry(zip_path, "blueprint/rust/src/classes/com_example_calc.rs");
    assert!(stub.contains("pub fn calc_total(_arg0: i32) -> i32"));
    assert!(stub.contains("pub fn reset() -> ()"));
    assert!(stub.contains("DEX: Lcom/example/Calc;"));
    assert!(!stub.contains("todo!()"));

    let bridge = read_entry(zip_path, "blueprint/rust/src/jni_bridge.rs");
    assert!(bridge.contains("#[no_mangle]"));
    assert!(bridge.contains("catch_unwind"));
    assert!(bridge.contains("Java_com_tinker_blueprint_shell_NativeBridge_nativeHello"));
    assert!(bridge.contains("Java_com_tinker_blueprint_shell_NativeBridge_com_example_calc_"));

    let native_kt = read_entry(
        zip_path,
        "blueprint/kotlin-shell/src/main/java/com/tinker/blueprint/shell/NativeBridge.kt",
    );
    assert!(native_kt.contains("System.loadLibrary(\"scaffold_native\")"));
    assert!(native_kt.contains("external fun nativeHello(): String"));
    assert!(native_kt.contains("external fun calcTotal(arg0: Int): Int"));

    let meta = read_entry(zip_path, "blueprint/blueprint_meta.json");
    let meta_value: serde_json::Value = serde_json::from_str(&meta).expect("meta JSON valid");
    assert_eq!(meta_value["format_version"], 1);
    assert_eq!(meta_value["methods_stubbed"], 2);
    assert!(meta_value["classes"].as_array().is_some_and(|c| c.len() == 1));
    assert!(meta_value["warnings"].is_array());

    let lib = read_entry(zip_path, "blueprint/rust/src/lib.rs");
    assert!(lib.contains("pub mod classes;"));
    assert!(lib.contains("pub use classes::com_example_calc;"));

    fs::remove_dir_all(apk.parent().expect("dir")).ok();
}

#[test]
fn dotted_csv_names_work_and_unknown_types_recorded() {
    let apk = fixture_apk("dotted");
    // Tipe objek: method dengan parameter class tidak dikenal → jobject + unknown.
    let dex = build_dex(&DexSpec {
        classes: vec!["Lcom/example/Repo;".to_string()],
        methods: vec![MethodSpec {
            class: 0,
            name: "saveBlob".into(),
            shorty: "VL".into(),
            ret: "V".into(),
            params: vec!["Lcom/example/Blob;".into()],
        }],
    });
    let apk2 = temp_dir("dotted2").join("blob.apk");
    write_zip(&apk2, &[("classes.dex", &dex)]);

    let value = json(&generate_blueprint_json(
        apk2.to_str().expect("utf8"),
        "com.example.Repo\n",
    ));
    assert_eq!(value["ok"], true, "{value}");
    assert_eq!(value["unknown_types"], serde_json::json!(["Lcom/example/Blob;"]));
    let stub = read_entry(
        value["zip_path"].as_str().expect("zip"),
        "blueprint/rust/src/classes/com_example_repo.rs",
    );
    assert!(stub.contains("arg0: jni::sys::jobject"));
    assert!(stub.contains("jobject"));

    fs::remove_dir_all(apk.parent().expect("dir")).ok();
    fs::remove_dir_all(apk2.parent().expect("dir")).ok();
}

#[test]
fn framework_class_in_csv_is_skipped_with_warning() {
    let dir = temp_dir("fw");
    let dex = build_dex(&DexSpec {
        classes: vec!["Landroidx/example/Thing;".to_string()],
        methods: vec![],
    });
    let apk = dir.join("fw.apk");
    write_zip(&apk, &[("classes.dex", &dex)]);
    let value = json(&generate_blueprint_json(
        apk.to_str().expect("utf8"),
        "Landroidx/example/Thing;\n",
    ));
    assert_eq!(value["ok"], false);
    // Tidak ada class app tersisa → generate_failed dengan warning framework.
    assert_eq!(value["code"], "generate_failed");
    assert!(
        serde_json::to_string(&value).unwrap().contains("framework class skipped"),
        "{value}"
    );
    fs::remove_dir_all(&dir).ok();
}

// ── Error path ──────────────────────────────────────────────────────────────

#[test]
fn empty_csv_returns_no_selection() {
    let apk = fixture_apk("noselection");
    let value = json(&generate_blueprint_json(apk.to_str().expect("utf8"), "  \n "));
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "no_selection");
    fs::remove_dir_all(apk.parent().expect("dir")).ok();
}

#[test]
fn invalid_apk_returns_invalid_apk_code() {
    let dir = temp_dir("invalid");
    let apk = dir.join("bukan.apk");
    fs::write(&apk, "teks biasa").expect("tulis");
    let value = json(&generate_blueprint_json(apk.to_str().expect("utf8"), "com.example.A"));
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "invalid_apk");
    fs::remove_dir_all(&dir).ok();
}

#[test]
fn missing_apk_returns_invalid_apk_code() {
    let value = json(&generate_blueprint_json(
        "/nonexistent/tinker-t2.apk",
        "com.example.A",
    ));
    assert_eq!(value["code"], "invalid_apk");
}

#[test]
fn too_many_classes_returns_error() {
    let apk = fixture_apk("toomany");
    let csv: String = (0..=MAX_SELECTED_CLASSES)
        .map(|i| format!("com.example.C{i}"))
        .collect::<Vec<_>>()
        .join("\n");
    let value = json(&generate_blueprint_json(apk.to_str().expect("utf8"), &csv));
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "too_many_classes");
    fs::remove_dir_all(apk.parent().expect("dir")).ok();
}

#[test]
fn unknown_class_only_returns_unknown_class_error() {
    let apk = fixture_apk("unknown");
    let value = json(&generate_blueprint_json(
        apk.to_str().expect("utf8"),
        "com.example.TidakAda\n",
    ));
    assert_eq!(value["ok"], false);
    assert_eq!(value["code"], "unknown_class");
    fs::remove_dir_all(apk.parent().expect("dir")).ok();
}

#[test]
fn mixed_known_and_unknown_continues_with_warning() {
    let apk = fixture_apk("mixed");
    let value = json(&generate_blueprint_json(
        apk.to_str().expect("utf8"),
        "com.example.Calc\ncom.example.TidakAda\n",
    ));
    assert_eq!(value["ok"], true, "{value}");
    assert_eq!(value["classes_included"], 1);
    let warnings = value["warnings"].as_array().expect("warnings array");
    assert!(warnings
        .iter()
        .any(|w| w.as_str().is_some_and(|s| s.contains("tidak ditemukan"))));
    fs::remove_dir_all(apk.parent().expect("dir")).ok();
}

#[test]
fn sanitization_never_produces_traversal_in_zip_entries() {
    let dir = temp_dir("san");
    // Nama aneh: `$`, angka, tanda hubung, underscore ganda.
    let dex = build_dex(&DexSpec {
        classes: vec!["Lcom/e/Weird$Inner$1;".to_string()],
        methods: vec![MethodSpec {
            class: 0,
            name: "do-thing".into(),
            shorty: "I".into(),
            ret: "I".into(),
            params: vec![],
        }],
    });
    let apk = dir.join("weird.apk");
    write_zip(&apk, &[("classes.dex", &dex)]);
    let value = json(&generate_blueprint_json(
        apk.to_str().expect("utf8"),
        "com.e.Weird$Inner$1\n",
    ));
    assert_eq!(value["ok"], true, "{value}");
    let files = value["files"].as_array().expect("files");
    for name in files {
        let name = name.as_str().expect("string");
        assert!(name.starts_with("blueprint/"), "{name}");
        assert!(!name.contains(".."), "{name}");
        assert!(!name.contains("//"), "{name}");
    }
    // Stub file ada dan identifier-nya valid.
    assert!(files.iter().any(|f| {
        f.as_str().is_some_and(|s| s.starts_with("blueprint/rust/src/classes/com_e_weird_inner_1"))
    }));
    fs::remove_dir_all(&dir).ok();
}

#[test]
fn old_blueprint_zips_are_cleaned_up() {
    let dir = temp_dir("cleanup");
    let apk = dir.join("app.apk");
    let dex = build_dex(&DexSpec {
        classes: vec!["Lcom/example/Calc;".to_string()],
        methods: vec![],
    });
    write_zip(&apk, &[("classes.dex", &dex)]);
    // Sisakan ZIP lama dengan pola nama yang sama.
    let stale = dir.join("blueprint-111.zip");
    fs::write(&stale, b"lama").expect("tulis stale");

    let value = json(&generate_blueprint_json(apk.to_str().expect("utf8"), "com.example.Calc"));
    assert_eq!(value["ok"], true, "{value}");
    assert!(!stale.exists(), "ZIP lama harus terhapus");
    // Tepat satu blueprint zip tersisa.
    let count = fs::read_dir(&dir)
        .expect("dir")
        .flatten()
        .filter(|e| {
            let n = e.file_name().to_string_lossy().into_owned();
            n.starts_with("blueprint-") && n.ends_with(".zip")
        })
        .count();
    assert_eq!(count, 1);
    fs::remove_dir_all(&dir).ok();
}

#[test]
fn t1_report_still_works_and_lists_app_classes() {
    // Regresi T1: analisis tetap ok + app_classes non-framework muncul.
    let apk = fixture_apk("t1");
    let value = json(&analyze_apk(apk.to_str().expect("utf8")));
    assert_eq!(value["ok"], true);
    assert!(value["app_classes"].as_array().is_some_and(|list| {
        list.iter().any(|c| c["full_name"] == "com.example.Calc")
    }));
    fs::remove_dir_all(apk.parent().expect("dir")).ok();
}
