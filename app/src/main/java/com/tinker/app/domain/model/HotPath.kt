package com.tinker.app.domain.model

/** Satu kandidat hot-path hasil analisis APK (Rustify, rev B). */
data class HotPath(
    val className: String,
    val methodName: String,
    val callCount: Long = 0,
)
