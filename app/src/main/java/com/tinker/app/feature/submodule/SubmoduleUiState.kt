package com.tinker.app.feature.submodule

import com.tinker.app.data.submodule.AbiScan
import com.tinker.app.data.submodule.CachedApk
import com.tinker.app.data.submodule.ModuleInfo

/**
 * State kartu "APK target" di layar Submodul Rust (rev F).
 *
 * - [None] belum ada APK dipilih
 * - [Copying] URI SAF sedang disalin ke `cacheDir/submodule`
 * - [Ready] salinan cache siap + hasil scan ABI ringan ([AbiScan])
 * - [CopyFailed] SAF gagal dibaca / berkas kosong / terlalu besar
 */
sealed interface TargetApkState {
    data object None : TargetApkState
    data object Copying : TargetApkState
    data class Ready(val apk: CachedApk, val scan: AbiScan) : TargetApkState {
        /** ZIP terbaca & aturan ABI arm64-v8a terpenuhi (boleh disisipkan). */
        val insertable: Boolean get() = scan is AbiScan.Ok && scan.supported
    }
    data class CopyFailed(val message: String) : TargetApkState
}

/** Status tombol "Simpan APK (.apk)" (SAF CreateDocument) di kartu hasil. */
sealed interface SaveState {
    data object Idle : SaveState
    data object Saving : SaveState
    data object Saved : SaveState
    data class Failed(val message: String) : SaveState
}

/**
 * Hasil akhir alur "Sisipkan Modul": APK sudah berisi `.so` + metadata DAN
 * sudah ditandatangani ulang dengan kunci personal Tinker (v1 + v2).
 * [signedPath] ada di cache sampai user menyimpan / reset.
 */
data class SubmoduleResult(
    val signedPath: String,
    /** Nama tampilan APK target (untuk saran nama simpan). */
    val sourceName: String,
    val moduleId: String,
    val moduleName: String,
    val moduleVersion: String,
    val abi: String,
    val inputBytes: Long,
    /** Ukuran APK final (sudah di-re-sign, termasuk blok signature). */
    val outputBytes: Long,
    val signingKeyLabel: String,
    val warnings: List<String>,
    val verifiedV1: Boolean,
    val verifiedV2: Boolean,
)

/**
 * State layar Submodul Rust (rev F).
 *
 * - [Idle] siap menerima pilihan APK / modul (tombol "Sisipkan Modul")
 * - [Inserting] "Menyisipkan…" — JNI insert → re-sign → verifikasi berjalan
 * - [Done] APK final siap disimpan (+ status [SaveState])
 * - [Failed] error eksplisit dengan kode machine-readable + [detailJson]
 */
sealed interface SubmoduleUiState {
    data object Idle : SubmoduleUiState
    data object Inserting : SubmoduleUiState
    data class Done(
        val result: SubmoduleResult,
        val save: SaveState = SaveState.Idle,
    ) : SubmoduleUiState
    data class Failed(
        val code: String,
        val message: String,
        val detailJson: String? = null,
    ) : SubmoduleUiState
}

/**
 * Satu sumber kebenaran tombol "Sisipkan Modul": phase Idle, APK target
 * siap (ZIP valid + ABI didukung), dan modul terpilih ada di katalog.
 */
fun canInsert(
    apk: TargetApkState,
    selectedModuleId: String?,
    modules: List<ModuleInfo>,
    phase: SubmoduleUiState,
): Boolean = phase is SubmoduleUiState.Idle &&
    apk is TargetApkState.Ready &&
    apk.insertable &&
    selectedModuleId != null &&
    modules.any { it.id == selectedModuleId }

/** Tombol "Simpan APK (.apk)" hanya aktif di Done dan belum pernah disimpan. */
fun canSave(phase: SubmoduleUiState): Boolean =
    phase is SubmoduleUiState.Done && phase.save is SaveState.Idle
