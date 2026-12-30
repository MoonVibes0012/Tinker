package com.tinker.app.feature.fastlog

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatProcessErrorsTest {

    private val ctx = "logcat -v threadtime --pid=1234"

    @Test
    fun `exit 1 with unexpected eof in external maps to read_logs_required`() {
        val err = LogcatProcessErrors.classify(
            exit = 1,
            stderr = "read: unexpected EOF!",
            context = ctx,
            external = true,
        )
        assertNotNull(err)
        assertEquals("read_logs_required", err!!.code)
        val detail = JSONObject(err.detailJson)
        assertEquals("read_logs_required", detail.getString("code"))
        assertEquals("process", detail.getString("stage"))
        assertTrue(detail.getString("detail").contains("exit=1"))
        assertTrue(detail.getString("detail").contains("unexpected EOF"))
        assertEquals(ctx, detail.getString("context"))
        assertTrue(err.message.contains("READ_LOGS"))
    }

    @Test
    fun `permission denial marker maps to read_logs_required even on exit 0`() {
        val err = LogcatProcessErrors.classify(
            exit = 0,
            stderr = "java.lang.SecurityException: Permission Denial: reading logs requires android.permission.READ_LOGS",
            context = ctx,
            external = true,
        )
        assertEquals("read_logs_required", err!!.code)
    }

    @Test
    fun `non-zero exit without permission marker maps to logcat_exit`() {
        val err = LogcatProcessErrors.classify(
            exit = 2,
            stderr = "logcat: invalid option -- 'x'",
            context = ctx,
            external = true,
        )
        assertEquals("logcat_exit", err!!.code)
        val detail = JSONObject(err.detailJson)
        assertEquals("process", detail.getString("stage"))
        assertTrue(detail.getString("detail").contains("exit=2"))
        assertTrue(detail.getString("detail").contains("invalid option"))
        assertTrue(err.message.contains("exit 2"))
    }

    @Test
    fun `null exit maps to logcat_spawn_failed`() {
        val err = LogcatProcessErrors.classify(exit = null, stderr = "", context = ctx, external = true)
        assertEquals("logcat_spawn_failed", err!!.code)
        val detail = JSONObject(err.detailJson)
        assertEquals("spawn", detail.getString("stage"))
    }

    @Test
    fun `clean exit is not an error`() {
        assertNull(LogcatProcessErrors.classify(exit = 0, stderr = "", context = ctx, external = true))
        assertNull(LogcatProcessErrors.classify(exit = 0, stderr = "   ", diagnostics = "", context = ctx, external = false))
    }

    @Test
    fun `stdout diagnostic unexpected eof in external is read_logs_required`() {
        val err = LogcatProcessErrors.classify(
            exit = 1,
            stderr = "",
            diagnostics = "read: unexpected EOF!",
            context = ctx,
            external = true,
        )
        assertEquals("read_logs_required", err!!.code)
    }

    @Test
    fun `error titles are specific for process and import codes`() {
        assertEquals("Izin READ_LOGS diperlukan", FastLogErrorTitles.title("read_logs_required"))
        assertEquals("Proses logcat berhenti", FastLogErrorTitles.title("logcat_exit"))
        assertEquals("Gagal menjalankan logcat", FastLogErrorTitles.title("logcat_spawn_failed"))
        assertEquals("PID tidak valid", FastLogErrorTitles.title("invalid_pid"))
        assertEquals("Bukan berkas teks", FastLogErrorTitles.title("not_text"))
        assertEquals("Berkas kosong", FastLogErrorTitles.title("empty_file"))
        assertEquals("FastLog gagal", FastLogErrorTitles.title("kode_tidak_dikenal"))
    }
}
