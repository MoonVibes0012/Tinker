package com.tinker.app.feature.modmenu

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tinker.app.core.log.TinkerLog
import com.tinker.app.core.util.Result
import com.tinker.app.data.inject.HookRule
import com.tinker.app.data.inject.HookRuleKind
import com.tinker.app.data.inject.HookRuleStore
import com.tinker.app.data.inject.HookRules
import com.tinker.app.data.inject.HookValueType
import com.tinker.app.data.inject.InjectMode
import com.tinker.app.data.inject.InjectOutcome
import com.tinker.app.data.inject.ModbridgeInjector
import com.tinker.app.data.inject.SelfDemoPreset
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeJson
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Logika layar Mod Menu (Rev G + Rev G.1):
 * - daftar target terpasang (launcher intent via <queries>) / APK file (SAF);
 * - scan schema Modbridge + signature APK vs cert Tinker;
 * - 3 mode: Auto discover (default), Preset (tersimpan per-target), Custom
 *   (template + editor manual);
 * - gate izin overlay + POST_NOTIFICATIONS (fallback edge handle);
 * - mulai/stop overlay lewat [ModOverlayController];
 * - Rev G.1 "Suntik SDK (paksa)": Mode A Stub Provider / Mode B LSPatch Hook
 *   (editor rules per-target + preset Self-demo + gate API 28+).
 * - Rev G.2: Mode C Dex Patch (Android 8–8.1, API 26–27; eksperimental 28+) —
 *   editor rules yang sama, field_set di-skip + warning.
 *
 * Semua dependensi Android diinjeksi lewat konstruktor supaya bisa diuji JVM.
 */
