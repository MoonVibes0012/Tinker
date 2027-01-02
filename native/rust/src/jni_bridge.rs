//! JNI bridge untuk `com.tinker.app.TinkerNative` (Kotlin `object`).
//!
//! Method pada Kotlin `object` adalah **static** — argumen kedua JNI adalah
//! `jclass` (`JClass`), bukan `jobject`. Semua pemanggilan dibungkus
//! `catch_unwind`: panic di native tidak menyeberang ke JVM, melainkan
//! berubah menjadi JSON error terstruktur.

use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;

fn emit_json(env: &mut JNIEnv, json: String) -> jstring {
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// `TinkerNative.jniHello(): String` → `"ok"` (sisa rev A, smoke JNI).
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_jniHello(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    emit_json(&mut env, crate::jni_hello().to_string())
}

/// `TinkerNative.analyzeApk(path: String): String` — JSON laporan T1.
///
/// Selalu mengembalikan string JSON:
/// sukses `{"ok":true,...}`, gagal `{"ok":false,"error":{"code","message"}}`.
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_analyzeApk(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let path: String = match env.get_string(&path) {
        Ok(java_path) => String::from(java_path),
        Err(err) => {
            return emit_json(
                &mut env,
                crate::apk_analyzer::panic_error_json_with(&format!("get_string JNI: {err}")),
            )
        }
    };

    // analyze_apk sudah punya catch_unwind sendiri; ini lapis kedua untuk
    // panic di glue JNI. Detail panic diambil dari hook global (lib.rs).
    let context = format!("analyzeApk: {path}");
    let analysis = std::panic::catch_unwind(|| crate::apk_analyzer::analyze_apk(&path));
    let json = analysis
        .unwrap_or_else(|_| crate::apk_analyzer::panic_error_json_with(&context));
    emit_json(&mut env, json)
}

// ── FastLog (rev C) ────────────────────────────────────────────────────────
//
// Semua entry point mengembalikan String JSON. Badan dipanggil lewat
// `guarded`: `catch_unwind` menangkap panic (hook global Rev B.1 menyimpan
// payload + lokasi) → JSON error `code=panic`, tidak pernah menyeberang ke JVM.

use jni::sys::{jdouble, jint, jlong};

fn guarded<F>(env: &mut JNIEnv, context: &str, f: F) -> jstring
where
    F: FnOnce() -> String,
{
    crate::install_panic_hook();
    let json = std::panic::catch_unwind(std::panic::AssertUnwindSafe(f))
        .unwrap_or_else(|_| crate::log_parser::panic_error_json_with(context));
    emit_json(env, json)
}

fn string_arg(env: &mut JNIEnv, value: &JString, context: &str) -> Result<String, String> {
    env.get_string(value)
        .map(String::from)
        .map_err(|err| {
            crate::log_parser::panic_error_json_with(&format!("{context}: get_string JNI: {err}"))
        })
}

/// `TinkerNative.logStartOwn(): String`
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logStartOwn(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded(&mut env, "logStartOwn", crate::log_parser::log_start_own)
}

/// `TinkerNative.logStartExternal(pid: Int): String`
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logStartExternal(
    mut env: JNIEnv,
    _class: JClass,
    pid: jint,
) -> jstring {
    let context = format!("logStartExternal: pid={pid}");
    guarded(&mut env, &context, || {
        crate::log_parser::log_start_external(i64::from(pid))
    })
}

/// `TinkerNative.logStop(): String`
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logStop(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded(&mut env, "logStop", crate::log_parser::log_stop)
}

/// `TinkerNative.logIngest(chunk: String): String` — baris stdout logcat.
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logIngest(
    mut env: JNIEnv,
    _class: JClass,
    chunk: JString,
) -> jstring {
    let context = "logIngest";
    let text = match string_arg(&mut env, &chunk, context) {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    guarded(&mut env, context, || crate::log_parser::log_ingest(&text))
}

/// `TinkerNative.logImport(path: String): String` — dump `.txt` di cache.
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logImport(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let context = "logImport";
    let path = match string_arg(&mut env, &path, context) {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    guarded(&mut env, context, || crate::log_parser::log_import(&path))
}

/// `TinkerNative.logPollBatch(sinceSeq: Long, maxLines: Int): String`
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logPollBatch(
    mut env: JNIEnv,
    _class: JClass,
    since_seq: jlong,
    max_lines: jint,
) -> jstring {
    let context = format!("logPollBatch: since={since_seq}, max={max_lines}");
    guarded(&mut env, &context, || {
        crate::log_parser::log_poll_batch(since_seq, i64::from(max_lines))
    })
}

/// `TinkerNative.logSetFilter(levelsMask: Int, pid: Int, query: String): String`
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logSetFilter(
    mut env: JNIEnv,
    _class: JClass,
    levels_mask: jint,
    pid: jint,
    query: JString,
) -> jstring {
    let context = "logSetFilter";
    let query = match string_arg(&mut env, &query, context) {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    guarded(&mut env, context, || {
        crate::log_parser::log_set_filter(i64::from(levels_mask), i64::from(pid), &query)
    })
}

/// `TinkerNative.logClear(): String`
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logClear(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded(&mut env, "logClear", crate::log_parser::log_clear)
}

/// `TinkerNative.logStats(): String`
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logStats(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded(&mut env, "logStats", crate::log_parser::log_stats)
}

/// `TinkerNative.logBenchmarkImport(path: String, kotlinMs: Long): String`
/// — bandingkan parse Rust vs baseline naive Kotlin untuk berkas yang sama.
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_logBenchmarkImport(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    kotlin_ms: jdouble,
) -> jstring {
    let context = "logBenchmarkImport";
    let path = match string_arg(&mut env, &path, context) {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    guarded(&mut env, context, || {
        crate::log_parser::log_benchmark_import(&path, kotlin_ms)
    })
}

// ── Rustify T2 (rev E) — Scaffold Generator ────────────────────────────────

/// `TinkerNative.generateBlueprint(path: String, classesCsv: String): String`
///
/// `classesCsv` = descriptor class dipisah newline (bukan `;` — `;` adalah
/// bagian descriptor). Return String JSON:
/// sukses `{"ok":true,"zip_path":...,"files":[...],"classes_included":...}`,
/// gagal `{"ok":false,"code","message","detail","location"}`.
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_generateBlueprint(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    classes_csv: JString,
) -> jstring {
    let context = "generateBlueprint";
    let path = match string_arg(&mut env, &path, context) {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    let csv = match string_arg(&mut env, &classes_csv, context) {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    let body = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        crate::scaffold_gen::generate_blueprint_json(&path, &csv)
    }))
    .unwrap_or_else(|_| {
        crate::apk_analyzer::panic_error_json_with(&format!(
            "generateBlueprint: {path}"
        ))
    });
    emit_json(&mut env, body)
}

// ── Rev F — Submodule inserter ──────────────────────────────────────────────

fn submodule_string_arg(env: &mut JNIEnv, value: &JString, name: &str) -> Result<String, String> {
    env.get_string(value).map(String::from).map_err(|err| {
        crate::module_inserter::argument_error_json(&format!("argumen {name}: {err}"))
    })
}

/// `TinkerNative.insertModuleUnsigned(apkPath, moduleId, moduleSoPath,
/// moduleJsonPath): String` — sisipkan modul prebuilt ke APK, hasil unsigned
/// ditandatangani ulang oleh Kotlin. Return JSON (sukses flat atau error
/// `{"ok":false,"code","message","detail"?,"location"?}`).
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_insertModuleUnsigned(
    mut env: JNIEnv,
    _class: JClass,
    apk_path: JString,
    module_id: JString,
    module_so_path: JString,
    module_json_path: JString,
) -> jstring {
    let context = "insertModuleUnsigned";
    let apk_path = match submodule_string_arg(&mut env, &apk_path, "apkPath") {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    let module_id = match submodule_string_arg(&mut env, &module_id, "moduleId") {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    let module_so_path = match submodule_string_arg(&mut env, &module_so_path, "moduleSoPath") {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    let module_json_path = match submodule_string_arg(&mut env, &module_json_path, "moduleJsonPath") {
        Ok(text) => text,
        Err(json) => return emit_json(&mut env, json),
    };
    guarded(&mut env, context, || {
        crate::module_inserter::insert_module_unsigned_json(
            &apk_path,
            &module_id,
            &module_so_path,
            &module_json_path,
        )
    })
}

// ── Rev G.1 — Modbridge injector (Suntik SDK paksa) ─────────────────────────

fn inject_string_arg(env: &mut JNIEnv, value: &JString, name: &str) -> Result<String, String> {
    env.get_string(value).map(String::from).map_err(|err| {
        crate::modbridge_injector::argument_error_json(&format!("argumen {name}: {err}"))
    })
}

/// `TinkerNative.injectStubProvider(apkPath, label, providerDexPath): String`
/// — Mode A (Stub Provider). Return JSON (lihat `modbridge_injector`).
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_injectStubProvider(
    mut env: JNIEnv,
    _class: JClass,
    apk_path: JString,
    label: JString,
    provider_dex_path: JString,
) -> jstring {
    let context = "injectStubProvider";
    let apk_path = match inject_string_arg(&mut env, &apk_path, "apkPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let label = match inject_string_arg(&mut env, &label, "label") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let provider_dex_path = match inject_string_arg(&mut env, &provider_dex_path, "providerDexPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    guarded(&mut env, context, || {
        crate::modbridge_injector::inject_stub_json(&apk_path, &label, &provider_dex_path)
    })
}

/// `TinkerNative.injectLspatch(apkPath, moduleApkPath, rulesJsonPath,
/// lspatchDir, providerDexPath): String` — Mode B (LSPatch Hook).
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_injectLspatch(
    mut env: JNIEnv,
    _class: JClass,
    apk_path: JString,
    module_apk_path: JString,
    rules_json_path: JString,
    lspatch_dir: JString,
    provider_dex_path: JString,
) -> jstring {
    let context = "injectLspatch";
    let apk_path = match inject_string_arg(&mut env, &apk_path, "apkPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let module_apk_path = match inject_string_arg(&mut env, &module_apk_path, "moduleApkPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let rules_json_path = match inject_string_arg(&mut env, &rules_json_path, "rulesJsonPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let lspatch_dir = match inject_string_arg(&mut env, &lspatch_dir, "lspatchDir") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let provider_dex_path = match inject_string_arg(&mut env, &provider_dex_path, "providerDexPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    guarded(&mut env, context, || {
        crate::modbridge_injector::inject_lspatch_json(
            &apk_path,
            &module_apk_path,
            &rules_json_path,
            &lspatch_dir,
            &provider_dex_path,
        )
    })
}

/// `TinkerNative.injectDexPatch(apkPath, label, rulesJsonPath, providerDexPath): String`
/// — Mode C (Dex Patch, Android 8–8.1). Return JSON (lihat `modbridge_injector`).
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_injectDexPatch(
    mut env: JNIEnv,
    _class: JClass,
    apk_path: JString,
    label: JString,
    rules_json_path: JString,
    provider_dex_path: JString,
) -> jstring {
    let context = "injectDexPatch";
    let apk_path = match inject_string_arg(&mut env, &apk_path, "apkPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let label = match inject_string_arg(&mut env, &label, "label") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let rules_json_path = match inject_string_arg(&mut env, &rules_json_path, "rulesJsonPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    let provider_dex_path = match inject_string_arg(&mut env, &provider_dex_path, "providerDexPath") {
        Ok(t) => t,
        Err(json) => return emit_json(&mut env, json),
    };
    guarded(&mut env, context, || {
        crate::modbridge_injector::inject_dex_patch_json(&apk_path, &label, &rules_json_path, &provider_dex_path)
    })
}
