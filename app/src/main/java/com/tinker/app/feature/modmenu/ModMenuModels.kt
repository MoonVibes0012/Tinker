package com.tinker.app.feature.modmenu

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeJson
import com.tinker.app.modbridge.ModbridgeSchema
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** App terpasang yang punya launcher intent (terbaca lewat <queries> — bukan QUERY_ALL_PACKAGES). */
data class InstalledApp(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
)

/** Hasil scan meta-data Modbridge pada app terpasang. */
data class InstalledScan(
    val schema: ModbridgeSchema?,
    val schemaError: String? = null,
    /** Rev G.1: path APK sumber app terpasang (`ApplicationInfo.sourceDir`) untuk "Suntik SDK". */
    val sourceApkPath: String? = null,
    /** Rev G.1: app bundle multi-APK — hanya base.apk yang bisa disuntik. */
    val splitApks: Boolean = false,
)

/** Hasil scan APK non-installed (getPackageArchiveInfo + signature check). */
data class ApkScan(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val schema: ModbridgeSchema?,
    val schemaError: String?,
    val signatureMatches: Boolean,
    val apkPath: String,
)

enum class ModBridgeStatus {
    /** Installed + schema Modbridge valid → apply tersedia. */
    DETECTED,

    /** Installed tanpa Modbridge SDK (atau schema invalid). */
    NOT_INTEGRATED,

    /** APK file + schema ada → preview saja, apply butuh install. */
    PREVIEW_ONLY,

    /** APK file tanpa schema Modbridge. */
    APK_NO_SCHEMA,
}

/** Target terpilih — terpasang atau APK file. */
sealed interface ModTarget {
    val packageName: String
    val label: String
    val versionName: String
    val versionCode: Long
    val schema: ModbridgeSchema?
    val schemaError: String?
    val bridgeStatus: ModBridgeStatus
    val signatureMatches: Boolean?
    val apkPath: String?
}

data class InstalledTarget(
    override val packageName: String,
    override val label: String,
    override val versionName: String,
    override val versionCode: Long,
    override val schema: ModbridgeSchema?,
    override val schemaError: String? = null,
    /** Rev G.1: APK sumber app terpasang (base.apk) untuk disuntik Modbridge. */
    val sourceApkPath: String? = null,
    /** Rev G.1: app bundle multi-APK — peringatan jujur di alur suntik. */
    val splitApks: Boolean = false,
) : ModTarget {
    override val bridgeStatus: ModBridgeStatus
        get() = if (schema != null) ModBridgeStatus.DETECTED else ModBridgeStatus.NOT_INTEGRATED
    override val signatureMatches: Boolean? get() = null
    override val apkPath: String? get() = null
}

data class ApkTarget(
    override val packageName: String,
    override val label: String,
    override val versionName: String,
    override val versionCode: Long,
    override val schema: ModbridgeSchema?,
    override val schemaError: String? = null,
    override val signatureMatches: Boolean,
    override val apkPath: String,
) : ModTarget {
    override val bridgeStatus: ModBridgeStatus
        get() = if (schema != null) ModBridgeStatus.PREVIEW_ONLY else ModBridgeStatus.APK_NO_SCHEMA
}

/**
 * Path APK sumber yang bisa disuntik "Suntik SDK (paksa)": app terpasang →
 * `sourceDir` (base.apk); APK file → salinan cache hasil SAF. Null = tidak ada.
 */
val ModTarget.injectSourceApkPath: String?
    get() = when (this) {
        is InstalledTarget -> sourceApkPath
        is ApkTarget -> apkPath
    }

/** Rev G.1: target multi-APK (app bundle) — hanya base.apk yang disuntik. */
val ModTarget.hasSplitApks: Boolean
    get() = this is InstalledTarget && splitApks

enum class ModTargetTab(val label: String) { INSTALLED("Terpasang"), APK_FILE("APK file") }

