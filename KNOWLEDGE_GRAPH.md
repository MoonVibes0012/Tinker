# KNOWLEDGE GRAPH — Tinker

**Snapshot:** 29 Desember 2026 · `Tinker@ee0817a` (rev A)
**Slice:** P1 · Tinker — bagian Tinker dari knowledge graph portofolio **Tinker · ExeStart · nonkernel-rs**, dipecah per repo pada 30 Desember 2026. ID global dipertahankan (`T-*`, `ED-T*`, `ADR-T-*`, `R-*`, `X-*`, `ADR-X-*`).
**Sumber:** clone utuh repo beserta riwayat git. Setiap node dan edge punya jangkar bukti berupa path file, ID commit, atau ID keputusan.
**Repo saudara:** `ExeStart` (P2) dan `nonkernel-rs` (P3) — masing-masing punya `KNOWLEDGE_GRAPH.md` sendiri dengan struktur dan ID yang sama.

> **Cara membaca dokumen ini.** Ini adalah knowledge graph dalam bentuk Markdown: **node** = proyek, komponen, atau keputusan arsitektur; **edge** = hubungan berlabel dan berarah (`from → to`) dengan tipe relasi dan tingkat bukti. Diagram Mermaid adalah tampilan visualnya; tabel edge adalah representasi presisi yang bisa dicari (`Ctrl+F`) dan diparsing.

---

## 0. Legenda

### 0.1 Prefix node

| Prefix | Entitas | Contoh |
|---|---|---|
| `P` | Proyek | `P1 Tinker`, `P2 ExeStart`, `P3 nonkernel-rs` |
| `T` | Komponen/internal Tinker | `T-05 Home` |
| `E` | Komponen/internal ExeStart | `E-04 WinePrefixMgr` |
| `N` | Komponen/internal nonkernel-rs | `N-03 host.rs` |
| `X` | Konsep/keputusan lintas proyek | `X-01 Rust core + shell tipis` |
| `R` | Edge lintas proyek | `R-01` |
| `ED-*` | Edge internal proyek | `ED-T03`, `ED-E05`, `ED-N02` |
| `ADR-*` | Architecture Decision Record | `ADR-T-01`, `ADR-E-01`, `ADR-N-01` |

### 0.2 Tipe edge

| Tipe | Arti | Arah |
|---|---|---|
| `uses` / `uses_tool` | Komponen/proyek memanggil atau memakai yang lain | berarah |
| `depends_on` | Butuh keberadaan/antarmuka pihak lain | berarah |
| `implements` | Kode mewujudkan kontrak/kebijakan | berarah |
| `produces` | Menghasilkan artifact/data | berarah |
| `audits_artifact` | Memeriksa artifact proyek lain | berarah |
| `fetches_ci_artifact` | Mengunduh artifact dari CI proyek lain | berarah |
| `shares_stack` | Sama-sama memakai teknologi/toolchain yang sama (bukan kode bersama) | dua arah |
| `shares_practice` | Sama-sama memakai konvensi/proses yang sama | dua arah |
| `conceptually_related` | Mirip secara konsep/produk | dua arah |
| `evaluated_rejected` | Sempat dinilai lalu ditolak/dibatasi | berarah |
| `documented_by` | Edge hanya didukung dokumen, belum kode/runtime | berarah |
| `planned_for` / `stub_for` | Direncanakan/distub, belum diimplementasi | berarah |
| `explicit_non_goal` | Sengaja tidak didukung | berarah |
| `no_code_link` | Tidak ada hubungan kode (dicatat sebagai batas) | — |

### 0.3 Tingkat bukti

| Label | Arti |
|---|---|
| `VERIFIED` | Terbaca langsung di kode, konfigurasi build, atau workflow repo. |
| `DOCUMENTED` | Tertulis di dokumen repo (README/ADR/HANDOFF/log); belum tentu teruji runtime. |
| `PLANNED` | Ada di roadmap/stub/komentar, belum ada implementasi. |
| `INFERRED` | Analisis dari penulis dokumen ini, bukan klaim eksplisit repo. |

---

## 1. Identitas

| Field | Nilai |
|---|---|
| **Repo** | `Tinker` (private) · branch `main` · HEAD `ee0817a` |
| **Tujuan** | "Personal productivity tool — Rustify + FastLog": aplikasi Android offline-first, **tanpa backend, tanpa login, tanpa analytics**. |
| **Fitur** | Rustify = analisis APK → blueprint Rust siap-compile (rev B); FastLog = logcat viewer Rust-accelerated per-app (rev C). |
| **Status** | rev A **walking skeleton**: UI shell, design system, `jniHello()`; dua fitur masih placeholder "Coming in rev B/C". |
| **Toolchain** | Kotlin 2.0.21 · Compose plugin 2.0.21 · AGP 8.5.2 · Gradle 8.10 · JDK 17 · compile/targetSdk 35 · minSdk 26 · `versionName 0.1.0-alpha`. |
| **Dependensi utama** | Compose BOM 2024.10.01 (ui, foundation, material3), core-ktx 1.13.1, activity-compose 1.9.3, lifecycle 2.8.6, core-splashscreen 1.0.1, datastore-preferences 1.1.1, coroutines 1.8.1, JUnit 4.13.2. |
| **Native** | `native/rust` crate `tinker_native` 0.1.0 · edition 2021 · crate-type `cdylib` + `rlib` · `jni = "0.21"` · release `opt-level=3`, `lto="thin"`, `strip="symbols"`, `codegen-units=1`. |
| **Build khusus** | `.cargo/config.toml`: `incremental=false` (hemat disk); target `aarch64-linux-android` linker diset cargo-ndk. |
| **Test** | 2 `@Test` Kotlin (`ApkReportTest`), 1 `#[test]` Rust (`jni_hello_returns_ok`). |
| **CI** | `.github/workflows/android.yml`: `unit-test`, `build-native`, `build-apk` (butuh keduanya); upload artifact `tinker-revA-debug-apk`. |
| **Lisensi** | MIT; 3 font variable (Fraunces, Inter, JetBrains Mono) di `THIRD_PARTY_NOTICES.md` (SIL OFL 1.1). |

