package com.tinker.app.feature.submodule

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.tinker.app.core.log.TinkerLog
import com.tinker.app.data.submodule.AbiScan
import com.tinker.app.data.submodule.AndroidSubmoduleEnv
import com.tinker.app.data.submodule.CachedApk
import com.tinker.app.data.submodule.InsertResult
import com.tinker.app.data.submodule.ModuleCatalog
import com.tinker.app.data.submodule.ModuleInfo
import com.tinker.app.data.submodule.ModuleSigner
import com.tinker.app.data.submodule.SignResult
import com.tinker.app.data.submodule.SubmoduleApk
import com.tinker.app.data.submodule.SubmoduleBridge
import com.tinker.app.data.submodule.SubmoduleEnv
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
 * Logika layar Submodul Rust (rev F):
 *
 * 1. Pilih APK target via SAF → salin ke `cacheDir/submodule/picked-<ts>.apk`
 *    (pola [SubmoduleApk]) → scan ABI ringan (Kotlin `java.util.zip`).
 * 2. Pilih modul Rust prebuilt dari katalog assets (`opt`, arm64-v8a).
 * 3. "Sisipkan Modul": berkas modul (`.so` + `module.json`) disalin ke cache →
 *    JNI `insertModuleUnsigned` (Rust) menghasilkan `unsigned-<ts>.apk` →
 *    [ModuleSigner] menandatangani ulang (v1 + v2, kunci personal) →
 *    `signed-<ts>.apk` → [SubmoduleUiState.Done].
 * 4. "Simpan APK (.apk)": salin signed ke URI SAF; berkas cache dihapus di
 *    `finally` (berhasil maupun gagal).
 *
 * Semua dependensi Android diinjeksi lewat konstruktor supaya bisa diuji di
 * JVM dengan [SubmoduleEnv] palsu.
 */
