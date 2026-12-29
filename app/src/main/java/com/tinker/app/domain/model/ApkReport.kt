package com.tinker.app.domain.model

/** Laporan analisis APK — skeleton untuk Rustify T1 (rev B). */
data class ApkReport(
    val packageName: String = "",
    val dexSizeBytes: Long = 0,
    val nativeLibs: List<String> = emptyList(),
    val classCount: Int = 0,
    val hotPaths: List<HotPath> = emptyList(),
    val portabilityScore: Float = 0f,
)