## 2. Node graph (komponen)

| ID | Node | Peran | Path kunci | Status |
|---|---|---|---|---|
| **T-01** | `TinkerApp` | `Application`; memanaskan `AppModule.prefsStore` di `onCreate`. | `app/.../TinkerApp.kt` | rev A |
| **T-02** | `MainActivity` + `TinkerNav` | Host Compose; `TinkerScreen` enum (Home, Rustify, FastLog, Settings); `when(screen)`, `rememberSaveable`, `BackHandler`, `AnimatedContent`, `installSplashScreen()`. | `app/.../MainActivity.kt` | rev A |
| **T-03** | Design tokens (`Color`, `Type`, `Shape`, `TinkerTheme`, `Motion`, `Spacing`) | Single source of truth warna/tipe/radius/spacing/motion; `MaterialTheme` dibungkus `TinkerTheme`. | `core/ui/theme/*` | rev A |
| **T-04** | Primitives `TButton`, `TCard`, `TChip` | Pembungkus Material supaya layar tidak mengulang radius/warna. | `core/ui/primitives/*` | rev A |
| **T-05** | Home (Screen + ViewModel + UiState) | Wordmark "Tinker", subtitle "oprek app-mu", 2 kartu fitur, gear → Settings; state statis. | `feature/home/*` | rev A |
| **T-06** | Rustify screen | Placeholder "Coming in rev B"; menjelaskan output T1 (dex size, native libs, class count, hot path, skor portabilitas). | `feature/rustify/RustifyScreen.kt` | placeholder |
| **T-07** | FastLog screen | Placeholder "Coming in rev C"; parsing/filter/render di Rust, filter per-app, buffer 100k+. | `feature/fastlog/FastLogScreen.kt` | placeholder |
| **T-08** | Settings (Screen + ViewModel) | 4 grup (Appearance, FastLog, Rustify, About), read-only dari DataStore defaults; `SettingsViewModel.factory(prefsStore)`. | `feature/settings/*` | rev A (read-only) |
| **T-09** | `AppModule` | Manual constructor DI; singleton `PrefsStore` double-checked locking; tanpa Hilt. | `core/di/AppModule.kt` | rev A |
| **T-10** | `PrefsStore` + `TinkerPrefs` | DataStore Preferences `tinker_prefs`; 4 key (mono font size, buffer size, blueprint template, last app) + setter `suspend`. | `data/prefs/PrefsStore.kt` | rev A |
| **T-11** | `Result<T>` + `DispatcherProvider` | Util masa depan: hasil tanpa exception & abstraksi dispatcher; belum direferensikan UI. | `core/util/*` | reserved |
| **T-12** | Domain models | `ApkReport` (package, dexSizeBytes, nativeLibs, classCount, hotPaths, portabilityScore), `HotPath`, `LogEntry`. | `domain/model/*` | skeleton |
| **T-13** | `TinkerNative` | `object`; `System.loadLibrary("tinker_native")`; `external fun jniHello(): String`. | `app/.../TinkerNative.kt` | rev A, belum dipanggil UI |
| **T-14** | Crate `tinker_native` | `lib.rs` (`jni_hello`), `jni_bridge.rs` (export JNI), stub `apk_analyzer.rs`, stub `log_parser.rs`. | `native/rust/src/*` | rev A |
| **T-15** | Resources | Sparkle adaptive icon + monochrome; splash; 3 font; ikon (arrow, back, gear, log); strings/colors/themes. | `app/src/main/res/*` | rev A |
| **T-16** | Build & CI | Gradle wrapper 8.10, `android.yml` 3 job, artifact APK debug. | `app/build.gradle.kts`, `.github/workflows/android.yml` | rev A |

## 3. Diagram komponen Tinker

