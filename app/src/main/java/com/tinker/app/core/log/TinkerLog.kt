package com.tinker.app.core.log

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logger internal ringan Tinker (rev D) — sumber data mode **Own** FastLog.
 *
 * Memformat tiap event menjadi satu baris threadtime logcat:
 * `MM-DD HH:MM:SS.mmm  PID  TID L TAG : message`
 * lalu menyimpannya di ring kecil (≤ [MAX_LINES]) dan meneruskan ke sink aktif
 * (FastLog Own → `logIngest` JNI → parser Rust yang sama dengan Import).
 *
 * Tanpa izin, tanpa proses `logcat`: Own selalu jalan di Android mana pun.
 */
object TinkerLog {
    const val TAG = "Tinker"
    const val MAX_LINES = 400

    private val lock = Any()
    private val buffer = ArrayDeque<String>()
    @Volatile
    private var sink: ((String) -> Unit)? = null

    /** Bisa diganti di unit test JVM (android.os.Process tidak tersedia di sana). */
    @Volatile
    internal var pidProvider: () -> Int = { android.os.Process.myPid() }

    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    internal var tidProvider: () -> Long = { Thread.currentThread().id }

    /** Rev G: verbose_log (Modbridge self-provider) — default false = hanya event penting. */
    @Volatile
    private var verboseEnabled: Boolean = false

    fun setVerbose(enabled: Boolean) {
        verboseEnabled = enabled
    }

    fun isVerbose(): Boolean = verboseEnabled

    fun d(tag: String, message: String) = emit('D', tag, message)
    fun i(tag: String, message: String) = emit('I', tag, message)
    fun w(tag: String, message: String) = emit('W', tag, message)
    fun e(tag: String, message: String) = emit('E', tag, message)

    /** Event verbose (level V) — hanya dicatat bila toggle `verbose_log` aktif. */
    fun v(tag: String, message: String) {
        if (verboseEnabled) emit('V', tag, message)
    }

    /** Format + simpan + teruskan ke sink (bila ada). Aman dari thread mana pun. */
    fun emit(level: Char, tag: String, message: String) {
        val pid = runCatching { pidProvider() }.getOrDefault(0)
        val tid = runCatching { tidProvider() }.getOrDefault(0L)
        val line = format(clockMs(), pid, tid, level, tag, message)
        val currentSink = synchronized(lock) {
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) buffer.removeFirst()
            sink
        }
        currentSink?.let { runCatching { it(line) } }
    }

    /** Salinan ring (terlama → terbaru). */
    fun snapshot(): List<String> = synchronized(lock) { buffer.toList() }

    /**
     * Pasang sink (mis. FastLog Own) dan kembalikan snapshot riwayat secara
     * atomik — tidak ada baris yang hilang di antara snapshot dan sink.
     */
    fun attachSink(newSink: (String) -> Unit): List<String> = synchronized(lock) {
        val history = buffer.toList()
        sink = newSink
        history
    }

    /** Lepas sink (null) — baris tetap masuk ring tapi tidak dikirim live. */
    fun setSink(newSink: ((String) -> Unit)?) {
        synchronized(lock) { sink = newSink }
    }

    /** Bersihkan ring + sink (khusus unit test). */
    internal fun resetForTest() {
        synchronized(lock) {
            buffer.clear()
            sink = null
        }
        verboseEnabled = false
    }

    /** Format satu baris threadtime — murni, diuji di JVM. */
    internal fun format(nowMs: Long, pid: Int, tid: Long, level: Char, tag: String, message: String): String {
        val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date(nowMs))
        val safeTag = tag.replace(':', '_').ifBlank { TAG }.take(23)
        return "$ts ${pid.toString().padStart(5)} ${tid.toString().padStart(5)} $level $safeTag: ${sanitize(message)}"
    }

    /** Satu baris log = satu baris: newline/CR jadi spasi, dipotong wajar. */
    internal fun sanitize(message: String): String {
        val single = message.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        return if (single.length > 2000) single.substring(0, 2000) + "…" else single
    }
}
