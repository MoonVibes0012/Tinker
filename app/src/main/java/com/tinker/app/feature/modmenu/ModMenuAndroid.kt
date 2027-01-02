package com.tinker.app.feature.modmenu

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.tinker.app.core.util.Result
import com.tinker.app.data.apk.ApkPicker
import com.tinker.app.data.inject.AndroidInjectEnv
import com.tinker.app.data.inject.HookRuleStore
import com.tinker.app.data.inject.ModbridgeInjector
import com.tinker.app.modbridge.ModbridgeContract
import com.tinker.app.modbridge.ModbridgeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Akses Android untuk Mod Menu:
 * - daftar app terpasang via launcher intent (`<queries>` — TANPA QUERY_ALL_PACKAGES);
 * - scan meta-data schema Modbridge (installed: PackageManager; APK: getPackageArchiveInfo);
 * - verifikasi signature APK non-installed vs cert Tinker (SHA-256 cert DER).
 */
class ModTargetRepository(private val context: Context) {
    private val pm: PackageManager = context.packageManager

    @Suppress("DEPRECATION")
    fun listInstalledApps(): List<InstalledApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.queryIntentActivities(intent, 0)
        }
        val out = LinkedHashMap<String, InstalledApp>()
        for (ri in resolved) {
            val ai = ri.activityInfo?.applicationInfo ?: continue
            val pkg = ai.packageName
            if (out.containsKey(pkg)) continue
            val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(pkg)
            val pkgInfo = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull()
            out[pkg] = InstalledApp(
                packageName = pkg,
                label = label,
                versionName = pkgInfo?.versionName ?: "",
                versionCode = pkgInfo?.let { versionCodeOf(it) } ?: 0L,
            )
        }
        // Tinker sendiri selalu di atas (target demo), sisanya urut label.
        return out.values.sortedWith(
            compareBy<InstalledApp> { it.packageName != context.packageName }.thenBy { it.label.lowercase() },
        )
    }

    @Suppress("DEPRECATION")
    fun scanInstalled(packageName: String): InstalledScan {
        val ai = pm.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
        val base = scanMeta(ai.metaData?.getString(ModbridgeContract.META_DATA_SCHEMA))
        // Rev G.1: path base.apk untuk "Suntik SDK (paksa)" + flag app bundle multi-APK.
        val splits = runCatching { ai.splitSourceDirs?.isNotEmpty() == true }.getOrDefault(false)
        return base.copy(sourceApkPath = ai.sourceDir, splitApks = splits)
    }

    /**
     * Salin APK SAF ke `cacheDir/modmenu/picked-<ts>.apk` (pola [ApkPicker]),
     * lalu baca package/version/meta-data/signature via getPackageArchiveInfo.
     */
    @Suppress("DEPRECATION")
    suspend fun scanApk(uriString: String): Result<ApkScan> = withContext(Dispatchers.IO) {
        val uri = Uri.parse(uriString)
        val dir = File(context.cacheDir, CACHE_SUBDIR)
        val target = try {
            dir.mkdirs()
            dir.listFiles()?.forEach { f -> if (f.isFile && f.name.startsWith(PICKED_PREFIX)) f.delete() }
            val out = File(dir, "$PICKED_PREFIX${System.currentTimeMillis()}.apk")
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("ContentResolver tidak memberi stream untuk URI ini")
            ApkPicker.copyStream(input, out)
            out
        } catch (e: Exception) {
            return@withContext Result.Error("Gagal menyalin APK: ${e.message ?: "error"}")
        }

        val flags = PackageManager.GET_META_DATA or
            if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val info = pm.getPackageArchiveInfo(target.absolutePath, flags)
        if (info == null) {
            target.delete()
            return@withContext Result.Error("APK tidak bisa dibaca (bukan APK valid)")
        }
        val ai = info.applicationInfo
        if (ai == null) {
            target.delete()
            return@withContext Result.Error("APK tanpa applicationInfo")
        }
        ai.sourceDir = target.absolutePath
        ai.publicSourceDir = target.absolutePath
        val scan = scanMeta(ai.metaData?.getString(ModbridgeContract.META_DATA_SCHEMA))
        val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(info.packageName ?: "APK")
        val tinkerDigests = runCatching {
            signerDigests(pm.getPackageInfo(context.packageName, flags))
        }.getOrDefault(emptyList())
        val apkDigests = runCatching { signerDigests(info) }.getOrDefault(emptyList())

        Result.Success(
            ApkScan(
                packageName = info.packageName ?: "unknown",
                label = label,
                versionName = info.versionName ?: "",
                versionCode = versionCodeOf(info),
                schema = scan.schema,
                schemaError = scan.schemaError,
                signatureMatches = ModSignatureCheck.matches(apkDigests, tinkerDigests),
                apkPath = target.absolutePath,
            ),
        )
    }

    private fun scanMeta(raw: String?): InstalledScan {
        if (raw == null) return InstalledScan(schema = null, schemaError = null)
        return when (val parsed = ModbridgeJson.parseSchema(raw)) {
            is Result.Success -> InstalledScan(schema = parsed.data, schemaError = null)
            is Result.Error -> InstalledScan(schema = null, schemaError = parsed.message)
        }
    }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signerDigests(info: PackageInfo): List<String> {
        if (Build.VERSION.SDK_INT >= 28) {
            val si = info.signingInfo ?: return emptyList()
            val signers = si.apkContentsSigners ?: si.signingCertificateHistory ?: return emptyList()
            return signers.map { sha256(it.toByteArray()) }.distinct()
        }
        val sigs = info.signatures ?: return emptyList()
        return sigs.map { sha256(it.toByteArray()) }.distinct()
    }

    companion object {
        const val CACHE_SUBDIR = "modmenu"
        const val PICKED_PREFIX = "picked-"

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

/** Gate izin Android nyata. */
class AndroidModPermissionGate(private val context: Context) : ModPermissionGate {
    override fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    override fun notificationsRequired(): Boolean = Build.VERSION.SDK_INT >= 33

    override fun notificationsGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
}

/** Perakitan dependensi Android untuk [ModMenuViewModel]. */
object ModMenuViewModelFactory {
    fun create(context: Context): ViewModelProvider.Factory {
        val app = context.applicationContext
        val repo = ModTargetRepository(app)
        val presetDir = File(app.filesDir, "modmenu")
        val store = ModPresetStore(presetDir)
        val templates = runCatching {
            app.assets.open(ModTemplates.ASSET_PATH).bufferedReader().use { it.readText() }
        }.map { ModTemplates.parse(it) }.getOrDefault(emptyList())
        val sdkReadme = {
            app.assets.open("modbridge/sdk/README.md").bufferedReader().use { it.readText() }
        }
        // Rev G.1: store rules hook per-target + orkestrator Suntik SDK.
        val hookRuleStore = HookRuleStore(presetDir)
        val injector = ModbridgeInjector(AndroidInjectEnv(app))
        return viewModelFactory {
            initializer {
                ModMenuViewModel(
                    listInstalled = repo::listInstalledApps,
                    scanInstalled = repo::scanInstalled,
                    scanApk = { uri -> repo.scanApk(uri) },
                    deleteApk = { path -> runCatching { File(path).delete() } },
                    presetStore = store,
                    templates = templates,
                    permissionGate = AndroidModPermissionGate(app),
                    overlay = ServiceModOverlayController(app),
                    sdkText = sdkReadme,
                    hookRuleStore = hookRuleStore,
                    injector = injector,
                    sdkInt = Build.VERSION.SDK_INT,
                    selfPackage = app.packageName,
                )
            }
        }
    }
}
