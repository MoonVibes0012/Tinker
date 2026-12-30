package com.tinker.app.data.logcat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Pembaca logcat untuk FastLog (rev C):
 *
 * - M1 own: `logcat -v threadtime --pid=<Process.myPid()>` via ProcessBuilder.
 * - M3 external: `logcat -v threadtime --pid=<pid>` — hanya jalan bila
 *   READ_LOGS sudah di-grant (lihat [probeReadLogs]).
 * - M2 import: salin dump `.txt` dari SAF ke cache internal (`cacheDir/fastlog`)
 *   lalu di-parse Rust.
 *
 * Semua fungsi yang menyentuh proses/IO berjalan di [Dispatchers.IO].
 */
object LogcatReader {

    /** Subfolder cache internal khusus salinan dump FastLog. */
    private const val CACHE_SUBDIR = "fastlog"

    /** Batas aman salinan dump (sama dengan `MAX_IMPORT_BYTES` di Rust). */
    const val MAX_IMPORT_BYTES: Long = 256L * 1024 * 1024

    /** Argumen logcat threadtime untuk satu PID. */
    fun logcatCommand(pid: Int): List<String> =
        listOf("logcat", "-v", "threadtime", "--pid=$pid")

    /**
     * Jalankan logcat untuk PID tertentu. stdout = log (di-ingest), stderr =
     * diagnostik proses (ditampung [StderrBuffer], TIDAK pernah masuk daftar
     * log — rev D).
     */
    fun startLogcat(pid: Int): Process =
        ProcessBuilder(logcatCommand(pid)).start()

    /** Penampung stderr proses logcat, dibatasi [maxChars] (bukan log). */
    class StderrBuffer(private val maxChars: Int = 8192) {
        private val sb = StringBuilder()

        @Synchronized
        fun append(line: String) {
            if (sb.length >= maxChars) return
            val room = maxChars - sb.length
            sb.append(if (line.length > room) line.substring(0, room) else line)
            sb.append('\n')
        }

        @Synchronized
        fun text(): String = sb.toString().trim()
    }

