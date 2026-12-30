package com.tinker.app.data.apk

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Helper SAF (Storage Access Framework) untuk Rustify T1.
 *
 * - [openApkIntent] — `ACTION_OPEN_DOCUMENT`, mime APK. Hasil SAF adalah
 *   `content://` URI (bukan path filesystem), jadi [copyToInternalCache]
 *   menyalinnya ke `cacheDir/rustify/picked-<ts>.apk` dan native hanya
 *   menerima path absolut file cache.
 * - [createReportIntent] — `ACTION_CREATE_DOCUMENT` untuk Export JSON.
 *
 * Tanpa izin storage legacy: SAF memberi akses per-berkas lewat grant URI.
 */
object ApkPicker {

    const val MIME_APK = "application/vnd.android.package-archive"
    private const val MIME_JSON = "application/json"

    /** Subfolder cache internal khusus salinan APK Rustify. */
    private const val CACHE_SUBDIR = "rustify"

    /** Prefix berkas salinan APK di cache Rustify (`picked-<ts>.apk`). */
    private const val PICKED_PREFIX = "picked-"

    /** Batas aman salinan APK (cache internal bukan tempat menyimpan file raksasa). */
    const val MAX_APK_BYTES: Long = 512L * 1024 * 1024

    fun openApkIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = MIME_APK
        }

    fun createReportIntent(suggestedName: String): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = MIME_JSON
            putExtra(Intent.EXTRA_TITLE, suggestedName)
        }

    /** Nama tampilan berkas dari URI SAF (best-effort; `null` kalau tidak tersedia). */
    fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
    }.getOrNull()

    /**
     * Salin [input] ke [target]. Gagal (IOException) kalau berkas kosong
     * (0 byte) atau melebihi [maxBytes]; [target] dihapus lagi saat gagal.
     * Murni Java IO — bisa diuji di JVM tanpa Android.
     */
    @Throws(IOException::class)
    fun copyStream(input: InputStream, target: File, maxBytes: Long = MAX_APK_BYTES): Long {
        target.parentFile?.mkdirs()
        var total = 0L
        try {
            input.use { src ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = src.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) {
                            throw IOException("APK melebihi batas $maxBytes byte")
                        }
                        out.write(buffer, 0, n)
                    }
                    out.flush()
                }
            }
            if (total <= 0L) throw IOException("berkas kosong (0 byte)")
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
        return total
    }

    /**
     * Salin isi URI pilihan SAF ke `cacheDir/rustify/picked-<ts>.apk` dan
     * kembalikan path absolutnya. Salinan lama dibersihkan dulu supaya cache
     * tidak menumpuk APK.
     */
    suspend fun copyToInternalCache(context: Context, uri: Uri): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                cleanupCache(context)
                val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
                val target = File(dir, "$PICKED_PREFIX${System.currentTimeMillis()}.apk")
                try {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IOException("ContentResolver tidak memberi stream untuk URI ini")
                    copyStream(input, target)
                    target.absolutePath
                } catch (e: CancellationException) {
                    target.delete()
                    throw e
                } catch (e: Throwable) {
                    target.delete()
                    throw e
                }
            }
        }

    /** Hapus satu salinan cache APK (dipanggil setelah analisis / saat error). */
    fun deleteCached(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching { File(path).delete() }
    }

    /**
     * Cari salinan APK terbaru yang masih valid di [dir] (rev E.1). Dipakai
     * saat memulihkan laporan terakhir: laporan tanpa berkas APK tidak bisa
     * di-scaffold, jadi harus dideteksi. Murni java.io.File — diuji di JVM.
     */
    fun findLatestApk(dir: File): File? {
        val files = dir.listFiles { file ->
            file.isFile && file.name.startsWith(PICKED_PREFIX) && file.name.endsWith(".apk") && file.length() > 0L
        } ?: return null
        return files.maxWithOrNull(compareBy<File> { it.lastModified() }.thenBy { it.name })
    }

    /** Path absolut salinan APK terbaru di cache Rustify, atau null bila tidak ada. */
    fun findLatestCachedApk(context: Context): String? =
        findLatestApk(File(context.cacheDir, CACHE_SUBDIR))?.absolutePath

    /** Hapus semua salinan APK lama di `cacheDir/rustify`. */
    fun cleanupCache(context: Context) {
        runCatching {
            File(context.cacheDir, CACHE_SUBDIR)
                .listFiles()
                ?.forEach { if (it.isFile) it.delete() }
        }
    }

    /** Tulis isi [file] ke URI hasil `ACTION_CREATE_DOCUMENT`. IO dispatcher. */
    suspend fun writeFile(context: Context, uri: Uri, file: File): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openOutputStream(uri).use { output ->
                    requireNotNull(output) { "stream output dari URI kosong" }
                    file.inputStream().use { input ->
                        input.copyTo(output)
                        output.flush()
                    }
                }
            }
        }

    /** Tulis JSON laporan ke URI hasil `ACTION_CREATE_DOCUMENT`. IO dispatcher. */
    suspend fun writeJson(context: Context, uri: Uri, json: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openOutputStream(uri).use { output ->
                    requireNotNull(output) { "stream output dari URI kosong" }
                    output.write(json.toByteArray(Charsets.UTF_8))
                }
            }
        }
}
