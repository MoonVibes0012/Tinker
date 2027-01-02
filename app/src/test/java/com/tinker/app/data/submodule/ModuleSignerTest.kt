package com.tinker.app.data.submodule

import com.android.apksig.ApkVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Tes JVM Rev F — [ModuleSigner]: keystore PKCS12 personal di assets
 * menandatangani APK dummy (v1 + v2, minSdk 26), hasilnya terverifikasi oleh
 * [ApkVerifier] dan entry asli tetap utuh. Juga error path: berkas hilang,
 * password salah → [SignResult.Error] tanpa meninggalkan berkas signed/.part.
 */
class ModuleSignerTest {

    private fun tempDir(): File =
        File(System.getProperty("java.io.tmpdir"), "tinker-sign-test-" + System.nanoTime()).apply { mkdirs() }

    private fun keystoreBytes(): ByteArray {
        val candidates = listOf(
            File("src/main/assets/signing/tinker-module-signer.p12"),
            File("app/src/main/assets/signing/tinker-module-signer.p12"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("keystore test tidak ditemukan (cwd=${File(".").absolutePath})")
        return file.readBytes()
    }

    private fun writeFixtureApk(target: File): File {
        ZipOutputStream(target.outputStream().buffered()).use { out ->
            out.putNextEntry(ZipEntry("AndroidManifest.xml"))
            out.write("<manifest/>".toByteArray())
            out.closeEntry()
            out.putNextEntry(ZipEntry("classes.dex"))
            out.write(ByteArray(64) { it.toByte() })
            out.closeEntry()
            out.putNextEntry(ZipEntry("lib/arm64-v8a/libtinker_opt.so"))
            out.write(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 2, 3))
            out.closeEntry()
        }
        return target
    }

    @Test
    fun sign_produces_verifiable_v1_and_v2_apk_and_keeps_entries() {
        val dir = tempDir()
        val input = writeFixtureApk(File(dir, "unsigned-123.apk"))

        val result = ModuleSigner.sign(input.absolutePath, keystoreBytes())

        assertTrue("hasil: $result", result is SignResult.Success)
        val success = result as SignResult.Success
        assertTrue(success.verifiedV1)
        assertTrue(success.verifiedV2)
        val signed = File(success.signedPath)
        assertTrue(signed.isFile)
        assertEquals("signed-123.apk", signed.name)
        assertEquals(signed.length(), success.signedBytes)
        assertTrue(success.signedBytes > 0)

        // Verifikasi independen lewat ApkVerifier (platform 21 → v1 + v2).
        val verified = ApkVerifier.Builder(signed)
            .setMinCheckedPlatformVersion(21)
            .build()
            .verify()
        assertTrue("isVerified: ${verified.errors}", verified.isVerified)
        assertTrue("v1", verified.isVerifiedUsingV1Scheme)
        assertTrue("v2", verified.isVerifiedUsingV2Scheme)

        // Blok signature v2 ada di dekat akhir berkas.
        val text = String(signed.readBytes(), Charsets.ISO_8859_1)
        assertTrue("APK Signing Block v2 harus ada", text.contains("APK Sig Block 42"))

        // Entry asli tetap ada; berkas signature v1 dibuat.
        val names = mutableSetOf<String>()
        ZipFile(signed).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                names += entry.name
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }
        assertTrue(names.contains("AndroidManifest.xml"))
        assertTrue(names.contains("classes.dex"))
        assertTrue(names.contains("lib/arm64-v8a/libtinker_opt.so"))
        assertTrue(names.any { it == "META-INF/MANIFEST.MF" })
        assertTrue(names.any { it.startsWith("META-INF/") && it.endsWith(".SF") })
        assertTrue(names.any { it.startsWith("META-INF/") && it.endsWith(".RSA") })

        // Tidak ada file .part tersisa; input unsigned tidak dihapus oleh signer.
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".part") })
        assertTrue(input.isFile)
        dir.deleteRecursively()
    }

    @Test
    fun sign_missing_unsigned_file_returns_error() {
        val dir = tempDir()
        val missing = File(dir, "unsigned-tidak-ada.apk")
        val result = ModuleSigner.sign(missing.absolutePath, keystoreBytes())
        assertTrue(result is SignResult.Error)
        assertTrue((result as SignResult.Error).message.contains("tidak ditemukan"))
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun sign_wrong_password_returns_error_and_cleans_up() {
        val dir = tempDir()
        val input = writeFixtureApk(File(dir, "unsigned-777.apk"))
        val result = ModuleSigner.sign(
            unsignedPath = input.absolutePath,
            keystoreBytes = keystoreBytes(),
            password = "password-salah",
        )
        assertTrue("hasil: $result", result is SignResult.Error)
        assertNotNull((result as SignResult.Error).message)
        assertFalse("tidak boleh ada APK signed", File(dir, "signed-777.apk").exists())
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".part") })
        assertTrue(input.isFile)
        dir.deleteRecursively()
    }

    @Test
    fun sign_corrupt_keystore_returns_error_with_detail() {
        val dir = tempDir()
        val input = writeFixtureApk(File(dir, "unsigned-888.apk"))
        val result = ModuleSigner.sign(input.absolutePath, "bukan-pkcs12".toByteArray())
        assertTrue(result is SignResult.Error)
        val error = result as SignResult.Error
        assertNotNull(error.detail)
        assertFalse(File(dir, "signed-888.apk").exists())
        dir.deleteRecursively()
    }

    @Test
    fun next_signed_file_replaces_unsigned_prefix_and_avoids_collision() {
        val dir = tempDir()
        val first = ModuleSigner.nextSignedFile(File(dir, "unsigned-42.apk"), dir)
        assertEquals("signed-42.apk", first.name)

        File(dir, "signed-42.apk").writeText("ada")
        val second = ModuleSigner.nextSignedFile(File(dir, "unsigned-42.apk"), dir)
        assertEquals("signed-42-1.apk", second.name)

        val other = ModuleSigner.nextSignedFile(File(dir, "hasil.apk"), dir)
        assertEquals("signed-hasil.apk", other.name)
        dir.deleteRecursively()
    }

    // ── Rev G.2.1 — regresi keystore kompatibel provider BC Android ──────────

    /** Cari urutan byte OID DER (tanpa tag/length) di dalam berkas. */
    private fun ByteArray.containsOid(hex: String): Boolean {
        val needle = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        if (needle.isEmpty() || needle.size > size) return false
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    /**
     * Rev G.2.1 — hotfix Android 8.1 (API 27):
     * `NoSuchAlgorithmException: no such algorithm: 1.2.840.113549.1.5.12 for
     * provider BC` terjadi karena p12 lama memakai PBES2/PBKDF2. Keystore
     * wajib memakai PBE legacy (pbeWithSHA1And3-KeyTripleDES-CBC) saja.
     */
    @Test
    fun keystore_uses_legacy_pbe_without_pbes2_or_pbkdf2_oid() {
        val bytes = keystoreBytes()
        assertFalse(
            "OID PBES2 (1.2.840.113549.1.5.13) tidak boleh ada di p12",
            bytes.containsOid("2a864886f70d01050d"),
        )
        assertFalse(
            "OID PBKDF2 (1.2.840.113549.1.5.12) tidak boleh ada di p12",
            bytes.containsOid("2a864886f70d01050c"),
        )
        assertTrue(
            "p12 harus memakai PBE legacy 3DES (1.2.840.113549.1.12.1.3)",
            bytes.containsOid("2a864886f70d010c0103"),
        )
    }

    @Test
    fun keystore_loads_alias_and_private_key_with_default_pkcs12_provider() {
        val ks = KeyStore.getInstance("PKCS12")
        keystoreBytes().inputStream().use { ks.load(it, ModuleSigner.STORE_PASSWORD.toCharArray()) }
        assertTrue("alias ${ModuleSigner.KEY_ALIAS} harus ada", ks.containsAlias(ModuleSigner.KEY_ALIAS))
        val key = ks.getKey(ModuleSigner.KEY_ALIAS, ModuleSigner.STORE_PASSWORD.toCharArray())
        assertTrue("harus PrivateKey, dapat: $key", key is PrivateKey)
        assertNotNull(ks.getCertificate(ModuleSigner.KEY_ALIAS))
    }
}
