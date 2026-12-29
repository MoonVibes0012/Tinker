# Tinker

[![Android CI](https://github.com/MoonVibes0012/Tinker/actions/workflows/android.yml/badge.svg)](https://github.com/MoonVibes0012/Tinker/actions/workflows/android.yml)

Personal productivity Android app — **offline-first**, tanpa backend, tanpa login, tanpa analytics.
Dua fitur: **Rustify** (analisis APK → blueprint Rust) dan **FastLog** (logcat viewer Rust-accelerated).

> **Status: rev A — walking skeleton.** UI shell + design system + Rust JNI `jniHello()`.
> Fitur Rustify & FastLog masih placeholder ("Coming in rev B/C").

## What (rev A)

- **Design system** — token warna paper/ink/accent/mint, tipografi Fraunces + Inter + JetBrains Mono, radius & spacing 4dp
- **Home** — wordmark "Tinker", subtitle "oprek app-mu", 2 kartu fitur, gear → Settings
- **Rustify** — placeholder "Coming in rev B"
- **FastLog** — placeholder "Coming in rev C"
- **Settings** — 4 grup: Appearance, FastLog, Rustify, About (nilai dari DataStore)
- **Icons** — Sparkle adaptive icon + monochrome layer (themed icon Android 13+)
- **Splash** — Sparkle di atas `paper` (core-splashscreen, fallback API 26–30)
- **Native** — crate Rust `tinker_native` (cdylib) dengan 1 export JNI: `jniHello() -> "ok"`
- **CI** — 3 job: `unit-test`, `build-native`, `build-apk` (artifact APK debug)

## Structure

```
.
├── README.md
├── AGENTS_GUIDE.md            # protokol workflow (parse → edit → serialize → commit → repo)
├── LICENSE                    # MIT
├── .github/workflows/android.yml
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/tinker/app/
│       │   ├── TinkerApp.kt
│       │   ├── MainActivity.kt          # when(screen) navigation
│       │   ├── TinkerNative.kt          # JNI bridge (jniHello)
│       │   ├── core/ui/theme/           # Color, Type, Shape, TinkerTheme
│       │   ├── core/ui/primitives/      # TButton, TCard, TChip
│       │   ├── core/util/               # Result, DispatcherProvider
│       │   ├── core/di/                 # AppModule (manual constructor DI)
│       │   ├── feature/home/            # HomeScreen, HomeViewModel, HomeUiState
│       │   ├── feature/rustify/         # placeholder
│       │   ├── feature/fastlog/         # placeholder
│       │   ├── feature/settings/        # SettingsScreen, SettingsViewModel
│       │   ├── domain/model/            # ApkReport, HotPath, LogEntry (skeleton)
│       │   └── data/prefs/              # PrefsStore (DataStore)
│       └── res/                         # icon, splash, colors, themes, strings, font
│       └── src/test/...                 # unit test skeleton (ApkReportTest)
├── native/rust/                         # crate Rust (cargo-ndk → libtinker_native.so)
├── tools/                               # (kosong di rev A)
└── THIRD_PARTY_NOTICES.md               # lisensi font (SIL OFL 1.1)
```

**Kenapa feature-based**: 4 fitur, 1 folder per fitur — gampang dicari/diubah.
`core/ui/theme` = single source of truth token; primitives membungkus Material supaya layar tidak
mengulang radius/warna. DI memakai constructor DI manual (`AppModule`) — Hilt tidak dipakai di rev A.

## Build

### Prasyarat

- JDK 17
- Android SDK — platform `android-35`, build-tools `35.0.0`
- Rust (stable) + target `aarch64-linux-android` + `cargo-ndk` (untuk native lib)

### Lokal (tanpa native lib)

```bash
./gradlew testDebugUnitTest     # unit test JVM
./gradlew assembleDebug         # APK debug (tanpa libtinker_native.so)
```

`local.properties` berisi `sdk.dir=...` (tidak di-commit).

### Native (Rust)

```bash
cd native/rust
cargo test
cargo clippy --all-targets -- -D warnings
cargo ndk -t arm64-v8a build --release
mkdir -p ../../app/src/main/jniLibs/arm64-v8a
cp target/aarch64-linux-android/release/libtinker_native.so ../../app/src/main/jniLibs/arm64-v8a/
```

### CI (cara utama build APK)

Push ke `main` → GitHub Actions menjalankan `unit-test`, `build-native`, `build-apk`.
Artifact **`tinker-revA-debug-apk`** bisa di-download dari halaman run Actions
(APK debug ±10 MB — Compose debug dex + 3 variable font; release/R8 belum diaktifkan di rev A).

### Install APK

```bash
adb install -r app-debug.apk
```

Butuh Android 8+ (API 26), arm64-v8a.

## Roadmap

| Rev | Isi |
|-----|-----|
| **A** | Walking skeleton: design system, icon, splash, Home, Settings, 2 placeholder, Rust `jniHello`, CI 3 job |
| **B** | Rustify T1 — laporan analisis APK (dex size, native libs, class count, hot-path candidates, portability score) |
| **C** | FastLog — parsing + filter + render logcat di Rust, buffer 100k+ baris, benchmark |
| **D** | Rustify T2–T3 — scaffold generator, partial transpile; polish |

## License

MIT — lihat [LICENSE](LICENSE).
