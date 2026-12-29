package com.tinker.app.domain.model

/** Statistik satu berkas `classes*.dex` (header + id-table hasil native T1). */
data class DexInfo(
    val name: String = "",
    val version: String = "",
    val headerSize: Int = 0,
    val fileSize: Int = 0,
    val stringIds: Int = 0,
    val typeIds: Int = 0,
    val protoIds: Int = 0,
    val fieldIds: Int = 0,
    val methodIds: Int = 0,
    val classDefs: Int = 0,
)

/** Kandidat hot-path hasil heuristik nama (bukan profil runtime). */
data class HotCandidate(
    val className: String = "",
    val methodName: String = "",
    val score: Int = 0,
    val reason: String = "",
)

/** Skor portabilitas Rust 0–100 per class (heuristik, lihat README §Rustify T1). */
data class PortabilityEntry(
    val className: String = "",
    val score: Int = 0,
    val note: String = "",
)

/**
 * Laporan analisis APK — Rustify T1 (rev B).
 *
 * Field lama (`packageName`, `hotPaths`, `portabilityScore`) dipertahankan
 * agar tes skeleton rev A tetap lulus; isi baru ada di field bawah.
 */
data class ApkReport(
    val fileName: String = "",
    val fileSizeBytes: Long = 0L,
    val dexCount: Int = 0,
    val dexSizeBytes: Long = 0L,
    val dexes: List<DexInfo> = emptyList(),
    val nativeLibCount: Int = 0,
    val nativeTotalBytes: Long = 0L,
    val nativeLibs: List<String> = emptyList(),
    val classCount: Int = 0,
    val candidates: List<HotCandidate> = emptyList(),
    val portability: List<PortabilityEntry> = emptyList(),
    /** JSON mentah dari native — dipakai untuk Export JSON. */
    val rawJson: String = "",

    // ── skeleton rev A (jangan dihapus: dipakai ApkReportTest) ──
    val packageName: String = "",
    val hotPaths: List<HotPath> = emptyList(),
    val portabilityScore: Float = 0f,
)
