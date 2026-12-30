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
    /** Package dotted (rev D, opsional — JSON lama tanpa field ini → kosong). */
    val packageName: String = "",
    /** Nama lengkap dotted; fallback ke [className] bila JSON lama. */
    val fullName: String = "",
    /** True bila package framework/library (skor rendah, label eksplisit). */
    val isFramework: Boolean = false,
) {
    /** `com.example.app.Calc.compute` — fallback simple name untuk JSON lama. */
    val displayName: String get() = "${fullName.ifEmpty { className }}.$methodName"
}

/** Skor portabilitas Rust 0–100 per class (heuristik, lihat README §Rustify T1). */
data class PortabilityEntry(
    val className: String = "",
    val score: Int = 0,
    val note: String = "",
    /** Package dotted (rev D, opsional). */
    val packageName: String = "",
    /** Nama lengkap dotted; fallback ke [className] bila JSON lama. */
    val fullName: String = "",
    /** True bila package framework/library — skor 0, label "framework/library". */
    val isFramework: Boolean = false,
    /** `plain` | `android` | `framework` (opsional; kosong untuk JSON lama). */
    val category: String = "",
) {
    /** Nama lengkap untuk UI; fallback simple name untuk JSON lama. */
    val displayName: String get() = fullName.ifEmpty { className }

    /** Label chip ringkas; framework selalu eksplisit "framework/library". */
    val badge: String
        get() = when {
            isFramework -> "framework/library"
            category == "android" -> "Android-dependent"
            else -> "app"
        }
}

/** Satu class app (non-framework) untuk daftar pilihan blueprint T2 (rev E). */
data class AppClassCandidate(
    /** Descriptor asli `Lcom/foo/Bar;` — format CSV generateBlueprint. */
    val descriptor: String = "",
    val fullName: String = "",
    val packageName: String = "",
    val methodCount: Int = 0,
    /** `plain` | `android` — heuristik ketergantungan Android. */
    val category: String = "",
) {
    /** Nama lengkap untuk UI; fallback descriptor. */
    val displayName: String get() = fullName.ifEmpty { descriptor }
}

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
    /** Semua class app non-framework (rev E, T2) — bahan daftar pilihan. */
    val appClasses: List<AppClassCandidate> = emptyList(),
    /** JSON mentah dari native — dipakai untuk Export JSON. */
    val rawJson: String = "",

    // ── skeleton rev A (jangan dihapus: dipakai ApkReportTest) ──
    val packageName: String = "",
    val hotPaths: List<HotPath> = emptyList(),
    val portabilityScore: Float = 0f,
)