```mermaid
flowchart TB
    APP["T-01 TinkerApp"] --> DI["T-09 AppModule"]
    DI --> PREFS["T-10 PrefsStore<br/>DataStore tinker_prefs"]
    MA["T-02 MainActivity + TinkerNav"] --> THEME["T-03 TinkerTheme<br/>Color / Type / Shape / Motion / Spacing"]
    MA --> HOME["T-05 Home"]
    MA --> RUST["T-06 Rustify placeholder"]
    MA --> FLOG["T-07 FastLog placeholder"]
    MA --> SET["T-08 Settings"]
    HOME --> THEME
    HOME --> PRIM["T-04 primitives<br/>TButton / TCard / TChip"]
    SET --> THEME
    SET --> PRIM
    SET -->|"factory(prefsStore)"| DI
    SET --> SVM["SettingsViewModel"] --> PREFS
    JNI["T-13 TinkerNative"] -->|"System.loadLibrary"| SO["T-14 libtinker_native.so<br/>Rust crate tinker_native"]
    SO --> HELLO["jni_bridge.rs<br/>Java_..._jniHello -> ok"]
    SO -.-> STUB["apk_analyzer / log_parser<br/>stub rev B/C"]
    CI["T-16 android.yml"] -->|"unit-test"| TEST["testDebugUnitTest"]
    CI -->|"build-native"| SO
    CI -->|"build-apk"| APK["APK debug<br/>artifact tinker-revA-debug-apk"]
    MA -.->|"belum dipanggil rev A"| JNI
```

## 4. Edge internal Tinker

| ID | From → To | Tipe | Detail & bukti | Status |
|---|---|---|---|---|
| **ED-T01** | T-01 `TinkerApp` → T-09 `AppModule` | `calls` | `onCreate` memanggil `AppModule.prefsStore(this)` untuk memanaskan DataStore. | VERIFIED |
| **ED-T02** | T-09 `AppModule` → T-10 `PrefsStore` | `creates_singleton` | Lazy singleton `PrefsStore(context.applicationContext)`; `@Volatile` + `synchronized`. | VERIFIED |
| **ED-T03** | T-02 `MainActivity` → T-03 `TinkerTheme` | `wraps` | `setContent { TinkerTheme { TinkerNav() } }`; splash dipasang lewat `installSplashScreen()`. | VERIFIED |
| **ED-T04** | T-02 `TinkerNav` → T-05/T-06/T-07/T-08 | `navigates_to` | `when(target)` 4 cabang; Home punya callback ke Rustify/FastLog/Settings; `BackHandler` kembali ke Home; transisi fade 260 ms / 180 ms. | VERIFIED |
| **ED-T05** | T-05 `Home` → T-03/T-04 | `renders_with` | `Text` displayLarge, `TCard` (Rustify = `primaryContainer`, FastLog = `surfaceVariant`), `Icon` gear. | VERIFIED |
| **ED-T06** | T-05 `Home` → `HomeViewModel` → `HomeUiState` | `state` | `MutableStateFlow(HomeUiState())` statis; 2 `FeatureCard` (id `rustify`, `fastlog`). | VERIFIED |
| **ED-T07** | T-08 `Settings` → T-03/T-04 | `renders_with` | Group → `TCard` → rows + divider; `Spacing` token; tanpa hardcode warna. | VERIFIED |
| **ED-T08** | T-08 `Settings` → T-09 `AppModule` → T-10 `PrefsStore` | `reads_state` | `viewModel(factory = SettingsViewModel.factory(AppModule.prefsStore(context)))`. | VERIFIED |
| **ED-T09** | T-10 `PrefsStore` → DataStore | `persists` | `preferencesDataStore(name = "tinker_prefs")`; key `mono_font_size_sp`, `buffer_size_lines`, `blueprint_template`, `last_app`. | VERIFIED |
| **ED-T10** | T-08 `SettingsViewModel` → `TinkerPrefs` | `maps` | `toUiState()` → 4 `SettingsGroup`; `stateIn(WhileSubscribed(5_000))`; nilai read-only. | VERIFIED |
| **ED-T11** | T-13 `TinkerNative` → T-14 `libtinker_native.so` | `loadLibrary` | `System.loadLibrary("tinker_native")`; satu method native `jniHello()`. | VERIFIED |
| **ED-T12** | T-14 `jni_bridge.rs` → `lib.rs::jni_hello` | `exports_JNI` | `Java_com_tinker_app_TinkerNative_jniHello` → `env.new_string("ok")`; error → null pointer. | VERIFIED |
| **ED-T13** | T-14 `apk_analyzer` / `log_parser` | `stub_for` | Dua file hanya berisi doc-comment; tetap dideklarasikan `pub mod` di `lib.rs`. | PLANNED (rev B/C) |
| **ED-T14** | T-14 → T-12 domain models | `planned_contract` | `ApkReport`/`HotPath` untuk Rustify rev B; `LogEntry` untuk FastLog rev C; belum ada kode yang menghubungkan. | PLANNED |
| **ED-T15** | UI rev A → T-13 `TinkerNative` | `not_wired` | Tidak ada pemanggil `jniHello()` di `app/src/main/java` (grep bersih); jembatan hanya ada. | VERIFIED (absence) |
| **ED-T16** | T-16 CI `unit-test` → test JVM | `runs` | `./gradlew testDebugUnitTest`; `ApkReportTest` 2 test. | VERIFIED |
| **ED-T17** | T-16 CI `build-native` → T-14 | `builds` | Rust stable + target `aarch64-linux-android`; `cargo clippy --all-targets -- -D warnings`; `cargo test`; `cargo ndk -t arm64-v8a build --release`. | VERIFIED |
| **ED-T18** | T-16 CI `build-apk` → APK | `produces` | `needs: [unit-test, build-native]`; salin `.so` ke `jniLibs/arm64-v8a`; `assembleDebug`; upload `tinker-revA-debug-apk`. | VERIFIED |
| **ED-T19** | T-15 resources → T-03 `Type.kt` | `supplies_fonts` | Fraunces/Inter/JetBrains Mono variable fonts; `FontVariation.Settings`; `@OptIn(ExperimentalTextApi)`. | VERIFIED |
| **ED-T20** | T-11 `Result` / `DispatcherProvider` | `reserved_unused` | Dideklarasikan untuk rev B/C; tidak ada referensi di layar rev A. | PLANNED |

