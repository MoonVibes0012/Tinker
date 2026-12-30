package com.tinker.app.domain.model

/** Satu baris logcat hasil parse Rust (threadtime) — rev C. */
data class LogEntry(
    /** Nomor urut dari ring buffer Rust; stabil untuk `key` LazyColumn. */
    val seq: Long = 0,
    /** `MM-DD HH:MM:SS.mmm`; kosong untuk baris raw. */
    val timestamp: String = "",
    val pid: Int = 0,
    val tid: Int = 0,
    /** Satu huruf: V D I W E F A, atau "?" untuk baris raw. */
    val level: String = "?",
    val tag: String = "",
    val message: String = "",
    /** Teks asli untuk baris malformed / terpotong (level "?"). */
    val raw: String? = null,
    /** True bila baris asli > 64 KiB dan dipotong di Rust. */
    val truncated: Boolean = false,
) {
    val isRaw: Boolean get() = raw != null
}