enum class ModMode(val label: String) {
    AUTO("Auto discover"),
    PRESET("Preset"),
    CUSTOM("Custom"),
}

/** State layar Mod Menu: Idle / Picked(target, schema) / OverlayRunning / Error. */
sealed interface ModMenuPhase {
    data object Idle : ModMenuPhase
    data class Picked(val target: ModTarget) : ModMenuPhase
    data class OverlayRunning(val target: ModTarget) : ModMenuPhase
    data class Error(val message: String) : ModMenuPhase
}

/** Efek satu kali dari ViewModel ke UI (izin, buka app, install, clipboard). */
sealed interface ModMenuEffect {
    data object OpenOverlaySettings : ModMenuEffect
    data object RequestNotifications : ModMenuEffect
    data class LaunchTarget(val packageName: String) : ModMenuEffect
    data class InstallApk(val apkPath: String) : ModMenuEffect
    data class CopyText(val text: String) : ModMenuEffect
    data class Message(val text: String) : ModMenuEffect
}

/** Signature APK non-installed dibandingkan dengan cert Tinker (SHA-256 cert DER). */
object ModSignatureCheck {
    /**
     * Cocok bila minimal satu signer APK sama dengan signer Tinker. APK tanpa
     * signature / cert Tinker tidak terbaca → tidak cocok (warning jujur).
     */
    fun matches(apkDigests: List<String>, tinkerDigests: List<String>): Boolean {
        if (apkDigests.isEmpty() || tinkerDigests.isEmpty()) return false
        return apkDigests.any { it in tinkerDigests }
    }
}

/** Aksi yang dipilih gate izin saat user menekan "Mulai Overlay". */
sealed interface ModStartAction {
    data object OpenOverlaySettings : ModStartAction
    data object RequestNotifications : ModStartAction
    data class Start(val edgeFallback: Boolean) : ModStartAction
}

/**
 * Gate izin murni (mudah diuji):
 * - belum bisa draw overlay → buka settings;
 * - API 33+ belum ditanya → minta POST_NOTIFICATIONS;
 * - ditolak → tetap start dengan edge handle fallback;
 * - semua beres → start normal.
 */
object ModStartGate {
    fun evaluate(
        canDrawOverlays: Boolean,
        notificationsRequired: Boolean,
        notificationsGranted: Boolean,
        notificationsAsked: Boolean,
    ): ModStartAction = when {
        !canDrawOverlays -> ModStartAction.OpenOverlaySettings
        notificationsRequired && !notificationsGranted && !notificationsAsked -> ModStartAction.RequestNotifications
        notificationsRequired && !notificationsGranted -> ModStartAction.Start(edgeFallback = true)
        else -> ModStartAction.Start(edgeFallback = false)
    }
}

/** Nilai toggle yang dikirim ke service overlay (sudah dihitung sesuai mode). */
data class ModOverlayConfig(
    val targetPackage: String,
    val targetLabel: String,
    val values: Map<String, ModValue>,
    val edgeFallback: Boolean,
    /** Schema target (JSON) supaya panel overlay tahu tipe/batas tiap toggle. */
    val schemaJson: String? = null,
) {
    fun toJson(): String {
        val root = JSONObject()
        root.put("targetPackage", targetPackage)
        root.put("targetLabel", targetLabel)
        root.put("edgeFallback", edgeFallback)
        if (!schemaJson.isNullOrBlank()) root.put("schemaJson", schemaJson)
        val v = JSONObject()
        for ((k, value) in values) v.put(k, value.toJsonAny())
        root.put("values", v)
        return root.toString()
    }

    companion object {
        fun parse(json: String): ModOverlayConfig {
            val root = JSONObject(json)
            val values = LinkedHashMap<String, ModValue>()
            val v = root.optJSONObject("values") ?: JSONObject()
            val keys = v.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                ModbridgeJson.valueFromJsonAny(v.opt(k))?.let { values[k] = it }
            }
            return ModOverlayConfig(
                targetPackage = root.getString("targetPackage"),
                targetLabel = root.optString("targetLabel", root.getString("targetPackage")),
                values = values,
                edgeFallback = root.optBoolean("edgeFallback", false),
                schemaJson = root.optString("schemaJson", "").takeIf { it.isNotBlank() },
            )
        }
    }
}

