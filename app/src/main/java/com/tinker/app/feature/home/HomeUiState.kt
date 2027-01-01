package com.tinker.app.feature.home

/** Satu kartu fitur di Home. */
data class FeatureCard(
    val id: String,
    val title: String,
    val description: String,
)

data class HomeUiState(
    val wordmark: String = "Tinker",
    val subtitle: String = "oprek app-mu",
    val features: List<FeatureCard> = listOf(
        FeatureCard(
            id = "rustify",
            title = "Rustify",
            description = "Analisis APK → blueprint Rust siap-compile",
        ),
        FeatureCard(
            id = "fastlog",
            title = "FastLog",
            description = "Logcat Rust-accelerated: live app ini + import dump",
        ),
        FeatureCard(
            id = "submodule",
            title = "Submodul Rust",
            description = "Sisipkan modul .so ke APK + re-sign",
        ),
        FeatureCard(
            id = "modmenu",
            title = "Mod Menu",
            description = "Overlay debug app sendiri · 3 mode",
        ),
    ),
)