class ModMenuViewModel(
    private val listInstalled: () -> List<InstalledApp>,
    private val scanInstalled: (String) -> InstalledScan,
    private val scanApk: suspend (String) -> Result<ApkScan>,
    private val deleteApk: (String) -> Unit,
    private val presetStore: ModPresetStore,
    templates: List<ModTemplate>,
    private val permissionGate: ModPermissionGate,
    private val overlay: ModOverlayController,
    private val sdkText: () -> String = { "" },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Rev G.1: simpan rules hook per-target (`modmenu_hookrules_<pkg>.json`). */
    private val hookRuleStore: HookRuleStore? = null,
    /** Rev G.1: orkestrator injeksi (aset → JNI Rust → re-sign p12). */
    private val injector: ModbridgeInjector? = null,
    /** Rev G.1: API level perangkat — gate Mode B LSPatch butuh 28+. */
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    /** Rev G.1: package Tinker sendiri — target self-demo LSPatch (Mode B). */
    private val selfPackage: String = "",
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ModMenuUiState(
            templates = templates,
            overlayPermissionGranted = permissionGate.canDrawOverlays(),
            notificationsRequired = permissionGate.notificationsRequired(),
            notificationsGranted = permissionGate.notificationsGranted(),
            sdkInt = sdkInt,
            selfPackage = selfPackage,
        ),
    )
    val uiState: StateFlow<ModMenuUiState> = _uiState.asStateFlow()

    private val _effects = Channel<ModMenuEffect>(Channel.UNLIMITED)
    val effects: Flow<ModMenuEffect> = _effects.receiveAsFlow()

    init {
        refreshInstalled()
        viewModelScope.launch {
            overlay.running.collect { run ->
                if (run == null && _uiState.value.phase is ModMenuPhase.OverlayRunning) {
                    // Overlay dihentikan dari luar layar (notifikasi Stop / service mati).
                    resetToIdle(notice = "Overlay dihentikan")
                }
            }
        }
    }

    // ── Target ─────────────────────────────────────────────────────────────

    fun refreshInstalled() {
        if (_uiState.value.installedLoading) return
        _uiState.update { it.copy(installedLoading = true) }
        viewModelScope.launch {
            val apps = runCatching { withContext(ioDispatcher) { listInstalled() } }
                .getOrElse { e ->
                    TinkerLog.w("ModMenu", "gagal membaca app terpasang: ${e.message}")
                    emptyList()
                }
            _uiState.update { it.copy(installed = apps, installedLoading = false) }
        }
    }

    fun selectTab(tab: ModTargetTab) {
        _uiState.update { it.copy(tab = tab) }
    }

    fun onInstalledSelected(packageName: String) {
        val app = _uiState.value.installed.firstOrNull { it.packageName == packageName } ?: return
        val oldApk = (_uiState.value.target as? ApkTarget)?.apkPath
        stopRunningOverlaySilently()
        val scan = runCatching { scanInstalled(packageName) }
            .getOrElse { e -> InstalledScan(schema = null, schemaError = e.message ?: "gagal membaca meta-data") }
        val target = InstalledTarget(
            packageName = app.packageName,
            label = app.label,
            versionName = app.versionName,
            versionCode = app.versionCode,
            schema = scan.schema,
            schemaError = scan.schemaError,
            sourceApkPath = scan.sourceApkPath,
            splitApks = scan.splitApks,
        )
        applyPickedTarget(target, oldApk)
    }

    /** Salin APK SAF ke cache lalu scan (dipanggil UI dengan string URI). */
    fun onApkPicked(uri: String) {
        if (_uiState.value.pickingApk) return
        stopRunningOverlaySilently()
        _uiState.update { it.copy(pickingApk = true, notice = null) }
        viewModelScope.launch {
            val oldApk = (_uiState.value.target as? ApkTarget)?.apkPath
            val result = runCatching { scanApk(uri) }
                .getOrElse { e -> Result.Error("Gagal scan APK: ${e.message ?: "error"}") }
            _uiState.update { it.copy(pickingApk = false) }
            when (result) {
                is Result.Success -> {
                    val s = result.data
                    val target = ApkTarget(
                        packageName = s.packageName,
                        label = s.label,
                        versionName = s.versionName,
                        versionCode = s.versionCode,
                        schema = s.schema,
                        schemaError = s.schemaError,
                        signatureMatches = s.signatureMatches,
                        apkPath = s.apkPath,
                    )
                    applyPickedTarget(target, oldApk)
                }
                is Result.Error -> {
                    oldApk?.let { deleteApk(it) }
                    _uiState.update {
                        it.copy(
                            phase = ModMenuPhase.Error(result.message),
                            mode = ModMode.AUTO,
                            presets = emptyList(),
                            selectedPresetName = null,
                            selectedTemplateName = null,
                            templateNote = null,
                            customValues = emptyMap(),
                            computedValues = emptyMap(),
                            starting = false,
                            hookRules = emptyList(),
                            ruleNotice = null,
                            modeNotice = null,
                            inject = InjectUiState.Closed,
                        )
                    }
                    TinkerLog.w("ModMenu", "scan APK gagal: ${result.message}")
                }
            }
        }
    }

    private fun applyPickedTarget(target: ModTarget, oldApkPath: String?) {
        if (oldApkPath != null && oldApkPath != target.apkPath) deleteApk(oldApkPath)
        injectGeneration++ // hasil injeksi target lama yang selesai belakangan diabaikan
        val schema = target.schema
        _uiState.update {
            it.copy(
                phase = ModMenuPhase.Picked(target),
                mode = ModMode.AUTO,
                presets = emptyList(),
                selectedPresetName = null,
                selectedTemplateName = null,
                templateNote = null,
                customValues = emptyMap(),
                computedValues = schema?.defaults() ?: emptyMap(),
                notice = null,
                starting = false,
                hookRules = emptyList(),
                ruleNotice = null,
                modeNotice = null,
                inject = InjectUiState.Closed,
            )
        }
        TinkerLog.i(
            "ModMenu",
            "target dipilih: ${target.packageName} · ${target.bridgeStatus} · ${schema?.toggles?.size ?: 0} toggle",
        )
        loadPresets(target.packageName)
        loadHookRules(target.packageName)
    }

    private fun loadHookRules(packageName: String) {
        val store = hookRuleStore ?: return
        viewModelScope.launch {
            val list = runCatching { store.load(packageName) }.getOrElse { emptyList() }
            mutate { state ->
                if (state.target?.packageName == packageName) state.copy(hookRules = list) else state
            }
        }
    }

    private fun loadPresets(packageName: String) {
        viewModelScope.launch {
            val list = runCatching { presetStore.list(packageName) }.getOrElse { emptyList() }
            mutate { state ->
                if (state.target?.packageName == packageName) state.copy(presets = list) else state
            }
        }
    }

    // ── Mode + nilai ───────────────────────────────────────────────────────

    fun selectMode(mode: ModMode) {
        mutate { state ->
            val schema = state.target?.schema
            val custom = when {
                mode != ModMode.CUSTOM -> state.customValues
                state.customValues.isNotEmpty() || schema == null -> state.customValues
                else -> schema.defaults()
            }
            state.copy(mode = mode, customValues = custom, notice = null)
        }
    }

    fun selectPreset(name: String?) {
        mutate { state ->
            state.copy(selectedPresetName = name, mode = ModMode.PRESET, notice = null)
        }
    }

    fun selectTemplate(name: String) {
        val state = _uiState.value
        val schema = state.target?.schema ?: return
        val template = state.templates.firstOrNull { it.name == name } ?: return
        val match = ModTemplates.match(template, schema)
        mutate {
            it.copy(
                mode = ModMode.CUSTOM,
                selectedTemplateName = name,
                customValues = match.values,
                templateNote = match.note,
                notice = null,
            )
        }
        TinkerLog.i("ModMenu", "template $name → ${match.applied.size}/${template.map.size} toggle")
    }

    /** Override manual satu toggle (editor Custom). Nilai invalid diabaikan. */
    fun setCustomValue(id: String, value: ModValue) {
        val schema = _uiState.value.target?.schema ?: return
        val toggle = schema.toggle(id) ?: return
        if (!toggle.accepts(value)) {
            _uiState.update { it.copy(notice = "Nilai $id tidak valid") }
            return
        }
        mutate { state ->
            state.copy(mode = ModMode.CUSTOM, customValues = state.customValues + (id to value), notice = null)
        }
    }

    fun savePreset(name: String) {
        val state = _uiState.value
        val target = state.target ?: return
        val schema = target.schema ?: return
        val clean = name.trim()
        if (clean.isEmpty()) {
            _uiState.update { it.copy(notice = "Nama preset kosong") }
            return
        }
        if (clean.length > ModPresetStore.MAX_NAME_LENGTH) {
            _uiState.update { it.copy(notice = "Nama preset terlalu panjang (maks ${ModPresetStore.MAX_NAME_LENGTH})") }
            return
        }
        val values = computeValues(state)
        viewModelScope.launch {
            val result = runCatching {
                presetStore.save(target.packageName, target.versionCode, clean, values)
            }
            result.onSuccess { file ->
                mutate { cur ->
                    if (cur.target?.packageName == target.packageName) {
                        cur.copy(presets = file.presets, selectedPresetName = clean, notice = "Preset '$clean' disimpan")
                    } else {
                        cur
                    }
                }
                TinkerLog.i("ModMenu", "preset disimpan: $clean · ${target.packageName} · ${values.size} toggle")
            }.onFailure { e ->
                _uiState.update { it.copy(notice = "Gagal simpan preset: ${e.message ?: "error"}") }
                TinkerLog.w("ModMenu", "gagal simpan preset: ${e.message}")
            }
        }
    }

    fun deletePreset(name: String) {
        val target = _uiState.value.target ?: return
        viewModelScope.launch {
            val file = runCatching { presetStore.delete(target.packageName, name) }.getOrNull() ?: return@launch
            mutate { cur ->
                if (cur.target?.packageName == target.packageName) {
                    cur.copy(
                        presets = file.presets,
                        selectedPresetName = cur.selectedPresetName.takeIf { it != name },
                        notice = "Preset '$name' dihapus",
                    )
                } else {
                    cur
                }
            }
        }
    }

    // ── Izin + overlay ─────────────────────────────────────────────────────

    /** Dipanggil UI saat onResume (kembali dari Settings izin overlay). */
    fun onResume() {
        syncPermissionFlags()
    }

    private fun syncPermissionFlags() {
        _uiState.update {
            it.copy(
                overlayPermissionGranted = permissionGate.canDrawOverlays(),
                notificationsRequired = permissionGate.notificationsRequired(),
                notificationsGranted = permissionGate.notificationsGranted(),
            )
        }
    }

    fun startOverlay() {
        val state = _uiState.value
        val target = (state.phase as? ModMenuPhase.Picked)?.target as? InstalledTarget ?: return
        if (target.schema == null || target.bridgeStatus != ModBridgeStatus.DETECTED) return
        if (state.starting) return
        syncPermissionFlags()
        val action = ModStartGate.evaluate(
            canDrawOverlays = permissionGate.canDrawOverlays(),
            notificationsRequired = permissionGate.notificationsRequired(),
            notificationsGranted = permissionGate.notificationsGranted(),
            notificationsAsked = state.notificationsAsked,
        )
        when (action) {
            ModStartAction.OpenOverlaySettings -> {
                TinkerLog.i("ModMenu", "izin overlay belum ada → buka settings")
                emit(ModMenuEffect.OpenOverlaySettings)
            }
            ModStartAction.RequestNotifications -> {
                TinkerLog.i("ModMenu", "minta izin POST_NOTIFICATIONS")
                emit(ModMenuEffect.RequestNotifications)
            }
            is ModStartAction.Start -> launchOverlay(target, action.edgeFallback)
        }
    }

    /** Hasil dialog POST_NOTIFICATIONS (API 33+). Ditolak → start dengan edge handle fallback. */
    fun onNotificationPermissionResult(granted: Boolean) {
        _uiState.update {
            it.copy(
                notificationsAsked = true,
                notificationsGranted = granted,
                notice = if (granted) it.notice else ModMenuUiState.NOTIF_DENIED_NOTICE,
            )
        }
        if (granted) {
            startOverlay()
        } else {
            val state = _uiState.value
            val target = (state.phase as? ModMenuPhase.Picked)?.target as? InstalledTarget ?: return
            if (target.schema == null) return
            if (!permissionGate.canDrawOverlays()) {
                syncPermissionFlags()
                emit(ModMenuEffect.OpenOverlaySettings)
            } else {
                launchOverlay(target, edgeFallback = true)
            }
        }
    }

    private fun launchOverlay(target: InstalledTarget, edgeFallback: Boolean) {
        val values = computeValues(_uiState.value)
        val config = ModOverlayConfig(
            targetPackage = target.packageName,
            targetLabel = target.label,
            values = values,
            edgeFallback = edgeFallback,
            schemaJson = target.schema?.let { ModbridgeJson.schemaToJson(it) },
        )
        _uiState.update { it.copy(starting = true) }
        try {
            overlay.start(config)
            mutate { state ->
                state.copy(
                    phase = ModMenuPhase.OverlayRunning(target),
                    starting = false,
                    notice = if (edgeFallback) ModMenuUiState.NOTIF_DENIED_NOTICE else state.notice,
                )
            }
            emit(ModMenuEffect.LaunchTarget(target.packageName))
            TinkerLog.i(
                "ModMenu",
                "overlay mulai · ${target.packageName} · ${values.size} toggle · edgeFallback=$edgeFallback",
            )
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    starting = false,
                    phase = ModMenuPhase.Error("Gagal memulai overlay: ${e.message ?: "error"}"),
                )
            }
            TinkerLog.e("ModMenu", "gagal mulai overlay: ${e.message}")
        }
    }

    /** Stop overlay + reset layar ke Idle (tombol Stop notifikasi / dialog back). */
    fun stopOverlay() {
        runCatching { overlay.stop() }
        TinkerLog.i("ModMenu", "overlay dihentikan")
        resetToIdle(notice = null)
    }

    /** Tombol "Install dulu" untuk APK file (UI membuka system installer). */
    fun requestInstall() {
        val target = _uiState.value.target as? ApkTarget ?: return
        emit(ModMenuEffect.InstallApk(target.apkPath))
    }

    /** Tombol "Salin SDK" — UI menyalin teks README SDK ke clipboard. */
    fun copySdk() {
        val text = runCatching { sdkText() }.getOrElse { "" }
        if (text.isNotBlank()) emit(ModMenuEffect.CopyText(text))
    }

    /** Back sistem / tombol back header: overlay running → stop + Idle; lainnya reset. */
    fun reset() {
        if (_uiState.value.phase is ModMenuPhase.OverlayRunning) {
            stopOverlay()
        } else {
            resetToIdle(notice = null)
        }
    }

    /** Tutup kartu error → kembali Idle. */
    fun dismissError() {
        resetToIdle(notice = null)
    }

    private fun stopRunningOverlaySilently() {
        if (_uiState.value.phase is ModMenuPhase.OverlayRunning || overlay.running.value != null) {
            runCatching { overlay.stop() }
            TinkerLog.i("ModMenu", "overlay lama dihentikan (ganti target)")
        }
    }

    private fun resetToIdle(notice: String?) {
        injectGeneration++ // batalkan hasil injeksi yang masih berjalan
        val oldApk = (_uiState.value.target as? ApkTarget)?.apkPath
        oldApk?.let { deleteApk(it) }
        _uiState.update {
            it.copy(
                phase = ModMenuPhase.Idle,
                mode = ModMode.AUTO,
                presets = emptyList(),
                selectedPresetName = null,
                selectedTemplateName = null,
                templateNote = null,
                customValues = emptyMap(),
                computedValues = emptyMap(),
                starting = false,
                notice = notice,
                hookRules = emptyList(),
                ruleNotice = null,
                modeNotice = null,
                inject = InjectUiState.Closed,
            )
        }
    }

    // ── Suntik SDK (paksa) — Rev G.1 ───────────────────────────────────────

    /** Nomor generasi injeksi — hasil proses lama yang selesai belakangan diabaikan. */
    private var injectGeneration = 0

    /** Tombol utama "Suntik SDK (paksa)" → dialog pilih mode. */
    fun openInjectDialog() {
        val state = _uiState.value
        if (!state.showsInjectAction) return
        if (state.inject is InjectUiState.Running) return
        if (state.inject is InjectUiState.ChooseMode || state.inject is InjectUiState.EditRules) return
        _uiState.update {
            it.copy(inject = InjectUiState.ChooseMode, notice = null, ruleNotice = null, modeNotice = null)
        }
    }

    /** Tutup dialog / editor / hasil injeksi (tidak berlaku saat Running). */
    fun closeInject() {
        if (_uiState.value.inject is InjectUiState.Running) return
        _uiState.update { it.copy(inject = InjectUiState.Closed, ruleNotice = null, modeNotice = null) }
    }

    /**
     * Pilih mode di dialog: STUB langsung jalan (Mode A); LSPATCH membuka
     * editor rules (Mode B) — ditolak bila API < 28; DEX_PATCH membuka editor
     * rules (Mode C) — ditolak bila API < 26, boleh di 28+ (eksperimental).
     *
     * Mode A ditolak untuk Tinker sendiri (self-demo): Tinker sudah punya
     * provider Modbridge asli — Mode B / Mode C mengganti provider di tempat.
     */
    fun chooseInjectMode(mode: InjectMode) {
        val state = _uiState.value
        if (state.inject !is InjectUiState.ChooseMode) return
        val target = state.target ?: return
        when (mode) {
            InjectMode.STUB -> {
                if (!state.stubModeAvailable) {
                    _uiState.update { it.copy(modeNotice = state.stubModeGateText) }
                    TinkerLog.w("ModMenu", "Mode A ditolak: Tinker sendiri (self-demo pakai Mode B LSPatch / Mode C Dex Patch)")
                    return
                }
                launchInject(InjectMode.STUB, target)
            }
            InjectMode.LSPATCH -> {
                if (!state.lspatchSupported) {
                    _uiState.update { it.copy(notice = state.lspatchGateText, modeNotice = state.lspatchGateText) }
                    TinkerLog.w("ModMenu", "LSPatch ditolak: API ${state.sdkInt} < 28")
                    return
                }
                _uiState.update {
                    it.copy(inject = InjectUiState.EditRules(InjectMode.LSPATCH), ruleNotice = null, notice = null, modeNotice = null)
                }
            }
            InjectMode.DEX_PATCH -> {
                if (!state.dexPatchSupported) {
                    _uiState.update { it.copy(notice = state.dexPatchGateText, modeNotice = state.dexPatchGateText) }
                    TinkerLog.w("ModMenu", "Dex Patch ditolak: API ${state.sdkInt} < 26")
                    return
                }
                _uiState.update {
                    it.copy(inject = InjectUiState.EditRules(InjectMode.DEX_PATCH), ruleNotice = null, notice = null, modeNotice = null)
                }
            }
        }
    }

    /** Editor rules: kembali ke dialog pilih mode. */
    fun backToModeChoice() {
        if (_uiState.value.inject !is InjectUiState.EditRules) return
        _uiState.update { it.copy(inject = InjectUiState.ChooseMode, ruleNotice = null, modeNotice = null) }
    }

    /**
     * Tambah satu rule hook (editor Mode B). Validasi lewat [HookRules.draft];
     * gagal → `ruleNotice` diisi pesan, daftar rules tidak berubah.
     */
    fun addHookRule(kind: HookRuleKind, className: String, member: String, valueType: HookValueType, valueRaw: String): Boolean {
        val state = _uiState.value
        if (state.inject !is InjectUiState.EditRules) return false
        val target = state.target ?: return false
        val draft = when (val d = HookRules.draft(kind, className, member, valueType, valueRaw)) {
            is Result.Error -> {
                _uiState.update { it.copy(ruleNotice = d.message) }
                return false
            }
            is Result.Success -> d.data
        }
        val next = when (val r = HookRules.add(state.hookRules, draft)) {
            is Result.Error -> {
                _uiState.update { it.copy(ruleNotice = r.message) }
                return false
            }
            is Result.Success -> r.data
        }
        _uiState.update { it.copy(hookRules = next, ruleNotice = "Rule ${next.last().id} ditambahkan") }
        persistHookRules(target.packageName, next)
        TinkerLog.i("ModMenu", "hook rule ditambah: ${next.last().id} · ${draft.kind.wire} ${draft.className}.${draft.member}")
        return true
    }

    /** Hapus satu rule hook berdasarkan id (`rule_<n>`). */
    fun removeHookRule(id: String) {
        val state = _uiState.value
        if (state.inject !is InjectUiState.EditRules) return
        val target = state.target ?: return
        val next = HookRules.remove(state.hookRules, id)
        if (next.size == state.hookRules.size) return
        _uiState.update { it.copy(hookRules = next, ruleNotice = "Rule $id dihapus") }
        persistHookRules(target.packageName, next)
    }

    /** Preset "Self-demo hook" — mengganti rules editor dengan preset Tinker sendiri. */
    fun applySelfDemoPreset() {
        val state = _uiState.value
        if (state.inject !is InjectUiState.EditRules) return
        val target = state.target ?: return
        val rules = SelfDemoPreset.rules()
        _uiState.update { it.copy(hookRules = rules, ruleNotice = "Preset Self-demo dimuat — ${rules.size} rule untuk Tinker sendiri") }
        persistHookRules(target.packageName, rules)
        TinkerLog.i("ModMenu", "preset Self-demo dimuat · ${target.packageName}")
    }

    /** Kosongkan semua rule target ini. */
    fun clearHookRules() {
        val state = _uiState.value
        if (state.inject !is InjectUiState.EditRules) return
        val target = state.target ?: return
        _uiState.update { it.copy(hookRules = emptyList(), ruleNotice = "Semua rule dihapus") }
        persistHookRules(target.packageName, emptyList())
    }

    /**
     * Tombol "Suntik dengan N rule" di editor rules — dipakai Mode B
     * (LSPATCH) dan Mode C (DEX_PATCH); gate API dicek ulang sesuai mode.
     */
    fun startRulesInject() {
        val state = _uiState.value
        val editor = state.inject as? InjectUiState.EditRules ?: return
        val target = state.target ?: return
        when (editor.mode) {
            InjectMode.LSPATCH -> if (!state.lspatchSupported) {
                _uiState.update { it.copy(notice = state.lspatchGateText) }
                return
            }
            InjectMode.DEX_PATCH -> if (!state.dexPatchSupported) {
                _uiState.update { it.copy(notice = state.dexPatchGateText) }
                return
            }
            InjectMode.STUB -> return
        }
        if (state.hookRules.isEmpty()) {
            _uiState.update { it.copy(ruleNotice = "Minimal 1 rule hook — tambah rule atau pakai preset Self-demo.") }
            return
        }
        launchInject(editor.mode, target)
    }

    /** Alias historis Rev G.1 untuk [startRulesInject] (nama lama dipakai tes lama). */
    fun startLspatchInject() = startRulesInject()

    /** Coba lagi dari kartu error dengan mode yang sama. */
    fun retryInject() {
        val failed = _uiState.value.inject as? InjectUiState.Failed ?: return
        val target = _uiState.value.target ?: return
        when (failed.mode) {
            InjectMode.LSPATCH -> {
                if (!_uiState.value.lspatchSupported) return
                if (_uiState.value.hookRules.isEmpty()) {
                    _uiState.update { it.copy(inject = InjectUiState.EditRules(InjectMode.LSPATCH), ruleNotice = "Minimal 1 rule hook — tambah rule atau pakai preset Self-demo.") }
                    return
                }
            }
            InjectMode.DEX_PATCH -> {
                if (!_uiState.value.dexPatchSupported) return
                if (_uiState.value.hookRules.isEmpty()) {
                    _uiState.update { it.copy(inject = InjectUiState.EditRules(InjectMode.DEX_PATCH), ruleNotice = "Minimal 1 rule hook — tambah rule atau pakai preset Self-demo.") }
                    return
                }
            }
            InjectMode.STUB -> Unit
        }
        launchInject(failed.mode, target)
    }

    /** Dari kartu error Mode B / Mode C → kembali ke editor rules. */
    fun backToRulesEditor() {
        val failed = _uiState.value.inject as? InjectUiState.Failed ?: return
        if (failed.mode != InjectMode.LSPATCH && failed.mode != InjectMode.DEX_PATCH) return
        _uiState.update { it.copy(inject = InjectUiState.EditRules(failed.mode), ruleNotice = null) }
    }

    private fun persistHookRules(packageName: String, rules: List<HookRule>) {
        val store = hookRuleStore ?: return
        viewModelScope.launch {
            runCatching { store.save(packageName, rules) }
                .onFailure { e ->
                    _uiState.update { it.copy(ruleNotice = "Gagal simpan rules: ${e.message ?: "error"}") }
                    TinkerLog.w("ModMenu", "gagal simpan hook rules: ${e.message}")
                }
        }
    }

    private fun launchInject(mode: InjectMode, target: ModTarget) {
        val state = _uiState.value
        if (state.phase !is ModMenuPhase.Picked || state.target?.packageName != target.packageName) return
        val generation = ++injectGeneration
        val sourcePath = target.injectSourceApkPath
        if (sourcePath.isNullOrBlank()) {
            _uiState.update {
                it.copy(
                    inject = InjectUiState.Failed(
                        mode, "io_error",
                        "APK sumber target tidak terbaca — coba pilih ulang target atau pakai APK file.",
                        target.packageName, InjectOutcome.STAGE_PREPARE,
                    ),
                )
            }
            return
        }
        val inj = injector
        if (inj == null) {
            _uiState.update {
                it.copy(
                    inject = InjectUiState.Failed(
                        mode, "asset_missing", "Injector tidak tersedia di build ini.", null, InjectOutcome.STAGE_PREPARE,
                    ),
                )
            }
            return
        }
        val rules = if (mode == InjectMode.STUB) emptyList() else state.hookRules
        _uiState.update { it.copy(inject = InjectUiState.Running(mode), notice = null, ruleNotice = null) }
        TinkerLog.i("ModMenu", "suntik SDK mulai · ${target.packageName} · mode=${mode.wire} · rules=${rules.size}")
        viewModelScope.launch {
            val outcome = withContext(ioDispatcher) {
                runCatching {
                    when (mode) {
                        InjectMode.STUB -> inj.injectStub(sourcePath, target.label)
                        InjectMode.LSPATCH -> inj.injectLspatch(sourcePath, target.label, rules)
                        InjectMode.DEX_PATCH -> inj.injectDexPatch(sourcePath, target.label, rules)
                    }
                }.getOrElse { t ->
                    InjectOutcome.Failure("panic", "Injeksi gagal: ${t.message ?: t.javaClass.simpleName}", t.javaClass.name, InjectOutcome.STAGE_INJECT)
                }
            }
            if (generation != injectGeneration) return@launch
            mutate { cur ->
                if (cur.target?.packageName != target.packageName || cur.phase !is ModMenuPhase.Picked) {
                    cur
                } else {
                    when (outcome) {
                        is InjectOutcome.Success -> cur.copy(inject = InjectUiState.InjectedReady(mode, outcome.summary.signedPath, outcome.summary))
                        is InjectOutcome.Failure -> cur.copy(inject = InjectUiState.Failed(mode, outcome.code, outcome.message, outcome.detail, outcome.stage))
                    }
                }
            }
            when (outcome) {
                is InjectOutcome.Success -> TinkerLog.i("ModMenu", "suntik SDK sukses · ${target.packageName} · mode=${mode.wire} · ${outcome.summary.outputBytes} B")
                is InjectOutcome.Failure -> TinkerLog.w("ModMenu", "suntik SDK gagal · ${target.packageName} · ${outcome.code}: ${outcome.message}")
            }
        }
    }

    // ── Internal ───────────────────────────────────────────────────────────

    private fun computeValues(state: ModMenuUiState): Map<String, ModValue> {
        val schema = state.target?.schema ?: return emptyMap()
        return when (state.mode) {
            ModMode.AUTO -> ModValueResolver.auto(schema)
            ModMode.PRESET -> ModValueResolver.preset(
                schema,
                state.presets.firstOrNull { it.name == state.selectedPresetName },
            )
            ModMode.CUSTOM -> ModValueResolver.custom(schema, state.customValues)
        }
    }

    /** Ubah state lalu hitung ulang [ModMenuUiState.computedValues] dari state baru. */
    private fun mutate(transform: (ModMenuUiState) -> ModMenuUiState) {
        _uiState.update { cur ->
            val next = transform(cur)
            next.copy(computedValues = computeValues(next))
        }
    }

    private fun emit(effect: ModMenuEffect) {
        _effects.trySend(effect)
    }
}
