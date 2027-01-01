package com.tinker.app.data.submodule

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

/** Hasil penandatanganan ulang APK unsigned (Rev F). */
sealed interface SignResult {
    data class Success(
        val signedPath: String,
        val signedBytes: Long,
        val verifiedV1: Boolean,
        val verifiedV2: Boolean,
    ) : SignResult

    data class Error(
        val message: String,
        val detail: String? = null,
    ) : SignResult
}

/**
 * Menandatangani ulang APK hasil sisip modul (Rev F) memakai `apksig`
 * (pure Java — jalan di Android maupun unit test JVM):
 *
 * - keystore PKCS12 personal di `assets/signing/tinker-module-signer.p12`
 *   (password + alias ada di konstanta di bawah — **BUKAN secret**, hanya
 *   untuk signing personal/debug; jangan dipakai untuk produksi);
 * - skema v1 + v2 (v3/v4 dimatikan), `minSdkVersion = 26`;
 * - entri `.so` di `lib/` yang tidak dikompresi di-align 16 KB (halaman 16 KB Android 15);
 * - hasil diverifikasi ulang dengan [ApkVerifier] (v1 diuji pada platform 21,
 *   v2 pada platform 26) + sertifikat penanda tangan harus cocok dengan
 *   sertifikat keystore;
 * - semua kegagalan → [SignResult.Error] dengan detail, berkas sementara
 *   dihapus dan tidak meninggalkan APK signed setengah jadi.
 *
 * Catatan: re-sign mengubah signature APK. App asli harus di-uninstall dulu
 * (data hilang), tidak bisa update dari Play, dan app dengan signature check
 * bisa menolak APK hasil re-sign.
 */
object ModuleSigner {

    /** Label kunci yang ditampilkan di kartu hasil UI. */
    const val SIGNING_KEY_LABEL = "Tinker personal (debug)"

    /** Path asset keystore PKCS12 personal. */
    const val KEYSTORE_ASSET = "signing/tinker-module-signer.p12"

    /** Alias kunci di keystore. */
    const val KEY_ALIAS = "tinker-module"

    /**
     * Password keystore personal. Sengaja didokumentasikan di kode/README:
     * ini BUKAN secret — hanya untuk debug/signing personal, bukan produksi.
     */
    const val STORE_PASSWORD = "tinker-module-debug"

    /** minSdk aplikasi Tinker (tidak diubah Rev F). */
    const val MIN_SDK = 26

    /** Alignment halaman 16 KB untuk .so yang tidak dikompresi (Android 15). */
    const val LIBRARY_PAGE_ALIGNMENT = 16 * 1024

    /** Platform minimum yang dipakai untuk memverifikasi skema v1. */
    private const val V1_CHECK_PLATFORM = 21

    private const val SIGNER_NAME = "TINKER_PERSONAL_DEBUG"