## 5. Alur utama Tinker

1. **Boot:** launcher → `TinkerApp.onCreate` → `AppModule.prefsStore(this)` → `MainActivity` → `installSplashScreen()` → `TinkerTheme` → `TinkerNav`.
2. **Navigasi:** `rememberSaveable` menyimpan enum layar → `AnimatedContent` fade → `BackHandler` mengembalikan ke Home untuk selain Home.
3. **Settings:** `SettingsScreen` mengambil `PrefsStore` dari `AppModule` → `SettingsViewModel` memetakan `Flow<TinkerPrefs>` menjadi 4 grup → UI read-only (setter `suspend` sudah tersedia tetapi belum dipanggil).
4. **Native:** `TinkerNative.jniHello()` (belum dipanggil UI rev A) → `libtinker_native.so` → `jni_bridge.rs` → `jni_hello()` = `"ok"`.
5. **CI:** push/PR ke `main` → `unit-test` + `build-native` paralel → `build-apk` → artifact APK debug ±10 MB (3 variable font + Compose debug dex).

## 6. Keputusan arsitektur Tinker (`ADR-T`)

| ID | Keputusan | Konteks / alasan | Konsekuensi | Bukti |
|---|---|---|---|---|
| **ADR-T-01** | **Offline-first, tanpa backend, tanpa login, tanpa analytics**; satu-satunya state persisten = Preferences DataStore `tinker_prefs`. | Alat personal; privasi; APK ringan. | Semua fitur harus lokal; tak ada sinkronisasi; state hanya 4 key. | `README.md`, `PrefsStore.kt` |
| **ADR-T-02** | **Jetpack Compose + Material3, single-activity**; navigasi enum `TinkerScreen` + `rememberSaveable` + `when` + `BackHandler` + `AnimatedContent`; **tanpa Compose Navigation**. | Hanya 4 layar di rev A; hemat dependensi; transisi seragam. | Layar baru = tambah enum + cabang `when`; state navigasi selamat dari config change; back selalu ke Home. | `MainActivity.kt` |
| **ADR-T-03** | **Feature-based package** (`feature/home`, `rustify`, `fastlog`, `settings`), `core/ui/theme` = single source of truth token, `core/ui/primitives` membungkus Material. | 4 fitur, 1 folder per fitur; layar tidak mengulang radius/warna. | Aturan keras: jangan hardcode warna/dp di layar; ubah token satu tempat. | `README.md`, `core/ui/*`, `AGENTS_GUIDE.md` |
| **ADR-T-04** | **Bundle 3 variable font** (Fraunces, Inter, JetBrains Mono), weight dipetakan via `FontVariation.Settings`; tanpa Google Fonts provider. | Offline-first; kontrol tipografi; mono disiapkan untuk FastLog. | APK +3 file font; butuh opt-in `ExperimentalTextApi`; lisensi OFL dicatat. | `Type.kt`, `THIRD_PARTY_NOTICES.md` |
| **ADR-T-05** | **Manual constructor DI** via `object AppModule` singleton; **Hilt tidak dipakai**. | Hanya ada satu dependency (PrefsStore); jaga build ringan. | Wiring eksplisit; `SettingsViewModel.factory(prefsStore)` manual; tanpa kodegen. | `AppModule.kt`, `README.md` |
| **ADR-T-06** | **Rust cdylib + JNI tipis**: 1 export `jniHello` di rev A; modul `apk_analyzer`/`log_parser` sudah distub. | Walk-through pipeline native dulu (walking skeleton), fitur menyusul. | Native belum memberi nilai fungsional; kontrak JNI akan berkembang rev B/C. | `lib.rs`, `jni_bridge.rs`, `TinkerNative.kt` |
| **ADR-T-07** | **Satu ABI: arm64-v8a** (`abiFilters`), **minSdk 26**, target/compile 35, JDK 17; **R8/minify off** di rev A. | Perangkat target modern; APK ramping; belum perlu obfuscation. | Tidak jalan di x86_64/armeabi; rilis nanti butuh keputusan keamanan/R8. | `app/build.gradle.kts` |
| **ADR-T-08** | **CI GitHub Actions 3 job**: `unit-test`, `build-native`, `build-apk` (`needs` keduanya); artifact `tinker-revA-debug-apk`. | Tidak ada toolchain Android lokal; CI = pintu utama build APK. | Native `.so` dibangun di CI lalu disalin ke `jniLibs`; hanya debug-signed; cache NDK/Rust di-setup action. | `.github/workflows/android.yml` |
| **ADR-T-09** | **Settings rev A read-only**, 4 grup, nilai dari default DataStore; setter sudah ada tapi belum dipakai UI. | Menyiapkan state spine sebelum aksi edit di rev B/C. | UI Settings = viewer; perubahan nilai baru lewat kode/fitur berikutnya. | `SettingsViewModel.kt`, `PrefsStore.kt` |
| **ADR-T-10** | **Model domain skeleton ditetapkan lebih dulu**: `ApkReport`/`HotPath` (rev B) dan `LogEntry` (rev C). | Kontrak data UI ↔ native sebelum implementasi. | Model belum terhubung ke native; test hanya bentuk default. | `domain/model/*`, `ApkReportTest.kt` |
| **ADR-T-11** | **Roadmap rev A→D mengunci scope**: A skeleton, B Rustify T1, C FastLog, D Rustify T2–T3. | Proyek personal bertahap; menghindari fitur setengah jadi. | Placeholder eksplisit "Coming in rev B/C" alih-alih UI kosong. | `README.md` Roadmap, dua layar placeholder |
| **ADR-T-12** | **Protokol agen**: parse → edit → serialize → commit → push → verify; 1 commit = 1 unit logis; scope tag `[repo, ci, build, theme, icon, splash, home, settings, rustify, fastlog, rust, nav, docs, fix]`; tanpa amend untuk commit yang sudah di-push; token tak pernah ditulis. | Kolaborasi agent + CI feedback dini; riwayat granular. | Riwayat 21 commit untuk rev A; setiap langkah di-push; disiplin secret. | `AGENTS_GUIDE.md` |
| **ADR-T-13** | **Splash & ikon berlapis**: `core-splashscreen` (API 31+) + `windowBackground` fallback (API 26–30); Sparkle adaptive icon + layer monochrome untuk themed icon Android 13+. | Dukungan Android 8+ tanpa mengorbankan API modern. | Dua jalur resource; tes visual manual. | `AndroidManifest.xml`, `res/values/themes.xml`, `mipmap-anydpi-v26/*` |

