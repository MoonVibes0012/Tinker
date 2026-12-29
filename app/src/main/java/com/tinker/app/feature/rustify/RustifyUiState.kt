package com.tinker.app.feature.rustify

import com.tinker.app.domain.model.ApkReport

/**
 * State layar Rustify (Rustify T1, rev B).
 *
 * - [Idle] belum ada APK dipilih
 * - [Loading] menyalin berkas + menjalankan analisis native
 * - [Result] laporan T1 siap dirender
 * - [Error] kode machine-readable + pesan user-readable (tidak pernah crash)
 */
sealed interface RustifyUiState {
    data object Idle : RustifyUiState
    data object Loading : RustifyUiState
    data class Result(val report: ApkReport) : RustifyUiState
    data class Error(val code: String, val message: String) : RustifyUiState
}
