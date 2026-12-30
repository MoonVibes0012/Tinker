package com.tinker.app.data.logcat

import com.tinker.app.TinkerNative
import com.tinker.app.domain.model.LogEntry
import com.tinker.app.domain.model.LogStats
import org.json.JSONObject

/** Bit level untuk `logSetFilter` — harus sama dengan `log_parser.rs`. */
object LogLevels {
    const val V = 1 shl 0
    const val D = 1 shl 1
    const val I = 1 shl 2
    const val W = 1 shl 3
    const val E = 1 shl 4
    const val F = 1 shl 5
    const val A = 1 shl 6
    const val UNKNOWN = 1 shl 7
    const val ALL = 0xFF
}

/** Hasil pemanggilan native FastLog — sukses berisi model, gagal berisi error terstruktur. */
sealed interface LogcatResult<out T> {
    data class Success<T>(val data: T) : LogcatResult<T>

    /**
     * `code` machine-readable: `empty_path`, `empty_file`, `file_too_large`,
     * `not_text`, `unreadable`, `invalid_pid`, `panic`, `native_unavailable`,
     * `bad_json`, `copy_failed`.
     */
    data class Error(
        val code: String,
        val message: String,
        val detail: String? = null,
        val location: String? = null,
        val context: String? = null,
    ) : LogcatResult<Nothing>
}

/** Satu halaman hasil `logPollBatch`. */
data class LogBatch(
    val entries: List<LogEntry>,
    val nextSeq: Long,
    val hasMore: Boolean,
    val stats: LogStats,
)

/** Hasil `logImport` (angka dari Rust). */
data class ImportOutcome(
    val lines: Long,
    val linesInBuffer: Int,
    val droppedEvicted: Long,
    val malformed: Long,
    val truncated: Long,
    val parseMs: Double,
    val fileBytes: Long,
    val fileName: String,
    val stats: LogStats,
)

/** Hasil `logBenchmarkImport`: Rust vs baseline naive Kotlin, apa adanya. */
data class BenchmarkOutcome(
    val rustMs: Double,
    val kotlinMs: Double,
    val lines: Long,
    val fileBytes: Long,
    val fileName: String,
    val malformed: Long,
    val winner: String,
)

/**
 * JNI wrapper Kotlin untuk FastLog ([TinkerNative.log*]).
 *
 * Native selalu mengembalikan JSON string; kelas ini memetakan
 * `{"ok":true,...}` → [LogcatResult.Success], `{"ok":false,"error":{...}}` →
 * [LogcatResult.Error]. Tidak ada error yang ditelan.
 */
object LogcatBridge {

    fun startOwn(): LogcatResult<LogStats> =
        call("logStartOwn", { TinkerNative.logStartOwn() }, ::parseStatsEnvelope)

    fun startExternal(pid: Int): LogcatResult<LogStats> =
        call("logStartExternal: pid=$pid", { TinkerNative.logStartExternal(pid) }, ::parseStatsEnvelope)

    fun stop(): LogcatResult<LogStats> =
        call("logStop", { TinkerNative.logStop() }, ::parseStatsEnvelope)

    fun ingest(chunk: String): LogcatResult<LogStats> =
        call("logIngest", { TinkerNative.logIngest(chunk) }, ::parseStatsEnvelope)

    fun importDump(path: String): LogcatResult<ImportOutcome> =
        call("logImport: $path", { TinkerNative.logImport(path) }, ::parseImportEnvelope)

    fun pollBatch(sinceSeq: Long, maxLines: Int): LogcatResult<LogBatch> =
        call("logPollBatch: since=$sinceSeq max=$maxLines", { TinkerNative.logPollBatch(sinceSeq, maxLines) }, ::parsePollEnvelope)

    fun setFilter(levelsMask: Int, pid: Int, query: String): LogcatResult<LogStats> =
        call("logSetFilter", { TinkerNative.logSetFilter(levelsMask, pid, query) }, ::parseStatsEnvelope)

    fun clear(): LogcatResult<LogStats> =
        call("logClear", { TinkerNative.logClear() }, ::parseStatsEnvelope)

    fun stats(): LogcatResult<LogStats> =
        call("logStats", { TinkerNative.logStats() }, ::parseStatsEnvelope)

    fun benchmark(path: String, kotlinMs: Double): LogcatResult<BenchmarkOutcome> =
        call("logBenchmarkImport: $path", { TinkerNative.logBenchmarkImport(path, kotlinMs) }, ::parseBenchmarkEnvelope)

    // ── Envelope + parser murni (diuji di JVM) ──────────────────────────────

