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

    // ── Rustify T2 (rev E) — Scaffold Generator ─────────────────────────────

    /**
     * Generate blueprint ZIP dari APK + daftar class terpilih.
     * [classesCsv]: descriptor class dipisah newline (bukan ';').
     * Return JSON: sukses {"ok":true,"zip_path",...};
     * gagal {"ok":false,"code","message","detail","location"}.
     */
    external fun generateBlueprint(path: String, classesCsv: String): String

    // ── Submodul Rust (rev F) — module inserter ─────────────────────────────

    /**
     * Sisipkan modul Rust prebuilt (`libtinker_<id>.so` + `module.json`) ke
     * salinan APK di cache, tanpa menandatangani ulang. Return JSON flat:
     * sukses {"ok":true,"unsigned_path","module","abi","input_bytes",
     * "output_bytes","warnings":[...]}; gagal {"ok":false,"code","message",
     * "detail"?,"location"?} dengan code not_apk / invalid_archive /
     * abi_unsupported / module_missing / zip_write_failed / io_error / panic.
     */
    external fun insertModuleUnsigned(
        apkPath: String,
        moduleId: String,
        moduleSoPath: String,
        moduleJsonPath: String,
    ): String

    // ── Rev G.1 — Suntik SDK (paksa): Modbridge injector ────────────────────

    /**
     * Mode A — Stub Provider. Sisipkan `<provider>` + `<meta-data>` schema
     * stub + `classes(N+1).dex` (provider dex) ke APK; signature lama
     * dibuang; APK unsigned ditulis di folder yang sama dengan [apkPath].
     * Return JSON: sukses {"ok":true,"mode":"stub","unsigned_path",...};
     * gagal {"ok":false,"code","message","detail"?}.
     */
    external fun injectStubProvider(apkPath: String, label: String, providerDexPath: String): String

    /**
     * Mode B — LSPatch Hook. Bungkus APK dengan loader LSPatch v0.6 +
     * modul TinkerHookModule + rules.json (origin.apk nested + provider dex).
     * Return JSON: sukses {"ok":true,"mode":"lspatch","unsigned_path",
     * "module":"TinkerHookModule","rules_applied":N,"hooks_active":M,...};
     * gagal {"ok":false,"code","message","detail"?}.
     */
    external fun injectLspatch(
        apkPath: String,
        moduleApkPath: String,
        rulesJsonPath: String,
        lspatchDir: String,
        providerDexPath: String,
    ): String

    /**
     * Mode C — Dex Patch (Android 8–8.1, API 26–27). Patch bytecode
     * `method_return` di `classes*.dex` target agar membaca toggle lewat
     * helper `TinkerHookRuntime` (ada di dex provider); field_set di-skip.
     * Return JSON: sukses {"ok":true,"mode":"dex_patch","unsigned_path",
     * "rules_total":N,"rules_patched":M,"rules_skipped":K,
     * "skipped_reasons":[...],"warnings":[...],...}; gagal {"ok":false,...}.
     */
    external fun injectDexPatch(
        apkPath: String,
        label: String,
        rulesJsonPath: String,
        providerDexPath: String,
    ): String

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