## 7. Batas & utang teknis Tinker (snapshot)

| Observasi | Dampak | Jembatan |
|---|---|---|
| `TinkerNative.jniHello()` belum dipanggil dari UI | Jembatan JNI belum teruji runtime di APK | Panggil di rev B saat `apk_analyzer` masuk |
| `apk_analyzer.rs`, `log_parser.rs` masih kosong | Rustify/FastLog belum punya native | Rev B/C |
| `Result` + `DispatcherProvider` belum dipakai | Kode util belum tervalidasi lewat pemakai nyata | Pakai di ViewModel/use case rev B/C |
| Test baru 2 kasus JVM + 1 Rust | Cakupan rendah (wajar untuk skeleton) | Tambah saat fitur masuk |
| R8 off, release belum diuji | APK release belum ada | Putuskan di rev D / sebelum rilis |

---

## 8. Relasi lintas proyek & konsep bersama

Tinker adalah **sibling Android dari ExeStart**: DNA stack sama (Kotlin + Rust JNI, arm64-v8a, API 26/35, AGP/Gradle/JDK sama, CI artifact) tetapi **nol kode bersama** dan tidak saling merujuk. Tinker–nonkernel-rs tidak ada hubungan langsung; satu-satunya jembatan adalah ide (audit APK, `INFERRED`).

### 8.1 Tiga proyek dalam satu meja

