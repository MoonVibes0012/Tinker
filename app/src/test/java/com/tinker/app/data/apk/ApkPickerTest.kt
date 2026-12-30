package com.tinker.app.data.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** Tes JVM murni untuk alur salin SAF→cache (tanpa Android Context). */
class ApkPickerTest {

    private fun tempDir(): File =
        File(System.getProperty("java.io.tmpdir"), "tinker-picker-test-" + System.nanoTime()).apply { mkdirs() }

    @Test
    fun `copyStream writes all bytes and returns size`() {
        val dir = tempDir()
        val target = File(dir, "picked-1.apk")
        val payload = ByteArray(200_000) { (it % 251).toByte() }

        val written = ApkPicker.copyStream(ByteArrayInputStream(payload), target)

        assertEquals(payload.size.toLong(), written)
        assertEquals(payload.size.toLong(), target.length())
        assertTrue(target.readBytes().contentEquals(payload))
        dir.deleteRecursively()
    }

    @Test
    fun `copyStream rejects empty stream and leaves no file`() {
        val dir = tempDir()
        val target = File(dir, "picked-empty.apk")

        val error = assertThrows(IOException::class.java) {
            ApkPicker.copyStream(ByteArrayInputStream(ByteArray(0)), target)
        }

        assertTrue(error.message.orEmpty().contains("kosong"))
        assertFalse(target.exists())
        dir.deleteRecursively()
    }

    @Test
    fun `copyStream rejects file over max bytes and cleans partial file`() {
        val dir = tempDir()
        val target = File(dir, "picked-big.apk")

        val error = assertThrows(IOException::class.java) {
            ApkPicker.copyStream(ByteArrayInputStream(ByteArray(1000)), target, maxBytes = 512)
        }

        assertTrue(error.message.orEmpty().contains("melebihi batas"))
        assertFalse("file sebagian harus dihapus", target.exists())
        dir.deleteRecursively()
    }

    @Test
    fun `findLatestApk ignores blueprint zips empty files and returns newest picked apk`() {
        val dir = tempDir()
        val older = File(dir, "picked-1000.apk").apply { writeText("apk-lama") }
        val newer = File(dir, "picked-2000.apk").apply { writeText("apk-baru") }
        older.setLastModified(1_000_000L)
        newer.setLastModified(2_000_000L)
        // Bukan kandidat: zip blueprint, berkas kosong, nama lain.
        File(dir, "blueprint-3000.zip").apply { writeText("zip") }.setLastModified(3_000_000L)
        File(dir, "picked-4000.apk").apply { writeText("") }.setLastModified(4_000_000L)
        File(dir, "lain.apk").apply { writeText("x") }.setLastModified(5_000_000L)

        assertEquals(newer.absolutePath, ApkPicker.findLatestApk(dir)?.absolutePath)
        dir.deleteRecursively()
    }

    @Test
    fun `findLatestApk returns null when only non apk files exist`() {
        val dir = tempDir()
        File(dir, "blueprint-1.zip").writeText("zip")
        File(dir, "picked-1.apk").writeText("")

        assertEquals(null, ApkPicker.findLatestApk(dir))
        assertEquals(null, ApkPicker.findLatestApk(File(dir, "tidak-ada")))
        dir.deleteRecursively()
    }
}
