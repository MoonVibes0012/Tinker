package com.tinker.app.feature.fastlog

import com.tinker.app.domain.model.LogEntry
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
            if ((next and 0x7F) == 0) next = 0xFF
            return next
        }
        val withoutD = toggle(0xFF, 2)
        assertEquals(0xFF and 2.inv(), withoutD)
        assertEquals(0xFF, toggle(withoutD, 2))
        // Semua level utama dicabut → kembali ALL (bukan 0 yang berarti semua di Rust).
        var mask = 0xFF
        for (bit in listOf(2, 4, 8, 16, 32, 64)) mask = toggle(mask, bit)
        assertEquals(0xFF, mask)
    }
}