| | **P1 · Tinker** | **P2 · ExeStart** | **P3 · nonkernel-rs** |
|---|---|---|---|
| **Peran** | Aplikasi produktivitas Android personal: **Rustify** (analisis APK → blueprint Rust) + **FastLog** (viewer logcat) | Menjalankan **.exe Windows (PE)** di Android tanpa VM, proot, chroot, atau root | **Linux 7.x micro-VM** yang embeddable di Wasmtime untuk AI agent/MCP/CLI, tanpa Docker/KVM/Node |
| **Status snapshot** | **rev A — walking skeleton**; Rustify rev B, FastLog rev C, Rustify T2–T3 rev D | **0.2.4-beta.1 / versionCode 8**; Box64 terpaket, Wine/Hangover **eksperimental** | **0.15.0**; fork Linux-headless dari `unkernel-rs`; audit tools baru |
| **Metrik git** | 21 commit · 66 file · ~1.173 LOC Kotlin · 49 LOC Rust | 179 commit · 131 file · ~6.030 LOC Kotlin · 3.230 LOC Rust | 187 commit · 65 file · ~38.932 LOC Rust (+~3.498 LOC test) |
| **Stack UI** | Kotlin 2.0.21 · **Jetpack Compose** + Material3 · single activity | Kotlin 1.9.24 · **Android Views programatik** · dark-only | CLI + Rust library + Python SDK + MCP (stdio) + NDJSON `serve` |
| **Stack native** | Rust `tinker_native` (cdylib) via JNI · `jni` 0.21 · cargo-ndk | Rust `exestart_native` (cdylib) via JNI + binary host `exestart-cli` · `jni` 0.21 · `libc` | Rust 2024 · `wasmtime` 48.0.10 · Cranelift JIT · PyO3 0.29.3 |
| **Platform** | Android · minSdk 26 / target 35 · **arm64-v8a saja** | Android · minSdk 26 / target 35 · **arm64-v8a saja** · NDK 27.2.12479018 | Host Linux x86_64/ARM64 headless · guest aarch64 (Alpine/Debian/OCI) |
| **Build** | AGP 8.5.2 · Gradle 8.10 · JDK 17 · CI `android.yml` (3 job) | AGP 8.5.2 · Gradle 8.10 · JDK 17 · CI `android.yml` (3 job) | Cargo locked · CI `ci.yml` (fmt/clippy/test) · `scripts/verify-sandbox.sh` |
| **Lisensi** | MIT · font SIL OFL 1.1 | MIT (app) + LGPL-2.1 (native core/Wine-derived) · Box64 MIT | MIT OR Apache-2.0 (artifact upstream GPL-2.0 dibawa runtime, tidak di-commit) |
| **Dokumen kunci** | `README.md`, `AGENTS_GUIDE.md`, `THIRD_PARTY_NOTICES.md` | `HANDOFF.md`, `BUG_HUNT_LOG.md` (BH-01…BH-126), `INCONSISTENCY_LOG.md` (INC-01…08), `docs/*` | `README.md`, `CHANGELOG.md`, `AGENTS.md`, `ideas.md`, `examples/SANDBOX_NOTES.md` |

### 8.2 Edge lintas proyek yang menyentuh Tinker

| ID | Edge | Tipe | Bukti utama | Status |
|---|---|---|---|---|
| **R-07** | Tinker ↔ ExeStart | `shares_stack` | Build file keduanya: Kotlin + Rust JNI cdylib, minSdk 26, target/compileSdk 35, `abiFilters arm64-v8a`, JDK 17, Gradle 8.10, AGP 8.5.2, cargo-ndk / NDK clang | VERIFIED |
| **R-08** | Tinker ↔ ExeStart | `conceptually_related` | `Tinker/README.md` (Rustify: analisis APK → blueprint Rust) vs `ExeStart/README.md` (validasi PE → eksekusi Windows); keduanya binary analysis on-device | INFERRED |
| **R-09** | Tinker ↔ ExeStart | `shares_practice` | `AGENTS_GUIDE.md` keduanya: commit kecil per unit, push realtime, token tidak masuk file, CI gate; HANDOFF/BUG_HUNT di ExeStart vs roadmap di Tinker | DOCUMENTED |
| **R-10** | Tinker ↔ ExeStart | `no_code_link` | Tidak ada impor/rujukan silang di seluruh source kedua repo | VERIFIED (absence) |
| **R-12** | Tinker → nonkernel-rs | `future_opportunity` | Rustify butuh analisis/validasi APK; nonkernel-rs punya `artifact-audit`/`compat-check` (tetapi belum berupa crate library terpisah). Belum ada rencana tertulis. | INFERRED |
| **R-13** | Tinker ↔ ExeStart ↔ nonkernel-rs | `shared_constraint` | Sandbox tanpa KVM: `ExeStart/docs/KVM_AUDIT.md`, `nonkernel-rs/examples/SANDBOX_NOTES.md`; Tinker hanya bisa build JVM/CI tanpa HP; semua uji runtime = checklist user | DOCUMENTED |
| **R-14** | Tinker ↔ ExeStart ↔ nonkernel-rs | `same_owner_chronology` | Tanggal commit: ExeStart 20 Des → nonkernel-rs fork 25–27 Des → Tinker 29 Des 2026 | VERIFIED |

### 8.3 Loop artifact ExeStart ↔ nonkernel-rs

Tinker **tidak ikut** loop ini. Loop adalah integrasi operasional ExeStart ↔ nonkernel-rs: ExeStart memproduksi artifact APK di CI, nonkernel-rs mengauditnya (`github-artifact`, `artifact-audit`, `compat-check`) dan bisa dipakai ExeStart sebagai optional smoke runtime. Diagram lengkap ada di `KNOWLEDGE_GRAPH.md` repo ExeStart / nonkernel-rs §8.3.

### 8.4 Konsep lintas proyek (X-node) yang menyentuh Tinker

