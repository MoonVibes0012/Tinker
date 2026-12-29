package com.tinker.app.data.apk

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Helper SAF (Storage Access Framework) untuk Rustify T1.
 *
 * - [openApkIntent] — `ACTION_OPEN_DOCUMENT`, mime APK; hasil [Uri] disalin
 *   ke cache internal supaya native bisa membaca path absolut.
 * - [createReportIntent] — `ACTION_CREATE_DOCUMENT` untuk Export JSON.
 *
 * Tanpa izin storage legacy: SAF memberi akses per-berkas lewat grant URI.
 */
object ApkPicker {

    const val MIME_APK = "application/vnd.android.package-archive"
    private const val MIME_JSON = "application/json"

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

    /** Salin isi URI pilihan ke `cacheDir`; kembalikan path absolutnya. IO dispatcher. */
    suspend fun copyToInternalCache(context: Context, uri: Uri): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val target = File(context.cacheDir, "rustify-apk-${System.currentTimeMillis()}.apk")
                context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "stream input dari URI kosong" }
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                target.absolutePath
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
