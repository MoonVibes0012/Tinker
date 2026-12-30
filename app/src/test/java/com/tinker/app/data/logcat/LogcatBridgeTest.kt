package com.tinker.app.data.logcat

import com.tinker.app.feature.fastlog.FastLogErrorTitles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatBridgeTest {

    @Test
    fun `poll envelope maps entries next seq has more and stats`() {
        val raw = """{
          "ok": true,
          "entries": [
            {"seq":11,"timestamp":"12-30 10:00:00.001","pid":100,"tid":101,"level":"I","tag":"Net","message":"halo","truncated":false},
            {"seq":12,"timestamp":"","pid":0,"tid":0,"level":"?","tag":"","message":"","raw":"garbage line","truncated":false}
          ],
          "next_seq": 12,
          "has_more": true,
          "stats": {"total_seen":12,"dropped_evicted":0,"buffer_len":12,"capacity":100000,"last_seq":12,"malformed":1,"truncated":0,"source":"own","source_pid":4242,"streaming":true}
        }"""

        val parsed = LogcatBridge.parseEnvelope(raw, "test") { LogcatBridge.parsePollEnvelope(it) }
        assertTrue(parsed is LogcatResult.Success)
        val batch = (parsed as LogcatResult.Success).data
        assertEquals(2, batch.entries.size)
        assertEquals(11L, batch.entries[0].seq)
        assertEquals("I", batch.entries[0].level)
        assertEquals("halo", batch.entries[0].message)
        assertEquals("garbage line", batch.entries[1].raw)
        assertTrue(batch.entries[1].isRaw)
        assertEquals(12L, batch.nextSeq)
        assertTrue(batch.hasMore)
        assertEquals(12L, batch.stats.totalSeen)
        assertEquals("own", batch.stats.source)
        assertEquals(4242, batch.stats.sourcePid)
        assertTrue(batch.stats.streaming)
        assertFalse(batch.stats.droppedEvicted > 0)
    }

    @Test
    fun `error envelope keeps code message detail location and context`() {
        val raw = """{"ok":false,"error":{"code":"file_too_large","message":"Berkas terlalu besar.","detail":"size=300000000","context":"logImport: /cache/x.txt"}}"""

        val parsed = LogcatBridge.parseEnvelope(raw, "logImport") { LogcatBridge.parseStatsEnvelope(it) }
        assertTrue(parsed is LogcatResult.Error)
        val err = parsed as LogcatResult.Error
        assertEquals("file_too_large", err.code)
        assertEquals("Berkas terlalu besar.", err.message)
        assertEquals("size=300000000", err.detail)
        assertEquals("logImport: /cache/x.txt", err.context)
    }

    @Test
    fun `panic envelope keeps location`() {
        val raw = """{"ok":false,"error":{"code":"panic","message":"FastLog gagal di native (panic).","detail":"boom","location":"src/log_parser.rs:12","context":"logPollBatch: since=0, max=500"}}"""
        val err = LogcatBridge.parseEnvelope(raw, "x") { LogcatBridge.parseStatsEnvelope(it) } as LogcatResult.Error
        assertEquals("panic", err.code)
        assertEquals("boom", err.detail)
        assertEquals("src/log_parser.rs:12", err.location)
    }

    @Test
    fun `malformed raw json becomes bad_json error not crash`() {
        val parsed = LogcatBridge.parseEnvelope("bukan json", "logStats") { LogcatBridge.parseStatsEnvelope(it) }
        assertTrue(parsed is LogcatResult.Error)
        assertEquals("bad_json", (parsed as LogcatResult.Error).code)
    }

    @Test
    fun `import envelope maps benchmark numbers`() {
        val raw = """{"ok":true,"lines":409,"lines_in_buffer":409,"dropped_evicted":0,"malformed":9,"truncated":0,"parse_ms":2.5,"file_bytes":37742,"file_name":"sample_logcat.txt","stats":{"total_seen":409,"dropped_evicted":0,"buffer_len":409,"capacity":100000,"last_seq":409,"malformed":9,"truncated":0,"source":"import","source_name":"sample_logcat.txt","streaming":false}}"""
        val outcome = (LogcatBridge.parseEnvelope(raw, "logImport") { LogcatBridge.parseImportEnvelope(it) } as LogcatResult.Success).data
        assertEquals(409L, outcome.lines)
        assertEquals(409, outcome.linesInBuffer)
        assertEquals(2.5, outcome.parseMs, 0.0001)
        assertEquals(37742L, outcome.fileBytes)
        assertEquals("sample_logcat.txt", outcome.fileName)
        assertEquals("import", outcome.stats.source)
        assertEquals("sample_logcat.txt", outcome.stats.sourceName)
        assertEquals(null, outcome.stats.sourcePid)
    }

    @Test
    fun `benchmark envelope is reported as-is including kotlin win`() {
        val raw = """{"ok":true,"rust_ms":0.42,"kotlin_ms":0.31,"lines":409,"file_bytes":37742,"file_name":"d.txt","malformed":9,"winner":"kotlin"}"""
        val bench = (LogcatBridge.parseEnvelope(raw, "logBenchmarkImport") { LogcatBridge.parseBenchmarkEnvelope(it) } as LogcatResult.Success).data
        assertEquals(0.42, bench.rustMs, 0.0001)
        assertEquals(0.31, bench.kotlinMs, 0.0001)
        assertEquals("kotlin", bench.winner)
        assertEquals(409L, bench.lines)
    }

    @Test
    fun `import error envelopes map not_text and empty_file cleanly`() {
        val notText = """{"ok":false,"error":{"code":"not_text","message":"Berkas bukan teks (mengandung byte NUL) — dump logcat harus .txt.","context":"logImport: /cache/fastlog/import-1.txt"}}"""
        val e1 = LogcatBridge.parseEnvelope(notText, "logImport") { LogcatBridge.parseImportEnvelope(it) } as LogcatResult.Error
        assertEquals("not_text", e1.code)
        assertEquals("logImport: /cache/fastlog/import-1.txt", e1.context)
        assertEquals("Bukan berkas teks", FastLogErrorTitles.title(e1.code))

        val empty = """{"ok":false,"error":{"code":"empty_file","message":"Berkas kosong (0 byte) — tidak ada baris untuk diimpor."}}"""
        val e2 = LogcatBridge.parseEnvelope(empty, "logImport") { LogcatBridge.parseImportEnvelope(it) } as LogcatResult.Error
        assertEquals("empty_file", e2.code)
        assertEquals("Berkas kosong", FastLogErrorTitles.title(e2.code))
    }
}
