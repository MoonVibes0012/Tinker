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
