package com.tinker.app.feature.modmenu

import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeSchema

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

    companion object {
        const val NOTIF_DENIED_NOTICE = "Notifikasi ditolak — gunakan edge handle untuk restore setelah Hide"
    }
}