    private inline fun <T> call(
        context: String,
        native: () -> String,
        noinline parse: (JSONObject) -> T,
    ): LogcatResult<T> {
        val raw = try {
            native()
        } catch (t: Throwable) {
            // UnsatisfiedLinkError / library hilang — jangan crash, jadikan error.
            return LogcatResult.Error(
                code = "native_unavailable",
                message = "Native FastLog tidak tersedia di build ini.",
                detail = "${t.javaClass.simpleName}: ${t.message ?: "unknown"}",
                context = context,
            )
        }
        return parseEnvelope(raw, context, parse)
    }

    internal fun <T> parseEnvelope(raw: String, context: String, parse: (JSONObject) -> T): LogcatResult<T> {
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return LogcatResult.Error(
                code = "bad_json",
                message = "Respons native FastLog tidak bisa dibaca.",
                detail = e.message ?: e.javaClass.simpleName,
                context = context,
            )
        }
        if (!root.optBoolean("ok", false)) {
            val err = root.optJSONObject("error")
            return LogcatResult.Error(
                code = err?.optString("code").orEmpty().ifEmpty { "unknown" },
                message = err?.optString("message").orEmpty().ifEmpty { "FastLog gagal." },
                detail = err?.optString("detail")?.takeIf { it.isNotEmpty() && it != "null" },
                location = err?.optString("location")?.takeIf { it.isNotEmpty() && it != "null" },
                context = err?.optString("context")?.takeIf { it.isNotEmpty() && it != "null" } ?: context,
            )
        }
        return try {
            LogcatResult.Success(parse(root))
        } catch (e: Exception) {
            LogcatResult.Error(
                code = "bad_json",
                message = "Isi respons native FastLog tidak lengkap.",
                detail = e.message ?: e.javaClass.simpleName,
                context = context,
            )
        }
    }

    internal fun parseStatsEnvelope(root: JSONObject): LogStats =
        parseStats(root.optJSONObject("stats"))

    internal fun parseStats(obj: JSONObject?): LogStats {
        if (obj == null) return LogStats()
        return LogStats(
            totalSeen = obj.optLong("total_seen", 0),
            droppedEvicted = obj.optLong("dropped_evicted", 0),
            bufferLen = obj.optInt("buffer_len", 0),
            capacity = obj.optInt("capacity", 100_000),
            lastSeq = obj.optLong("last_seq", 0),
            malformed = obj.optLong("malformed", 0),
            truncated = obj.optLong("truncated", 0),
            source = obj.optString("source", "idle"),
            sourcePid = if (obj.has("source_pid") && !obj.isNull("source_pid")) obj.optInt("source_pid") else null,
            sourceName = if (obj.has("source_name") && !obj.isNull("source_name")) obj.optString("source_name") else null,
            streaming = obj.optBoolean("streaming", false),
        )
    }

    internal fun parsePollEnvelope(root: JSONObject): LogBatch {
        val arr = root.optJSONArray("entries")
        val entries = ArrayList<LogEntry>(arr?.length() ?: 0)
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                entries.add(
                    LogEntry(
                        seq = o.optLong("seq", 0),
                        timestamp = o.optString("timestamp", ""),
                        pid = o.optInt("pid", 0),
                        tid = o.optInt("tid", 0),
                        level = o.optString("level", "?"),
                        tag = o.optString("tag", ""),
                        message = o.optString("message", ""),
                        raw = if (o.has("raw") && !o.isNull("raw")) o.optString("raw") else null,
                        truncated = o.optBoolean("truncated", false),
                    ),
                )
            }
        }
        return LogBatch(
            entries = entries,
            nextSeq = root.optLong("next_seq", 0),
            hasMore = root.optBoolean("has_more", false),
            stats = parseStats(root.optJSONObject("stats")),
        )
    }

    internal fun parseImportEnvelope(root: JSONObject): ImportOutcome =
        ImportOutcome(
            lines = root.optLong("lines", 0),
            linesInBuffer = root.optInt("lines_in_buffer", 0),
            droppedEvicted = root.optLong("dropped_evicted", 0),
            malformed = root.optLong("malformed", 0),
            truncated = root.optLong("truncated", 0),
            parseMs = root.optDouble("parse_ms", 0.0),
            fileBytes = root.optLong("file_bytes", 0),
            fileName = root.optString("file_name", ""),
            stats = parseStats(root.optJSONObject("stats")),
        )

    internal fun parseBenchmarkEnvelope(root: JSONObject): BenchmarkOutcome =
        BenchmarkOutcome(
            rustMs = root.optDouble("rust_ms", 0.0),
            kotlinMs = root.optDouble("kotlin_ms", 0.0),
            lines = root.optLong("lines", 0),
            fileBytes = root.optLong("file_bytes", 0),
            fileName = root.optString("file_name", ""),
            malformed = root.optLong("malformed", 0),
            winner = root.optString("winner", ""),
        )
}
