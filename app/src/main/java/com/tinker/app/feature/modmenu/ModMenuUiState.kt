package com.tinker.app.feature.modmenu

import com.tinker.app.data.inject.HookRule
import com.tinker.app.data.inject.InjectMode
import com.tinker.app.data.inject.InjectSummary
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeSchema

/**
 * State alur "Suntik SDK (paksa)" (Rev G.1) — machine kecil di dalam
 * [ModMenuUiState.inject]:
 *
 * `Closed → ChooseMode → (STUB) Running → InjectedReady | Failed`
 * `ChooseMode → EditRules → Running → InjectedReady | Failed`
 */
sealed interface InjectUiState {
    /** Tidak ada alur injeksi aktif. */
    data object Closed : InjectUiState

    /** Dialog pilih mode: Stub Provider (cepat) / LSPatch Hook (Android 9+). */
    data object ChooseMode : InjectUiState

    /** Editor rules Mode B (in-page) sebelum injeksi. */
    data object EditRules : InjectUiState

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

    /** Preview editor rules: "N rule didefinisikan → N toggle akan aktif …". */
    val rulePreview: String
        get() = rulePreview(hookRules.size)

    companion object {
        const val LSPATCH_MIN_SDK = 28
        const val STUB_SELF_GATE_TEXT =
            "Tidak tersedia untuk Tinker sendiri — provider Modbridge asli sudah ada; pakai Mode B (LSPatch)."
        const val NOTIF_DENIED_NOTICE = "Notifikasi ditolak — gunakan edge handle untuk restore setelah Hide"

        fun lspatchGateText(sdkInt: Int): String = "LSPatch butuh Android 9+ (API 28) — perangkat ini API $sdkInt"

        fun rulePreview(count: Int): String =
            "$count rule didefinisikan → $count toggle akan aktif di Modbridge provider hasil suntikan"
    }
}
