package com.tinker.app.feature.modmenu

import com.tinker.app.data.inject.HookRule
import com.tinker.app.data.inject.HookRuleKind
import com.tinker.app.data.inject.InjectMode
import com.tinker.app.data.inject.InjectSummary
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeSchema

/**
 * State alur "Suntik SDK (paksa)" (Rev G.1 / G.2) — machine kecil di dalam
 * [ModMenuUiState.inject]:
 *
 * `Closed → ChooseMode → (STUB) Running → InjectedReady | Failed`
 * `ChooseMode → EditRules(mode) → Running → InjectedReady | Failed`
 *
 * [EditRules] membawa mode yang dipilih: LSPATCH (Mode B, API 28+) atau
 * DEX_PATCH (Mode C, API 26–27 + eksperimental di 28+).
 */
sealed interface InjectUiState {
    /** Tidak ada alur injeksi aktif. */
    data object Closed : InjectUiState

    /** Dialog pilih mode: Stub Provider (cepat) / LSPatch Hook (Android 9+) / Dex Patch (Android 8–8.1). */
    data object ChooseMode : InjectUiState

    /** Editor rules (in-page) sebelum injeksi — Mode B (LSPATCH) atau Mode C (DEX_PATCH). */
    data class EditRules(val mode: InjectMode = InjectMode.LSPATCH) : InjectUiState

    /** Injeksi + re-sign berjalan di background. */
    data class Running(val mode: InjectMode) : InjectUiState

    /** Sukses: APK signed siap disimpan (SAF) / di-install ulang. */
    data class InjectedReady(
        val mode: InjectMode,
        val signedPath: String,
        val summary: InjectSummary,
    ) : InjectUiState

    /** Gagal terstruktur — kartu error pola Rev E.1 (Lihat/Salin detail). */
    data class Failed(
        val mode: InjectMode,
        val code: String,
        val message: String,
        val detail: String?,
        val stage: String,
    ) : InjectUiState
}

/**
 * State lengkap layar Mod Menu. Semua turunan (target, schema, bisa mulai,
 * preset aktif) dihitung dari field — UI tidak menurunkan logika sendiri.
 */
