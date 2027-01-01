package com.tinker.app.data.submodule

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.tinker.app.data.apk.ApkPicker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** Hasil deteksi ABI ringan dari isi ZIP APK (Kotlin, java.util.zip). */
sealed interface AbiScan {
    /** ZIP terbaca; [abis] = himpunan ABI dari entri `lib/<abi>/...` (urut). */
    data class Ok(val abis: List<String>) : AbiScan {
        val hasNativeLibs: Boolean get() = abis.isNotEmpty()
        val hasArm64V8a: Boolean get() = abis.contains("arm64-v8a")

        /**
         * Aturan Rev F: tanpa native lib → boleh (tambah arm64-v8a); ada
         * arm64-v8a → boleh; hanya ABI lain → tidak didukung.
         */
        val supported: Boolean get() = !hasNativeLibs || hasArm64V8a

        /** Ringkasan pendek untuk kartu APK target. */
        val summary: String
            get() = when {
                !hasNativeLibs -> "Tanpa native lib — arm64-v8a akan ditambahkan"
                hasArm64V8a -> abis.joinToString(", ")
                else -> "Tidak didukung: ${abis.joinToString(", ")} (butuh arm64-v8a)"
            }
    }

    /** Bukan ZIP / rusak — detail teknis untuk UI. */
    data class Invalid(val detail: String) : AbiScan
}

/** APK pilihan user yang sudah disalin ke cache internal. */
data class CachedApk(
    val displayName: String,
    val cachePath: String,
    val sizeBytes: Long,
)

/**
 * Helper berkas Rev F — pola sama dengan [ApkPicker] (SAF → salin ke cache
 * internal → native hanya menerima path absolut), tapi memakai subfolder
 * `cacheDir/submodule` sendiri supaya tidak mengganggu cache Rustify.
 *
 * Rust module inserter menulis `unsigned-<ts>.apk` di folder yang sama
 * dengan APK input (`cacheDir/submodule`), lalu [ModuleSigner] menulis
 * `signed-<ts>.apk` di folder yang sama.
 */
object SubmoduleApk {
    const val CACHE_SUBDIR = "submodule"
    const val PICKED_PREFIX = "picked-"
    const val TARGET_ABI = "arm64-v8a"

    /** Batas salinan APK target (sama dengan batas ApkPicker). */
    const val MAX_APK_BYTES: Long = ApkPicker.MAX_APK_BYTES

    fun openApkIntent(): Intent = ApkPicker.openApkIntent()

    /** Intent SAF simpan APK hasil (mime APK). */
    fun createSaveIntent(suggestedName: String): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = ApkPicker.MIME_APK
            putExtra(Intent.EXTRA_TITLE, suggestedName)
        }

    /**
     * Scan ringan ABI dari nama entry ZIP `lib/<abi>/...`. Murni `java.util.zip`
     * (bisa diuji di JVM dengan berkas nyata). Bukan validasi APK lengkap —
     * Rust tetap memvalidasi magic/isi ZIP saat menyisipkan.
     */
    fun scanAbis(apkPath: String): AbiScan = try {
        val abis = sortedSetOf<String>()
        ZipFile(apkPath).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                abiOfLibEntry(entries.nextElement().name)?.let(abis::add)
            }
        }
        AbiScan.Ok(abis.toList())
    } catch (t: Throwable) {
        AbiScan.Invalid(t.message ?: t.javaClass.simpleName)
    }

    /** `lib/arm64-v8a/libx.so` → `arm64-v8a`; nama lain → `null`. */
    fun abiOfLibEntry(name: String): String? {
        if (!name.startsWith("lib/")) return null
        val rest = name.removePrefix("lib/")
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        return rest.substring(0, slash)
    }

    /** Nama berkas saran untuk SAF CreateDocument: `tinker-<nama>-<ts>.apk`. */
    fun suggestedSaveName(displayName: String, nowMs: Long = System.currentTimeMillis()): String {
        val base = displayName.removeSuffix(".apk")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_', '.')
            .ifEmpty { "app" }
        return "tinker-$base-$nowMs.apk"
    }

    /**
     * Salin URI SAF ke `cacheDir/submodule/picked-<ts>.apk` (membersihkan isi
     * folder kerja dulu). Gagal (IOException / kosong / > batas) → Result.failure,
     * tanpa menyisakan berkas setengah jadi.
     */
    suspend fun copyApkToCache(context: Context, uri: Uri): Result<CachedApk> =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.cacheDir, CACHE_SUBDIR)
                cleanupDir(dir)
                dir.mkdirs()
                val target = File(dir, "$PICKED_PREFIX${System.currentTimeMillis()}.apk")
                try {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IOException("ContentResolver tidak memberi stream untuk URI ini")
                    ApkPicker.copyStream(input, target, MAX_APK_BYTES)
                    val displayName = ApkPicker.displayName(context, uri) ?: target.name
                    CachedApk(
                        displayName = displayName,
                        cachePath = target.absolutePath,
                        sizeBytes = target.length(),
                    )
                } catch (e: CancellationException) {
                    target.delete()
                    throw e
                } catch (e: Throwable) {
                    target.delete()
                    throw e
                }
            }
        }

    /** Tulis [file] ke URI hasil ACTION_CREATE_DOCUMENT. IO dispatcher. */
    suspend fun writeToUri(context: Context, uri: Uri, file: File): Result<Unit> =
        ApkPicker.writeFile(context, uri, file)

    /** Hapus seluruh isi `cacheDir/submodule` (APK, unsigned, signed, modul). */
    fun cleanupCache(context: Context) {
        cleanupDir(File(context.cacheDir, CACHE_SUBDIR))
    }

    /** Hapus isi direktori kerja [dir] tanpa menghapus direktori itu sendiri. */
    fun cleanupDir(dir: File) {
        runCatching {
            dir.listFiles()?.forEach { entry ->
                runCatching { entry.deleteRecursively() }
            }
        }
    }
}
