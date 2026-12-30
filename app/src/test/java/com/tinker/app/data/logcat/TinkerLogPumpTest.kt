package com.tinker.app.data.logcat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TinkerLogPumpTest {

    @Test
    fun `lines submitted in one burst are batched into a single ingest chunk`() {
        val chunks = Collections.synchronizedList(ArrayList<String>())
        val latch = CountDownLatch(1)
        val pump = TinkerLogPump(maxBatchLines = 32, maxDelayMs = 30L) { chunk ->
            chunks.add(chunk)
            latch.countDown()
        }
        pump.submit("baris-1")
        pump.submit("baris-2")
        pump.submit("baris-3")
        assertTrue("chunk tidak datang", latch.await(2, TimeUnit.SECONDS))
        Thread.sleep(80)
        assertEquals(1, chunks.size)
        assertEquals(listOf("baris-1", "baris-2", "baris-3"), chunks[0].split("\n"))
    }

    @Test
    fun `flushAndWait delivers pending lines synchronously`() {
        val chunks = Collections.synchronizedList(ArrayList<String>())
        val pump = TinkerLogPump(maxBatchLines = 32, maxDelayMs = 5_000L) { chunk -> chunks.add(chunk) }
        pump.submit("a")
        pump.submit("b")
        pump.flushAndWait(2_000)
        assertEquals(1, chunks.size)
        assertEquals(listOf("a", "b"), chunks[0].split("\n"))
    }

    @Test
    fun `chunks are split at maxBatchLines without losing lines`() {
        val lines = Collections.synchronizedList(ArrayList<String>())
        val done = CountDownLatch(1)
        val pump = TinkerLogPump(maxBatchLines = 2, maxDelayMs = 20L) { chunk ->
            lines.addAll(chunk.split("\n"))
            if (lines.size >= 5) done.countDown()
        }
        for (i in 1..5) pump.submit("l$i")
        assertTrue("semua baris tidak terkirim", done.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("l1", "l2", "l3", "l4", "l5"), lines.toList())
    }

    @Test
    fun `ingest failure does not kill the pump`() {
        var calls = 0
        val ok = CountDownLatch(1)
        val pump = TinkerLogPump(maxBatchLines = 32, maxDelayMs = 10L) {
            calls++
            if (calls == 1) throw IllegalStateException("boom")
            ok.countDown()
        }
        pump.submit("x")
        pump.flushAndWait(1_000)
        pump.submit("y")
        assertTrue("pump mati setelah ingest gagal", ok.await(2, TimeUnit.SECONDS))
    }
}
