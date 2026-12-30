package com.tinker.app.domain.model

/** Statistik ring buffer dari Rust (`logStats` / `stats` pada tiap respons). */
data class LogStats(
    val totalSeen: Long = 0,
    val droppedEvicted: Long = 0,
    val bufferLen: Int = 0,
    val capacity: Int = 100_000,
    val lastSeq: Long = 0,
    val malformed: Long = 0,
    val truncated: Long = 0,
    /** "idle" | "own" | "external" | "import". */
    val source: String = "idle",
    val sourcePid: Int? = null,
    val sourceName: String? = null,
    val streaming: Boolean = false,
)
