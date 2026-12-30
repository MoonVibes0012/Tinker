package com.tinker.app.feature.fastlog

import com.tinker.app.data.logcat.BenchmarkOutcome
import com.tinker.app.data.logcat.LogLevels
import com.tinker.app.data.logcat.LogcatReader
import com.tinker.app.domain.model.LogEntry
import com.tinker.app.domain.model.LogStats
import org.json.JSONObject

/** Mode FastLog: 3 sumber log, masing-masing jujur soal izinnya. */
enum class FastLogMode(val label: String) {
    /** M1 — live log internal Tinker (logger sendiri, tanpa izin, selalu jalan). */
    Own("Own"),

    /** M2 — impor dump `.txt` lewat SAF (selalu jalan, offline). */
    Import("Import"),

    /** M3 — live PID app lain (butuh READ_LOGS di-grant via adb). */
    External("External");

    /** Tag footer: `own` / `import` / `external`. */
    val tag: String get() = name.lowercase()
}

/** Phase layar: idle → streaming (live) → imported (dump) → error. */
enum class FastLogPhase { Idle, Streaming, Imported, Error }

/** Error FastLog siap tampil: kode + pesan + JSON detail lengkap (bisa disalin). */
data class FastLogError(
    val code: String,
    val message: String,
    val detailJson: String,
)

/** State layar FastLog (rev C). */
data class FastLogUiState(
    val mode: FastLogMode = FastLogMode.Own,
    val phase: FastLogPhase = FastLogPhase.Idle,
    /** True saat salin/parse dump berjalan. */
    val busy: Boolean = false,
    /** Window log yang ditampilkan (baris terbaru di ekor; maks [FastLogWindow.UI_MAX]). */
    val entries: List<LogEntry> = emptyList(),
    /** Masih ada baris lebih lama di ring Rust yang bisa dimuat. */
    val hasOlder: Boolean = false,
    val stats: LogStats = LogStats(),
    /** Bitmask level aktif (V..A + Unknown); [LogLevels.ALL] = semua. */
    val levelsMask: Int = LogLevels.ALL,
    val query: String = "",
    val pidFilter: Int? = null,
    val subtitle: String = "app · Tinker (pid -)",
    val error: FastLogError? = null,
    val benchmark: BenchmarkOutcome? = null,
    /** Angka ms terakhir: parse import (Rust) atau poll+decode batch (Kotlin). */
    val lastMs: Double? = null,
    /** "parse" (dari Rust parse_ms) atau "poll" (diukur Kotlin). */
    val lastMsLabel: String = "poll",
    /** null = belum dicek. */
    val readLogsGranted: Boolean? = null,
    /** Banner informatif (mis. READ_LOGS belum di-grant). */
    val notice: String? = null,
    val externalPid: String = "",
    val processes: List<LogcatReader.ProcessInfo> = emptyList(),
)

/** Konstanta window UI — Rust menyimpan 100k, UI hanya memegang potongannya. */
object FastLogWindow {
    /** Baris terbaru yang dimuat ke state saat mulai / selesai import. */
    const val UI_LATEST = 5000

    /** Batas keras state UI (setelah "muat lebih lama"). */
    const val UI_MAX = 20_000

    /** Tambah entry baru di ekor; abaikan seq yang sudah ada; jaga batas UI_MAX. */
    fun append(current: List<LogEntry>, incoming: List<LogEntry>, max: Int = UI_MAX): List<LogEntry> {
        if (incoming.isEmpty()) return current
        val lastSeq = current.lastOrNull()?.seq ?: -1L
        val fresh = incoming.filter { it.seq > lastSeq }
        if (fresh.isEmpty()) return current
        val merged = current + fresh
        return if (merged.size > max) merged.subList(merged.size - max, merged.size) else merged
    }

    /** Tambah entry lebih lama di depan; abaikan seq yang sudah ada; jaga batas UI_MAX. */
    fun prependOlder(current: List<LogEntry>, older: List<LogEntry>, max: Int = UI_MAX): List<LogEntry> {
        if (older.isEmpty()) return current
        val first = current.firstOrNull()?.seq ?: Long.MAX_VALUE
        val before = older.filter { it.seq < first }
        if (before.isEmpty()) return current
        val merged = before + current
        return if (merged.size > max) merged.subList(0, max) else merged
    }
}

/** Banner jujur untuk M3 tanpa grant. */
object ExternalBanner {
    const val TEXT =
        "Live log app lain butuh READ_LOGS. Grant via adb:\n" +
            "adb shell pm grant com.tinker.app android.permission.READ_LOGS\n" +
            "(debug build) — atau gunakan Import Dump."
}