| ID | Konsep lintas proyek | Diwujudkan di | Edge |
|---|---|---|---|
| **X-01** | **Rust core + shell tipis**: logika berat/testable di Rust, UI/FFI jadi lapisan tipis. | Tinker `tinker_native`; ExeStart `exestart_native`; nonkernel-rs `lib nonkernel_rs` | `implements` di ketiganya |
| **X-02** | **Fail loud, fail safe**: preflight sebelum aksi mahal; tak ada kegagalan senyap. | ExeStart (preflight runtime/storage, exit 127), Tinker (placeholder jujur), nonkernel (`--require-sandbox`, audit exit nonzero) | `shares_practice` |
| **X-03** | **Offline-first / no backend / network opt-in**. | Tinker (tanpa backend), ExeStart (tanpa permission INTERNET), nonkernel (jaringan opt-in, air-gapped default) | `shares_practice` |
| **X-04** | **Minimal dependency**: hindari framework yang menambah ukuran/kompleksitas. | Tinker (tanpa Hilt/Navigation), ExeStart (tanpa Compose), nonkernel (MCP zero-dependency, pure Rust ZIP/diff, tanpa unzip/aapt) | `shares_practice` |
| **X-05** | **CI-first + artifact-driven**: binary tidak di-commit; CI yang membangun artifact; verifikasi host-side karena tak ada KVM/HP. | Tinker (APK artifact), ExeStart (3 tier APK + native libs), nonkernel (pinned artifact fetch + audit commands) | `shares_practice` |
| **X-06** | **Dokumen bukti ber-ID**: README status jujur, log bug/decision, inkonsistensi dilacak, batas ditulis. | ExeStart `BUG_HUNT_LOG`/`HANDOFF`/`INC`; nonkernel `CHANGELOG`/`SANDBOX_NOTES`/`ideas.md`; Tinker `AGENTS_GUIDE`/roadmap | `shares_practice` |
| **X-07** | **Android stack alignment** (Tinker & ExeStart): Kotlin + Rust JNI, minSdk 26, target 35, arm64-v8a, JDK 17, Gradle 8.10, AGP 8.5.2, NDK 27.2.12479018. | `Tinker/app/build.gradle.kts`, `ExeStart/app/build.gradle.kts`, `.github/workflows/android.yml` keduanya | `shares_stack` (R-07) |
| **X-08** | **Disiplin secret & commit**: token tidak masuk repo/pesan; commit kecil per unit; push realtime. | `Tinker/AGENTS_GUIDE.md`, `ExeStart/AGENTS_GUIDE.md`, `ExeStart/tools/auto-commit-watcher.sh` | `shares_practice` (R-09) |
| **X-10** | **Batasan sandbox bersama**: tanpa `/dev/kvm`, tanpa emulator Android arm64, tanpa HP fisik di sesi build; semua uji runtime ditunda ke checklist user. | `ExeStart/docs/KVM_AUDIT.md`, `nonkernel-rs/examples/SANDBOX_NOTES.md`, `Tinker/README.md` (build JVM only) | `shares_practice` (R-13) |

### 8.5 Keputusan lintas portofolio (`ADR-X`)

| ID | Keputusan | Bukti / wujud | Konsekuensi |
|---|---|---|---|
| **ADR-X-01** | Setiap proyek menaruh logika inti di **Rust** dengan batas tipis ke UI/FFI; UI tidak memuat logika biner. | Tinker JNI 1 export; ExeStart JNI + modul murni; nonkernel lib+bin+PyO3 | Satu bahasa untuk logika kritis; test host mudah; FFI jadi titik rawan yang dijaga (`catch_unwind`, JNI keep). |
| **ADR-X-02** | **Validasi sebelum eksekusi**: tolak format/runtime tidak valid di depan, dengan pesan eksplisit; jangan jatuh ke crash senyap. | ExeStart preflight ELF + PE warnings; nonkernel `compat-check` + `--require-sandbox`; Tinker placeholder eksplisit | Butuh tabel/policy yang dipelihara; menambah usaha di awal tetapi menghindari bug mahal. |
| **ADR-X-03** | **Tidak ada backend/telemetry**; jaringan hanya opt-in dan bisa dimatikan total. | Tinker README; ExeStart PRIVACY/manifest tanpa INTERNET; nonkernel `--net` opt-in | Fitur kolaboratif/sync tidak ada; aplikasi 100% lokal. |
| **ADR-X-04** | **CI adalah pabrik artifact**, source tidak menyimpan binary besar; pin dependency/versi; cache dengan marker. | Tinker CI 3 job; ExeStart FILE_SIZE_POLICY + build-hangover pins; nonkernel cache/SHA pins | Butuh GitHub Actions; build lokal harus mengikuti resep yang sama; artifact harus diunduh. |
| **ADR-X-05** | **Keterbatasan ditulis, bukan disembunyikan**; benchmark/klaim diuji apa adanya. | `RUST_MIGRATION_BENCH.md` (Rust tidak lebih cepat), `KVM_AUDIT`, `SANDBOX_NOTES`, README "Batas jujur" | Kepercayaan naik; tapi dokumen harus disinkronkan (ExeStart punya INC log untuk itu). |
| **ADR-X-06** | **Tooling lintas proyek lewat CLI**, bukan kode bersama: nonkernel-rs mengaudit artifact ExeStart; ExeStart mendeteksi nonkernel-rs. | R-01…R-06 | Tidak ada coupling build; kedua repo bisa rilis terpisah; integrasi hanya di level proses/artifact. |
| **ADR-X-07** | **Kesamaan stack Android**: minSdk 26, targetSdk 35, arm64-v8a, JDK 17, Gradle 8.10, AGP 8.5.2, NDK 27.2.12479018, Kotlin (2.0.21 vs 1.9.24). | build file & workflow | Pengalaman/replika toolchain sama; Tinker bisa meniru pola packaging ExeStart (native lib ke jniLibs) bila perlu. |
| **ADR-X-08** | **Urutan evolusi portofolio**: ExeStart (20 Des) → nonkernel-rs fork/rename/audit (25–27 Des) → Tinker (29 Des). | tanggal commit | Pengetahuan audit artifact/fork sandbox mendahului Tinker; Tinker lahir sebagai sibling Android baru, belum terhubung ke tooling audit. |