/** Snapshot overlay yang sedang berjalan (proses yang sama). */
data class ModOverlayRun(
    val targetPackage: String,
    val targetLabel: String,
    val edgeFallback: Boolean,
)

/** State proses-tunggal overlay — service menulis, ViewModel mengamati. */
object ModOverlayRuntime {
    private val _running = MutableStateFlow<ModOverlayRun?>(null)
    val running: StateFlow<ModOverlayRun?> = _running.asStateFlow()

    fun set(run: ModOverlayRun?) {
        _running.value = run
    }
}

/** Konstanta Intent service overlay (dipakai controller + service). */
object ModOverlayContract {
    const val SERVICE_CLASS = "com.tinker.app.feature.modmenu.ModOverlayService"
    const val ACTION_START = "com.tinker.app.action.MOD_OVERLAY_START"
    const val ACTION_STOP = "com.tinker.app.action.MOD_OVERLAY_STOP"
    const val ACTION_RESTORE = "com.tinker.app.action.MOD_OVERLAY_RESTORE"
    const val EXTRA_CONFIG = "config"
    const val CHANNEL_ID = "mod_overlay"
    const val NOTIFICATION_ID = 0x4D4F // "MO"
}

/** Kontrol overlay dari ViewModel (diinjeksi supaya VM bisa diuji JVM). */
interface ModOverlayController {
    val running: StateFlow<ModOverlayRun?>
    fun start(config: ModOverlayConfig)
    fun stop()
}

/** Implementasi Android: start/stop [ModOverlayContract.SERVICE_CLASS] lewat Intent. */
class ServiceModOverlayController(private val context: Context) : ModOverlayController {
    override val running: StateFlow<ModOverlayRun?> = ModOverlayRuntime.running

    override fun start(config: ModOverlayConfig) {
        val intent = Intent(ModOverlayContract.ACTION_START)
            .setClassName(context.packageName, ModOverlayContract.SERVICE_CLASS)
            .putExtra(ModOverlayContract.EXTRA_CONFIG, config.toJson())
        ContextCompat.startForegroundService(context, intent)
    }

    override fun stop() {
        val intent = Intent(ModOverlayContract.ACTION_STOP)
            .setClassName(context.packageName, ModOverlayContract.SERVICE_CLASS)
        runCatching { context.startService(intent) }
            .onFailure {
                runCatching { context.stopService(Intent().setClassName(context.packageName, ModOverlayContract.SERVICE_CLASS)) }
            }
    }
}

/** Gate izin Android (diinjeksi ke ViewModel). */
interface ModPermissionGate {
    fun canDrawOverlays(): Boolean

    /** true hanya di API 33+ (POST_NOTIFICATIONS runtime permission). */
    fun notificationsRequired(): Boolean
    fun notificationsGranted(): Boolean
}

/** Perhitungan nilai final per mode (murni). */
object ModValueResolver {
    /** Auto discover = default schema. */
    fun auto(schema: ModbridgeSchema): Map<String, ModValue> = schema.defaults()

    /** Preset = nilai preset yang valid untuk schema, sisanya default. */
    fun preset(schema: ModbridgeSchema, preset: ModPreset?): Map<String, ModValue> =
        if (preset == null) schema.defaults() else schema.merge(preset.toggles)

    /** Custom = template + override editor (keduanya sudah dalam bentuk nilai schema). */
    fun custom(schema: ModbridgeSchema, customValues: Map<String, ModValue>): Map<String, ModValue> =
        schema.merge(customValues)
}