class SubmoduleViewModel(
    private val env: SubmoduleEnv,
    /** Salin URI SAF (string) pilihan user ke cache; default di factory = [SubmoduleApk.copyApkToCache]. */
    private val copyFn: suspend (String) -> Result<CachedApk>,
    /** Tulis berkas signed ke URI SAF (string); default di factory = [SubmoduleApk.writeToUri]. */
    private val saveFn: suspend (File, String) -> Result<Unit>,
    private val insertFn: (apkPath: String, moduleId: String, moduleSoPath: String, moduleJsonPath: String) -> InsertResult =
        SubmoduleBridge::insert,
    private val signFn: (unsignedPath: String, keystoreBytes: ByteArray) -> SignResult =
        { path, keystore -> ModuleSigner.sign(path, keystore) },
    private val scanFn: (apkPath: String) -> AbiScan = SubmoduleApk::scanAbis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private val _uiState = MutableStateFlow<SubmoduleUiState>(SubmoduleUiState.Idle)
    val uiState: StateFlow<SubmoduleUiState> = _uiState.asStateFlow()

    private val _apkState = MutableStateFlow<TargetApkState>(TargetApkState.None)
    val apkState: StateFlow<TargetApkState> = _apkState.asStateFlow()

    private val _modules = MutableStateFlow<List<ModuleInfo>>(emptyList())
    val modules: StateFlow<List<ModuleInfo>> = _modules.asStateFlow()

    private val _selectedModuleId = MutableStateFlow<String?>(null)
    val selectedModuleId: StateFlow<String?> = _selectedModuleId.asStateFlow()

    private var pickJob: Job? = null
    private var pickSeq: Long = 0L

    private var insertJob: Job? = null
    private var insertToken: Long = 0L

    private var saveToken: Long = 0L

    init {
        loadModules()
    }

    /** Baca katalog modul dari assets lewat [env] (deterministik, urut id). */
    private fun loadModules() {
        viewModelScope.launch(ioDispatcher) {
            val loaded = try {
                ModuleCatalog.list(env)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                TinkerLog.e("Submodule", "Katalog modul gagal dibaca: ${t.message}")
                emptyList()
            }
            _modules.value = loaded
            if (loaded.isEmpty()) {
                TinkerLog.w("Submodule", "Tidak ada modul Rust di assets/modules")
            }
        }
    }

    /**
     * URI APK target dari SAF (string `content://...`). State hasil/error lama
     * di-reset ke [SubmoduleUiState.Idle], pilihan modul dikosongkan, APK lama
     * (dan seluruh isi folder kerja) diganti salinan baru lewat [copyFn].
     * Diabaikan saat [SubmoduleUiState.Inserting].
     */
    fun onApkPicked(uri: String) {
        if (_uiState.value is SubmoduleUiState.Inserting) return
        pickSeq += 1
        val seq = pickSeq
        pickJob?.cancel()
        _uiState.value = SubmoduleUiState.Idle
        _selectedModuleId.value = null
        _apkState.value = TargetApkState.Copying
        pickJob = viewModelScope.launch {
            try {
                val copied = copyFn(uri)
                if (seq != pickSeq) return@launch
                val cached = copied.getOrElse { t ->
                    if (t is CancellationException) throw t
                    TinkerLog.e("Submodule", "Salin APK gagal: ${t.message ?: t.javaClass.simpleName}")
                    _apkState.value = TargetApkState.CopyFailed(t.message ?: t.javaClass.simpleName)
                    return@launch
                }
                val scan = withContext(ioDispatcher) { scanFn(cached.cachePath) }
                if (seq != pickSeq) return@launch
                _apkState.value = TargetApkState.Ready(cached, scan)
                val scanInfo = when (scan) {
                    is AbiScan.Ok -> "abi=${scan.abis.ifEmpty { listOf("none") }.joinToString("+")} supported=${scan.supported}"
                    is AbiScan.Invalid -> "zip invalid: ${scan.detail}"
                }
                TinkerLog.i("Submodule", "APK target siap: ${cached.displayName} ${cached.sizeBytes}B $scanInfo")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (seq == pickSeq) {
                    _apkState.value = TargetApkState.CopyFailed(t.message ?: t.javaClass.simpleName)
                }
            }
        }
    }

    /**
     * Pilih modul dari katalog; `false` bila phase bukan [SubmoduleUiState.Idle]
     * (sedang menyisipkan / hasil / error) atau id tidak ada di katalog.
     */
    fun selectModule(id: String): Boolean {
        if (_uiState.value !is SubmoduleUiState.Idle) return false
        if (_modules.value.none { it.id == id }) return false
        _selectedModuleId.value = id
        return true
    }

    /**
     * Pipeline "Sisipkan Modul": materialisasi berkas modul → JNI insert →
     * re-sign → verifikasi. Tidak melakukan apa-apa bila [canInsert] false.
     */
    fun insert() {
        val apk = _apkState.value as? TargetApkState.Ready ?: return
        val moduleId = _selectedModuleId.value
        if (!canInsert(apk, moduleId, _modules.value, _uiState.value)) return
        val module = _modules.value.firstOrNull { it.id == moduleId } ?: return
        val token = ++insertToken
        insertJob?.cancel()
        _uiState.value = SubmoduleUiState.Inserting
        insertJob = viewModelScope.launch {
            try {
                val outcome = withContext(ioDispatcher) { runInsert(apk, module) }
                if (token != insertToken) return@launch
                _uiState.value = outcome
                when (outcome) {
                    is SubmoduleUiState.Done -> TinkerLog.i(
                        "Submodule",
                        "Modul ${outcome.result.moduleId} tersisip + re-sign: " +
                            "${outcome.result.inputBytes}B → ${outcome.result.outputBytes}B " +
                            "v1=${outcome.result.verifiedV1} v2=${outcome.result.verifiedV2} " +
                            "warnings=${outcome.result.warnings.joinToString("+")}",
                    )
                    is SubmoduleUiState.Failed -> TinkerLog.e(
                        "Submodule",
                        "Sisip modul gagal: ${outcome.code} — ${outcome.message}",
                    )
                    else -> Unit
                }
            } catch (ce: CancellationException) {
                if (token == insertToken && _uiState.value == SubmoduleUiState.Inserting) {
                    _uiState.value = SubmoduleUiState.Idle
                }
                throw ce
            } catch (t: Throwable) {
                if (token == insertToken) {
                    TinkerLog.e("Submodule", "Sisip modul exception: ${t.javaClass.simpleName}")
                    _uiState.value = SubmoduleUiState.Failed(
                        code = "panic",
                        message = "Sisip modul gagal: ${t.message ?: t.javaClass.simpleName}",
                        detailJson = SubmoduleErrorDetail.build(
                            code = "panic",
                            message = t.message ?: "exception",
                            detail = t.javaClass.name,
                            stage = SubmoduleErrorDetail.STAGE_INSERT,
                            fileName = apk.apk.displayName,
                            cachePath = apk.apk.cachePath,
                            moduleId = module.id,
                            inputBytes = apk.apk.sizeBytes,
                        ),
                    )
                }
            }
        }
    }

    /** Dijalankan di [ioDispatcher]; tidak pernah melempar kecuali pembatalan. */
    private fun runInsert(apk: TargetApkState.Ready, module: ModuleInfo): SubmoduleUiState {
        val apkPath = apk.apk.cachePath
        val fileName = apk.apk.displayName
        val dir = env.cacheDir
        if (!dir.isDirectory && !dir.mkdirs()) {
            return SubmoduleUiState.Failed(
                code = "io_error",
                message = "Folder cache modul tidak bisa dibuat.",
                detailJson = SubmoduleErrorDetail.build(
                    code = "io_error",
                    message = "Folder cache modul tidak bisa dibuat.",
                    detail = dir.absolutePath,
                    stage = SubmoduleErrorDetail.STAGE_INSERT,
                    fileName = fileName,
                    cachePath = apkPath,
                    moduleId = module.id,
                ),
            )
        }
        val keystore = env.readAsset(ModuleSigner.KEYSTORE_ASSET)
            ?: return signFailed(
                message = "Keystore penanda tangan tidak ada di aplikasi.",
                detail = "asset tidak ditemukan: ${ModuleSigner.KEYSTORE_ASSET}",
                apk = apk,
                module = module,
            )
        val soBytes = env.readAsset(module.soAssetPath)
            ?: return SubmoduleUiState.Failed(
                code = "module_missing",
                message = "Berkas modul ${module.id} tidak ada di aplikasi (${module.soAssetPath}).",
                detailJson = SubmoduleErrorDetail.build(
                    code = "module_missing",
                    message = "Berkas .so modul tidak ditemukan di assets.",
                    detail = module.soAssetPath,
                    stage = SubmoduleErrorDetail.STAGE_INSERT,
                    fileName = fileName,
                    cachePath = apkPath,
                    moduleId = module.id,
                    inputBytes = apk.apk.sizeBytes,
                ),
            )
        val jsonBytes = env.readAsset(module.jsonAssetPath)
            ?: return SubmoduleUiState.Failed(
                code = "module_missing",
                message = "Metadata modul ${module.id} tidak ada di aplikasi (${module.jsonAssetPath}).",
                detailJson = SubmoduleErrorDetail.build(
                    code = "module_missing",
                    message = "module.json modul tidak ditemukan di assets.",
                    detail = module.jsonAssetPath,
                    stage = SubmoduleErrorDetail.STAGE_INSERT,
                    fileName = fileName,
                    cachePath = apkPath,
                    moduleId = module.id,
                    inputBytes = apk.apk.sizeBytes,
                ),
            )
        val soFile = File(dir, "module-${module.id}.so")
        val jsonFile = File(dir, "module-${module.id}.json")
        try {
            soFile.writeBytes(soBytes)
            jsonFile.writeBytes(jsonBytes)
        } catch (t: Throwable) {
            return SubmoduleUiState.Failed(
                code = "io_error",
                message = "Gagal menyalin berkas modul ke cache.",
                detailJson = SubmoduleErrorDetail.build(
                    code = "io_error",
                    message = "Gagal menyalin berkas modul ke cache.",
                    detail = "${t.javaClass.simpleName}: ${t.message}",
                    stage = SubmoduleErrorDetail.STAGE_INSERT,
                    fileName = fileName,
                    cachePath = apkPath,
                    moduleId = module.id,
                    inputBytes = apk.apk.sizeBytes,
                ),
            )
        }

        val inserted = try {
            insertFn(apkPath, module.id, soFile.absolutePath, jsonFile.absolutePath)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return SubmoduleUiState.Failed(
                code = "panic",
                message = "Sisip modul gagal: ${t.message ?: t.javaClass.simpleName}",
                detailJson = SubmoduleErrorDetail.build(
                    code = "panic",
                    message = t.message ?: "exception",
                    detail = t.javaClass.name,
                    stage = SubmoduleErrorDetail.STAGE_INSERT,
                    fileName = fileName,
                    cachePath = apkPath,
                    moduleId = module.id,
                    inputBytes = apk.apk.sizeBytes,
                ),
            )
        }
        val summary = when (inserted) {
            is InsertResult.Error -> return SubmoduleUiState.Failed(
                code = inserted.code,
                message = inserted.message,
                detailJson = SubmoduleErrorDetail.build(
                    code = inserted.code,
                    message = inserted.message,
                    detail = inserted.detail,
                    location = inserted.location,
                    stage = SubmoduleErrorDetail.STAGE_INSERT,
                    fileName = fileName,
                    cachePath = apkPath,
                    moduleId = module.id,
                    inputBytes = apk.apk.sizeBytes,
                ),
            )
            is InsertResult.Success -> inserted.summary
        }

        val unsigned = File(summary.unsignedPath)
        val signed = try {
            signFn(summary.unsignedPath, keystore)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SignResult.Error(
                message = "Signing APK gagal: ${t.message ?: t.javaClass.simpleName}",
                detail = "${t.javaClass.name}: ${t.message}",
            )
        }
        // APK unsigned antara tidak pernah disimpan / ditampilkan.
        runCatching { unsigned.delete() }
        return when (signed) {
            is SignResult.Error -> SubmoduleUiState.Failed(
                code = "sign_failed",
                message = signed.message,
                detailJson = SubmoduleErrorDetail.build(
                    code = "sign_failed",
                    message = signed.message,
                    detail = signed.detail,
                    stage = SubmoduleErrorDetail.STAGE_SIGN,
                    fileName = fileName,
                    cachePath = summary.unsignedPath,
                    moduleId = module.id,
                    inputBytes = summary.inputBytes,
                    outputBytes = summary.outputBytes,
                    warnings = summary.warnings,
                ),
            )
            is SignResult.Success -> SubmoduleUiState.Done(
                SubmoduleResult(
                    signedPath = signed.signedPath,
                    sourceName = fileName,
                    moduleId = module.id,
                    moduleName = module.name,
                    moduleVersion = module.version,
                    abi = summary.abi.ifEmpty { module.abi },
                    inputBytes = summary.inputBytes,
                    outputBytes = signed.signedBytes,
                    signingKeyLabel = ModuleSigner.SIGNING_KEY_LABEL,
                    warnings = summary.warnings,
                    verifiedV1 = signed.verifiedV1,
                    verifiedV2 = signed.verifiedV2,
                ),
            )
        }
    }

    private fun signFailed(
        message: String,
        detail: String?,
        apk: TargetApkState.Ready,
        module: ModuleInfo,
    ): SubmoduleUiState.Failed = SubmoduleUiState.Failed(
        code = "sign_failed",
        message = message,
        detailJson = SubmoduleErrorDetail.build(
            code = "sign_failed",
            message = message,
            detail = detail,
            stage = SubmoduleErrorDetail.STAGE_SIGN,
            fileName = apk.apk.displayName,
            cachePath = apk.apk.cachePath,
            moduleId = module.id,
            inputBytes = apk.apk.sizeBytes,
        ),
    )

    /** Nama berkas saran untuk SAF CreateDocument pada state [SubmoduleUiState.Done]. */
    fun suggestedSaveName(): String {
        val done = _uiState.value as? SubmoduleUiState.Done
            ?: return SubmoduleApk.suggestedSaveName("app", nowMs())
        return SubmoduleApk.suggestedSaveName(done.result.sourceName, nowMs())
    }

    /**
     * Simpan APK hasil ke URI dari ACTION_CREATE_DOCUMENT. Salinan cache
     * (`signed-<ts>.apk`) dihapus di `finally` — berhasil maupun gagal —
     * sehingga tombol simpan hanya bisa dipakai sekali per hasil.
     */
    fun saveResult(uri: String) {
        val done = _uiState.value as? SubmoduleUiState.Done ?: return
        if (done.save != SaveState.Idle) return
        val token = ++saveToken
        val file = File(done.result.signedPath)
        _uiState.value = done.copy(save = SaveState.Saving)
        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) { saveFn(file, uri) }
                if (token != saveToken) return@launch
                val now = _uiState.value
                if (now is SubmoduleUiState.Done && now.result == done.result) {
                    _uiState.value = now.copy(
                        save = result.fold(
                            onSuccess = { SaveState.Saved },
                            onFailure = { SaveState.Failed(it.message ?: it.javaClass.simpleName) },
                        ),
                    )
                    if (result.isSuccess) {
                        TinkerLog.i("Submodule", "APK tersimpan: ${done.result.outputBytes}B")
                    } else {
                        TinkerLog.e("Submodule", "Simpan APK gagal: ${result.exceptionOrNull()?.message}")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (token == saveToken) {
                    val now = _uiState.value
                    if (now is SubmoduleUiState.Done && now.result == done.result) {
                        _uiState.value = now.copy(save = SaveState.Failed(t.message ?: t.javaClass.simpleName))
                    }
                }
            } finally {
                runCatching { file.delete() }
            }
        }
    }

    /**
     * Reset penuh ("Ganti APK" / back saat hasil/error): hentikan kerja,
     * kosongkan state APK + modul terpilih, hapus seluruh isi folder kerja.
     * Diabaikan saat [SubmoduleUiState.Inserting].
     */
    fun reset() {
        if (_uiState.value is SubmoduleUiState.Inserting) return
        pickSeq += 1
        pickJob?.cancel()
        pickJob = null
        insertToken += 1
        insertJob?.cancel()
        insertJob = null
        saveToken += 1
        _uiState.value = SubmoduleUiState.Idle
        _apkState.value = TargetApkState.None
        _selectedModuleId.value = null
        runCatching { SubmoduleApk.cleanupDir(env.cacheDir) }
    }

    override fun onCleared() {
        pickSeq += 1
        insertToken += 1
        saveToken += 1
        runCatching { SubmoduleApk.cleanupDir(env.cacheDir) }
        super.onCleared()
    }

    companion object {
        /**
         * Factory untuk Compose: mengikat [AndroidSubmoduleEnv], SAF copy, dan
         * SAF save ke `applicationContext`.
         */
        fun factory(context: Context): ViewModelProvider.Factory {
            val appContext = context.applicationContext
            return viewModelFactory {
                initializer {
                    SubmoduleViewModel(
                        env = AndroidSubmoduleEnv(appContext),
                        copyFn = { uri -> SubmoduleApk.copyApkToCache(appContext, Uri.parse(uri)) },
                        saveFn = { file, uri -> SubmoduleApk.writeToUri(appContext, Uri.parse(uri), file) },
                    )
                }
            }
        }
    }
}
