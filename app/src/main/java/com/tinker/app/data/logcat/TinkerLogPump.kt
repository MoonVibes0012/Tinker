package com.tinker.app.data.logcat

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Batch baris [com.tinker.app.core.log.TinkerLog] → chunk untuk `logIngest`.
 *
 * Berjalan di satu thread latar (daemon) supaya `TinkerLog.emit` tidak pernah
 * memanggil JNI di main thread. Baris yang datang dalam [maxDelayMs]
 * digabung menjadi satu chunk (maks [maxBatchLines] baris per chunk) agar
 * tidak ada satu panggilan JNI per baris.
 */
class TinkerLogPump(
    private val maxBatchLines: Int = 32,
    private val maxDelayMs: Long = 40L,
    private val ingest: (String) -> Unit,
) {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tinker-log-pump").apply { isDaemon = true }
    }
    private val lock = Any()
    private val pending = StringBuilder()
    private var pendingLines = 0
    private var scheduled = false

    /** Dipanggil dari thread mana pun (mis. main thread saat `TinkerLog.emit`). */
    fun submit(line: String) {
        synchronized(lock) {
            if (pending.isNotEmpty()) pending.append('\n')
            pending.append(line)
            pendingLines++
            if (!scheduled) {
                scheduled = true
                // Jadwalkan drain (non-blocking) — tidak menahan thread executor.
                runCatching { executor.schedule({ drain() }, maxDelayMs, TimeUnit.MILLISECONDS) }
            }
        }
    }

    private fun drain() {
        while (true) {
            val chunk: String
            synchronized(lock) {
                if (pending.isEmpty()) {
                    scheduled = false
                    return
                }
                chunk = takeChunkLocked()
            }
            runCatching { ingest(chunk) }
        }
    }

    private fun takeChunkLocked(): String {
        if (pendingLines <= maxBatchLines) {
            val all = pending.toString()
            pending.setLength(0)
            pendingLines = 0
            return all
        }
        // Ambil maks maxBatchLines baris pertama; sisanya menunggu putaran berikut.
        var cut = -1
        var seen = 0
        var i = 0
        while (i < pending.length) {
            if (pending[i] == '\n') {
                seen++
                if (seen == maxBatchLines) {
                    cut = i
                    break
                }
            }
            i++
        }
        if (cut < 0) {
            val all = pending.toString()
            pending.setLength(0)
            pendingLines = 0
            return all
        }
        val chunk = pending.substring(0, cut)
        pending.delete(0, cut + 1)
        pendingLines -= maxBatchLines
        return chunk
    }

    /** Tunggu sampai semua baris yang sudah di-submit ter-ingest (dipakai Stop). */
    fun flushAndWait(timeoutMs: Long = 500L) {
        runCatching {
            executor.submit { drain() }.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }
}