    /**
     * Pompa stdout proses ke [onBatch] dalam batch baris.
     *
     * Batch dikirim bila: sudah 32 baris, atau ≥50 ms sejak flush terakhir,
     * atau tidak ada data siap di buffer (`reader.ready() == false`) supaya
     * log yang jarang tetap tampil cepat. Baris diagnostik logcat sendiri
     * (`logcat: ...`, `Permission Denial`, `read: unexpected EOF!`) dan baris
     * batas buffer (`--------- beginning of ...`) tidak di-ingest — diagnostik
     * dilaporkan ke [onProcessMessage] (ditampung untuk kartu error), bukan
     * log palsu di daftar. stderr dibaca terpisah ke [stderr] bila diberikan.
     */
    suspend fun pump(
        process: Process,
        onBatch: suspend (String) -> Unit,
        onProcessMessage: suspend (String) -> Unit = {},
        stderr: StderrBuffer? = null,
    ) = withContext(Dispatchers.IO) {
        coroutineScope {
            if (stderr != null) {
                launch {
                    runCatching {
                        process.errorStream.bufferedReader(Charsets.UTF_8).use { err ->
                            while (true) {
                                val line = err.readLine() ?: break
                                stderr.append(line)
                            }
                        }
                    }
                }
            }
            val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
            val batch = StringBuilder()
            var batchLines = 0
            var lastFlushNs = System.nanoTime()
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (isBufferBoundary(line)) continue
                    if (isLogcatProcessMessage(line)) {
                        if (batch.isNotEmpty()) {
                            val chunk = batch.toString()
                            batch.setLength(0)
                            batchLines = 0
                            onBatch(chunk)
                        }
                        onProcessMessage(line.trim())
                        continue
                    }
                    if (batch.isNotEmpty()) batch.append('\n')
                    batch.append(line)
                    batchLines++
                    val now = System.nanoTime()
                    val due = batchLines >= 32 || now - lastFlushNs >= 50_000_000L || !reader.ready()
                    if (due && batch.isNotEmpty()) {
                        val chunk = batch.toString()
                        batch.setLength(0)
                        batchLines = 0
                        lastFlushNs = now
                        onBatch(chunk)
                    }
                }
                if (batch.isNotEmpty()) onBatch(batch.toString())
            } catch (e: IOException) {
                // Stream ditutup saat stop / proses mati — bukan error fatal.
                if (batch.isNotEmpty()) runCatching { onBatch(batch.toString()) }
            }
        }
    }

    /** Baris penanda batas buffer logcat (`--------- beginning of main`) — bukan log. */
    internal fun isBufferBoundary(line: String): Boolean = line.trim().startsWith("--------- ")

    /** Baris diagnostik logcat (bukan log): jangan disimpan sebagai log. */
    internal fun isLogcatProcessMessage(line: String): Boolean {
        val t = line.trim()
        return t.startsWith("logcat: ") ||
            t.contains("Permission Denial") ||
            t.contains("requires android.permission.READ_LOGS") ||
            t.contains("not allowed to read") ||
            t.contains("read: unexpected EOF")
    }

    /** Hentikan proses dengan aman (destroy + tunggu singkat). */
    fun stopProcess(process: Process?) {
        if (process == null) return
        runCatching {
            process.destroy()
            if (!process.waitFor(300, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        }
    }

    // ── M3: deteksi READ_LOGS ───────────────────────────────────────────────

    /**
     * Deteksi apakah READ_LOGS efektif di-grant: jalankan
     * `logcat -d -v threadtime -t 1`; dianggap granted hanya bila exit 0,
     * tidak ada pesan penolakan izin, dan output memuat **minimal satu baris
     * threadtime valid** (`MM-DD HH:MM:SS.mmm ...`). Baris batas buffer
     * (`--------- beginning of main`) saja TIDAK cukup — itu sumber false
     * positive di rev C. Konservatif: output kosong/boundary saja → belum granted.
     */
    suspend fun probeReadLogs(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "1")
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(2, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@runCatching false
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exit = process.exitValue()
            val denied = output.contains("Permission Denial") ||
                output.contains("Permission denied") ||
                output.contains("requires android.permission.READ_LOGS") ||
                output.contains("not allowed to read")
            exit == 0 && !denied && hasThreadtimeLine(output)
        }.getOrDefault(false)
    }

    private val THREADTIME_PREFIX = Regex("^\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} ")

    /** True bila [output] memuat minimal satu baris log threadtime yang valid. */
    internal fun hasThreadtimeLine(output: String): Boolean =
        output.lineSequence().any { THREADTIME_PREFIX.containsMatchIn(it.trim()) }

    // ── M3: daftar proses (opsional) ────────────────────────────────────────

    data class ProcessInfo(val pid: Int, val name: String)

    /**
     * Baca daftar proses via `ps -A` (toybox; biasanya boleh tanpa izin).
     * Best-effort: format tidak standar → daftar kosong; user tetap bisa
     * mengetik PID manual.
     */
    suspend fun listProcesses(limit: Int = 60): List<ProcessInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val process = ProcessBuilder("ps", "-A")
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@runCatching emptyList()
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            parsePsOutput(output, limit)
        }.getOrDefault(emptyList())
    }

    /**
     * Parser toleran output `ps -A`: PID = kolom pertama (atau kedua bila
     * kolom pertama USER, format toybox Android), nama = kolom terakhir.
     * Helper process (`ps`, `sh`, `logcat`, `logcatd`) dibuang — bukan target
     * app yang berguna (rev D).
     */
    internal fun parsePsOutput(output: String, limit: Int = 60): List<ProcessInfo> {
        val out = ArrayList<ProcessInfo>()
        for (raw in output.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 2) continue
            val pid = parts[0].toIntOrNull() ?: parts.getOrNull(1)?.toIntOrNull() ?: continue
            if (pid <= 0) continue
            val name = parts.last()
            if (name == "NAME" || isHelperProcess(name)) continue
            out.add(ProcessInfo(pid, name))
            if (out.size >= limit) break
        }
        return out
    }

    /** Proses helper shell/logcat — tidak ditampilkan di daftar "Proses terbaca". */
    internal fun isHelperProcess(name: String): Boolean = name in HELPER_PROCESS_NAMES

    private val HELPER_PROCESS_NAMES = setOf("ps", "sh", "logcat", "logcatd")

    // ── M2: SAF import dump ─────────────────────────────────────────────────

    /** Intent pilih dump `.txt` (SAF, tanpa izin storage). */
    fun openDumpIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain", "text/*"))
        }

    /** Nama tampilan berkas dari URI SAF (best-effort). */
    fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
    }.getOrNull()

    /**
     * Salin [input] ke [target] dengan batas ukuran. Gagal (IOException) bila
     * berkas kosong atau > [maxBytes]; [target] dihapus lagi saat gagal.
     * Murni Java IO — bisa diuji di JVM.
     */
    @Throws(IOException::class)
    fun copyStream(input: InputStream, target: File, maxBytes: Long = MAX_IMPORT_BYTES): Long {
        target.parentFile?.mkdirs()
        var total = 0L
        try {
            input.use { src ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = src.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) {
                            throw IOException("dump melebihi batas $maxBytes byte")
                        }
                        out.write(buffer, 0, n)
                    }
                    out.flush()
                }
            }
            if (total <= 0L) throw IOException("berkas kosong (0 byte)")
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
        return total
    }

    /**
     * Salin URI SAF ke `cacheDir/fastlog/import-<ts>.txt`; salinan lama
     * dibersihkan lebih dulu. Kembalikan path absolut.
     */
    suspend fun copyToInternalCache(context: Context, uri: Uri): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                cleanupCache(context)
                val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
                val target = File(dir, "import-${System.currentTimeMillis()}.txt")
                try {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IOException("ContentResolver tidak memberi stream untuk URI ini")
                    copyStream(input, target)
                    target.absolutePath
                } catch (e: CancellationException) {
                    target.delete()
                    throw e
                } catch (e: Throwable) {
                    target.delete()
                    throw e
                }
            }
        }

    /** Hapus satu salinan cache dump (dipanggil di `finally` setelah import). */
    fun deleteCached(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching { File(path).delete() }
    }

    /** Hapus semua salinan dump lama di `cacheDir/fastlog`. */
    fun cleanupCache(context: Context) {
        runCatching {
            File(context.cacheDir, CACHE_SUBDIR)
                .listFiles()
                ?.forEach { if (it.isFile) it.delete() }
        }
    }

    // ── Benchmark baseline: parser naive Kotlin ─────────────────────────────

    private val WHITESPACE = Regex("\\s+")

    /**
     * Baseline "naive Kotlin" untuk benchmark: baca seluruh teks, pecah per
     * baris dengan regex whitespace `limit=6`, `toIntOrNull` pid/tid, potong
     * tag di ':' dan bangun [com.tinker.app.domain.model.LogEntry].
     * Sengaja tidak dioptimalkan — ini pembanding, bukan parser produksi.
     */
    fun naiveParse(text: String): List<com.tinker.app.domain.model.LogEntry> {
        val out = ArrayList<com.tinker.app.domain.model.LogEntry>()
        var seq = 0L
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            seq++
            val parts = line.trim().split(WHITESPACE, limit = 6)
            if (parts.size < 6) {
                out.add(com.tinker.app.domain.model.LogEntry(seq = seq, raw = line))
                continue
            }
            val pid = parts[2].toIntOrNull() ?: 0
            val tid = parts[3].toIntOrNull() ?: 0
            val level = parts[4].firstOrNull()?.toString() ?: "?"
            val rest = parts[5]
            val colon = rest.indexOf(':')
            val tag = if (colon > 0) rest.substring(0, colon).trim() else ""
            val message = if (colon >= 0) rest.substring(colon + 1).trimStart() else rest
            out.add(
                com.tinker.app.domain.model.LogEntry(
                    seq = seq,
                    timestamp = parts[0] + " " + parts[1],
                    pid = pid,
                    tid = tid,
                    level = level,
                    tag = tag,
                    message = message,
                    raw = if (colon > 0) null else rest,
                ),
            )
        }
        return out
    }

    /**
     * Ukur baseline naive Kotlin untuk berkas [file]: `readText()` + [naiveParse].
     * Kembalikan (milidetik, jumlah entry). Dibaca dengan `readText` (sama
     * seperti baseline yang dilaporkan di README).
     */
    fun measureNaiveKotlin(file: File): Pair<Double, Int> {
        val start = System.nanoTime()
        val text = file.readText()
        val parsed = naiveParse(text)
        val ms = (System.nanoTime() - start) / 1_000_000.0
        return ms to parsed.size
    }
}