data class ModMenuUiState(
    val phase: ModMenuPhase = ModMenuPhase.Idle,
    val tab: ModTargetTab = ModTargetTab.INSTALLED,
    val installed: List<InstalledApp> = emptyList(),
    val installedLoading: Boolean = false,
    val pickingApk: Boolean = false,
    val mode: ModMode = ModMode.AUTO,
    val presets: List<ModPreset> = emptyList(),
    val selectedPresetName: String? = null,
    val templates: List<ModTemplate> = emptyList(),
    val selectedTemplateName: String? = null,
    val templateNote: String? = null,
    val customValues: Map<String, ModValue> = emptyMap(),
    val computedValues: Map<String, ModValue> = emptyMap(),
    val overlayPermissionGranted: Boolean = false,
    val notificationsRequired: Boolean = false,
    val notificationsGranted: Boolean = true,
    val notificationsAsked: Boolean = false,
    val notice: String? = null,
    val starting: Boolean = false,
    /** API level perangkat (diinjeksi; gate LSPatch butuh 28+). */
    val sdkInt: Int = 0,
    /** Package Tinker sendiri — target self-demo LSPatch (Rev G.1). */
    val selfPackage: String = "",
    /** Pesan di dialog pilih mode (mis. Mode A ditolak untuk Tinker sendiri). */
    val modeNotice: String? = null,
    /** Rules hook Mode B untuk target terpilih (dimuat dari `modmenu_hookrules_<pkg>.json`). */
    val hookRules: List<HookRule> = emptyList(),
    /** Pesan validasi / info editor rules. */
    val ruleNotice: String? = null,
    /** Alur Suntik SDK (Rev G.1). */
    val inject: InjectUiState = InjectUiState.Closed,
) {
    /** Target aktif (Picked atau OverlayRunning). */
    val target: ModTarget?
        get() = when (val p = phase) {
            is ModMenuPhase.Picked -> p.target
            is ModMenuPhase.OverlayRunning -> p.target
            else -> null
        }

    val schema: ModbridgeSchema?
        get() = target?.schema

    val isOverlayRunning: Boolean
        get() = phase is ModMenuPhase.OverlayRunning

    /** Tombol "Mulai Overlay" hanya aktif untuk target terpasang yang punya Modbridge. */
    val canStartOverlay: Boolean
        get() {
            val t = target
            return phase is ModMenuPhase.Picked && t is InstalledTarget &&
                t.bridgeStatus == ModBridgeStatus.DETECTED && !starting
        }

    /** Tombol "Install dulu" hanya untuk APK file. */
    val canInstallApk: Boolean
        get() = target is ApkTarget

    /** Preset yang sedang dipilih di mode Preset. */
    val activePreset: ModPreset?
        get() = presets.firstOrNull { it.name == selectedPresetName }

    val isPicked: Boolean
        get() = phase is ModMenuPhase.Picked

    val isError: Boolean
        get() = phase is ModMenuPhase.Error

    // ── Suntik SDK (paksa) — Rev G.1 ───────────────────────────────────────

    /** LSPatch hook butuh Android 9+ (API 28+). */
    val lspatchSupported: Boolean
        get() = sdkInt >= LSPATCH_MIN_SDK

    /** Rev G.2: Mode C Dex Patch butuh API 26+ (Android 8+). */
    val dexPatchSupported: Boolean
        get() = sdkInt >= DEX_PATCH_MIN_SDK

    /** Rev G.2: di API 28+ Mode C tetap boleh, ditandai eksperimental (Mode B lebih lengkap). */
    val dexPatchExperimental: Boolean
        get() = sdkInt >= LSPATCH_MIN_SDK

    val dexPatchGateText: String
        get() = dexPatchGateText(sdkInt)

    /** Mode yang sedang diedit di [InjectUiState.EditRules] (null bila bukan di editor). */
    val rulesEditorMode: InjectMode?
        get() = (inject as? InjectUiState.EditRules)?.mode

    /** Rev G.2: jumlah rule field_set yang akan dilewati di Mode C. */
    val dexPatchFieldSetCount: Int
        get() = hookRules.count { it.kind == HookRuleKind.FIELD_SET }

    /** Rev G.2: warning field_set untuk Mode C (null bila tidak ada field_set). */
    val dexPatchFieldSetWarning: String?
        get() = dexPatchFieldSetWarning(hookRules)

    /** Rev G.2: preview editor rules untuk Mode C (method_return dipatch, field_set dilewati). */
    val dexPatchPreview: String
        get() = dexPatchPreview(hookRules)

    /** Target terpilih adalah Tinker sendiri (self-demo: Mode B mengganti provider + schema). */
    val isSelfTarget: Boolean
        get() = phase is ModMenuPhase.Picked && selfPackage.isNotEmpty() && target?.packageName == selfPackage

    /**
     * "Suntik SDK (paksa)" relevan bila target belum punya Modbridge SDK, ATAU
     * target adalah Tinker sendiri (self-demo LSPatch — Tinker sudah punya SDK asli).
     */
    val showsInjectAction: Boolean
        get() = phase is ModMenuPhase.Picked && (target?.schema == null || isSelfTarget)

    /** Mode A (stub) hanya untuk app tanpa SDK — tidak berlaku untuk Tinker sendiri. */
    val stubModeAvailable: Boolean
        get() = !isSelfTarget

    val stubModeGateText: String
        get() = STUB_SELF_GATE_TEXT

    /** Tombol utama "Suntik SDK (paksa)" bisa ditekan (dialog belum terbuka / percobaan gagal). */
    val canOpenInjectDialog: Boolean
        get() = showsInjectAction && (inject is InjectUiState.Closed || inject is InjectUiState.Failed)

    /** Injeksi sedang berjalan (tombol utama ditampilkan nonaktif). */
    val injectRunning: Boolean
        get() = inject is InjectUiState.Running

    val injectReady: InjectUiState.InjectedReady?
        get() = inject as? InjectUiState.InjectedReady

    /** Teks gate untuk perangkat di bawah API 28. */
    val lspatchGateText: String
        get() = lspatchGateText(sdkInt)

    /** Apakah editor rules perlu tampilkan warning field_set (hanya Mode C). */
    val showDexPatchFieldSetWarning: Boolean
        get() = rulesEditorMode == InjectMode.DEX_PATCH && dexPatchFieldSetWarning != null

    /** Preview editor rules: "N rule didefinisikan → N toggle akan aktif …". */
    val rulePreview: String
        get() = rulePreview(hookRules.size)

    companion object {
        const val LSPATCH_MIN_SDK = 28
        /** Rev G.2: Dex Patch (Mode C) jalan di Android 8+ (API 26+). */
        const val DEX_PATCH_MIN_SDK = 26
        const val STUB_SELF_GATE_TEXT =
            "Tidak tersedia untuk Tinker sendiri — provider Modbridge asli sudah ada; pakai Mode B (LSPatch, API 28+) atau Mode C (Dex Patch, API 26–27)."
        const val NOTIF_DENIED_NOTICE = "Notifikasi ditolak — gunakan edge handle untuk restore setelah Hide"

        fun lspatchGateText(sdkInt: Int): String = "LSPatch butuh Android 9+ (API 28) — perangkat ini API $sdkInt"

        fun dexPatchGateText(sdkInt: Int): String = "Dex Patch butuh Android 8+ (API 26) — perangkat ini API $sdkInt"

        fun rulePreview(count: Int): String =
            "$count rule didefinisikan → $count toggle akan aktif di Modbridge provider hasil suntikan"

        /**
         * Rev G.2: warning field_set Mode C — `field_set` butuh LSPatch (API 28+)
         * atau SDK manual; di API 26–27 rule tsb dilewati (method_return tetap dipatch).
         */
        fun dexPatchFieldSetWarning(rules: List<HookRule>): String? {
            val n = rules.count { it.kind == HookRuleKind.FIELD_SET }
            if (n == 0) return null
            return "$n field_set rule tidak didukung di Mode C (API 26–27) — akan dilewati; gunakan SDK manual atau LSPatch (API 28+) untuk field_set"
        }

        /** Rev G.2: preview editor Mode C. */
        fun dexPatchPreview(rules: List<HookRule>): String {
            val total = rules.size
            val methodReturn = rules.count { it.kind == HookRuleKind.METHOD_RETURN }
            val fieldSet = total - methodReturn
            val base = "$total rule didefinisikan → $methodReturn method_return akan dipatch di dex"
            return if (fieldSet > 0) "$base · $fieldSet field_set dilewati (butuh API 28+/SDK manual)" else base
        }
    }
}
