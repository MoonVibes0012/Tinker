package com.tinker.app.core.log

import com.tinker.app.data.logcat.LogcatReader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TinkerLogTest {

    private val fixedMs = 1_767_000_000_000L // waktu tetap untuk format deterministik

    @Before
    fun setUp() {
        TinkerLog.resetForTest()
        TinkerLog.pidProvider = { 11860 }
        TinkerLog.tidProvider = { 11860L }
        TinkerLog.clockMs = { fixedMs }
    }

    @After
    fun tearDown() {
        TinkerLog.resetForTest()
    }

    private fun ts(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date(ms))

    @Test
    fun `format produces threadtime line parseable by the FastLog parser`() {
        val line = TinkerLog.format(fixedMs, 11860, 11860L, 'I', "Tinker", "halo dunia")
        assertEquals("${ts(fixedMs)} 11860 11860 I Tinker: halo dunia", line)

        val entries = LogcatReader.naiveParse(line)
        assertEquals(1, entries.size)
        assertEquals("I", entries[0].level)
        assertEquals(11860, entries[0].pid)
        assertEquals("Tinker", entries[0].tag)
        assertEquals("halo dunia", entries[0].message)
        assertEquals(null, entries[0].raw)
    }

    @Test
    fun `newlines are sanitized so one event is exactly one line`() {
        val line = TinkerLog.format(fixedMs, 1, 2L, 'E', "FastLog", "baris1\nbaris2\r\nbaris3")
        assertFalse(line.contains('\n'))
        assertFalse(line.contains('\r'))
        assertTrue(line.endsWith(": baris1 baris2 baris3"))
    }

    @Test
    fun `tag with colon is sanitized and blank tag falls back`() {
        val line = TinkerLog.format(fixedMs, 1, 2L, 'W', "A:B", "x")
        assertTrue(line.contains(" W A_B: x"))
        val blank = TinkerLog.format(fixedMs, 1, 2L, 'W', "  ", "x")
        assertTrue(blank.contains(" W Tinker: x"))
    }

    @Test
    fun `emit stores in ring and forwards to attached sink`() {
        val received = ArrayList<String>()
        val history = TinkerLog.attachSink { received.add(it) }
        assertTrue(history.isEmpty())

        TinkerLog.i("FastLog", "satu")
        TinkerLog.w("Rustify", "dua")

        assertEquals(2, received.size)
        assertEquals(2, TinkerLog.snapshot().size)
        assertTrue(received[0].contains(" I FastLog: satu"))
        assertTrue(received[1].contains(" W Rustify: dua"))
        assertEquals(received, TinkerLog.snapshot())

        TinkerLog.setSink(null)
        TinkerLog.i("FastLog", "tiga")
        assertEquals(2, received.size)
        assertEquals(3, TinkerLog.snapshot().size)
    }

    @Test
    fun `attachSink returns existing history atomically then streams new lines`() {
        TinkerLog.i("App", "lama-1")
        TinkerLog.i("App", "lama-2")
        val live = ArrayList<String>()
        val history = TinkerLog.attachSink { live.add(it) }
        assertEquals(2, history.size)
        assertTrue(history[0].contains("lama-1"))
        TinkerLog.i("App", "baru")
        assertEquals(1, live.size)
        assertTrue(live[0].contains("baru"))
    }

    @Test
    fun `verbose events are suppressed unless verbose mode is enabled`() {
        TinkerLog.v("Modbridge", "detail-1")
        assertTrue(TinkerLog.snapshot().isEmpty())

        TinkerLog.setVerbose(true)
        TinkerLog.v("Modbridge", "detail-2")
        TinkerLog.i("Modbridge", "penting")
        val snap = TinkerLog.snapshot()
        assertEquals(2, snap.size)
        assertTrue(snap[0].contains(" V Modbridge: detail-2"))
        assertTrue(snap[1].contains(" I Modbridge: penting"))

        TinkerLog.setVerbose(false)
        TinkerLog.v("Modbridge", "detail-3")
        assertEquals(2, TinkerLog.snapshot().size)
    }

    @Test
    fun `ring is capped at MAX_LINES keeping the newest`() {
        repeat(TinkerLog.MAX_LINES + 25) { i -> TinkerLog.d("Ring", "baris-$i") }
        val snap = TinkerLog.snapshot()
        assertEquals(TinkerLog.MAX_LINES, snap.size)
        assertTrue(snap.last().contains("baris-${TinkerLog.MAX_LINES + 24}"))
        assertFalse(snap.any { it.contains("baris-0") })
    }
}
