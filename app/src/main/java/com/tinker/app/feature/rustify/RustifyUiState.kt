package com.tinker.app.feature.rustify

import com.tinker.app.data.apk.BlueprintSummary
import com.tinker.app.domain.model.ApkReport

/**
 * State layar Rustify (Rustify T1, rev B; detail error rev B.1).
 *
 * - [Idle] belum ada APK dipilih
 * - [Loading] menyalin berkas + menjalankan analisis native
 * - [Result] laporan T1 siap dirender (+ path APK cache untuk T2)
 * - [Error] kode machine-readable + pesan user-readable + [Error.detailJson]
 *   (JSON lengkap yang bisa dilihat/disalin user langsung dari HP tanpa adb)
 */
sealed interface RustifyUiState {
    data object Idle : RustifyUiState
    data object Loading : RustifyUiState
    data class Result(
        val report: ApkReport,
        /** Path APK di cache internal — dipakai T2 generateBlueprint (rev E). */
        val cachedApkPath: String? = null,
    ) : RustifyUiState
    data class Error(
        val code: String,
        val message: String,
        val detailJson: String? = null,
    ) : RustifyUiState
}

/**
 * State generator blueprint T2 (rev E). Terpisah dari [RustifyUiState] supaya
 * laporan T1 tetap tampil saat generate berjalan.
 */
sealed interface BlueprintState {
    data object Idle : BlueprintState
    data object Generating : BlueprintState
    data class Ready(val summary: BlueprintSummary) : BlueprintState
    data class Error(
        val code: String,
        val message: String,
        val detailJson: String? = null,
    ) : BlueprintState
}

/**
 * Kondisi tombol "Scaffold Rust" aktif (rev E.1) — satu sumber kebenaran yang
 * dipakai UI dan unit test: ada class terpilih, salinan APK masih di cache,
 * dan tidak sedang men-generate.
 */
fun canScaffold(
    selectedCount: Int,
    cachedApkPath: String?,
    blueprintState: BlueprintState,
): Boolean = selectedCount > 0 &&
    !cachedApkPath.isNullOrBlank() &&
    blueprintState != BlueprintState.Generating
