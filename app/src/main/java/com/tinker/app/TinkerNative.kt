package com.tinker.app

/**
 * JNI bridge ke crate Rust `tinker_native` (libtinker_native.so).
 * rev A: [jniHello] → "ok" (smoke).
 * rev B: [analyzeApk] — analisis APK T1, selalu mengembalikan JSON string
 * (sukses `{"ok":true,...}`; gagal `{"ok":false,"error":{...}}`), native
 * tidak pernah crash ke JVM.
 */
object TinkerNative {
    init {
        System.loadLibrary("tinker_native")
    }

    external fun jniHello(): String

    /** Path absolut berkas APK di cache internal → JSON laporan T1. */
    external fun analyzeApk(path: String): String
}
