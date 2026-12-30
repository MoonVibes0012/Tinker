package com.tinker.app.feature.fastlog

import com.tinker.app.data.logcat.BenchmarkOutcome
import com.tinker.app.data.logcat.LogLevels
import com.tinker.app.data.logcat.LogcatReader
import com.tinker.app.domain.model.LogEntry
import com.tinker.app.domain.model.LogStats
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastLogUiStateTest {

    private fun entry(seq: Long) = LogEntry(seq = seq, timestamp = "12-30 10:00:00.000", pid = 1, tid = 1, level = "I", tag = "T", message = "m$seq")

    @Test
    fun `append keeps latest window and drops oldest`() {
        val current = (1L..5L).map(::entry)
        val merged = FastLogWindow.append(current, (6L..10L).map(::entry), max = 6)
        assertEquals(6, merged.size)
        assertEquals(listOf(5L, 6L, 7L, 8L, 9L, 10L), merged.map { it.seq })
    }

    @Test
    fun `append ignores duplicate or older seq`() {
        val current = (1L..3L).map(::entry)
        val merged = FastLogWindow.append(current, listOf(entry(2), entry(3)), max = 10)
        assertEquals(current, merged)
        val merged2 = FastLogWindow.append(current, listOf(entry(3), entry(4)), max = 10)
        assertEquals(listOf(1L, 2L, 3L, 4L), merged2.map { it.seq })
    }

    @Test
    fun `prependOlder puts older entries in front and respects max`() {
        val current = (10L..15L).map(::entry)
        val older = (5L..9L).map(::entry)
        val merged = FastLogWindow.prependOlder(current, older, max = 20)
        assertEquals((5L..15L).toList(), merged.map { it.seq })

        val capped = FastLogWindow.prependOlder(current, older, max = 8)
        assertEquals(8, capped.size)
        assertEquals(5L, capped.first().seq)
    }

    @Test
    fun `error detail json carries stage and native fields`() {
        val json = FastLogErrorDetail.build(
            code = "panic",
            message = "FastLog gagal di native (panic).",
            detail = "boom",
            location = "src/log_parser.rs:12",
            context = "logPollBatch",
            fileName = "dump.txt",
            fileSizeBytes = 1024,
            cachePath = "/cache/fastlog/import-1.txt",
            stage = "import",
        )
        val obj = JSONObject(json)
        assertEquals("panic", obj.getString("code"))
        assertEquals("import", obj.getString("stage"))
        assertEquals("src/log_parser.rs:12", obj.getString("location"))
        assertEquals(1024L, obj.getLong("file_size_bytes"))
        assertTrue(obj.getString("cache_path").contains("import-1.txt"))
    }

    @Test
    fun `toggle level semantics keep at least all when everything deselected`() {
        // Simulasi logika toggle dari ViewModel tanpa Android.
        fun toggle(cur: Int, bit: Int): Int {
            var next = if (cur == 0xFF) 0xFF and bit.inv() else if ((cur and bit) != 0) cur and bit.inv() else cur or bit
            if ((next and 0x1E) == 0) next = 0xFF
            return next
        }
        val withoutD = toggle(0xFF, 2)
        assertEquals(0xFF and 2.inv(), withoutD)
        assertEquals(0xFF, toggle(withoutD, 2))
        // Semua level utama dicabut → kembali ALL (bukan 0 yang berarti semua di Rust).
        var mask = 0xFF
        for (bit in listOf(2, 4, 8, 16)) mask = toggle(mask, bit)
        assertEquals(0xFF, mask)
    }

    // ── Rev D: isolasi state antar mode + footer mode ────────────────────────

    private fun staleOwnState() = FastLogUiState(
        mode = FastLogMode.Own,
        phase = FastLogPhase.Streaming,
        entries = listOf(entry(1), entry(2)),
        hasOlder = true,
        stats = LogStats(totalSeen = 3, bufferLen = 3, source = "own", sourcePid = 4242, streaming = true),
        levelsMask = LogLevels.E,
        query = "boom",
        pidFilter = 4242,
        subtitle = "app · Tinker (pid 4242)",
        error = FastLogError("logcat_exit", "x", "{}"),
        benchmark = BenchmarkOutcome(2.3, 2.9, 409, 37742, "d.txt", 9, "rust"),
        lastMs = 8.55,
        lastMsLabel = "poll",
        notice = "sisa banner lama",
        externalPid = "1234",
        processes = listOf(LogcatReader.ProcessInfo(1234, "com.example.app")),
        readLogsGranted = true,
    )

    @Test
    fun `selectMode resets entries error notice stats subtitle benchmark and filter`() {
        val next = FastLogTransitions.selectMode(staleOwnState(), FastLogMode.Import, ownPid = 4242)

        assertEquals(FastLogMode.Import, next.mode)
        assertEquals(FastLogPhase.Idle, next.phase)
        assertTrue(next.entries.isEmpty())
        assertFalse(next.hasOlder)
        assertEquals(LogStats(), next.stats)
        assertEquals(LogLevels.ALL, next.levelsMask)
        assertEquals("", next.query)
        assertNull(next.pidFilter)
        assertNull(next.error)
        assertNull(next.notice)
        assertNull(next.benchmark)
        assertNull(next.lastMs)
        assertEquals("Import dump .txt", next.subtitle)
        // Data izin/PID/proses tetap, bukan state log mode lama.
        assertEquals("1234", next.externalPid)
        assertEquals(1, next.processes.size)
        assertEquals(true, next.readLogsGranted)
    }

    @Test
    fun `selectMode from imported to own leaves no import log behind`() {
        val imported = FastLogUiState(
            mode = FastLogMode.Import,
            phase = FastLogPhase.Imported,
            entries = listOf(entry(1), entry(2), entry(3)),
            stats = LogStats(totalSeen = 3, bufferLen = 3, source = "import", sourceName = "dump.txt"),
            subtitle = "Import: dump.txt",
        )
        val next = FastLogTransitions.selectMode(imported, FastLogMode.Own, ownPid = 777)
        assertTrue(next.entries.isEmpty())
        assertEquals("idle", FastLogTransitions.footerSource(next))
        assertEquals("app · Tinker (pid 777)", next.subtitle)
        assertEquals(LogStats(), next.stats)
    }

    @Test
    fun `selectMode to external without grant shows permission banner and clears stale notice`() {
        val noGrant = staleOwnState().copy(readLogsGranted = false)
        val toExternal = FastLogTransitions.selectMode(noGrant, FastLogMode.External, ownPid = 4242)
        assertEquals(ExternalBanner.TEXT, toExternal.notice)
        assertTrue(toExternal.entries.isEmpty())

        val granted = staleOwnState().copy(readLogsGranted = true)
        val toExternalGranted = FastLogTransitions.selectMode(granted, FastLogMode.External, ownPid = 4242)
        assertNull(toExternalGranted.notice)
    }

    @Test
    fun `selectMode same mode is a no-op`() {
        val state = staleOwnState()
        assertEquals(state, FastLogTransitions.selectMode(state, FastLogMode.Own, ownPid = 4242))
    }

    @Test
    fun `footer source reflects active mode and falls back to idle`() {
        assertEquals("idle", FastLogTransitions.footerSource(FastLogUiState(mode = FastLogMode.Own)))
        assertEquals(
            "own",
            FastLogTransitions.footerSource(
                FastLogUiState(
                    mode = FastLogMode.Own,
                    phase = FastLogPhase.Streaming,
                    stats = LogStats(source = "own"),
                ),
            ),
        )
        assertEquals(
            "external",
            FastLogTransitions.footerSource(
                FastLogUiState(
                    mode = FastLogMode.External,
                    phase = FastLogPhase.Streaming,
                    stats = LogStats(source = "external"),
                ),
            ),
        )
        assertEquals(
            "import",
            FastLogTransitions.footerSource(
                FastLogUiState(mode = FastLogMode.Import, phase = FastLogPhase.Imported),
            ),
        )
        assertEquals(
            "idle",
            FastLogTransitions.footerSource(
                FastLogUiState(mode = FastLogMode.Import, phase = FastLogPhase.Error),
            ),
        )
    }

    @Test
    fun `import window of 5000 can prepend 1000 older entries in order`() {
        val latest = (1001L..6000L).map(::entry)
        val older = (1L..1000L).map(::entry)
        val merged = FastLogWindow.prependOlder(latest, older)
        assertEquals(6000, merged.size)
        assertEquals(1L, merged.first().seq)
        assertEquals(6000L, merged.last().seq)
        assertEquals((1L..6000L).toList(), merged.map { it.seq })
        assertTrue(merged.size <= FastLogWindow.UI_MAX)
    }
}
