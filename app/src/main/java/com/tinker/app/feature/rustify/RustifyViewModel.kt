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
import com.tinker.app.domain.model.AppClassCandidate
import com.tinker.app.domain.model.ApkReport
import com.tinker.app.domain.model.isDexDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Logika Rustify T1 + T2 (rev E, hotfix E.1):
 * - salin URI SAF ke cache internal (Dispatchers.IO)
 * - panggil JNI analyzeApk (Dispatchers.Default)
 * - petakan ke [RustifyUiState]; error eksplisit, tidak ditelan.
 * - seleksi class → `selectedClasses` (descriptor kanonik) → generateBlueprint.
 *
 * Rev E.1: `cachedApkPath` adalah satu-satunya sumber kebenaran "APK siap
 * di-scaffold". Laporan yang dipulihkan dari cache TIDAK boleh menimpa state
 * live dan hanya ditampilkan bila salinan APK-nya masih ada.
 */
class RustifyViewModel(
    private val analyzer: ApkAnalyzerBridge = ApkAnalyzerBridge,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Bisa diganti di unit test JVM untuk memeriksa CSV yang dikirim ke JNI. */
    private val generateBlueprintFn: (apkPath: String, classesCsv: String) -> BlueprintResult =
        BlueprintBridge::generate,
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
    @Volatile
    private var cachedApkPath: String? = null

    /** Job generate yang sedang berjalan (dibatalkan saat pilihan/APK berubah). */
    private var blueprintJob: Job? = null

    /** Token anti-stale: hasil generate lama tidak boleh menimpa state baru. */
    private var generateToken: Long = 0L

    /** Job salin+analisis APK yang sedang berjalan. */
    private var pickJob: Job? = null
    private var pickSeq: Long = 0L
    @Volatile
    private var pickInFlight: Boolean = false

    /** Toggle satu class; false bila key tidak valid atau menambah melebihi [MAX_SELECTED_CLASSES]. */
    fun toggleClass(key: String): Boolean {
        val descriptor = key.trim()
        if (!isDexDescriptor(descriptor)) return false
        val current = _selectedClasses.value
        return if (descriptor in current) {
            updateSelection(current - descriptor)
            true
        } else if (current.size >= MAX_SELECTED_CLASSES) {
            false
        } else {
            updateSelection(current + descriptor)
            true
        }
    }

    /**
     * Pilih maks [MAX_SELECTED_CLASSES] class app non-framework secara
     * deterministik (urutan laporan: method terbanyak → nama). Framework dan
     * descriptor tidak valid disaring dulu.
     */
    fun selectAllAppClasses(appClasses: List<AppClassCandidate>) {
        val chosen = appClasses.asSequence()
            .filter { it.selectable }
            .map { it.selectionKey }
            .filter { isDexDescriptor(it) }
            .distinct()
            .take(MAX_SELECTED_CLASSES)
            .toSet()
        updateSelection(chosen)
    }

    /** "Batalkan pilihan": kosongkan pilihan + reset blueprint; APK & laporan tetap. */
    fun clearSelection() {
        cancelGenerating()
        _selectedClasses.value = emptySet()
        _blueprintState.value = BlueprintState.Idle
    }

    /** Tutup kartu hasil/error blueprint; pilihan user dipertahankan. */
    fun dismissBlueprint() {
        if (_blueprintState.value == BlueprintState.Generating) return
        _blueprintState.value = BlueprintState.Idle
    }

    /** Reset state blueprint + pilihan (kompatibilitas rev E). */
    fun resetBlueprint() = clearSelection()

    private fun updateSelection(newSelection: Set<String>) {
        if (newSelection == _selectedClasses.value) return
        cancelGenerating()
        _selectedClasses.value = newSelection
        // Pilihan berubah → blueprint lama tidak lagi mewakili pilihan.
        if (_blueprintState.value != BlueprintState.Idle) {
            _blueprintState.value = BlueprintState.Idle
        }
    }

    private fun cancelGenerating() {
        generateToken += 1
        blueprintJob?.cancel()
        blueprintJob = null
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
        val selection = _selectedClasses.value
        if (selection.isEmpty()) {
            _blueprintState.value = BlueprintState.Error(
                code = "no_selection",
                message = "Belum ada class yang dipilih — centang minimal satu class app.",
            )
            return
        }
        // CSV = descriptor yang sama persis dengan isi selectedClasses.
        val csv = BlueprintBridge.buildCsv(selection)
        blueprintJob?.cancel()
        val token = ++generateToken
        _blueprintState.value = BlueprintState.Generating
        blueprintJob = viewModelScope.launch {
            try {
                val result = withContext(defaultDispatcher) { generateBlueprintFn(path, csv) }
                if (token != generateToken) return@launch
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
            } catch (ce: CancellationException) {
                if (token == generateToken && _blueprintState.value == BlueprintState.Generating) {
                    _blueprintState.value = BlueprintState.Idle
                }
                throw ce
            } catch (t: Throwable) {
                if (token == generateToken) {
                    TinkerLog.e("Rustify", "Generate blueprint exception: ${t.javaClass.simpleName}")
                    _blueprintState.value = BlueprintState.Error(
                        code = "panic",
                        message = "Generate blueprint gagal: ${t.message ?: t.javaClass.simpleName}",
                        detailJson = RustifyErrorDetail.build(
                            code = "panic",
                            message = t.message ?: "exception",
                            detail = t.javaClass.name,
                            fileName = (_uiState.value as? RustifyUiState.Result)?.report?.fileName,
                            cachePath = path,
                            stage = RustifyErrorDetail.STAGE_GENERATE,
                        ),
                    )
                }
            } finally {
                // Jangan pernah nyangkut di Generating bila native melempar
                // exception atau hasil tidak sempat diterapkan.
                if (token == generateToken && _blueprintState.value == BlueprintState.Generating) {
                    _blueprintState.value = BlueprintState.Error(
                        code = "generate_failed",
                        message = "Generate blueprint tidak selesai — coba lagi.",
                    )
                }
            }
        }
    }

    /**
     * Salin ZIP blueprint ke URI SAF. Cache zip dihapus HANYA saat sukses
     * supaya kegagalan simpan bisa langsung dicoba ulang (rev E.1).
     */
    fun saveBlueprintZip(uri: Uri, context: Context, onDone: (Boolean) -> Unit) {
        val summary = (_blueprintState.value as? BlueprintState.Ready)?.summary ?: run {
            onDone(false)
            return
        }
        val zipPath = summary.zipPath
        viewModelScope.launch(ioDispatcher) {
            val result = ApkPicker.writeFile(context, uri, File(zipPath))
            if (result.isSuccess) ApkPicker.deleteCached(zipPath)
            onDone(result.isSuccess)
        }
    }

    /** Dipanggil setelah SAF picker mengembalikan URI APK. */
    fun onApkPicked(uri: Uri, context: Context) {
        // APK baru: batalkan pekerjaan lama, reset pilihan + blueprint + cache path.
        val seq = ++pickSeq
        pickJob?.cancel()
        pickInFlight = true
        cancelGenerating()
        _selectedClasses.value = emptySet()
        _blueprintState.value = BlueprintState.Idle
        cachedApkPath = null
        _uiState.value = RustifyUiState.Loading
        pickJob = viewModelScope.launch {
            try {
                val displayName = ApkPicker.displayName(context, uri)
                TinkerLog.i("Rustify", "Pilih APK: ${displayName ?: "apk"}")
                // Laporan lama tidak berlaku untuk APK baru.
                deleteCachedReportBestEffort(context)
                val copied = ApkPicker.copyToInternalCache(context, uri)
                val path = copied.getOrElse { err ->
                    // copy_failed: SecurityException / IOException / ukuran 0 —
                    // bukan panic, dan cache tidak boleh menyisakan file setengah jadi.
                    val reason = err.message ?: err.javaClass.simpleName
                    TinkerLog.e("Rustify", "Gagal salin APK: $reason")
                    if (seq == pickSeq) {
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
                    }
                    return@launch
                }
                if (seq != pickSeq) {
                    ApkPicker.deleteCached(path)
                    return@launch
                }

                val cacheSize = runCatching { File(path).length() }.getOrDefault(0L)
                try {
                    TinkerLog.i("Rustify", "Mulai analisis: ${displayName ?: "apk"} (${cacheSize} B)")
                    val startedAt = System.nanoTime()
                    val result = withContext(defaultDispatcher) { analyzer.analyze(path) }
                    if (seq != pickSeq) {
                        ApkPicker.deleteCached(path)
                        return@launch
                    }
                    val durationMs = (System.nanoTime() - startedAt) / 1_000_000.0
                    when (result) {
                        is AnalyzeResult.Success -> {
                            TinkerLog.i(
                                "Rustify",
                                "Analisis sukses: ${result.report.fileName} dex=${result.report.dexCount} " +
                                    "class=${result.report.classCount} dalam ${"%.1f".format(java.util.Locale.US, durationMs)} ms",
                            )
                            cacheReport(context, result.report.rawJson)
                            onAnalysisSuccess(result.report, path)
                        }
                        is AnalyzeResult.Error -> {
                            TinkerLog.e(
                                "Rustify",
                                "Analisis gagal: ${result.code} — ${result.message} " +
                                    "(${"%.1f".format(java.util.Locale.US, durationMs)} ms)",
                            )
                            // Analysis gagal: salinan APK tidak berguna untuk T2.
                            ApkPicker.deleteCached(path)
                            cachedApkPath = null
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
                } catch (ce: CancellationException) {
                    ApkPicker.deleteCached(path)
                    throw ce
                } catch (t: Throwable) {
                    TinkerLog.e("Rustify", "Analisis exception: ${t.javaClass.simpleName}")
                    ApkPicker.deleteCached(path)
                    cachedApkPath = null
                    if (seq == pickSeq) {
                        _uiState.value = RustifyUiState.Error(
                            code = "panic",
                            message = "Analisis gagal: ${t.message ?: t.javaClass.simpleName}",
                            detailJson = RustifyErrorDetail.build(
                                code = "panic",
                                message = t.message ?: "exception",
                                detail = t.javaClass.name,
                                fileName = displayName,
                                fileSizeBytes = cacheSize,
                                cachePath = path,
                                stage = RustifyErrorDetail.STAGE_ANALYZE,
                            ),
                        )
                    }
                }
            } finally {
                if (seq == pickSeq) pickInFlight = false
            }
        }
    }

    /**
     * State [RustifyUiState.Result] + path APK cache diisi bersamaan — dipakai
     * jalur [onApkPicked] dan [restoreCachedReport] supaya tombol Scaffold
     * tidak pernah melihat laporan tanpa APK.
     */
    internal fun onAnalysisSuccess(report: ApkReport, cachedPath: String) {
        cachedApkPath = cachedPath
        _uiState.value = RustifyUiState.Result(report, cachedPath)
    }

    /** Tulis ulang pilihan/analisis terakhir ke file cache ringan (opsional). */
    private fun cacheReport(context: Context, rawJson: String) {
        if (rawJson.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            runCatching {
                File(context.filesDir, REPORT_CACHE_NAME).writeText(rawJson)
            }
        }
    }

    private fun deleteCachedReportBestEffort(context: Context) {
        runCatching { File(context.filesDir, REPORT_CACHE_NAME).delete() }
    }

    /**
     * Guard rev E.1: pemulihan laporan cache hanya boleh saat state benar-benar
     * Idle — tidak ada laporan live, tidak ada APK cache terpasang, dan tidak
     * ada pick yang sedang berjalan. Mencegah laporan lama menimpa state live
     * (yang dulu menghapus `cachedApkPath` → tombol Scaffold mati permanen).
     */
    internal fun shouldRestoreReport(): Boolean =
        _uiState.value is RustifyUiState.Idle && cachedApkPath == null && !pickInFlight

    /**
     * Pulihkan laporan terakhir dari cache saat layar dibuka (best-effort).
     *
     * Rev E.1: hanya jalan bila state masih [RustifyUiState.Idle], tidak ada
     * pick yang sedang berjalan, dan salinan APK-nya MASIH ADA di cache.
     * Laporan tanpa APK tidak bisa di-scaffold → jangan ditampilkan (cegah
     * tombol "Scaffold Rust" mati permanen).
     */
    fun restoreCachedReport(context: Context) {
        if (!shouldRestoreReport()) return
        viewModelScope.launch(ioDispatcher) {
            runCatching {
                if (!shouldRestoreReport()) return@runCatching
                val file = File(context.filesDir, REPORT_CACHE_NAME)
                if (!file.isFile) return@runCatching
                val apkPath = ApkPicker.findLatestCachedApk(context) ?: return@runCatching
                val parsed = analyzer.parse(file.readText())
                if (parsed is AnalyzeResult.Success && shouldRestoreReport()) {
                    TinkerLog.i("Rustify", "Pulihkan laporan terakhir: ${parsed.report.fileName}")
                    onAnalysisSuccess(parsed.report, apkPath)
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

    /**
     * Reset penuh ("Ganti APK" / back saat laporan tampil): hentikan kerja
     * berjalan, hapus APK cache + zip blueprint + laporan cache, kosongkan
     * pilihan + blueprint, kembali ke [RustifyUiState.Idle] (tombol "Pilih APK").
     */
    fun reset(context: Context? = null) {
        pickSeq += 1
        pickJob?.cancel()
        pickJob = null
        pickInFlight = false
        cancelGenerating()
        cachedApkPath?.let { ApkPicker.deleteCached(it) }
        cachedApkPath = null
        if (context != null) {
            // Semua isi cacheDir/rustify: picked-*.apk + blueprint-*.zip.
            ApkPicker.cleanupCache(context)
            deleteCachedReportBestEffort(context)
        } else {
            (_blueprintState.value as? BlueprintState.Ready)?.summary?.zipPath?.let { ApkPicker.deleteCached(it) }
        }
        _blueprintState.value = BlueprintState.Idle
        _selectedClasses.value = emptySet()
        _uiState.value = RustifyUiState.Idle
    }

    companion object {
        /** Batas class per generate (kontrak T2 Rust `MAX_SELECTED_CLASSES`). */
        const val MAX_SELECTED_CLASSES = 50

        /** Nama berkas laporan T1 terakhir di `filesDir`. */
        internal const val REPORT_CACHE_NAME = "rustify-last-report.json"

        fun factory(): ViewModelProvider.Factory = viewModelFactory {
            initializer { RustifyViewModel() }
        }
    }
}
