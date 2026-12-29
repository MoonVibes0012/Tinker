package com.tinker.app.domain.model

/** Satu baris logcat — skeleton untuk FastLog (rev C). */
data class LogEntry(
    val timestamp: Long = 0,
    val pid: Int = 0,
    val level: String = "",
    val tag: String = "",
    val message: String = "",
)