    /**
     * Tandatangani [unsignedPath] dengan [keystoreBytes] (PKCS12). Output:
     * `signed-<...>.apk` di folder yang sama dengan berkas unsigned.
     */
    fun sign(
        unsignedPath: String,
        keystoreBytes: ByteArray,
        password: String = STORE_PASSWORD,
        alias: String = KEY_ALIAS,
    ): SignResult {
        val input = File(unsignedPath)
        if (!input.isFile || input.length() == 0L) {
            return SignResult.Error("Berkas unsigned tidak ditemukan atau kosong.", unsignedPath)
        }
        val dir = input.absoluteFile.parentFile
            ?: return SignResult.Error("Folder cache tidak diketahui.", unsignedPath)
        val output = nextSignedFile(input, dir)
        val tmp = File(dir, ".${output.name}.part")
        var outputCreated = false
        try {
            val keyStore = KeyStore.getInstance("PKCS12")
            keystoreBytes.inputStream().use { stream ->
                keyStore.load(stream, password.toCharArray())
            }
            val key = keyStore.getKey(alias, password.toCharArray()) as? PrivateKey
                ?: return SignResult.Error("Kunci privat '$alias' tidak ditemukan di keystore PKCS12.")
            val cert = keyStore.getCertificate(alias) as? X509Certificate
                ?: return SignResult.Error("Sertifikat '$alias' tidak ditemukan di keystore PKCS12.")

            val signerConfig = ApkSigner.SignerConfig.Builder(
                SIGNER_NAME,
                key,
                listOf(cert),
            ).build()

            tmp.delete()
            ApkSigner.Builder(listOf(signerConfig))
                .setInputApk(input)
                .setOutputApk(tmp)
                .setMinSdkVersion(MIN_SDK)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(false)
                .setV4SigningEnabled(false)
                .setOtherSignersSignaturesPreserved(false)
                .setLibraryPageAlignmentBytes(LIBRARY_PAGE_ALIGNMENT)
                .build()
                .sign()

            if (!tmp.isFile || tmp.length() == 0L) {
                tmp.delete()
                return SignResult.Error("ApkSigner tidak menghasilkan berkas APK.")
            }
            if (output.exists()) output.delete()
            if (!tmp.renameTo(output)) {
                tmp.delete()
                return SignResult.Error(
                    "Gagal memindahkan APK hasil sign ke nama akhir.",
                    output.absolutePath,
                )
            }
            outputCreated = true

            // v1 diuji pada platform 21 (di platform >= 24 apksig hanya
            // melaporkan v2); v2 diuji pada minSdk 26.
            val legacy = ApkVerifier.Builder(output)
                .setMinCheckedPlatformVersion(V1_CHECK_PLATFORM)
                .build()
                .verify()
            val modern = ApkVerifier.Builder(output)
                .setMinCheckedPlatformVersion(MIN_SDK)
                .build()
                .verify()
            val v1 = legacy.isVerified && legacy.isVerifiedUsingV1Scheme
            val v2 = legacy.isVerified && legacy.isVerifiedUsingV2Scheme &&
                modern.isVerified && modern.isVerifiedUsingV2Scheme
            val certs = modern.signerCertificates + legacy.signerCertificates
            val certMatches = certs.any { it.encoded.contentEquals(cert.encoded) }

            if (!v1 || !v2 || !certMatches) {
                output.delete()
                outputCreated = false
                val errors = (legacy.errors + modern.errors)
                    .map { it.toString() }
                    .distinct()
                val detail = buildString {
                    append("v1=").append(v1)
                    append(", v2=").append(v2)
                    append(", certCocok=").append(certMatches)
                    if (errors.isNotEmpty()) append("; ").append(errors.joinToString("; "))
                }
                return SignResult.Error("Verifikasi APK hasil sign gagal.", detail)
            }
            return SignResult.Success(
                signedPath = output.absolutePath,
                signedBytes = output.length(),
                verifiedV1 = v1,
                verifiedV2 = v2,
            )
        } catch (t: Throwable) {
            tmp.delete()
            if (outputCreated) output.delete()
            return SignResult.Error(
                "Signing APK gagal: ${t.message ?: t.javaClass.simpleName}",
                "${t.javaClass.name}: ${t.message}",
            )
        }
    }

    /**
     * Nama output: `unsigned-<ts>.apk` → `signed-<ts>.apk`; nama lain →
     * `signed-<nama>`. Bila sudah ada, tambah suffix `-1`, `-2`, … supaya
     * tidak menimpa hasil lain di cache.
     */
    internal fun nextSignedFile(input: File, dir: File): File {
        val rawName = input.name
        val base = if (rawName.startsWith("unsigned-")) {
            "signed-${rawName.removePrefix("unsigned-")}"
        } else {
            "signed-$rawName"
        }
        var candidate = File(dir, base)
        if (!candidate.exists()) return candidate
        val stem = base.removeSuffix(".apk")
        var n = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem-$n.apk")
            n += 1
        }
        return candidate
    }
}
