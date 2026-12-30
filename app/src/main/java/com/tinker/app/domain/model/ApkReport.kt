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

/** True bila [s] berbentuk descriptor DEX `L...;` (termasuk class default-package `LFoo;`). */
fun isDexDescriptor(s: String): Boolean =
    s.length > 2 && s.startsWith('L') && s.endsWith(';')

/**
 * `com.foo.Bar` → `Lcom/foo/Bar;` — fallback untuk laporan JSON lama yang
 * belum membawa field `descriptor` (rev E.1, backward-compatible).
 */
fun descriptorFromName(fullName: String, simpleName: String = ""): String {
    val name = fullName.ifBlank { simpleName }.trim()
    if (name.isEmpty()) return ""
    if (isDexDescriptor(name)) return name
    return "L${name.replace('.', '/')};"
}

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
    /** Descriptor DEX asli `Lcom/foo/Bar;` (rev E.1, opsional untuk JSON lama). */
    val descriptor: String = "",
) {
    /** `com.example.app.Calc.compute` — fallback simple name untuk JSON lama. */
    val displayName: String get() = "${fullName.ifEmpty { className }}.$methodName"

    /** Kunci seleksi kanonik: descriptor Rust bila ada, else turunan fullName. */
    val selectionKey: String
        get() = if (isDexDescriptor(descriptor)) descriptor else descriptorFromName(fullName, className)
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
    /** Descriptor DEX asli `Lcom/foo/Bar;` (rev E.1, opsional untuk JSON lama). */
    val descriptor: String = "",
) {
    /** Nama lengkap untuk UI; fallback simple name untuk JSON lama. */
    val displayName: String get() = fullName.ifEmpty { className }

    /** Kunci seleksi kanonik: descriptor Rust bila ada, else turunan fullName. */
    val selectionKey: String
        get() = if (isDexDescriptor(descriptor)) descriptor else descriptorFromName(fullName, className)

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

    /**
     * Kunci seleksi kanonik (rev E.1): descriptor DEX dari Rust. Fallback
     * turunan fullName hanya untuk laporan lama tanpa descriptor.
     */
    val selectionKey: String
        get() = if (isDexDescriptor(descriptor)) descriptor else descriptorFromName(fullName)

    /** True bila kandidat ini layak dipilih untuk blueprint (non-framework). */
    val selectable: Boolean
        get() = category != "framework" && selectionKey.isNotEmpty()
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
