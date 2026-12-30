package com.tinker.app.feature.rustify

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.tinker.app.core.log.TinkerLog
import com.tinker.app.data.apk.AnalyzeResult
import com.tinker.app.data.apk.ApkAnalyzerBridge
import com.tinker.app.data.apk.ApkPicker
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Logika Rustify T1:
 * - salin URI SAF ke cache internal (Dispatchers.IO)
 * - panggil JNI analyzeApk (Dispatchers.Default)
 * - petakan ke [RustifyUiState]; error eksplisit, tidak ditelan.
 */
class RustifyViewModel(
    private val analyzer: ApkAnalyzerBridge = ApkAnalyzerBridge,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val _uiState = MutableStateFlow<RustifyUiState>(RustifyUiState.Idle)
    val uiState: StateFlow<RustifyUiState> = _uiState.asStateFlow()

    /** Dipanggil setelah SAF picker mengembalikan URI APK. */
    fun onApkPicked(uri: Uri, context: Context) {
        _uiState.value = RustifyUiState.Loading
        viewModelScope.launch {
            val displayName = ApkPicker.displayName(context, uri)
            TinkerLog.i("Rustify", "Pilih APK: ${displayName ?: "apk"}")
            val copied = ApkPicker.copyToInternalCache(context, uri)
            val path = copied.getOrElse { err ->
                // copy_failed: SecurityException / IOException / ukuran 0 —
                // bukan panic, dan cache tidak boleh menyisakan file setengah jadi.
                val reason = err.message ?: err.javaClass.simpleName
                TinkerLog.e("Rustify", "Gagal salin APK: $reason")
                _uiState.value = RustifyUiState.Error(
                    code = "copy_failed",
                    message = "Tidak bisa membaca atau menyalin berkas yang dipilih. Coba lagi.",
                    detailJson = RustifyErrorDetail.build(
                        code = "copy_failed",
                        message = reason,
                        detail = err.javaClass.name,
                        fileName = displayName,
                        stage = RustifyErrorDetail.STAGE_COPY,
                    ),
                )
                return@launch
            }

            val cacheSize = runCatching { File(path).length() }.getOrDefault(0L)
            try {
                TinkerLog.i("Rustify", "Mulai analisis: ${displayName ?: "apk"} (${cacheSize} B)")
                val startedAt = System.nanoTime()
                val result = withContext(defaultDispatcher) { analyzer.analyze(path) }
                val durationMs = (System.nanoTime() - startedAt) / 1_000_000.0
                when (result) {
                    is AnalyzeResult.Success -> {
                        TinkerLog.i(
                            "Rustify",
                            "Analisis sukses: ${result.report.fileName} dex=${result.report.dexCount} " +
                                "class=${result.report.classCount} dalam ${"%.1f".format(java.util.Locale.US, durationMs)} ms",
                        )
                        cacheReport(context, result.report.rawJson)
                        _uiState.value = RustifyUiState.Result(result.report)
                    }
                    is AnalyzeResult.Error -> {
                        TinkerLog.e(
                            "Rustify",
                            "Analisis gagal: ${result.code} — ${result.message} " +
                                "(${"%.1f".format(java.util.Locale.US, durationMs)} ms)",
                        )
                        _uiState.value = RustifyUiState.Error(
                            code = result.code,
                            message = result.message,
                            detailJson = RustifyErrorDetail.build(
                                code = result.code,
                                message = result.message,
                                detail = result.detail,
                                location = result.location,
                                context = result.context,
                                fileName = displayName,
                                fileSizeBytes = cacheSize,
                                cachePath = path,
                                stage = RustifyErrorDetail.STAGE_ANALYZE,
                            ),
                        )
                    }
                }
            } finally {
                // Cache internal hanya tempat lewat: jangan menumpuk APK.
                ApkPicker.deleteCached(path)
            }
        }
    }

    /** Tulis ulang pilihan/analisis terakhir ke file cache ringan (opsional). */
    private fun cacheReport(context: Context, rawJson: String) {
        if (rawJson.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            runCatching {
                File(context.filesDir, "rustify-last-report.json").writeText(rawJson)
            }
        }
    }

    /** Pulihkan laporan terakhir dari cache saat layar dibuka (best-effort). */
    fun restoreCachedReport(context: Context) {
        viewModelScope.launch(ioDispatcher) {
            runCatching {
                val file = File(context.filesDir, "rustify-last-report.json")
                if (file.exists()) {
                    val parsed = analyzer.parse(file.readText())
                    if (parsed is AnalyzeResult.Success) {
                        _uiState.value = RustifyUiState.Result(parsed.report)
                    }
                }
            }
        }
    }

    /** Tulis JSON laporan ke URI hasil ACTION_CREATE_DOCUMENT; kembalikan sukses/gagal. */
    fun exportJson(uri: Uri, context: Context, rawJson: String, onDone: (Boolean) -> Unit) {
        viewModelScope.launch(ioDispatcher) {
            val result = ApkPicker.writeJson(context, uri, rawJson)
            onDone(result.isSuccess)
        }
    }

    fun reset() {
        _uiState.value = RustifyUiState.Idle
    }

    companion object {
        fun factory(): ViewModelProvider.Factory = viewModelFactory {
            initializer { RustifyViewModel() }
        }
    }
}
