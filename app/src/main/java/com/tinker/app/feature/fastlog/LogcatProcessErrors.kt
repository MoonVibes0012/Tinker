package com.tinker.app.feature.fastlog

/**
 * Klasifikasi error proses logcat menjadi [FastLogError] terstruktur (rev D).
 *
 * Murni (tanpa Android) supaya bisa diuji di JVM. Dipakai saat proses logcat
 * berhenti: exit code + stderr + diagnostik stdout → kode machine-readable
 * (`read_logs_required` / `logcat_exit` / `logcat_spawn_failed`) + detail JSON
 * (exit code, stderr, context) untuk kartu error. Tidak pernah ada baris
 * stderr/`logcat berhenti` yang masuk daftar log.
 */
object LogcatProcessErrors {
    const val CODE_READ_LOGS_REQUIRED = "read_logs_required"
    const val CODE_LOGCAT_EXIT = "logcat_exit"
    const val CODE_LOGCAT_SPAWN_FAILED = "logcat_spawn_failed"

    /** Penanda izin ditolak di stderr/stdout logcat (berbagai versi Android). */
    private val PERMISSION_MARKERS = listOf(
        "Permission Denial",
        "Permission denied",
        "requires android.permission.READ_LOGS",
        "not allowed to read",
        "Failed to get access to the logd socket",
        "Operation not permitted",
    )

    /**
     * @param exit null = proses tidak pernah berjalan (spawn gagal).
     * @param external true untuk mode External (log PID app lain).
     * @return error terstruktur, atau null bila proses berhenti normal
     *   (exit 0 tanpa penanda masalah).
     */
    fun classify(
        exit: Int?,
        stderr: String,
        diagnostics: String = "",
        context: String,
        external: Boolean,
    ): FastLogError? {
        val text = listOf(stderr.trim(), diagnostics.trim())
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        if (exit == null) return spawnFailed(context, text)

        val permission = PERMISSION_MARKERS.any { text.contains(it, ignoreCase = true) }
        val unexpectedEof = text.contains("unexpected EOF", ignoreCase = true)
        // Di Android modern logd menutup koneksi saat READ_LOGS tidak ada:
        // `read: unexpected EOF!` + exit 1. Di mode External itu izin, bukan bug.
        if (permission || (external && exit != 0 && unexpectedEof)) {
            return processError(
                code = CODE_READ_LOGS_REQUIRED,
                message = "Live log butuh izin READ_LOGS. Grant via adb: " +
                    "adb shell pm grant com.tinker.app android.permission.READ_LOGS " +
                    "(debug build) — atau pakai Import Dump.",
                exit = exit,
                text = text,
                context = context,
            )
        }
        if (exit != 0) {
            return processError(
                code = CODE_LOGCAT_EXIT,
                message = "Proses logcat berhenti (exit $exit).",
                exit = exit,
                text = text,
                context = context,
            )
        }
        return null
    }

    /** Proses gagal dijalankan (ProcessBuilder melempar / tidak pernah start). */
    fun spawnFailed(context: String, detail: String): FastLogError = FastLogError(
        code = CODE_LOGCAT_SPAWN_FAILED,
        message = "Tidak bisa menjalankan proses logcat.",
        detailJson = FastLogErrorDetail.build(
            code = CODE_LOGCAT_SPAWN_FAILED,
            message = "ProcessBuilder logcat gagal.",
            detail = detail.ifBlank { null },
            context = context,
            stage = "spawn",
        ),
    )

    private fun processError(
        code: String,
        message: String,
        exit: Int,
        text: String,
        context: String,
    ): FastLogError {
        val detail = buildString {
            append("exit=").append(exit)
            if (text.isNotEmpty()) append('\n').append("stderr=").append(text)
        }
        return FastLogError(
            code = code,
            message = message,
            detailJson = FastLogErrorDetail.build(
                code = code,
                message = message,
                detail = detail,
                context = context,
                stage = "process",
            ),
        )
    }
}
