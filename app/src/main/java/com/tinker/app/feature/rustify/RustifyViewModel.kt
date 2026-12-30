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
import com.tinker.app.data.apk.BlueprintBridge
import com.tinker.app.data.apk.BlueprintResult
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
    private val blueprintBridge: BlueprintBridge = BlueprintBridge,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val _uiState = MutableStateFlow<RustifyUiState>(RustifyUiState.Idle)
    val uiState: StateFlow<RustifyUiState> = _uiState.asStateFlow()

    // ── Rustify T2 (rev E): pilihan class + blueprint ────────────────────────

    /** Class terpilih (key = descriptor `Lcom/foo/Bar;`). */
    private val _selectedClasses = MutableStateFlow<Set<String>>(emptySet())
    val selectedClasses: StateFlow<Set<String>> = _selectedClasses.asStateFlow()

    private val _blueprintState = MutableStateFlow<BlueprintState>(BlueprintState.Idle)
    val blueprintState: StateFlow<BlueprintState> = _blueprintState.asStateFlow()

    /** Path APK yang masih ada di cache (dihapus saat reset / APK baru). */
    private var cachedApkPath: String? = null

    /** Toggle satu class; false bila menambah melebihi [MAX_SELECTED_CLASSES]. */
    fun toggleClass(key: String): Boolean {
        val current = _selectedClasses.value
        return if (key in current) {
            _selectedClasses.value = current - key
            true
        } else if (current.size >= MAX_SELECTED_CLASSES) {
            false
        } else {
            _selectedClasses.value = current + key
            true
        }
    }

    /** Pilih semua class app (dibatasi [MAX_SELECTED_CLASSES]). */
    fun selectAllAppClasses(descriptors: List<String>) {
        _selectedClasses.value = descriptors.take(MAX_SELECTED_CLASSES).toSet()
    }

    fun clearSelection() {
        _selectedClasses.value = emptySet()
    }

    /** Reset state blueprint (ganti APK / keluar layar). */
    fun resetBlueprint() {
        _blueprintState.value = BlueprintState.Idle
        _selectedClasses.value = emptySet()
    }

    /** Generate blueprint ZIP dari APK cache + pilihan user (Dispatchers.Default). */
    fun generateBlueprint() {
        val path = cachedApkPath
        if (path == null) {
            _blueprintState.value = BlueprintState.Error(
                code = "invalid_apk",
                message = "APK tidak ada di cache — pilih ulang APK untuk generate blueprint.",
            )
            return
        }
        val csv = BlueprintBridge.buildCsv(_selectedClasses.value)
        _blueprintState.value = BlueprintState.Generating
        viewModelScope.launch {
            val result = withContext(defaultDispatcher) { blueprintBridge.generate(path, csv) }
            when (result) {
                is BlueprintResult.Success -> {
                    TinkerLog.i(
                        "Rustify",
                        "Blueprint siap: class=${result.summary.classesIncluded} " +
                            "method=${result.summary.methodsStubbed} files=${result.summary.files.size}",
                    )
                    _blueprintState.value = BlueprintState.Ready(result.summary)
                }
                is BlueprintResult.Error -> {
                    TinkerLog.e("Rustify", "Blueprint gagal: ${result.code} — ${result.message}")
                    _blueprintState.value = BlueprintState.Error(
                        code = result.code,
                        message = result.message,
                        detailJson = RustifyErrorDetail.build(
                            code = result.code,
                            message = result.message,
                            detail = result.detail,
                            location = result.location,
                            fileName = (_uiState.value as? RustifyUiState.Result)?.report?.fileName,
                            cachePath = path,
                            stage = RustifyErrorDetail.STAGE_GENERATE,
                        ),
                    )
                }
            }
        }
    }

    /** Salin ZIP blueprint ke URI SAF; hapus cache zip setelah selesai. */
    fun saveBlueprintZip(uri: android.net.Uri, context: Context, onDone: (Boolean) -> Unit) {
        val summary = (_blueprintState.value as? BlueprintState.Ready)?.summary ?: run {
            onDone(false)
            return
        }
        val zipPath = summary.zipPath
        viewModelScope.launch(ioDispatcher) {
            val result = ApkPicker.writeFile(context, uri, java.io.File(zipPath))
            // Cache zip hanya tempat lewat — dihapus sukses/gagal.
            ApkPicker.deleteCached(zipPath)
            onDone(result.isSuccess)
        }
    }

    /** Dipanggil setelah SAF picker mengembalikan URI APK. */
    fun onApkPicked(uri: Uri, context: Context) {
        _uiState.value = RustifyUiState.Loading
        viewModelScope.launch {
            val displayName = ApkPicker.displayName(context, uri)
            TinkerLog.i("Rustify", "Pilih APK: ${displayName ?: "apk"}")
            // APK baru: reset pilihan + blueprint lama.
            _selectedClasses.value = emptySet()
            _blueprintState.value = BlueprintState.Idle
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
                        _uiState.value = RustifyUiState.Result(result.report, path)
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
                // rev E: APK TETAP di cache — dipakai T2 generateBlueprint.
                // Bersih-bersih tetap jalan saat APK berikutnya dipilih
                // (ApkPicker.copyToInternalCache → cleanupCache).
                cachedApkPath = path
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
        cachedApkPath?.let { ApkPicker.deleteCached(it) }
        cachedApkPath = null
        _blueprintState.value = BlueprintState.Idle
        _selectedClasses.value = emptySet()
        _uiState.value = RustifyUiState.Idle
    }

    companion object {
        /** Batas class per generate (kontrak T2 Rust `MAX_SELECTED_CLASSES`). */
        const val MAX_SELECTED_CLASSES = 50

        fun factory(): ViewModelProvider.Factory = viewModelFactory {
            initializer { RustifyViewModel() }
        }
    }
}
