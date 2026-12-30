package com.tinker.app.feature.fastlog

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.tinker.app.core.log.TinkerLog
import com.tinker.app.data.logcat.LogLevels
import com.tinker.app.data.logcat.LogcatBridge
import com.tinker.app.data.logcat.LogcatReader
import com.tinker.app.data.logcat.LogcatResult
import com.tinker.app.data.logcat.TinkerLogPump
import com.tinker.app.domain.model.LogStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Logika FastLog (rev C):
 *
 * - M1 own: `logcat -v threadtime --pid=<pid sendiri>` → [LogcatBridge.ingest]
 *   per batch → poll tiap 150 ms → window UI 5.000 baris terbaru.
 * - M2 import: SAF → salin ke `cacheDir/fastlog` → `logImport` (Rust) →
 *   benchmark Rust vs baseline naive Kotlin → poll window terbaru.
 * - M3 external: cek READ_LOGS; belum di-grant → banner (tanpa proses);
 *   sudah → `logcat --pid=<pid>` dengan alur yang sama seperti own.
 */
class FastLogViewModel(
    private val bridge: LogcatBridge = LogcatBridge,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val ownPid: Int = android.os.Process.myPid()

    private val _uiState = MutableStateFlow(
        FastLogUiState(subtitle = "app · Tinker (pid $ownPid)"),
    )
    val uiState: StateFlow<FastLogUiState> = _uiState.asStateFlow()

    /** Serialisasi poll + setFilter (JNI tetap thread-safe; ini menjaga urutan sinceSeq). */
    private val pollMutex = Mutex()

    private var sinceSeq: Long = 0
    private var pollJob: Job? = null
    private var streamJob: Job? = null
    private var queryJob: Job? = null
    private var importJob: Job? = null
    private var resetJob: Job? = null
    private var activeProcess: java.lang.Process? = null
    private var stopping = false

    /** Sesi Own aktif (logger internal → logIngest, tanpa proses logcat). */
    private var ownSession = false

    /** Batch baris TinkerLog → logIngest di thread latar (satu thread, daemon). */
    private val ownPump = TinkerLogPump { chunk ->
        val res = bridge.ingest(chunk)
        if (res is LogcatResult.Error) {
            viewModelScope.launch { abortOwn(res) }
        }
    }

    /** Naik tiap pindah mode / clear — hasil import lama yang telat dibuang. */
    private var epoch: Int = 0

    // ── Mode + izin ─────────────────────────────────────────────────────────

    fun selectMode(mode: FastLogMode) {
        if (_uiState.value.mode == mode) return
        epoch++
        cancelLiveSilently()
        importJob?.cancel()
        importJob = null
        queryJob?.cancel()
        queryJob = null
        // Reset total tampilan (log, banner, subtitle, footer, filter, benchmark).
        _uiState.update { FastLogTransitions.selectMode(it, mode, ownPid) }
        // Buffer + filter Rust juga dikosongkan supaya tidak ada sisa mode lama.
        resetJob = viewModelScope.launch {
            withContext(ioDispatcher) { ownPump.flushAndWait() }
            pollMutex.withLock { sinceSeq = 0 }
            withContext(defaultDispatcher) {
                bridge.clear()
                bridge.setFilter(LogLevels.ALL, -1, "")
            }
        }
        if (mode == FastLogMode.External && _uiState.value.readLogsGranted == null) {
            refreshPermission()
        }
    }

    /** Cek ulang READ_LOGS + daftar proses (bila granted). */
    fun refreshPermission() {
        viewModelScope.launch {
            val granted = withContext(ioDispatcher) { LogcatReader.probeReadLogs() }
            val processes = if (granted) withContext(ioDispatcher) { LogcatReader.listProcesses() } else emptyList()
            _uiState.update { st ->
                val notice = when {
                    st.mode == FastLogMode.External && !granted -> ExternalBanner.TEXT
                    st.notice == ExternalBanner.TEXT -> null
                    else -> st.notice
                }
                st.copy(
                    readLogsGranted = granted,
                    processes = processes,
                    notice = notice,
                )
            }
        }
    }

    fun onExternalPidChanged(text: String) {
        val digits = text.filter { it.isDigit() }.take(7)
        _uiState.update { it.copy(externalPid = digits) }
    }

    fun selectProcess(pid: Int) {
        _uiState.update { it.copy(externalPid = pid.toString()) }
    }

    // ── Live (M1 / M3) ──────────────────────────────────────────────────────

    /** Tombol Start: tergantung mode. Import tidak memakai Start (pakai tombol Import). */
    fun start() {
        val st = _uiState.value
        when (st.mode) {
            FastLogMode.Own -> viewModelScope.launch {
                resetJob?.join()
                startOwnInternal()
            }

            FastLogMode.External -> viewModelScope.launch {
                resetJob?.join()
                startExternal(st.externalPid)
            }

            FastLogMode.Import -> Unit
        }
    }

    private suspend fun startExternal(rawPid: String) {
        // 1) Izin dulu: jangan pernah validasi PID sebelum READ_LOGS terbukti ada.
        val granted = withContext(ioDispatcher) { LogcatReader.probeReadLogs() }
        if (!granted) {
            _uiState.update { it.copy(readLogsGranted = false, notice = ExternalBanner.TEXT, error = null) }
            TinkerLog.w("FastLog", "External: READ_LOGS belum di-grant — start dibatalkan sebelum validasi PID")
            return
        }
        val processes = if (_uiState.value.processes.isEmpty()) {
            withContext(ioDispatcher) { LogcatReader.listProcesses() }
        } else {
            _uiState.value.processes
        }
        _uiState.update { it.copy(readLogsGranted = true, processes = processes, notice = null) }

        // 2) Baru validasi PID setelah izin ada.
        val pid = rawPid.trim().toIntOrNull()
        if (pid == null || pid <= 0) {
            TinkerLog.w("FastLog", "External: PID tidak valid \"$rawPid\"")
            _uiState.update { st ->
                st.copy(
                    error = FastLogError(
                        code = "invalid_pid",
                        message = "PID harus angka > 0.",
                        detailJson = FastLogErrorDetail.build(
                            code = "invalid_pid",
                            message = "PID harus angka > 0.",
                            detail = "input=\"$rawPid\"",
                            context = "logStartExternal",
                            stage = "start",
                        ),
                    ),
                )
            }
            return
        }
        startLive(pid, external = true)
    }

    /**
     * Own (rev D, Opsi 1): TIDAK menjalankan `logcat` sama sekali. Buffer Rust
     * di-reset (source=own), riwayat [TinkerLog] di-ingest, lalu setiap event
     * Tinker baru di-stream lewat [ownPump] → `logIngest` → poll 150 ms.
     * Tanpa izin, tanpa `read: unexpected EOF!`.
     */
    private suspend fun startOwnInternal() {
        if (_uiState.value.phase == FastLogPhase.Streaming) return
        val started = withContext(defaultDispatcher) { bridge.startOwn() }
        if (started is LogcatResult.Error) {
            setError(started, stage = "start")
            return
        }
        val stats = (started as LogcatResult.Success).data
        pollMutex.withLock { sinceSeq = 0 }
        _uiState.update { st ->
            st.copy(
                phase = FastLogPhase.Streaming,
                entries = emptyList(),
                hasOlder = false,
                stats = stats,
                error = null,
                notice = null,
                benchmark = null,
                lastMs = null,
                lastMsLabel = "poll",
                subtitle = subtitleFor(FastLogMode.Own, stats),
            )
        }
        ownSession = true
        // attachSink atomik: riwayat + live tidak kehilangan baris di sela.
        val history = TinkerLog.attachSink { line -> ownPump.submit(line) }
        if (history.isNotEmpty()) {
            withContext(defaultDispatcher) { bridge.ingest(history.joinToString("\n")) }
        }
        TinkerLog.i("FastLog", "Own: sesi log internal dimulai (pid ${stats.sourcePid ?: ownPid})")
        startPollLoop()
    }

    private fun abortOwn(err: LogcatResult.Error) {
        if (!ownSession) return
        ownSession = false
        TinkerLog.setSink(null)
        pollJob?.cancel()
        pollJob = null
        setError(err, stage = "ingest", forcePhase = true)
        viewModelScope.launch(defaultDispatcher) { bridge.stop() }
    }

    private suspend fun stopOwn() {
        if (!ownSession) return
        TinkerLog.i("FastLog", "Own: sesi dihentikan")
        ownSession = false
        TinkerLog.setSink(null)
        pollJob?.cancel()
        pollJob = null
        withContext(ioDispatcher) { ownPump.flushAndWait() }
        pollOnce(POLL_PAGE)
        val res = withContext(defaultDispatcher) { bridge.stop() }
        val stats = (res as? LogcatResult.Success)?.data
        if (_uiState.value.phase != FastLogPhase.Streaming) return
        _uiState.update { s -> s.copy(phase = FastLogPhase.Idle, stats = stats ?: s.stats) }
    }

    private suspend fun startLive(pid: Int, external: Boolean) {
        if (_uiState.value.phase == FastLogPhase.Streaming) return
        val started = withContext(defaultDispatcher) {
            if (external) bridge.startExternal(pid) else bridge.startOwn()
        }
        if (started is LogcatResult.Error) {
            setError(started, stage = "start")
            return
        }
        val stats = (started as LogcatResult.Success).data
        val process = try {
            withContext(ioDispatcher) { LogcatReader.startLogcat(pid) }
        } catch (t: Throwable) {
            _uiState.update { st ->
                st.copy(
                    phase = FastLogPhase.Idle,
                    error = LogcatProcessErrors.spawnFailed(
                        context = "logcat -v threadtime --pid=$pid",
                        detail = "${t.javaClass.name}: ${t.message ?: "unknown"}",
                    ),
                )
            }
            return
        }
        activeProcess = process
        stopping = false
        pollMutex.withLock { sinceSeq = 0 }
        _uiState.update { st ->
            st.copy(
                phase = FastLogPhase.Streaming,
                entries = emptyList(),
                hasOlder = false,
                stats = stats,
                error = null,
                notice = null,
                benchmark = null,
                lastMs = null,
                subtitle = subtitleFor(st.mode, stats),
            )
        }
        TinkerLog.i("FastLog", "External: mulai stream PID $pid")
        streamJob = viewModelScope.launch(ioDispatcher) { runPump(process) }
        startPollLoop()
    }

    private suspend fun runPump(process: java.lang.Process) {
        val stderr = LogcatReader.StderrBuffer()
        val diagnostics = StringBuilder()
        var failure: String? = null
        var manual = false
        try {
            LogcatReader.pump(
                process = process,
                onBatch = { chunk ->
                    val res = withContext(defaultDispatcher) { bridge.ingest(chunk) }
                    if (res is LogcatResult.Error) failure = "${res.code}: ${res.message}"
                },
                onProcessMessage = { message ->
                    // Diagnostik proses (permission/EOF) — bukan log; dipakai
                    // untuk mengklasifikasi error saat proses berhenti.
                    if (diagnostics.length < 4096) diagnostics.append(message).append('\n')
                },
                stderr = stderr,
            )
        } catch (c: CancellationException) {
            manual = true
            throw c
        } catch (t: Throwable) {
            failure = "${t.javaClass.simpleName}: ${t.message ?: "unknown"}"
        } finally {
            if (!manual) {
                val exit = withContext(ioDispatcher) {
                    runCatching { process.waitFor() }.getOrDefault(-1)
                }
                finishLive(process, exit, stderr.text(), diagnostics.toString(), failure)
            }
        }
    }

    private fun startPollLoop() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                var rounds = 0
                while (rounds < MAX_DRAIN_ROUNDS) {
                    val more = pollOnce(POLL_PAGE)
                    if (!more) break
                    rounds++
                }
            }
        }
    }

    /** Satu panggilan poll; kembalikan true bila masih ada batch berikutnya. */
    private suspend fun pollOnce(maxLines: Int): Boolean {
        pollMutex.withLock {
            val t0 = System.nanoTime()
            val res = withContext(defaultDispatcher) { bridge.pollBatch(sinceSeq, maxLines) }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            when (res) {
                is LogcatResult.Error -> {
                    abortLive(res, stage = "poll")
                    return false
                }

                is LogcatResult.Success -> {
                    val batch = res.data
                    if (batch.nextSeq > sinceSeq) sinceSeq = batch.nextSeq
                    _uiState.update { st ->
                        val merged = FastLogWindow.append(st.entries, batch.entries)
                        st.copy(
                            entries = merged,
                            hasOlder = merged.firstOrNull()?.let { it.seq > 1L } ?: false,
                            stats = batch.stats,
                            lastMs = elapsedMs,
                            lastMsLabel = "poll",
                            subtitle = subtitleFor(st.mode, batch.stats),
                        )
                    }
                    return batch.hasMore
                }
            }
        }
    }

    /** Tombol Stop: hentikan sesi Own (sink dilepas, pump di-flush) atau proses logcat. */
    fun stop() {
        if (ownSession) {
            viewModelScope.launch { stopOwn() }
            return
        }
        val process = activeProcess ?: return
        stopping = true
        pollJob?.cancel()
        pollJob = null
        viewModelScope.launch(ioDispatcher) { LogcatReader.stopProcess(process) }
        // Watchdog: kalau pump tidak selesai dalam 1 dtk, paksa state Idle.
        viewModelScope.launch {
            delay(1000)
            if (activeProcess === process && stopping) {
                activeProcess = null
                streamJob?.cancel()
                streamJob = null
                val res = withContext(defaultDispatcher) { bridge.stop() }
                val stats = (res as? LogcatResult.Success)?.data
                _uiState.update { st ->
                    st.copy(phase = FastLogPhase.Idle, stats = stats ?: st.stats, notice = null)
                }
                stopping = false
            }
        }
    }

    private suspend fun finishLive(
        process: java.lang.Process,
        exit: Int,
        stderr: String,
        diagnostics: String,
        failure: String?,
    ) {
        if (activeProcess !== process) return
        activeProcess = null
        pollJob?.cancel()
        pollJob = null
        stopping = false
        // Satu poll terakhir untuk menangkap sisa batch yang baru di-ingest.
        pollOnce(POLL_PAGE)
        val res = withContext(defaultDispatcher) { bridge.stop() }
        val stats = (res as? LogcatResult.Success)?.data
        if (_uiState.value.phase != FastLogPhase.Streaming) return

        val st = _uiState.value
        val context = LogcatReader.logcatCommand(st.stats.sourcePid ?: -1).joinToString(" ")
        val err: FastLogError? = when {
            failure != null -> FastLogError(
                code = failure.substringBefore(':').ifBlank { "logcat_exit" },
                message = "FastLog gagal saat memproses output logcat: $failure",
                detailJson = FastLogErrorDetail.build(
                    code = failure.substringBefore(':').ifBlank { "logcat_exit" },
                    message = failure,
                    detail = failure,
                    context = context,
                    stage = "ingest",
                ),
            )

            else -> LogcatProcessErrors.classify(
                exit = exit,
                stderr = stderr,
                diagnostics = diagnostics,
                context = context,
                external = st.mode == FastLogMode.External,
            )
        }

        if (err != null) {
            TinkerLog.e("FastLog", "proses logcat berhenti: code=${err.code} exit=$exit")
            // Error terstruktur → kartu error; daftar log tidak pernah diisi
            // baris stderr/"logcat berhenti".
            val readLogsMissing = err.code == LogcatProcessErrors.CODE_READ_LOGS_REQUIRED
            _uiState.update { s ->
                s.copy(
                    phase = FastLogPhase.Error,
                    stats = stats ?: s.stats,
                    error = err,
                    readLogsGranted = if (readLogsMissing) false else s.readLogsGranted,
                    notice = if (readLogsMissing) ExternalBanner.TEXT else s.notice,
                )
            }
        } else {
            _uiState.update { s ->
                s.copy(phase = FastLogPhase.Idle, stats = stats ?: s.stats)
            }
        }
    }

    /** Error saat live: hentikan proses/job, tampilkan kartu error. */
    private fun abortLive(err: LogcatResult.Error, stage: String) {
        val process = activeProcess
        activeProcess = null
        stopping = false
        pollJob?.cancel()
        pollJob = null
        streamJob?.cancel()
        streamJob = null
        if (process != null) LogcatReader.stopProcess(process)
        setError(err, stage = stage, forcePhase = true)
        viewModelScope.launch(defaultDispatcher) { bridge.stop() }
    }

    // ── Import (M2) ─────────────────────────────────────────────────────────

    /** Dipanggil setelah SAF picker mengembalikan URI dump `.txt`. */
    fun onDumpPicked(uri: Uri, context: Context) {
        if (_uiState.value.busy) return
        val token = ++epoch
        cancelLiveSilently()
        importJob?.cancel()
        // Import selalu mulai dari layar bersih — tidak ada sisa mode lain.
        _uiState.update {
            it.copy(
                mode = FastLogMode.Import,
                phase = FastLogPhase.Idle,
                busy = true,
                entries = emptyList(),
                hasOlder = false,
                stats = LogStats(),
                error = null,
                notice = null,
                benchmark = null,
                lastMs = null,
                lastMsLabel = "parse",
                subtitle = "Import dump .txt",
            )
        }
        importJob = viewModelScope.launch {
            val displayName = LogcatReader.displayName(context, uri)
            TinkerLog.i("FastLog", "Import: mulai ${displayName ?: "dump.txt"}")
            val copied = LogcatReader.copyToInternalCache(context, uri)
            val path = copied.getOrElse { err ->
                if (token != epoch) return@launch
                val reason = err.message ?: err.javaClass.simpleName
                TinkerLog.e("FastLog", "Import: gagal salin — $reason")
                _uiState.update { st ->
                    st.copy(
                        busy = false,
                        phase = FastLogPhase.Error,
                        error = FastLogError(
                            code = "copy_failed",
                            message = "Tidak bisa membaca atau menyalin berkas dump. Coba lagi.",
                            detailJson = FastLogErrorDetail.build(
                                code = "copy_failed",
                                message = reason,
                                detail = err.javaClass.name,
                                fileName = displayName,
                                stage = "copy",
                            ),
                        ),
                    )
                }
                return@launch
            }
            try {
                if (token != epoch) return@launch
                val file = File(path)
                val size = runCatching { file.length() }.getOrDefault(0L)
                val (kotlinMs, _) = withContext(ioDispatcher) { LogcatReader.measureNaiveKotlin(file) }
                // Kosongkan ring lama dulu: kalau import gagal, tidak ada sisa log mode lain.
                withContext(defaultDispatcher) { bridge.clear() }
                val imported = withContext(defaultDispatcher) { bridge.importDump(path) }
                if (token != epoch) return@launch
                when (imported) {
                    is LogcatResult.Error -> {
                        failImport(imported, displayName, size, path)
                    }

                    is LogcatResult.Success -> {
                        val outcome = imported.data
                        val bench = withContext(defaultDispatcher) { bridge.benchmark(path, kotlinMs) }
                        withContext(defaultDispatcher) { bridge.setFilter(LogLevels.ALL, -1, "") }
                        val from = maxOf(0L, outcome.stats.lastSeq - FastLogWindow.UI_LATEST)
                        val window = withContext(defaultDispatcher) {
                            bridge.pollBatch(from, FastLogWindow.UI_LATEST)
                        }
                        pollMutex.withLock { sinceSeq = outcome.stats.lastSeq }
                        val batch = (window as? LogcatResult.Success)?.data
                        if (token != epoch) return@launch
                        val benchData = (bench as? LogcatResult.Success)?.data
                        if (benchData != null) {
                            TinkerLog.i(
                                "FastLog",
                                "Benchmark: rust=${"%.2f".format(java.util.Locale.US, benchData.rustMs)} ms " +
                                    "kotlin=${"%.2f".format(java.util.Locale.US, benchData.kotlinMs)} ms " +
                                    "winner=${benchData.winner} lines=${benchData.lines}",
                            )
                        }
                        TinkerLog.i(
                            "FastLog",
                            "Import: sukses ${outcome.fileName} lines=${outcome.lines} malformed=${outcome.malformed} " +
                                "parse=${"%.2f".format(java.util.Locale.US, outcome.parseMs)} ms",
                        )
                        _uiState.update { st ->
                            st.copy(
                                mode = FastLogMode.Import,
                                busy = false,
                                phase = FastLogPhase.Imported,
                                entries = batch?.entries ?: emptyList(),
                                hasOlder = (batch?.entries?.firstOrNull()?.seq ?: 0L) > 1L,
                                stats = outcome.stats,
                                levelsMask = LogLevels.ALL,
                                query = "",
                                pidFilter = null,
                                benchmark = (bench as? LogcatResult.Success)?.data,
                                lastMs = outcome.parseMs,
                                lastMsLabel = "parse",
                                subtitle = "Import: ${outcome.fileName}",
                                error = null,
                                notice = null,
                            )
                        }
                    }
                }
            } finally {
                LogcatReader.deleteCached(path)
                if (token == epoch) _uiState.update { it.copy(busy = false) }
            }
        }
    }

    private fun failImport(err: LogcatResult.Error, fileName: String?, size: Long, cachePath: String) {
        TinkerLog.e("FastLog", "Import gagal: code=${err.code} file=${fileName ?: "-"} — ${err.message}")
        _uiState.update { st ->
            st.copy(
                phase = FastLogPhase.Error,
                error = FastLogError(
                    code = err.code,
                    message = err.message,
                    detailJson = FastLogErrorDetail.build(
                        code = err.code,
                        message = err.message,
                        detail = err.detail,
                        location = err.location,
                        context = err.context,
                        fileName = fileName,
                        fileSizeBytes = size,
                        cachePath = cachePath,
                        stage = "import",
                    ),
                ),
            )
        }
    }

    // ── Filter + paging ─────────────────────────────────────────────────────

    fun onQueryChanged(query: String) {
        _uiState.update { it.copy(query = query) }
        queryJob?.cancel()
        queryJob = viewModelScope.launch {
            delay(QUERY_DEBOUNCE_MS)
            applyFilter()
        }
    }

    fun toggleLevel(bit: Int) {
        val cur = _uiState.value.levelsMask
        var next = if (cur == LogLevels.ALL) {
            LogLevels.ALL and bit.inv()
        } else if ((cur and bit) != 0) {
            cur and bit.inv()
        } else {
            cur or bit
        }
        // Tidak ada satu pun chip D/I/W/E terpilih → kembali ke "Semua"
        // (Rust mengartikan mask 0 = semua, jadi jangan pernah mengirim subset kosong).
        val mainBits = LogLevels.D or LogLevels.I or LogLevels.W or LogLevels.E
        if ((next and mainBits) == 0) next = LogLevels.ALL
        _uiState.update { it.copy(levelsMask = next) }
        viewModelScope.launch { applyFilter() }
    }

    fun selectAllLevels() {
        if (_uiState.value.levelsMask == LogLevels.ALL) return
        _uiState.update { it.copy(levelsMask = LogLevels.ALL) }
        viewModelScope.launch { applyFilter() }
    }

    /** Terapkan filter aktif ke Rust lalu muat ulang window terbaru. */
    fun applyFilter() {
        viewModelScope.launch {
            pollMutex.withLock {
                val st = _uiState.value
                val res = withContext(defaultDispatcher) {
                    val set = bridge.setFilter(st.levelsMask, st.pidFilter ?: -1, st.query)
                    if (set is LogcatResult.Error) return@withContext set
                    val stats = (set as LogcatResult.Success).data
                    val from = maxOf(0L, stats.lastSeq - FastLogWindow.UI_LATEST)
                    bridge.pollBatch(from, FastLogWindow.UI_LATEST)
                }
                when (res) {
                    is LogcatResult.Error -> {
                        TinkerLog.e("FastLog", "Filter gagal: ${res.code} — ${res.message}")
                        setError(res, stage = "filter")
                    }
                    is LogcatResult.Success -> {
                        val batch = res.data
                        sinceSeq = maxOf(batch.nextSeq, batch.entries.lastOrNull()?.seq ?: 0L)
                        _uiState.update { s ->
                            s.copy(
                                entries = batch.entries,
                                hasOlder = (batch.entries.firstOrNull()?.seq ?: 0L) > 1L,
                                stats = batch.stats,
                            )
                        }
                    }
                }
            }
        }
    }

    /** "Muat lebih lama": ambil satu halaman (≤5.000) entry sebelum window saat ini. */
    fun loadOlder() {
        val st = _uiState.value
        val first = st.entries.firstOrNull()?.seq ?: return
        if (first <= 1L || st.busy) return
        viewModelScope.launch {
            pollMutex.withLock {
                val from = maxOf(0L, first - 1 - FastLogWindow.UI_LATEST)
                val res = withContext(defaultDispatcher) {
                    bridge.pollBatch(from, FastLogWindow.UI_LATEST)
                }
                if (res is LogcatResult.Success) {
                    val older = res.data.entries.filter { it.seq < first }
                    _uiState.update { s ->
                        s.copy(
                            entries = FastLogWindow.prependOlder(s.entries, older),
                            hasOlder = older.isNotEmpty() && older.first().seq > 1L,
                        )
                    }
                }
            }
        }
    }

    // ── Clear ───────────────────────────────────────────────────────────────

    /** Kosongkan buffer Rust + state UI (filter chips dipertahankan). */
    fun clear() {
        epoch++
        TinkerLog.i("FastLog", "Clear buffer (mode ${_uiState.value.mode.tag})")
        cancelLiveSilently()
        importJob?.cancel()
        importJob = null
        _uiState.update {
            it.copy(
                busy = false,
                error = null,
                notice = null,
                benchmark = null,
                lastMs = null,
                entries = emptyList(),
                hasOlder = false,
            )
        }
        resetJob = viewModelScope.launch {
            withContext(ioDispatcher) { ownPump.flushAndWait() }
            pollMutex.withLock { sinceSeq = 0 }
            val res = withContext(defaultDispatcher) { bridge.clear() }
            val stats = (res as? LogcatResult.Success)?.data ?: LogStats()
            _uiState.update { st ->
                st.copy(
                    entries = emptyList(),
                    hasOlder = false,
                    stats = stats,
                    phase = FastLogPhase.Idle,
                    subtitle = FastLogTransitions.defaultSubtitle(st.mode, ownPid, st.externalPid),
                    notice = if (st.mode == FastLogMode.External && st.readLogsGranted == false) {
                        ExternalBanner.TEXT
                    } else {
                        null
                    },
                )
            }
        }
    }

    fun dismissError() {
        _uiState.update { st ->
            st.copy(error = null, phase = if (st.phase == FastLogPhase.Error) FastLogPhase.Idle else st.phase)
        }
    }

    // ── Util ────────────────────────────────────────────────────────────────

    private fun cancelLiveSilently() {
        if (ownSession) {
            ownSession = false
            TinkerLog.setSink(null)
        }
        val process = activeProcess
        activeProcess = null
        stopping = false
        pollJob?.cancel()
        pollJob = null
        streamJob?.cancel()
        streamJob = null
        LogcatReader.stopProcess(process)
    }

    private fun setError(
        err: LogcatResult.Error,
        stage: String,
        fileName: String? = null,
        fileSize: Long? = null,
        cachePath: String? = null,
        forcePhase: Boolean = false,
    ) {
        _uiState.update { st ->
            st.copy(
                busy = false,
                phase = if (forcePhase || st.phase != FastLogPhase.Streaming) FastLogPhase.Error else st.phase,
                error = FastLogError(
                    code = err.code,
                    message = err.message,
                    detailJson = FastLogErrorDetail.build(
                        code = err.code,
                        message = err.message,
                        detail = err.detail,
                        location = err.location,
                        context = err.context,
                        fileName = fileName,
                        fileSizeBytes = fileSize,
                        cachePath = cachePath,
                        stage = stage,
                    ),
                ),
            )
        }
    }

    private fun subtitleFor(mode: FastLogMode, stats: LogStats): String = when (stats.source) {
        "import" -> "Import: ${stats.sourceName ?: "dump.txt"}"
        "external" -> "External PID ${stats.sourcePid ?: "-"}"
        "own" -> "app · Tinker (pid ${stats.sourcePid ?: ownPid})"
        else -> FastLogTransitions.defaultSubtitle(mode, ownPid, _uiState.value.externalPid)
    }

    companion object {
        const val POLL_INTERVAL_MS = 150L
        const val POLL_PAGE = 500
        const val MAX_DRAIN_ROUNDS = 16
        const val QUERY_DEBOUNCE_MS = 250L

        fun factory(): ViewModelProvider.Factory = viewModelFactory {
            initializer { FastLogViewModel() }
        }
    }
}
