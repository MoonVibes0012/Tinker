package com.tinker.app.data.submodule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Tes JVM Rev F — [SubmoduleApk]: deteksi ABI ringan dari nama entry ZIP
 * (tanpa Android), aturan dukungan arm64-v8a, nama saran simpan, dan
 * pembersihan folder kerja.
 */
class SubmoduleApkTest {

    private fun tempDir(): File =
        File(System.getProperty("java.io.tmpdir"), "tinker-subapk-test-" + System.nanoTime()).apply { mkdirs() }

    private fun zipOf(dir: File, name: String, entries: List<String>): File {
        val file = File(dir, name)
        ZipOutputStream(file.outputStream().buffered()).use { out ->
            for (entry in entries) {
                out.putNextEntry(ZipEntry(entry))
                out.write(byteArrayOf(1, 2, 3, 4))
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun scan_no_native_libs_is_supported_and_will_add_arm64() {
        val dir = tempDir()
        val apk = zipOf(dir, "nolib.apk", listOf("AndroidManifest.xml", "classes.dex", "resources.arsc"))
        val scan = SubmoduleApk.scanAbis(apk.absolutePath)
        assertTrue(scan is AbiScan.Ok)
        scan as AbiScan.Ok
        assertTrue(scan.abis.isEmpty())
        assertFalse(scan.hasNativeLibs)
        assertTrue("tanpa native lib boleh", scan.supported)
        assertTrue(scan.summary.contains("arm64-v8a"))
        dir.deleteRecursively()
    }

    @Test
    fun scan_arm64_only_is_supported() {
        val dir = tempDir()
        val apk = zipOf(
            dir, "arm64.apk",
            listOf("AndroidManifest.xml", "lib/arm64-v8a/libfoo.so", "lib/arm64-v8a/libtinker_opt.so"),
        )
        val scan = SubmoduleApk.scanAbis(apk.absolutePath) as AbiScan.Ok
        assertEquals(listOf("arm64-v8a"), scan.abis)
        assertTrue(scan.hasNativeLibs)
        assertTrue(scan.hasArm64V8a)
        assertTrue(scan.supported)
        assertEquals("arm64-v8a", scan.summary)
        dir.deleteRecursively()
    }

    @Test
    fun scan_only_armeabi_v7a_is_unsupported() {
        val dir = tempDir()
        val apk = zipOf(dir, "v7a.apk", listOf("AndroidManifest.xml", "lib/armeabi-v7a/libfoo.so"))
        val scan = SubmoduleApk.scanAbis(apk.absolutePath) as AbiScan.Ok
        assertEquals(listOf("armeabi-v7a"), scan.abis)
        assertFalse(scan.hasArm64V8a)
        assertFalse("hanya ABI lain harus ditolak", scan.supported)
        assertTrue(scan.summary.contains("armeabi-v7a"))
        assertTrue(scan.summary.contains("Tidak didukung"))
        dir.deleteRecursively()
    }

    @Test
    fun scan_mixed_abis_with_arm64_is_supported() {
        val dir = tempDir()
        val apk = zipOf(
            dir, "mix.apk",
            listOf(
                "AndroidManifest.xml",
                "lib/armeabi-v7a/liba.so",
                "lib/arm64-v8a/liba.so",
                "lib/x86_64/liba.so",
            ),
        )
        val scan = SubmoduleApk.scanAbis(apk.absolutePath) as AbiScan.Ok
        assertEquals(listOf("arm64-v8a", "armeabi-v7a", "x86_64"), scan.abis)
        assertTrue(scan.supported)
        dir.deleteRecursively()
    }

    @Test
    fun scan_non_zip_is_invalid_with_detail() {
        val dir = tempDir()
        val file = File(dir, "bukan.apk")
        file.writeText("halo ini teks biasa, bukan zip")
        val scan = SubmoduleApk.scanAbis(file.absolutePath)
        assertTrue(scan is AbiScan.Invalid)
        assertTrue((scan as AbiScan.Invalid).detail.isNotEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun scan_missing_file_is_invalid() {
        val dir = tempDir()
        val scan = SubmoduleApk.scanAbis(File(dir, "hilang.apk").absolutePath)
        assertTrue(scan is AbiScan.Invalid)
        dir.deleteRecursively()
    }

    @Test
    fun abi_of_lib_entry_parses_only_lib_paths() {
        assertEquals("arm64-v8a", SubmoduleApk.abiOfLibEntry("lib/arm64-v8a/libfoo.so"))
        assertEquals("armeabi-v7a", SubmoduleApk.abiOfLibEntry("lib/armeabi-v7a/libfoo.so"))
        assertEquals("x86", SubmoduleApk.abiOfLibEntry("lib/x86/bar.so"))
        assertNull(SubmoduleApk.abiOfLibEntry("lib/"))
        assertNull(SubmoduleApk.abiOfLibEntry("lib/tanpa-slash.so"))
        assertNull(SubmoduleApk.abiOfLibEntry("assets/lib/arm64-v8a/libfoo.so"))
        assertNull(SubmoduleApk.abiOfLibEntry("classes.dex"))
    }

    @Test
    fun suggested_save_name_sanitizes_and_keeps_apk_suffix() {
        assertEquals("tinker-base-1.apk", SubmoduleApk.suggestedSaveName("base.apk", 1))
        assertEquals("tinker-app_v2.0-99.apk", SubmoduleApk.suggestedSaveName("app_v2.0", 99))
        assertEquals("tinker-a_b_c-5.apk", SubmoduleApk.suggestedSaveName("a b/c!.apk", 5))
        assertEquals("tinker-app-7.apk", SubmoduleApk.suggestedSaveName("", 7))
        assertEquals("tinker-app-8.apk", SubmoduleApk.suggestedSaveName("...", 8))
    }

    @Test
    fun cleanup_dir_removes_contents_but_keeps_dir() {
        val dir = tempDir()
        File(dir, "a.apk").writeText("a")
        File(dir, "sub").mkdirs()
        File(dir, "sub/b.bin").writeText("b")
        SubmoduleApk.cleanupDir(dir)
        assertTrue(dir.isDirectory)
        assertEquals(0, dir.listFiles().orEmpty().size)
        // idempoten pada direktori tak ada
        SubmoduleApk.cleanupDir(File(dir, "tidak-ada"))
        dir.deleteRecursively()
    }

    @Test
    fun cache_subdir_and_target_abi_constants() {
        assertEquals("submodule", SubmoduleApk.CACHE_SUBDIR)
        assertEquals("arm64-v8a", SubmoduleApk.TARGET_ABI)
        assertEquals("picked-", SubmoduleApk.PICKED_PREFIX)
    }
}