/**
 * Transisi state FastLog yang murni (tanpa Android) — diuji di JVM.
 *
 * Rev D: pindah mode TIDAK boleh menyisakan log/banner/stats mode lama.
 */
object FastLogTransitions {

    /** Subtitle default per mode (sebelum ada sesi aktif). */
    fun defaultSubtitle(mode: FastLogMode, ownPid: Int, externalPid: String): String = when (mode) {
        FastLogMode.Own -> "app · Tinker (pid $ownPid)"
        FastLogMode.Import -> "Import dump .txt"
        FastLogMode.External -> "External PID ${externalPid.ifEmpty { "-" }}"
    }

    /**
     * Pindah ke [next]: buang seluruh state tampilan mode lama — daftar log,
     * hasOlder, stats (→ idle), error, notice, benchmark, lastMs, filter —
     * lalu set subtitle default mode baru. Izin/daftar proses/PID dipertahankan.
     */
    fun selectMode(current: FastLogUiState, next: FastLogMode, ownPid: Int): FastLogUiState {
        if (current.mode == next) return current
        return FastLogUiState(
            mode = next,
            phase = FastLogPhase.Idle,
            busy = false,
            entries = emptyList(),
            hasOlder = false,
            stats = LogStats(),
            levelsMask = LogLevels.ALL,
            query = "",
            pidFilter = null,
            subtitle = defaultSubtitle(next, ownPid, current.externalPid),
            error = null,
            benchmark = null,
            lastMs = null,
            lastMsLabel = "poll",
            readLogsGranted = current.readLogsGranted,
            notice = if (next == FastLogMode.External && current.readLogsGranted == false) {
                ExternalBanner.TEXT
            } else {
                null
            },
            externalPid = current.externalPid,
            processes = current.processes,
        )
    }

    /**
     * Sumber yang ditulis di footer: `own` / `external` saat streaming,
     * `import` setelah impor sukses, `idle` saat tidak ada sesi aktif.
     */
    fun footerSource(state: FastLogUiState): String = when (state.phase) {
        FastLogPhase.Streaming -> state.stats.source.takeIf { it != "idle" } ?: state.mode.tag
        FastLogPhase.Imported -> "import"
        else -> "idle"
    }
}

/** Judul kartu error per kode machine-readable (dipakai ErrorCard, diuji JVM). */
object FastLogErrorTitles {
    fun title(code: String): String = when (code) {
        "copy_failed" -> "Gagal menyalin berkas"
        "empty_file" -> "Berkas kosong"
        "file_too_large" -> "Berkas terlalu besar"
        "not_text" -> "Bukan berkas teks"
        "unreadable" -> "Tidak bisa baca berkas"
        "empty_path" -> "Path kosong"
        "invalid_pid" -> "PID tidak valid"
        "panic" -> "FastLog gagal di native"
        "native_unavailable" -> "Native tidak tersedia"
        "bad_json" -> "Respons native tidak valid"
        "spawn_failed" -> "Gagal menjalankan logcat"
        LogcatProcessErrors.CODE_LOGCAT_SPAWN_FAILED -> "Gagal menjalankan logcat"
        LogcatProcessErrors.CODE_LOGCAT_EXIT -> "Proses logcat berhenti"
        LogcatProcessErrors.CODE_READ_LOGS_REQUIRED -> "Izin READ_LOGS diperlukan"
        else -> "FastLog gagal"
    }
}

/** Pembentuk JSON detail error FastLog (bisa disalin/di-screenshot dari HP). */
object FastLogErrorDetail {
    fun build(
        code: String,
        message: String,
        detail: String? = null,
        location: String? = null,
        context: String? = null,
        fileName: String? = null,
        fileSizeBytes: Long? = null,
        cachePath: String? = null,
        stage: String? = null,
    ): String {
        val json = JSONObject()
        json.put("code", code)
        json.put("message", message)
        if (!stage.isNullOrBlank()) json.put("stage", stage)
        if (!detail.isNullOrBlank()) json.put("detail", detail)
        if (!location.isNullOrBlank()) json.put("location", location)
        if (!context.isNullOrBlank()) json.put("context", context)
        if (!fileName.isNullOrBlank()) json.put("file_name", fileName)
        if (fileSizeBytes != null) json.put("file_size_bytes", fileSizeBytes)
        if (!cachePath.isNullOrBlank()) json.put("cache_path", cachePath)
        return json.toString(2)
    }
}
