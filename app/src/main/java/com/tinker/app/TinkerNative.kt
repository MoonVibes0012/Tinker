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

    // ── FastLog (rev C) — semua return String JSON ─────────────────────────

    /** Mulai sesi live proses sendiri (reset buffer, source=own). */
    external fun logStartOwn(): String

    /** Mulai sesi live PID app lain (butuh READ_LOGS yang di-grant). */
    external fun logStartExternal(pid: Int): String

    /** Hentikan sesi live (buffer + filter tetap). */
    external fun logStop(): String

    /** Kirim chunk stdout logcat (boleh banyak baris) ke parser Rust. */
    external fun logIngest(chunk: String): String

    /** Parse berkas dump `.txt` di cache internal → ring buffer 100k. */
    external fun logImport(path: String): String

    /** Ambil batch entry cocok filter dengan seq > sinceSeq (maks 5.000). */
    external fun logPollBatch(sinceSeq: Long, maxLines: Int): String

    /** Set filter: bitmask level (0=semua), pid (<=0=semua), query teks. */
    external fun logSetFilter(levelsMask: Int, pid: Int, query: String): String

    /** Kosongkan buffer + statistik (filter dipertahankan). */
    external fun logClear(): String

    /** Statistik ring buffer + source saat ini. */
    external fun logStats(): String

    /** Benchmark parse dump: Rust vs parser naive Kotlin (kotlinMs diukur Kotlin). */
    external fun logBenchmarkImport(path: String, kotlinMs: Double): String
}
