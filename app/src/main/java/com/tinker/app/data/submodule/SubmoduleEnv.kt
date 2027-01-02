package com.tinker.app.data.submodule

import android.content.Context
import java.io.File

/**
 * Akses ke sumber daya perangkat yang dibutuhkan alur Rev F: folder cache
 * internal + pembacaan asset (modul + keystore). Diabstraksi supaya
 * `SubmoduleViewModel` bisa diuji di JVM dengan [FakeSubmoduleEnv].
 */
interface SubmoduleEnv {
    /** `cacheDir/submodule` — semua berkas kerja Rev F (APK, unsigned, signed). */
    val cacheDir: File

    /** Baca asset mentah; `null` bila tidak ada / gagal. Path relatif terhadap `assets/`. */
    fun readAsset(path: String): ByteArray?

    /** Nama entri di folder asset [dir] (mis. `"modules"` → `["opt", ...]`). */
    fun listAssets(dir: String): List<String>
}

/** Implementasi Android: aset dari `AssetManager`, cache dari `cacheDir`. */
class AndroidSubmoduleEnv(context: Context) : SubmoduleEnv {
    private val appContext = context.applicationContext

    override val cacheDir: File
        get() = File(appContext.cacheDir, SubmoduleApk.CACHE_SUBDIR)

    override fun readAsset(path: String): ByteArray? = runCatching {
        appContext.assets.open(path).use { it.readBytes() }
    }.getOrNull()

    override fun listAssets(dir: String): List<String> = runCatching {
        appContext.assets.list(dir)?.toList().orEmpty()
    }.getOrDefault(emptyList())
}