### 8.6 Peluang & risiko yang menyentuh Tinker (bukan edge)

| Peluang / risiko | Detail | Status |
|---|---|---|
| Tinker Rustify memakai `artifact-audit`/`compat-check` | Butuh mengekstrak fungsi audit dari `nonkernel-rs/src/main.rs` menjadi crate; belum ada rencana tertulis | INFERRED (belum ada) |
| Satu bahasa desain/komponen UI untuk Tinker & ExeStart | Tinker Compose vs ExeStart Views; tidak ada kode bersama | Tidak ada |
| Ketergantungan versi | Tinker menarik versi Compose/Kotlin lebih baru dari ExeStart; risiko drift toolchain lintas repo | Catatan |
| Dokumentasi bergeser | ExeStart README masih menyebut angka test lama; Tinker README akan cepat basi kalau rev B/C dikerjakan | Catatan (INC ExeStart sudah ada) |

---

## 9. Timeline Tinker

| Tanggal (2026) | Peristiwa | Bukti |
|---|---|---|
| **29 Des** | Tinker repo dibuat; 21 commit rev A dalam satu hari (skeleton, design system, JNI `jniHello`, CI). | git log Tinker |

---

## 10. Indeks bukti, konvensi ID & cara merawat graph

### 10.1 File bukti terpenting — Tinker

| Proyek | Arsitektur | Keputusan / riwayat | Batas / risiko |
|---|---|---|---|
| **Tinker** | `README.md` (§What, §Structure, §Roadmap), `app/.../MainActivity.kt`, `core/ui/theme/*`, `native/rust/src/*` | `AGENTS_GUIDE.md`, riwayat 21 commit ber-scope | README "(Status: rev A)", placeholder screens, `ApkReportTest` |

### 10.2 Konvensi ID

- `BH-xxx` — nomor bug hunt ExeStart (BH-01…BH-126) → dipakai di `BUG_HUNT_LOG.md` dan komentar kode.
- `INC-xx` — inkonsistensi dokumen ExeStart (INC-01…08) → `INCONSISTENCY_LOG.md`.
- `HB-xx` — temuan audit build Hangover rev A (`docs/HANGOVER_BUILD_AUDIT.md`).
- Commit scope Tinker `[scope]` → `AGENTS_GUIDE.md` (daftar scope).
- nonkernel-rs: commit konvensional `feat(...)`, `fix(...)`, `docs:`, `ci:`; versi semver di Cargo.toml/PyPI.

### 10.3 Cara memperbarui graph ini

1. **Ambil snapshot baru**: `git -C . log -1 --oneline`; perbarui blok metadata di atas dan tabel identitas (§1).
2. **Node baru**: tambahkan baris di tabel node (§2) dengan prefix `T`; pertahankan kolom bukti.
3. **Edge baru**: tambahkan `ED-T*` (internal) atau `R-*` (lintas) dengan tipe dari legenda; isi status `VERIFIED`/`DOCUMENTED`/`PLANNED`/`INFERRED`.
4. **ADR baru**: tambahkan baris `ADR-T-*` dengan konteks, keputusan, konsekuensi, bukti; jangan hapus ADR lama — tandai `superseded_by` di kolom keputusan.
5. **Jika ada kontradiksi dokumen**: catat di §7 (Batas & utang teknis) dan rujuk `INC-*` bila ada.
6. **Jaga Mermaid tetap sinkron** dengan tabel edge: diagram hanya ringkasan; tabel adalah sumber kebenaran.
7. **Sinkron dengan repo saudara**: edge `R-*`/`X-*`/`ADR-X-*` disalin identik di ketiga repo; perbarui ketiganya bila berubah.

### 10.4 Keterbatasan dokumen ini

- Dibuat dari **snapshot 29 Des 2026**; tidak ada device Android/HP, tidak ada KVM — semua klaim runtime mengikuti dokumen repo, bukan hasil eksekusi baru.
- "Setiap keputusan arsitektur" dimaksudkan sebagai **keputusan yang terdokumentasi/terbaca di kode**; keputusan implisit kecil (mis. nama variabel, urutan `when`) tidak diberi ID terpisah.
- Edge `INFERRED` (R-08, R-12, peluang §8.6) adalah analisis, bukan klaim repo; jangan dipakai sebagai dependensi nyata tanpa verifikasi.
- Path file ditulis relatif terhadap root repo Tinker; ID `BH-*`/`INC-*` merujuk ke file log ExeStart.
- Dokumen ini hanya memuat node/edge/ADR milik Tinker; detail ExeStart dan nonkernel-rs ada di repo masing-masing.

---

*Selesai — knowledge graph Tinker.*
