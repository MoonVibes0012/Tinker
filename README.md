# Tinker

[![Android CI](https://github.com/MoonVibes0012/Tinker/actions/workflows/android.yml/badge.svg)](https://github.com/MoonVibes0012/Tinker/actions/workflows/android.yml)

Personal productivity Android app — **offline-first**, tanpa backend, tanpa login, tanpa analytics.
Tiga fitur: **Rustify** (analisis APK → blueprint Rust), **FastLog** (logcat viewer Rust-accelerated), dan **Submodul Rust** (sisipkan modul `.so` prebuilt ke APK + re-sign, rev F).

> **Status: rev F — Submodul Rust.** Pilih APK target → pilih modul Rust prebuilt (`opt`) → sisipkan `.so` + metadata → re-sign dengan kunci personal (v1 + v2) → simpan via SAF. Batas jujur ada di [§Submodul Rust](#submodul-rust-rev-f): re-sign mengubah signature (app asli harus di-uninstall, data hilang), modul hanya aktif bila app target memuatnya via JNI, hanya arm64-v8a, dan `opt` bukan klaim speedup.

## What

- **Design system** — token warna paper/ink/accent/mint, tipografi Fraunces + Inter + JetBrains Mono, radius & spacing 4dp
- **Home** — wordmark "Tinker", subtitle "oprek app-mu", 4 kartu fitur (Rustify, FastLog, Submodul Rust rev F, Mod Menu rev G), gear → Settings
- **Rustify T1** — pilih APK via SAF (mime APK), analisis offline di Rust, laporan: stat 2×2, top-5 kandidat hot-path, top-5 skor portabilitas (nama lengkap + label framework/library, kandidat app diprioritaskan), Export JSON
- **FastLog** — 3 mode: Own = log internal Tinker (tanpa izin, selalu jalan) · Import dump `.txt` via SAF (ring 100k, filter Rust) · External PID app lain (butuh grant `READ_LOGS` via adb — cek izin dulu, banner jelas); filter level/pid/search, footer statistik per mode, benchmark Rust vs Kotlin naive, kartu error terstruktur dengan detail JSON
- **Submodul Rust (rev F)** — pilih APK target via SAF (scan ABI ringan Kotlin) → pilih modul `opt` (arm64-v8a) → JNI `insertModuleUnsigned` menyisipkan `libtinker_opt.so` (STORED, align 16 KB) + `assets/tinker_modules/opt/module.json` → `ModuleSigner` (apksig, v1 + v2, minSdk 26) → simpan `.apk` via SAF. Lihat [§Submodul Rust](#submodul-rust-rev-f)
- **Settings** — 4 grup: Appearance, FastLog, Rustify, About (nilai dari DataStore)
- **Icons** — Sparkle adaptive icon + monochrome layer (themed icon Android 13+)
- **Splash** — Sparkle di atas `paper` (core-splashscreen, fallback API 26–30)
- **Native** — crate Rust `tinker_native` (cdylib): `jniHello()` smoke + `analyzeApk(path) -> JSON` + `log*` FastLog + `generateBlueprint` (T2) + `insertModuleUnsigned` (rev F); crate terpisah `native/rust-modules/opt` → `libtinker_opt.so` (modul prebuilt, rev F)
- **Mod Menu (rev G)** — overlay debug untuk app **milik sendiri** yang mengintegrasikan Modbridge SDK: 3 mode (Auto discover / Preset / Custom), target Terpasang atau APK file (preview), floating button coral + panel toggle, self-demo 2 toggle (`verbose_log`, `fastlog_mono_dp`). Lihat [§Mod Menu (rev G)](#mod-menu-rev-g)
- **CI** — 4 job: `unit-test`, `build-native`, `build-module-opt` (artifact `tinker-module-opt`), `build-apk` (artifact APK debug `tinker-revG-debug-apk`, sudah berisi aset modul + Modbridge)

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
│       │   ├── TinkerNative.kt          # JNI bridge (jniHello, analyzeApk)
│       │   ├── core/ui/theme/           # Color, Type, Shape, TinkerTheme
│       │   ├── core/ui/primitives/      # TButton, TCard, TChip
│       │   ├── core/util/               # Result, DispatcherProvider
│       │   ├── core/di/                 # AppModule (manual constructor DI)
│       │   ├── data/apk/                # ApkAnalyzerBridge (JSON), ApkPicker (SAF)
│       │   ├── core/log/                # TinkerLog (logger internal mode Own)
│       │   ├── data/logcat/             # LogcatBridge (JSON batch), LogcatReader (ProcessBuilder external, SAF import, probe READ_LOGS), TinkerLogPump
│       │   ├── data/prefs/               # PrefsStore (DataStore)
│       │   ├── data/submodule/          # rev F: ModuleSigner (apksig), SubmoduleBridge (JSON), ModuleCatalog, SubmoduleApk, SubmoduleEnv
│       │   ├── data/inject/             # rev G.1: HookRule/HookRules/SelfDemoPreset, HookRuleStore, ModbridgeInjectBridge, ModbridgeInjector
│       │   ├── feature/home/            # HomeScreen, HomeViewModel, HomeUiState
│       │   ├── feature/rustify/         # RustifyScreen, ViewModel, UiState (T1)
│       │   ├── feature/fastlog/         # FastLogScreen, ViewModel, UiState, LogEntry/LogStats
│       │   ├── feature/submodule/       # rev F: SubmoduleScreen, ViewModel, UiState, ErrorDetail
│       │   ├── feature/settings/        # SettingsScreen, SettingsViewModel
│       │   └── domain/model/            # ApkReport, DexInfo, HotCandidate, PortabilityEntry, LogEntry, LogStats
│       ├── assets/modules/opt/module.json          # rev F: metadata modul (id, name, version, abi, size, sha256, exports)
│       ├── assets/signing/tinker-module-signer.p12 # rev F: keystore PKCS12 personal/debug (BUKAN secret)
│       ├── res/                         # icon (termasuk ic_module rev F), splash, colors, themes, strings, font
│       └── src/test/...                 # unit test JVM (146 tes)
├── native/rust/                         # crate Rust (cargo-ndk → libtinker_native.so)
├── native/rust-modules/opt/             # rev F: crate cdylib libtinker_opt.so (modul prebuilt)
├── native/inject-provider/              # rev G.1: Java provider Modbridge suntikan (InjectedModbridgeProvider)
├── native/inject-module/                # rev G.1: modul LSPatch TinkerHookModule + stub Xposed compile-only
├── tools/build-modules.sh               # rev F: build modul opt + tulis module.json / --meta
├── tools/build-inject-assets.sh         # rev G.1: LSPatch v0.6 loader + provider dex + modul hook dex
└── THIRD_PARTY_NOTICES.md               # lisensi font (SIL OFL 1.1) + LSPatch (GPL-3.0)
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

### Modul Rust prebuilt (rev F)

```bash
./tools/build-modules.sh          # cargo ndk -t arm64-v8a build --release (crate native/rust-modules/opt)
                                  # → app/src/main/assets/modules/arm64-v8a/libtinker_opt.so (gitignored)
                                  # → tulis ulang app/src/main/assets/modules/opt/module.json (size + sha256 nyata)
./tools/build-modules.sh --meta   # hanya hitung ulang module.json dari .so yang sudah ada di assets
```

Butuh `cargo-ndk` di PATH + `ANDROID_NDK_HOME` / `ANDROID_HOME`. `.so` hasil build **tidak
di-commit** (`.gitignore`); CI yang membangunnya (job `build-module-opt` → artifact
`tinker-module-opt`) lalu job `build-apk` menyalinnya ke `assets/modules/arm64-v8a/` dan
menulis ulang `module.json` dengan ukuran + sha256 nyata sebelum `assembleDebug`.

### Aset injeksi "Suntik SDK" (rev G.1)

```bash
./tools/build-inject-assets.sh    # butuh ANDROID_HOME (build-tools 35.0.0, platform android-35) + curl + python3
                                  # unduh jar LSPatch v0.6-398 resmi (sha256 dipin) → app/src/main/assets/lspatch/
                                  # javac+d8 provider  → app/src/main/assets/modbridge/inject/modbridge_provider.dex
                                  # javac+d8+aapt2 modul → app/src/main/assets/modbridge/inject/tinker_hook_module.apk
```

Semua output gitignored; CI job `build-inject` yang membangunnya (artifact
`tinker-inject-assets`) lalu `build-apk` menyalinnya ke `app/src/main/assets/` sebelum
`assembleDebug`. `LSPATCH_JAR=/path/jar` melewati unduhan (offline).

### CI (cara utama build APK)

Push ke `main` → GitHub Actions menjalankan `unit-test`, `build-native`,
`build-module-opt`, `build-inject`, lalu `build-apk` (needs keempatnya).
Artifact **`tinker-revG1-debug-apk`** bisa di-download dari halaman run Actions
(APK debug — Compose debug dex + 3 variable font + aset injeksi; release/R8 belum diaktifkan).
Artifact modul: **`tinker-module-opt`** (`libtinker_opt.so` arm64-v8a); artifact aset injeksi:
**`tinker-inject-assets`** (`lspatch/` + `modbridge/inject/`). Job `build-apk` juga
memvalidasi end-to-end injector: target dummy `aapt2 link` → Mode A + Mode B via
`inject_cli` → cek manifest/entri ZIP → re-sign `apksigner` → verify; APK Tinker sendiri
wajib `authority_conflict`.

Catatan fork: push ke `main` fork tidak memicu workflow — dispatch manual:

```bash
gh workflow run android.yml --repo prehutao1-wq/Tinker --ref main
```

### Install APK

```bash
adb install -r app-debug.apk
```

Butuh Android 8+ (API 26), arm64-v8a.

## Rustify T1 (rev B)

Alur: pilih `.apk` lewat SAF (`ACTION_OPEN_DOCUMENT`, mime
`application/vnd.android.package-archive`) → disalin ke cache internal →
`TinkerNative.analyzeApk(path)` (Rust) → JSON → layar laporan. Semua offline,
tanpa izin storage legacy (grant URI per-berkas).

### Yang diukur

| Ukuran | Sumber |
|---|---|
| Ukuran berkas APK | metadata filesystem |
| Jumlah & total ukuran DEX | entry `classes*.dex` di root ZIP (ukuran uncompressed) |
| Header tiap DEX | magic `dex\n`, versi 035–039, `header_size`, `file_size`, `string/type/proto/field/method/class_defs_size` |
| Native libs | entry `lib/<abi>/*.so`: jumlah, total ukuran, daftar nama |
| Jumlah class | Σ `class_defs_size` seluruh DEX (multidex diagregasi) |
| Top-5 kandidat hot-path | heuristik nama dari `method_ids` + `string_ids` |
| Top-5 skor portabilitas | heuristik nama class + superclass/interface Android |

### Rumus heuristik (sengaja sederhana & jujur)

**Kandidat hot-path** (skor 0–100, ditampilkan bila ≥ 40, ambil 5 teratas):

- +55 bila nama method mengandung salah satu: `parse, load, query, render,
  format, tokenize, process, compute, decode, encode, serialize, read, write,
  scan, filter`.
- +5 per distinct class yang memuat nama method yang sama (maksimal +30),
  sebagai proksi "sering dipakai" — bukan call graph nyata.

**Skor portabilitas Rust** (0–100, mulai 100, ambil 5 tertinggi):

- −18 bila nama class mengandung `Activity, Fragment, View, Adapter,
  Service, Receiver, Provider`.
- −35 bila superclass berdeskriptor `Landroid/...`.
- −15 bila mengimplementasikan interface `Landroid/...`.
- Skor akhir = `100 − min(total penalti, 100)`.

### Pembaruan rev D — heuristik lebih jujur

**Prefix framework/library yang dikecualikan** (class dengan package ini bukan
kandidat logic app):

`android.`, `androidx.`, `java.`, `javax.`, `kotlin.`, `kotlinx.`, `dalvik.`,
`org.jetbrains.`, `com.google.android.`, `com.android.`, `sun.`,
`org.xmlpull.`, `org.xml.`, `org.json.`, `org.apache.`

- **Portabilitas**: class framework/library → `score = 0`, `category =
  "framework"`, `note = "framework/library — bukan kode app"` (tidak pernah
  100/100). Class non-framework → rumus lama (`100 − penalti`); `category =
  "plain"` bila tanpa penalti, `"android"` bila ada penalti.
- **Hot-path**: kandidat framework hanya muncul bila lolos ambang ≥ 40, lalu
  skornya ditahan **≤ 30** dan `reason` diawali `framework/library · ...`,
  sehingga kandidat app selalu di atasnya.
- **Tie-break bermakna** (bukan alfabetis murni): skor ↓ → kandidat app
  sebelum framework → **jumlah method class** (dari `method_ids`) ↓ → nama
  method / nama lengkap ↑ (tie-break terakhir).
- **Field JSON baru (opsional, backward-compatible)**: `package`, `full_name`,
  `is_framework` di `candidates` dan `portability`; plus `category` (`plain` |
  `android` | `framework`) di `portability`. Kotlin mem-parse dengan default
  aman: `full_name` kosong → fallback `class_name`, `is_framework` → `false`,
  `category` → `""`.
- **UI**: top-5 menampilkan nama lengkap (`com.example.app.Calc`, wrap/ellipsis
  maks 2 baris) + baris sekunder package; chip `framework/library` /
  `Android-dependent` / `app`.
- **Limitasi tetap**: masih heuristik nama + tabel DEX — bukan call graph,
  bukan bytecode, bukan resolusi superclass lintas-dex.

### Batasan jujur (T1)

- **Hanya header + id-table** (string/type/method/class_def). Tidak membaca
  bytecode/code item; ini bukan analisis instruksi.
- **Tanpa profil runtime**: "sering dipakai" = frekuensi nama di tabel, bukan
  frekuensi pemanggilan sebenarnya.
- **Obfuscation/R8**: nama teracak membuat heuristik nama tidak bermakna;
  skor harus dibaca sebagai indikator kasar, bukan akurat.
- **Multidex**: seluruh `classes*.dex` dibaca dan diagregasi; tidak ada
  resolusi silang-dex untuk tipe bersama.
- **Portabilitas ≠ kepastian teknis**: skor membantu memilih kandidat yang
  bersih dari keterikatan framework Android, bukan jaminan hasil transpile.
- Belum ada: scaffold generator (T2, rev C) dan transpile instruksional
  penuh (T3, rev D).

### Format error JSON (rev B.1)

Native selalu mengembalikan `{"ok":false,"error":{...}}`; field `detail`,
`location`, `context` hanya ada saat relevan:

| `code` | Arti |
|---|---|
| `empty_path` | path yang dikirim ke native kosong |
| `not_apk` | berkas bukan arsip ZIP (magic `PK` tidak ada) |
| `no_dex` | ZIP valid tapi tidak ada `classes*.dex` di root |
| `invalid_archive` | ZIP rusak / entry gagal dibaca / kompresi tak didukung |
| `dex_parse_error` | header DEX rusak, terpotong, atau tabel di luar batas buffer |
| `dex_too_large` | entry DEX > 128 MiB setelah dekompresi (anti bomb) |
| `unreadable` | berkas tidak ada / tidak bisa dibuka / I/O gagal |
| `panic` | panic tak terduga; `detail` = payload, `location` = `file:line`, `context` = panggilan |
| `copy_failed` | (Kotlin) SAF URI gagal disalin ke cache: SecurityException/IOException/0 byte |

UI menampilkan kartu error dengan tombol **Lihat detail** / **Salin detail**
(JSON lengkap: kode, pesan, payload panic, lokasi, nama + ukuran berkas,
path cache, tahap) — cukup screenshot/clipboard dari HP, tanpa `adb logcat`.

### Catatan hotfix rev B.1

- **Akar panic rev B (dua bug, keduanya di parser):**
  1. `dex.rs` membaca offset header bergeser `0x18` (mis. `string_ids_size`
     di `0x40` yang sebenarnya `type_ids_size`, `class_defs_size` di `0x68`
     yang sebenarnya `data_size`). Layout resmi: `file_size 0x20`,
     `header_size 0x24`, `endian_tag 0x28`, `string_ids 0x38/0x3c`,
     `type_ids 0x40/0x44`, `proto 0x48/0x4c`, `field 0x50/0x54`,
     `method_ids 0x58/0x5c`, `class_defs 0x60/0x64`.
  2. `parse_strings`/`parse_types` memakai `u32_at(off)` (nilai elemen
     pertama tabel) sebagai base, bukan `off` itu sendiri → offset string
     sampah → `&b[start..end]` panik (`range start index … out of range`).
  Fixture rev B tidak menangkapnya karena memakai offset yang sama-sama salah
  dan `string_ids_size = 0`. Sekarang parser diuji juga terhadap APK nyata
  (APK debug Tinker sendiri: 12 dex, 12.968 class, 3 native lib → `ok=true`).
- Sekarang: base tabel = offset tabel; semua baca byte lewat `checked_add` +
  cek batas (`u32_at`/`u16_at`), `read_string_data` dibatasi 1024 byte,
  jumlah entri dibatasi ukuran buffer, `class_count`/total memakai
  `saturating_add`, layout tabel divalidasi sebelum dipakai.
- `std::panic::set_hook` (sekali) menyimpan payload + lokasi ke slot global;
  `analyze_apk` dan JNI sama-sama `catch_unwind`; `[profile.release]` memakai
  `panic = "unwind"` eksplisit.
- Kotlin: SAF `content://` selalu disalin ke `cacheDir/rustify/picked-<ts>.apk`
  (validasi > 0 byte, batas 512 MiB), cache lama dibersihkan, file cache
  dihapus di `finally` setelah analisis.

## Rustify T2 — Scaffold Generator (rev E)

Setelah laporan T1 tampil, user memilih class (checkbox pada top-5 hot-path,
top-5 portabilitas, dan daftar **"Semua kandidat app"** — semua class
non-framework, maks 50 per generate) lalu menekan **Scaffold Rust**. Native
`TinkerNative.generateBlueprint(apkPath, classesCsv)` menghasilkan blueprint
ZIP: **stub/SCAFFOLD, bukan transpile penuh** — signature method cocok dengan
DEX, body kosong (nilai default), diisi manual atau menunggu T3.

Format `classesCsv`: **satu descriptor class per baris** (`Lcom/foo/Bar;`),
dipisah newline — bukan `;` karena `;` adalah bagian descriptor. Nama dotted
(`com.foo.Bar`) juga diterima dan dinormalisasi.

### Isi blueprint ZIP

```
blueprint/
├── README.md            ← struktur + tabel mapping + build ringkas
├── BLUEPRINT.md         ← APK asal, class dipilih, jumlah method, warning
├── blueprint_meta.json  ← mesin-readable (format_version, classes, warnings)
├── rust/                ← crate `scaffold_native` (cdylib, jni 0.21)
│   ├── Cargo.toml, .cargo/config.toml
│   └── src/{lib,jni_bridge,errors}.rs + classes/<sanitized_class>.rs
├── kotlin-shell/        ← shell Android minSdk 26 + NativeBridge.kt
└── docs/BUILD.md        ← cargo-ndk → jniLibs → gradlew assembleDebug
```

Rust crate hasil generate bisa di-`cargo check` setelah dependensi terunduh
(NDK perlu hanya saat build ke arm64-v8a). `jni_bridge.rs` berisi
`nativeHello()` (proof-of-life) + JNI fn untuk method yang **bridgeable**
(param + return primitif/`String`/`void`); method bertipe objek tetap stub
Rust murni. Semua JNI fn dibungkus `catch_unwind`.

### Mapping tipe DEX ↔ Rust/Kotlin

| DEX | Rust (stub) | Kotlin |
|---|---|---|
| `Z` / `B` / `S` | `bool` / `i8` / `i16` | `Boolean` / `Byte` / `Short` |
| `I` / `J` | `i32` / `i64` | `Int` / `Long` |
| `F` / `D` / `C` | `f32` / `f64` / `u16` | `Float` / `Double` / `Char` |
| `V` | `()` | `Unit` |
| `Ljava/lang/String;` | `String` | `String` |
| `[X` | `Vec<...>` (maks kedalaman 2) | `kotlin.Array<...>` |
| lain / tidak dikenal | `jni::sys::jobject` | `Any?` + dicatat di `unknown_types` |

Stub TIDAK memakai `todo!()` di signature non-Never — nilai default saja
(`0`, `false`, `String::new()`, `null_mut`), sehingga crate hasil generate
compile.

### Hotfix rev E.1 — alur pilih → scaffold → reset

Root cause tombol **Scaffold Rust** tetap disabled (laporan tes HP): `RustifyScreen`
memanggil `restoreCachedReport()` di setiap masuk layar (termasuk saat rotasi),
dan fungsi itu menimpa state `Result` live dengan `Result(report, cachedApkPath = null)`.
Laporan dari `files/rustify-last-report.json` juga dipulihkan tanpa memeriksa
salinan APK di cache. Karena syarat tombol aktif membutuhkan `cachedApkPath != null`,
checkbox yang dicentang tidak pernah mengaktifkan tombol; teks petunjuk
"Pilih ulang APK…" ikut hilang begitu ada class terpilih.

Perbaikan:

- **Descriptor kanonik end-to-end**: report T1 membawa `descriptor` DEX (`L...;`)
  di `candidates`, `portability`, dan `app_classes` (Rust; field baru —
  backward-compatible). Kotlin memetakan `selectionKey` (descriptor Rust bila
  ada, fallback `fullName` untuk JSON lama). Checkbox top-5 hot-path, top-5
  portabilitas, dan daftar "Semua kandidat app" memakai key yang sama persis
  dengan CSV `generateBlueprint`.
- **Restore aman**: laporan cache hanya dipulihkan bila state masih `Idle`,
  tidak ada pick berjalan, dan `picked-*.apk` terbaru masih ada di cache;
  kalau tidak, layar tetap `Idle` (tombol "Pilih APK" tampil). `cachedApkPath`
  diisi bersamaan dengan state `Result` lewat satu jalur (`onAnalysisSuccess`).
- **Tombol Scaffold**: `canScaffold(selectedCount, cachedApkPath, blueprintState)`
  — aktif iff ada class terpilih, APK cache ada, dan tidak sedang `Generating`.
  Tap → "Menyusun blueprint…" → kartu Ready (ringkasan + "Simpan Blueprint
  (.zip)") atau kartu Error (Lihat/Salin detail).
- **Pilih semua (maks 50)**: hanya `AppClassCandidate.selectable` (non-framework,
  descriptor valid), dedupe, urutan laporan (method terbanyak → nama) →
  deterministik. Chip "N dipilih" + tombol **Batalkan pilihan** ada di area
  seleksi (dekat "Pilih semua"); Batalkan pilihan mengosongkan `selectedClasses`
  + `blueprintState` ke `Idle`, APK dan laporan tetap.
- **Ganti APK / reset**: tombol **Ganti APK** di header laporan (dan back sistem
  saat laporan/error tampil) memanggil `reset()`: batalkan job, hapus
  `cacheDir/rustify/*` (APK cache + zip blueprint), hapus laporan cache,
  kosongkan pilihan + `blueprintState`, kembali ke state awal layar Rustify
  dengan tombol "Pilih APK". Ganti APK sengaja reset ke Idle (tidak langsung
  membuka SAF picker) supaya user melihat state ter-reset dan bisa memilih APK
  lain. Back sistem saat `Idle`/`Loading` tetap ke Home seperti sebelumnya;
  panah header ke Home.
- **Tidak nyangkut**: `generateBlueprint()` memakai token anti-stale + `finally`
  yang memastikan state tidak bertahan di `Generating` bila native melempar
  exception; mengubah pilihan saat generate membatalkan hasil lama. Cache zip
  blueprint dihapus hanya setelah simpan sukses (gagal → bisa langsung coba
  lagi); "Tutup" kartu hasil mempertahankan pilihan.
- **Tes Kotlin**: toggle → `selectedClasses` → `canScaffold`; pilih semua ≤50
  app class (framework/invalid/duplikat disaring); `generateBlueprint` menerima
  CSV descriptor yang sama dengan `selectedClasses`; error/exception → Error
  card (bukan `Generating`); Batalkan pilihan; reset APK menghapus berkas cache.

### Limitasi (jujur)

- Method body kosong; T3 (transpile penuh) belum ada.
- Info proto bisa tidak lengkap pada APK obfuscated → stub generik + warning
  `method tanpa info proto lengkap`.
- Class framework/library ditolak dua lapis (UI disabled + Rust skip warning).
- Class tidak ditemukan di APK dilewati + warning; bila SEMUA tidak dikenal →
  error `unknown_class`.
- Batas: 50 class/generate, 64 MiB ZIP, 64 method/class.
- Nama class disanitasi ke identifier valid (`$`, `-`, digit depan) — anti
  path traversal di ZIP.
- Error codes: `no_selection`, `too_many_classes`, `invalid_apk`,
  `unknown_class`, `generate_failed`, `zip_too_large`, `panic`.

## FastLog (rev D)

Viewer logcat **Rust-accelerated**, 100% offline. Tiga mode dengan batasan
permission yang jujur:

| Mode | Sumber | Izin | Selalu jalan? |
|------|--------|------|----------------|
| **Own** (default) | logger internal `TinkerLog` (threadtime) → `logIngest` | — | ✅ |
| **Import** | dump `.txt` via SAF (≤256 MiB) | — (SAF per-berkas) | ✅ |
| **External** | `logcat -v threadtime --pid=<pid app lain>` | `READ_LOGS` (grant adb) | ⚠️ hanya setelah grant |

**Jujur soal READ_LOGS (rev D)**: di Android modern `logcat` — baik untuk PID
sendiri maupun PID app lain — butuh `READ_LOGS`. Tanpa grant, `logd` menutup
koneksi dan `logcat` keluar dengan `exit 1` + `read: unexpected EOF!`. Karena
itu **Own tidak lagi memanggil `logcat`**: Own menampilkan log internal Tinker
(0 izin, selalu jalan). `READ_LOGS` berlevel
`signature|privileged|development`: app third-party **tidak bisa**
membacanya lewat dialog izin biasa. Tanpa grant, mode External hanya
menampilkan banner (bukan data palsu, bukan crash):

```
Live log app lain butuh READ_LOGS. Grant via adb:
adb shell pm grant com.tinker.app android.permission.READ_LOGS
(debug build) — atau gunakan Import Dump.
```

Grant hanya untuk build debug/development dan hilang saat uninstall. Tombol
**Cek ulang izin** menjalankan ulang deteksi (`logcat -d -v threadtime -t 1`);
deteksi ini heuristik **konservatif**: dianggap granted hanya bila exit 0,
tanpa pesan penolakan, dan output memuat minimal satu baris threadtime valid
(`MM-DD HH:MM:SS.mmm ...`). Baris batas buffer
(`--------- beginning of main`) saja tidak cukup — itu sumber false positive
rev C.

Urutan mode External (rev D): **cek izin dulu** → belum grant tampilkan banner
izin (tombol Cek ulang izin / Import Dump), `invalid_pid` tidak pernah muncul
sebelum izin ada → baru validasi PID → baru jalankan `logcat`. Tombol Mulai
selalu bisa ditekan; daftar "Proses terbaca" membuang helper process `ps`,
`sh`, `logcat`, `logcatd` dan menampilkan nama package app.

### Ambil dump untuk mode Import

```bash
adb logcat -v threadtime > dump.txt
```

Di app: mode **Import** → **Pilih dump .txt** → pilih `dump.txt` (SAF
`ACTION_OPEN_DOCUMENT`, `text/plain`). Berkas disalin ke
`cacheDir/fastlog/import-<ts>.txt` (validasi > 0 byte, batas 256 MiB, salinan
lama dihapus, berkas cache dihapus di `finally`), lalu di-parse Rust.

### Arsitektur: parser + ring buffer + paging

- **Parser** `native/rust/src/log_parser.rs`: byte-level manual (tanpa regex)
  untuk `MM-DD HH:MM:SS.mmm  PID  TID L TAG : message`; level V/D/I/W/E/F/A.
  Baris malformed tidak dibuang → disimpan `raw` (level `?`/Unknown). Baris
  > 64 KiB dipotong dan ditandai `truncated`. Semua akses checked, tanpa
  `unwrap` di jalur data.
- **Ring buffer** kapasitas **100.000 baris** (evict oldest →
  `dropped_evicted`) + budget byte 64 MiB supaya 100k baris raksasa tidak OOM.
  Thread-safe (`Mutex`). Stats: `total_seen`, `dropped_evicted`, `buffer_len`,
  `last_seq`, `malformed`, `truncated`, `source`.
- **Filter** di Rust: bitmask level (0xFF = semua; 0 juga berarti semua), pid
  opsional, query substring case-insensitive (ASCII) pada tag + message + raw.
- **Paging**: `logPollBatch(sinceSeq, maxLines)` → entry `seq > sinceSeq` urut
  naik, maks 5.000 per panggilan (`has_more` untuk drain). Live: poll tiap
  **150 ms**. Ring Rust menyimpan 100k, tetapi state UI hanya memuat window
  **5.000 baris terbaru** (tombol "Muat lebih lama" menambah ≤5.000 baris per
  tap, batas keras 20.000) — footer tetap menampilkan `total_seen`/`buffer_len`
  dari Rust.
- **Own live (Opsi 1, rev D)**: `TinkerLog` (Kotlin, `core/log/TinkerLog.kt`)
  memformat event Tinker menjadi baris threadtime
  (`MM-DD HH:MM:SS.mmm  PID  TID L TAG : message`) → ring internal (400 baris)
  → sink aktif → `TinkerLogPump` (batch ≤32 baris / 40 ms di thread latar) →
  `logIngest(chunk)` (JNI) → `logPollBatch` → UI. **Tanpa proses `logcat`,
  tanpa izin.** Yang dicatat: lifecycle app/activity, navigasi layar, aksi
  Rustify (pilih APK, mulai analisis, sukses/gagal + durasi), aksi FastLog
  (start/stop, import, benchmark, error). Saat Own dimulai, ring Rust
  di-reset (source `own`), riwayat TinkerLog (≤400 baris) di-ingest, lalu
  event baru live.
- **External**: `logcat -v threadtime --pid=<pid>` dengan stdout (log) dan
  stderr (diagnostik) **terpisah**. stdout → `logIngest`; stderr + pesan
  diagnostik (`logcat: ...`, `Permission Denial`, `read: unexpected EOF!`)
  ditampung di buffer terbatas untuk klasifikasi error — **tidak pernah masuk
  daftar log**. Baris batas buffer (`--------- beginning of ...`) dilewati di
  live pump. Daftar proses dibaca dari `ps -A` (helper process disaring); PID
  juga bisa diketik manual / diketuk dari chip proses.
- **Error proses terstruktur (rev D)**: saat proses berhenti, exit code +
  stderr + diagnostik diklasifikasi menjadi kartu error dengan kode:
  - `read_logs_required` — penanda izin ditolak, atau (External) exit ≠ 0 +
    `unexpected EOF`; kartu + banner izin muncul, `readLogsGranted=false`.
  - `logcat_exit` — exit ≠ 0 tanpa penanda izin; detail berisi `exit=<n>` +
    `stderr=...` + `context=<command>`.
  - `logcat_spawn_failed` — `ProcessBuilder` gagal start.
  Kartu error punya **Lihat detail** / **Salin detail** (JSON lengkap).
- **Isolasi state antar mode (rev D)**: pindah chip Own/Import/External
  menghentikan sesi berjalan, me-reset daftar log, banner, subtitle, footer
  stats, filter, benchmark, dan mengosongkan ring + filter Rust. Footer
  menulis sumber jujur: `own` / `external` saat streaming, `import` setelah
  impor, `idle` saat tidak ada sesi. Clear mengosongkan buffer + stats mode
  aktif (Rust & UI). Import selalu mulai dari layar bersih; gagal import
  (`not_text`, `empty_file`, …) tidak menyisakan log mode lain.
- **Footer**: `<buffer_len> lines · <X> ms <parse|poll> · Rust · <source>`.
  `parse` = `parse_ms` dari Rust saat import; `poll` = waktu panggilan
  `logPollBatch` + decode JSON, diukur Kotlin (`System.nanoTime`) untuk batch
  terakhir; `<source>` = `own` / `external` / `import` / `idle`.
- **Error**: semua entry JNI dibungkus `catch_unwind` + panic hook rev B.1 →
  JSON `{"ok":false,"error":{code,message,detail,location,context}}`. Kode:
  `empty_path`, `empty_file`, `file_too_large`, `not_text`, `unreadable`,
  `invalid_pid`, `panic` (Rust) + `copy_failed`, `native_unavailable`,
  `bad_json`, `read_logs_required`, `logcat_exit`, `logcat_spawn_failed`
  (Kotlin). Judul kartu error dipetakan di `FastLogErrorTitles`. Kartu error
  punya **Lihat detail** / **Salin detail** (JSON lengkap) — bisa
  di-screenshot tanpa adb.

### Benchmark (jujur, angka nyata)

Diukur di **VM Linux pengembangan** (bukan HP; 2 vCPU) memakai
`cargo run --release --example bench_dump` vs baseline **naive Kotlin**
(`readText()` + `Regex("\\s+")` split + bangun `LogEntry`, tanpa optimasi) di
JVM 17:

| Berkas | Baris | Ukuran | Rust (`rust_ms`) | Kotlin naive (`kotlin_ms`) |
|--------|------:|-------:|-----------------:|---------------------------:|
| `native/rust/tests/fixtures/sample_logcat.txt` | 409 | 37.742 B | 2,32 ms (1 run, cold) | 2,88–3,72 ms (JVM hangat; run pertama 98 ms) |
| dump sintetis 100k baris | 100.000 | 9.690.778 B | 80,1 ms (1 run, cold) | 299–383 ms (JVM hangat; run pertama 881 ms) |

- Untuk berkas kecil hasilnya **dekat** — kalau JVM sudah hangat, Kotlin bisa
  sama cepat atau lebih cepat; itu dilaporkan apa adanya (field `winner`).
- Keunggulan Rust membesar di 100k baris (≈80 ms vs ≈300 ms di VM ini).
- `rust_ms` = buka + baca + parse byte-level + isi ring (Rust `Instant`);
  `kotlin_ms` = baseline naive Kotlin diukur `System.nanoTime()` di JVM. Satu
  run, tanpa pemanasan.
- Di HP, **benchmark strip** setelah Import menampilkan `rust_ms` vs
  `kotlin_ms` hasil ukur perangkat itu sendiri (angkanya wajar berbeda).

### Limitasi rev D

- **Format `threadtime` saja**; format lain (`brief`, `long`, `time`, `thread`,
  `-v json`) disimpan sebagai raw.
- **Own = log internal Tinker**, bukan seluruh logcat sistem: hanya event yang
  dicatat `TinkerLog` (lifecycle, navigasi, aksi Rustify/FastLog). Log sistem /
  app lain tetap lewat External (butuh grant) atau Import dump.
- **External butuh grant** `READ_LOGS` (debug build); tanpa root/Shizuku.
  Deteksi izin heuristik (probe `logcat -d -t 1`), bisa false negative di
  perangkat aneh — bila itu terjadi, pakai Import Dump.
- **Import tidak mengklaim apa pun soal izin**: bekerja dari file dump yang
  diberikan user via SAF.
- **Buffer UI di-window** (5.000 terbaru; maks 20.000 setelah "Muat lebih
  lama"); baris lebih lama bisa dimuat ulang selama belum ter-evict dari ring
  Rust (100k).
- `logcat` dijalankan sebagai proses terpisah; batas kernel logcat tetap
  berlaku dan baris yang sangat panjang bisa terpotong di sumber.
- Benchmark mengukur parse + ring, bukan render Compose di layar.

## Submodul Rust (rev F)

Fitur: **pilih APK target → pilih modul Rust prebuilt (`opt`) → sisipkan `.so` + metadata ke
APK → re-sign dengan kunci personal → simpan APK hasil via SAF.**

### Batas jujur (wajib dibaca)

- **Re-sign mengubah signature APK.** App asli harus di-uninstall dulu — **data app asli
  hilang**. APK hasil tidak bisa update dari Play, dan app dengan signature check bisa
  menolak APK hasil re-sign.
- **Modul hanya aktif jika app target memanggil `System.loadLibrary("tinker_opt")`** atau
  punya kode JNI yang memuatnya. **APK arbitrary tetap mendapat `.so`, tetapi inert jika
  tidak di-load** — tidak ada sihir auto-load.
- **Rev F hanya ABI `arm64-v8a`.** APK yang punya native lib tetapi **tidak** punya
  `lib/arm64-v8a/` ditolak `abi_unsupported` (mencegah crash campuran ABI). APK tanpa native
  lib sama sekali tetap boleh — `lib/arm64-v8a/` ditambahkan.
- **Modul `opt` = Optimization helper** (version, ping, checksum/fast-compare) — **bukan
  klaim speedup**. Tidak ada benchmark/klaim percepatan app target.

Teks di atas juga tampil di kartu peringatan layar Submodul Rust.

### Modul `opt` (`native/rust-modules/opt`)

Crate cdylib Rust murni → `libtinker_opt.so`:

| Export | Fungsi |
|--------|--------|
| `tinker_opt_version() -> *const c_char` | C ABI, kembalikan string statis `"0.1.0"` |
| `Java_com_tinker_opt_OptBridge_ping` | JNI: `"pong:tinker_opt:0.1.0"` |
| `Java_com_tinker_opt_OptBridge_checksum` | JNI: FNV-1a 64-bit, hex 16 karakter |
| `Java_com_tinker_opt_OptBridge_fastEquals` | JNI: perbandingan byte cepat |
| `JNI_OnLoad` minimal | kembalikan `JNI_VERSION_1_6` supaya `loadLibrary` aman |

Metadata di `assets/modules/opt/module.json`: `id`, `name` ("Optimization helper"),
`version`, `abi`, `size`, `sha256`, `exports`. File ini di-commit; CI menulis ulang
`size`/`sha256` dari `.so` artifact nyata sebelum `assembleDebug` (step
`./tools/build-modules.sh --meta`). `libtinker_opt.so` sendiri tidak di-commit.

### Pipeline (Rust → Kotlin)

1. **Kotlin** menyalin APK pilihan ke `cacheDir/submodule/picked-<ts>.apk` (pola `ApkPicker`,
   batas 50 MB) lalu scan ABI ringan via `java.util.zip` (`SubmoduleApk.scanAbis`) untuk
   info di kartu APK.
2. Saat "Sisipkan Modul": `SubmoduleViewModel` menyalin `libtinker_opt.so` + `module.json`
   dari assets ke cache (`module-opt.so`, `module-opt.json`), lalu memanggil JNI
   `TinkerNative.insertModuleUnsigned(apkPath, moduleId, moduleSoPath, moduleJsonPath)`.
3. **Rust `module_inserter`** (`native/rust/src/module_inserter.rs`):
   - validasi APK: bukan ZIP / magic bukan `PK` → `not_apk`; ZIP rusak → `invalid_archive`;
   - scan `lib/<abi>/...` → hanya ABI lain tanpa `arm64-v8a` → `abi_unsupported`;
   - tulis ZIP baru `unsigned-<ts>.apk` di folder yang sama dengan APK input (sementara
     `.unsigned-<pid>-<ts>.apk.part`, dihapus saat error; cap input + 64 MiB):
     - salin semua entri asli dengan method kompresi tetap;
     - buang signature lama: `META-INF/*.SF`, `*.RSA`, `*.DSA`, `*.EC`, `MANIFEST.MF`;
     - tambah `lib/arm64-v8a/libtinker_opt.so` **STORED** (uncompressed), data offset
       di-align **16384 byte** (halaman 16 KB, aman Android 15) via extra field;
     - tambah `assets/tinker_modules/opt/module.json` (deflate);
     - bila entri sama sudah ada → diganti dengan aman + warning `replaced_existing`;
   - output JSON flat: sukses `{"ok":true,"unsigned_path","module","abi","input_bytes",
     "output_bytes","warnings":[...]}`; gagal `{"ok":false,"code","message","detail"?,
     "location"?}` dengan code `not_apk`, `invalid_archive`, `abi_unsupported`,
     `module_missing`, `zip_write_failed`, `io_error`, `panic`.
   - `catch_unwind` + panic hook Rev B.1; tanpa `unwrap`/`expect` di jalur data.
4. **Kotlin `ModuleSigner`** (`data/submodule/ModuleSigner.kt`, `apksig 8.5.2` pure Java):
   load keystore PKCS12 dari `assets/signing/tinker-module-signer.p12` → `ApkSigner`
   **v1 + v2** (v3/v4 off), `minSdkVersion 26`, `setLibraryPageAlignmentBytes(16384)` →
   `signed-<ts>.apk` → verifikasi ulang `ApkVerifier` (v1 di platform 21, v2 di platform 26,
   sertifikat penanda tangan harus cocok dengan sertifikat keystore). APK unsigned antara
   dihapus. Semua kegagalan signing → `sign_failed` dengan detail.
5. **UI** (`feature/submodule/`): header back + judul "Submodul Rust" + chip `arm64-v8a`;
   kartu APK target ("Pilih APK"), kartu Modul (radio `opt` + versi/ukuran/ABI/exports),
   kartu peringatan (tint accent-soft), tombol "Sisipkan Modul" (aktif hanya jika APK valid
   + ABI didukung + modul dipilih), loading "Menyisipkan…", kartu hasil (ukuran input→output,
   modul, ABI, signing key "Tinker personal (debug)", skema v1+v2, warnings), tombol
   "Simpan APK (.apk)" via SAF `CreateDocument` (mime APK; salinan cache dihapus di
   `finally`), "Ganti APK" reset. Error card dengan "Lihat detail" / "Salin detail".
   Back sistem: saat hasil/error → reset ke Idle; saat Idle → Home; saat Inserting ditahan.
   Pilih APK baru me-reset hasil/error + pilihan modul; pilihan modul hanya bisa diubah
   saat phase Idle.
6. **Home**: kartu ke-3 "Submodul Rust" — desc "Sisipkan modul .so ke APK + re-sign",
   kartu paper-2 seperti FastLog, tile ikon ink `#1F2933`, ikon vector `ic_module`
   (Socket + Module, path tetap sesuai spesifikasi rev F). Navigasi `when(screen)` di
   `MainActivity`: `TinkerScreen.Submodule`.

### Keystore personal (BUKAN secret)

| Item | Nilai |
|------|-------|
| File | `app/src/main/assets/signing/tinker-module-signer.p12` |
| Format | PKCS12, RSA 2048, SHA256withRSA, berlaku ±27 tahun |
| Alias | `tinker-module` |
| Password (store & key) | `tinker-module-debug` |
| DN | `CN=Tinker Personal Debug, OU=Submodule, O=Tinker, C=ID` |
| Label UI | "Tinker personal (debug)" |

Keystore ini **sengaja publik dan didokumentasikan** — hanya untuk debug/signing personal
di perangkat, **jangan dipakai untuk produksi**. Siapa pun yang memegang APK Tinker bisa
membaca password ini. Untuk rilis nyata, pakai keystore sendiri yang tidak di-commit.

### Error code UI

| Code | Asal | Judul kartu |
|------|------|-------------|
| `not_apk` | Rust | Bukan APK valid |
| `invalid_archive` | Rust | Arsip APK rusak |
| `abi_unsupported` | Rust (juga hint scan Kotlin) | ABI tidak didukung |
| `module_missing` | Rust / asset Kotlin hilang | Modul tidak lengkap |
| `zip_write_failed` | Rust | Gagal menulis APK |
| `io_error` | Rust / cache Kotlin | Masalah berkas |
| `sign_failed` | Kotlin `ModuleSigner` (termasuk keystore hilang / verifikasi gagal) | Re-sign gagal |
| `panic` | Rust catch_unwind / exception JNI | Gagal di native |

Detail error berbentuk JSON (kode, pesan, tahap `insert`/`sign`, detail, lokasi, nama
berkas, path cache, id modul, ukuran) bisa dilihat dan disalin dari kartu error.

### Tes rev F

- Rust `native/rust`: `cargo test` (95 tes) + `cargo clippy --all-targets -- -D warnings`
  — `tests/module_inserter.rs` (13 tes): insert sukses + entri baru, `.so` STORED dan offset
  data ter-align 16384 (dibaca dari local/central header), signature lama terhapus,
  hanya armeabi-v7a → `abi_unsupported`, tanpa native lib → sukses, modul hilang →
  `module_missing`, bukan zip → `not_apk`, duplikat → `replaced_existing`, output bisa
  dibuka ulang (CRC + ukuran valid), ZIP rusak, cap ukuran, dll.
- Rust `native/rust-modules/opt`: `cargo test` (5 tes) + clippy.
- Kotlin JVM `./gradlew testDebugUnitTest` (146 tes) — baru: `ModuleSignerTest` (5),
  `SubmoduleBridgeTest` (8), `ModuleCatalogTest` (5), `SubmoduleApkTest` (10),
  `SubmoduleViewModelTest` (25).

## Mod Menu (rev G)

**Framing jujur.** Mod Menu adalah **overlay debug untuk app MILIK SENDIRI** yang sudah
mengintegrasikan Modbridge SDK. Bukan untuk modifikasi app pihak ketiga; tidak ada bypass
IAP/DRM/lisensi; 100% offline. Istilah "mod menu" mengikuti konvensi developer (mirip remote
config / debug drawer / admin panel lokal) — bukan cheat menu.

- Bridge = `ContentProvider` kecil dengan permission `signature` Tinker + schema toggle di
  meta-data manifest. **Bukan** `/proc/<pid>/mem`, bukan `ptrace`, bukan hook lintas-UID.
- "Auto discover" = scan metadata Modbridge di app target (`PackageManager` untuk app
  terpasang, `getPackageArchiveInfo` untuk APK non-installed). **Bukan** scan memori.
- App target harus ditandatangani dengan kunci Tinker (keystore `p12` rev F). Tanpa itu,
  sistem menolak akses provider (signature permission).
- Real-time reaction: Modbridge PUT menulis nilai; **app target wajib observe** perubahan
  (Flow / SharedPreferences listener / DataStore). Overlay tidak mem-force-state app; dia
  hanya mengirim nilai baru.

### Modbridge SDK

Manifest Tinker (sudah terpasang):

```xml
<permission android:name="com.tinker.permission.MODBRIDGE"
            android:protectionLevel="signature"/>
```

Manifest app target (SDK snippet ada di `app/src/main/assets/modbridge/sdk/`):

```xml
<uses-permission android:name="com.tinker.permission.MODBRIDGE"/>
<provider android:name=".modbridge.ModbridgeProvider"
          android:authorities="${applicationId}.tinker.modbridge"
          android:exported="true"
          android:permission="com.tinker.permission.MODBRIDGE"/>
<meta-data android:name="com.tinker.modbridge.schema"
           android:value='{"v":1,"name":"MyApp","toggles":[
             {"id":"debug_log","type":"bool","label":"Verbose log","default":false},
             {"id":"fps_cap","type":"int","label":"FPS cap","min":30,"max":120,"default":60},
             {"id":"speed","type":"float","label":"Speed x","min":0.5,"max":3.0,"default":1.0},
             {"id":"mode","type":"enum","label":"Mode","values":["normal","debug","bench"],"default":"normal"}
           ]}'/>
```

URI contract (`content://<pkg>.tinker.modbridge/...`):

| URI | Method | Arti |
|-----|--------|------|
| `/ping` | GET | `{ok:true,v:1,name:"..."}` — cek bridge hidup |
| `/schema` | GET | schema JSON lengkap (mirror meta-data, bisa dibaca runtime) |
| `/toggles` | GET | `{id: value, ...}` semua toggle (default + override) |
| `/toggles/<id>` | GET | nilai satu toggle |
| `/toggles/<id>` | PUT | body `{"value": ...}` → `{ok:true}` atau `{ok:false,error:"..."}` |

Respons query berupa matrix cursor satu kolom `json` berisi JSON di atas. `update()` dengan
nilai tidak valid / id tidak dikenal / route salah → `IllegalArgumentException` (diteruskan
ke overlay sebagai "Gagal set <id>: ..." + revert UI).

Isi snippet SDK (`assets/modbridge/sdk/`, disalin lewat tombol **Salin SDK** di layar):

- `TinkerModBridge.kt` — helper `observe()` (ContentObserver → `Flow`), parser schema,
  validator nilai, dan template `abstract class TinkerModBridgeProvider` (thread-safe).
- `README.md` — cara integrasi (2 baris manifest + 1 class provider + deklarasi toggle +
  observe).
- `example/ExampleModbridgeProvider.kt`, `example/ExampleConsumer.kt` — contoh minimal
  (referensi, tidak di-compile di Tinker).

### Self-demo Tinker

Tinker mendeklarasikan provider sendiri di `com.tinker.app.tinker.modbridge` dengan 2 toggle
yang **benar-benar** memengaruhi Tinker (ditandai chip "Demo" di daftar target):

| Toggle | Tipe | Default | Efek nyata |
|--------|------|---------|------------|
| `verbose_log` | bool | `false` | `true` → `TinkerLog.v()` ikut mencatat event verbose (detail); `false` → hanya event penting |
| `fastlog_mono_dp` | int 10–18 | `13` | Ukuran font mono baris daftar log FastLog (runtime, real-time via `StateFlow`); fallback ke DataStore/Settings `monoFontSizeSp` bila belum pernah di-set |

Nilai disimpan di `SharedPreferences("tinker_modbridge")` lewat `ModbridgeEngine`
(`synchronized`, `commit()`), schema di meta-data manifest identik dengan
`ModbridgeSelf.schema`. Karena app yang sama, permission signature tidak memicu prompt.

### Layar Mod Menu

- **Kartu Target** — tab **Terpasang** (query launcher intent via `<queries>`, **tanpa**
  `QUERY_ALL_PACKAGES`; Tinker sendiri di atas dengan chip "Demo") dan tab **APK file** (SAF
  `OpenDocument`, salin ke `cacheDir/modmenu/`, `getPackageArchiveInfo(GET_META_DATA)`).
  - Installed + bridge ada → "Modbridge terdeteksi — N toggle" + chip "Apply tersedia".
  - Installed tanpa bridge → "App belum pakai Modbridge SDK" + tombol utama **Suntik SDK
    (paksa)** (rev G.1) + tombol sekunder "Salin SDK (manual)".
  - APK file + schema ada → "Preview: N toggle (schema only — install dulu untuk apply)" +
    tombol "Install dulu" (FileProvider `modmenu.files` → intent VIEW `application/vnd.android.package-archive` ke installer sistem).
  - APK file tanpa schema → "APK belum punya Modbridge SDK" + tombol utama **Suntik SDK
    (paksa)** + tombol sekunder "Salin SDK (manual)".
  - APK file: verifikasi signature (`GET_SIGNING_CERTIFICATES` API 28+ /
    `GET_SIGNATURES` API 26–27, SHA-256 cert dibanding cert Tinker) → chip "Signature
    cocok" / "Signature berbeda".
  - Chip status (Apply tersedia / Preview only / Injected stub / LSPatch hook / Demo / …)
    selalu 1 baris utuh; baris status pakai `StatusRow` (teks `weight(1f)`, chip turun ke
    baris baru bila ruang sempit) — lihat §Chip status rev G.1.
- **Kartu Mode** — 3 chip: **Auto discover** (default schema), **Preset** (tersimpan per
  target di `filesDir/modmenu/modmenu_presets_<pkg>.json`), **Custom** (template Verbose /
  Performance / Minimal dari `assets/modbridge/templates.json`, match by id; toggle yang
  tidak ada di target di-skip + catatan "Template akan set X dari Y toggle; Z tidak
  tersedia"; editor manual bool switch / int slider / float slider 1 desimal / enum chip;
  "Simpan sebagai preset" dengan nama).
- **Mulai Overlay** — gate izin: `Settings.canDrawOverlays` (kalau false → buka
  `ACTION_MANAGE_OVERLAY_PERMISSION`), API 33+ minta `POST_NOTIFICATIONS` (kalau ditolak →
  tetap boleh mulai + pesan "Notifikasi ditolak — gunakan edge handle untuk restore setelah
  Hide" + edge handle aktif). Service start foreground → launch app target (hanya untuk
  target terpasang).
- **Back sistem** saat overlay running → dialog "Hentikan overlay?" → stop + state Idle.
- Kartu peringatan: "Overlay untuk testing/debug app milik sendiri; tidak untuk app pihak
  ketiga."

### Overlay service

- `ModOverlayService` — foreground service (`foregroundServiceType="specialUse"`, property
  `PROPERTY_SPECIAL_USE_FGS_SUBTYPE="overlay debug tool"`, permission
  `FOREGROUND_SERVICE_SPECIAL_USE`). Channel `mod_overlay`, notifikasi "Mod Menu · <target>"
  / "Overlay aktif · tap untuk kembali" dengan aksi **Show floating button** (restore) dan
  **Stop**. API 34+ memakai `ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE`.
- **Floating button** 56dp oval coral `#E76F51` + ikon Sparkle putih `ic_mod_sparkle`,
  `TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_FOCUSABLE`, gravity `TOP|START`, draggable; posisi
  disimpan ke DataStore (`modmenu_overlay_x`, `modmenu_overlay_y`) dan dipulihkan saat
  service start. Tap (bukan drag) → toggle panel.
- **Panel** kartu paper `#FBF8F3` radius 20dp border 1dp `#E7E1D8`: header "Mod Menu ·
  <target>", kontrol per tipe (bool Switch coral, int SeekBar, float SeekBar 0.1, enum
  chip), tombol "Sembunyikan" + "Tutup menu". Setiap perubahan → `ContentResolver.update`
  ke provider target di coroutine IO; error → pesan "Gagal set <id>: ..." + toast + revert
  UI ke nilai sebelumnya.
- **State machine** (`OverlayStateMachine`, diuji JVM): `Hidden ↔ Floating ↔ Expanded`.
  Hide (dari Expanded) → tombol INVISIBLE + edge handle transparan 8×40dp di tepi layar;
  tap edge handle atau aksi notifikasi → Restore → Floating. Close → Floating. Stop →
  service berhenti, overlay hilang, layar Mod Menu kembali Idle.
- Semua transisi (start, expand, close, hide, restore, toggle set, stop, error) dicatat ke
  `TinkerLog` (event FastLog own live).

### Manifest & permission rev G

- Tinker: `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`,
  `POST_NOTIFICATIONS`, permission signature `com.tinker.permission.MODBRIDGE`, provider
  self-demo, service `ModOverlayService`, FileProvider `modmenu.files` (khusus cache APK),
  `<queries>` launcher intent. Tidak ada permission berbahaya lain yang ditambah.
- Ikon: `ic_mod_menu.xml` (kartu Home, tile 40dp rounded 12dp accent-soft `#F4A261`),
  `ic_mod_sparkle.xml` (floating button).

### Tes rev G

Kotlin JVM `./gradlew testDebugUnitTest` — **222 tes** (naik dari 146; +76):

| Test | Jumlah | Fokus |
|------|--------|-------|
| `ModbridgeSchemaTest` | 18 | parser schema bool/int/float/enum, default, min/max, values, invalid → error, sanitize/merge |
| `ModbridgeEngineTest` | 10 | contract query ping/schema/toggles/single, update set, validasi, self-provider + manifest, `resolveFastLogMonoDp` |
| `ModbridgeSdkAssetsTest` | 3 | asset snippet SDK lengkap + README + contoh |
| `ModPresetStoreTest` | 9 | save/list/delete/persist, `targetVersionCode`, `createdAt`, nama aman |
| `ModMenuViewModelTest` | 27 | pilih target, signature check, scan schema, 3 mode → computed values, permission gate, POST_NOTIFICATIONS fallback, reset/ganti target, config round-trip |
| `ModOverlayStateMachineTest` | 7 | transisi Hidden↔Floating↔Expanded, edge handle restore path, visibility |
| `HomeUiStateTest` | 1 | kartu ke-4 Mod Menu |
| `TinkerLogTest` | 7 | +1 tes gating verbose |

Rust tidak disentuh: `cargo test` 95 (native) + 5 (opt), `clippy -D warnings` tetap.

### Limitasi jujur (rev G)

- Hanya untuk app yang **ditandatangani kunci Tinker** dan memakai Modbridge SDK. App pihak
  ketiga tanpa SDK hanya menampilkan "Belum pakai Modbridge SDK" — tidak ada tombol apply.
- APK non-installed = **preview schema only**; apply & react butuh target terpasang dan
  berjalan.
- Reaksi real-time bergantung pada target yang observe perubahan; overlay hanya menulis
  nilai lewat `ContentResolver.update`, tidak memaksa state internal app.
- Bukan memory scan, bukan ptrace, bukan hook lintas-UID, bukan transpile bytecode (T3),
  tidak ada bypass IAP/DRM/lisensi.
- `verbose_log` hanya menambah event `TinkerLog.v` (detail alur internal Tinker), bukan
  mengubah level logcat sistem. `fastlog_mono_dp` hanya mengubah ukuran font baris daftar
  log FastLog (bukan seluruh UI mono lain).
- `POST_NOTIFICATIONS` ditolak → aksi notifikasi "Show floating button"/"Stop" tidak
  muncul; restore memakai edge handle transparan, stop lewat back di layar Mod Menu.
- Posisi tombol dipulihkan saat service start, bukan auto-start setelah reboot (mulai
  manual dari layar Mod Menu).
- Signature APK non-installed dibandingkan dengan sertifikat Tinker yang sedang terpasang;
  kalau Tinker di-build ulang dengan kunci berbeda, pembanding ikut berubah.

## Suntik SDK (paksa) — rev G.1 / G.2.1

**Framing jujur.** "Suntik SDK (paksa)" menambahkan dukungan Modbridge ke APK target yang
**belum** memakai Modbridge SDK. Mode A/B (rev G.1) menambah provider/LSPatch tanpa menulis
ulang bytecode app; **Mode C (rev G.2)** adalah satu-satunya jalur yang menulis ulang bytecode:
hanya `method_return` pada method target yang didefinisikan rule, ditulis ulang ke instruksi
Dalvik minimal yang memanggil helper `TinkerHookRuntime` (bukan decompile/smali edit penuh,
bukan hook native). Tiga mode dengan konsekuensi berbeda:

| | **Mode A — Stub Provider (cepat)** | **Mode B — LSPatch Hook (eksperimental, Android 9+)** | **Mode C — Dex Patch (Android 8–8.1, API 26–27)** |
|---|---|---|---|
| Isi suntikan | `classes<N+1>.dex` berisi `InjectedModbridgeProvider` + `<provider>` + `<meta-data>` schema + 1 toggle `injected_flag` | Loader LSPatch v0.6 (`classes.dex` metaloader + `assets/lspatch/loader.dex` + `liblspatch.so` 4 ABI + `origin.apk`) + modul `TinkerHookModule` + `rules.json` + provider Modbridge nyata | `classes*.dex` target dipatch di tempat (bytecode `method_return` ditulis ulang) + `classes(N+1).dex` berisi `InjectedModbridgeProvider` + `TinkerHookRuntime` + `<provider>` + `<meta-data>` schema `mode:"dex_patch"` |
| Efek toggle | **Stub** — nilai tersimpan di SharedPreferences provider; app target tidak membacanya, perilaku tidak berubah | **Nyata** untuk toggle yang punya rule: nilai return method di-override / field di-set. Toggle tanpa rule tetap stub | **Nyata untuk `method_return`**: method target memanggil `TinkerHookRuntime.get<Type>("rule_N", default)` yang membaca SharedPreferences `tinker_hook_config` tiap invocation. `field_set` **tidak didukung** di Mode C → dilewati + warning |
| Syarat | APK valid (minSdk 26) | **Android 9+ (API 28+)** — gate di UI; minSdk target dinaikkan ke 28 bila lebih rendah | **Android 8+ (API 26+)** — aktif di API 26–27, eksperimental di API 28+ (alternatif ringan); minSdk tidak diubah |
| Kapan dipakai | fallback cepat / hanya butuh provider untuk dibaca overlay | butuh efek nyata lengkap (method + field) di Android 9+ | Android 8–8.1 (API 26–27) yang tidak bisa LSPatch; atau butuh efek `method_return` tanpa LSPatch |

**Kenapa LSPatch butuh Android 9+ (API 28)?** LSPatch v0.6 menyuntik loader lewat
`android:appComponentFactory` (`LSPAppComponentFactoryStub`) di manifest — atribut itu baru
ada sejak API 28. Di API 26–27 tidak ada titik masuk setara yang bisa dipakai loader tanpa
hack proses, jadi gate API 28 **dipertahankan** (tidak di-hack); perangkat API 26–27 memakai
Mode C.

**Peringatan bersama (semua mode, tampil di dialog):** re-sign mengubah signature APK →
**uninstall app asli dulu** (data app lama hilang), tidak bisa update dari Play, signature
check bisa menolak. Hanya untuk app milik sendiri / uji coba pribadi.

### Alur UI

- Kartu Target, target tanpa SDK (`App belum pakai Modbridge SDK` / `APK belum punya
  Modbridge SDK`) → tombol utama **Suntik SDK (paksa)** + tombol sekunder kecil **Salin SDK
  (manual)** (untuk integrasi source; tidak berubah).
- Tap → dialog **3 mode** (Rev G.2): **Stub Provider (cepat)** (Mode A) / **LSPatch Hook
  (eksperimental, Android 9+)** (Mode B) / **Dex Patch (Android 8–8.1)** (Mode C; di API 28+
  berjudul "Dex Patch (eksperimental)").
  - Mode B nonaktif di API < 28 dengan teks "LSPatch butuh Android 9+ (API 28) — perangkat
    ini API N"; Mode A tetap bisa.
  - Mode C aktif di API 26+ ("Dex Patch butuh Android 8+ (API 26) — perangkat ini API N"
    bila di bawahnya); di API 28+ tetap boleh sebagai alternatif ringan/eksperimental.
  - Penjelasan Mode C di dialog: "Patch bytecode method target agar membaca nilai toggle dari
    Modbridge provider secara real-time. Tanpa LSPatch. Hanya method_return yang didukung;
    field_set butuh API 28+ (LSPatch) atau SDK manual."
- Mode A → langsung injeksi (`Running` → `InjectedReady`). Mode B dan C → editor rules dulu
  (`EditRules(mode)`; judul "LSPATCH HOOK — RULES" / "DEX PATCH — RULES") → tombol "Suntik
  dengan N rule". Di Mode C editor menampilkan preview "N rule didefinisikan → M
  method_return akan dipatch di dex · K field_set dilewati (butuh API 28+/SDK manual)" dan
  **warning** bila ada rule `field_set`: "N field_set rule tidak didukung di Mode C (API
  26–27) — akan dilewati; gunakan SDK manual atau LSPatch (API 28+) untuk field_set" (patch
  tetap lanjut untuk `method_return`, tidak crash).
- `InjectedReady(mode, signedPath, summary)`: kartu **APK HASIL SUNTIK** dengan chip mode
  (`Injected stub` / `LSPatch hook` / `Dex patch`), ringkasan (paket, authority, dex, modul,
  rules dipatch/dilewati, ukuran, verifikasi signature, warning), tombol **Simpan APK
  (.apk)** via SAF `CreateDocument` dan **Install APK hasil** (FileProvider
  `modmenu.files` → `cacheDir/modmenu-inject/`).
  - Mode A: "Stub terpasang — toggle tidak mengubah perilaku app (mode stub)."
  - Mode B: "N hook aktif — tiap rule jadi 1 toggle di Modbridge provider hasil suntikan."
  - Mode C: "M method dipatch — M dari N rule aktif (K dilewati)" + chip "M method dipatch",
    "M rule aktif", "provider nyata", "Android 26+"; baris Dex "classes.dex + classes2.dex",
    baris Rules "M dipatch · K dilewati" + daftar alasan skip.
  - Label **Tanda tangan** (fix Rev G.2.1) dihitung dari hasil verifikasi apksig aktual:
    `signed ✓ (v1+v2) · <kunci>` — hanya skema yang benar-benar terverifikasi yang disebut
    (`signed ✓ (v1)` / `signed ✓ (v2)` / `signed ✗ (tidak terverifikasi)`); tidak pernah
    mengklaim v2/v3 yang tidak dicek.
  - Semua mode: "Install ulang app asli: uninstall dulu lalu install APK hasil (data app lama
    hilang)."
- Gagal → kartu error pola Rev E.1: judul per kode (`dex_patch_failed` → "Gagal patch dex
  (Mode C)", `dex_checksum_recompute_failed` → "Checksum dex gagal dihitung ulang") + pesan +
  `Kode: … · tahap: … · mode: …` + **Lihat detail** / **Salin detail** + **Coba lagi** (+
  "Kembali ke editor rules" untuk Mode B dan Mode C).
- Target terpasang memakai `ApplicationInfo.sourceDir` (base.apk) sebagai sumber; app bundle
  multi-APK diberi catatan "hanya base.apk yang disuntik". Tab APK file memakai salinan cache
  hasil SAF. APK sumber selalu di-stage ke `cacheDir/modmenu-inject/` sebelum disuntik
  (injector Rust menulis APK unsigned di folder input; `/data/app` read-only).
- Setelah APK hasil di-install ulang dan target dipilih lagi: schema hasil suntikan terbaca
  dari meta-data → chip status **Injected stub — N toggle (stub)**, **LSPatch hook — N hook
  aktif**, atau **Dex patch — N method aktif** (menggantikan "Apply tersedia"); overlay
  berjalan seperti target SDK biasa.
- **Self-demo Tinker sendiri**: Tinker sudah punya Modbridge SDK asli, jadi kartu Target
  untuk Tinker menampilkan blok "Self-demo: … Mode B (LSPatch, API 28+) atau Mode C (Dex
  Patch, Android 8–8.1)" + tombol **Suntik SDK (paksa)** (target terintegrasi). Di dialog,
  Mode A (stub) **nonaktif** dengan teks "Tidak tersedia untuk Tinker sendiri — provider
  Modbridge asli sudah ada; pakai Mode B (LSPatch, API 28+) atau Mode C (Dex Patch, API
  26–27)." — hanya Mode B / Mode C yang boleh (lihat §Mode B / §Mode C → target terintegrasi).

### Mode A — Stub Provider

- Sumber: `native/inject-provider/src/main/java/com/tinker/modbridge/inject/InjectedModbridgeProvider.java`
  (Java murni) → `javac -source 8 -target 8` + `d8 --min-api 26` →
  `assets/modbridge/inject/modbridge_provider.dex` (di-build `tools/build-inject-assets.sh`,
  gitignored).
- Authority `<pkg>.tinker.modbridge`; route `/ping`, `/schema`, `/toggles`,
  `/toggles/<id>` (GET → MatrixCursor kolom `json`; PUT body `{"value":…}`; `call("put", …)`).
  Caller check: `Binder.getCallingUid()` harus UID sendiri atau package `com.tinker.app` —
  selain itu `SecurityException`.
- Nilai disimpan bertipe di `SharedPreferences("tinker_hook_config")` provider
  (bool/int/float/string); range int/float & enum divalidasi.
- Schema stub: `{"v":1,"name":"<label>","injected":true,"stubs":true,"toggles":[{"id":"injected_flag","type":"bool","label":"Injected flag (stub)","default":false}]}`.
- Injector Rust (`modbridge_injector.rs`, `inject_stub`): parse AXML manifest → sisipkan
  `<provider android:name="com.tinker.modbridge.inject.InjectedModbridgeProvider"
  android:authorities="<pkg>.tinker.modbridge" android:exported="true"/>` + `<meta-data
  android:name="com.tinker.modbridge.schema" android:value="<schema>"/>` → tambah
  `classes<N+1>.dex` (atau `classes.dex` bila belum ada) → buang signature lama
  (`META-INF/{MANIFEST.MF,*.SF,*.RSA,*.DSA,*.EC}`) → tulis `unsigned-<ts>.apk` di cache
  kerja → Kotlin re-sign p12 Tinker (`ModuleSigner`, v1+v2) → `ApkVerifier`.
- Error JSON terstruktur: `not_apk`, `invalid_archive`, `already_injected`,
  `authority_conflict`, `manifest_parse_error`, `dex_inject_failed`, `sign_failed`
  (+ `io_error`, `zip_write_failed`).

### Mode B — LSPatch Hook (Android 9+)

- **Sumber & versi LSPatch**: LSPatch v0.6 release 398 (`jar-v0.6-398-release.jar`, sha256
  `c179d884cb5dda151d6066320a2cf3658b4c15160306a0af2bd4c71faf6c3540`, lisensi GPL-3.0 —
  lihat `THIRD_PARTY_NOTICES.md`). `tools/build-inject-assets.sh` mengunduh jar resmi itu di
  CI (sha256 dipin), mengekstrak `metaloader.dex` (10.392 B), `loader.dex` (1.083.556 B),
  `so/{armeabi-v7a,arm64-v8a,x86,x86_64}/liblspatch.so` ke `app/src/main/assets/lspatch/`
  (gitignored — tidak di-commit). LSPatch tidak menyediakan API Android-side untuk patch
  APK; karena itu injector-nya ditulis sendiri di Rust (`inject_lspatch`), mereplikasi
  format keluaran CLI resmi (diverifikasi terhadap output CLI v0.6-398).
- **Format APK hasil** (outer APK):
  - `AndroidManifest.xml` hasil edit AXML:
    `android:appComponentFactory="org.lsposed.lspatch.metaloader.LSPAppComponentFactoryStub"`,
    `android:debuggable="false"`, `uses-sdk minSdkVersion=28` (dinaikkan bila perlu +
    warning), `<meta-data android:name="lspatch" android:value="<base64 config JSON>"/>`,
    plus `<provider>` `InjectedModbridgeProvider` + `<meta-data>` schema Modbridge dari rules.
  - `classes.dex` = `metaloader.dex`; `assets/lspatch/config.json`
    (`{"useManager":false,"debuggable":false,"overrideVersionCode":false,"sigBypassLevel":0,
    "appComponentFactory":"<orig>","lspConfig":{"API_CODE":93,"VERSION_CODE":398,
    "VERSION_NAME":"0.6","CORE_VERSION_CODE":7024,"CORE_VERSION_NAME":"1.9.2"}}`);
    `assets/lspatch/loader.dex`; `assets/lspatch/modules/<modulePkg>.apk`;
    `assets/lspatch/so/<abi>/liblspatch.so` (STORED, align 16 KB); `assets/lspatch/origin.apk`
    (STORED — zip APK asli: manifest asli + dex asli + resources);
    `assets/tinker_modbridge/rules.json` (embedded config).
  - Dex asli + signature lama TIDAK ada di outer APK — runtime LSPatch mengekstrak
    `origin.apk` ke cache dan memakainya sebagai `sourceDir`/classloader app.
- **Modul `TinkerHookModule`** (`native/inject-module/`, package `com.tinker.modbridge.hook`):
  implements `de.robv.android.xposed.IXposedHookLoadPackage` (`assets/xposed_init`), di-build
  javac + d8 + aapt2 link → `tinker_hook_module.apk` + `tinker_hook_module.dex`
  (`assets/modbridge/inject/`). Stub compile-only Xposed API (`native/inject-module/stubs/`)
  hanya untuk kompilasi — kelas stub tidak ikut ke dex; runtime memakai kelas Xposed asli
  dari `loader.dex` LSPatch (terverifikasi ada via `dexdump`).
- **Cara kerja hook** (saat `handleLoadPackage` di proses target):
  - Membaca `assets/tinker_modbridge/rules.json` dari `ZipFile(lpparam.appInfo.sourceDir)`.
  - `method_return`: `XposedBridge.hookAllMethods(class, member, afterHookedMethod)` — bila
    tipe return cocok dengan `value_type` rule → `param.setResult(nilai)`.
  - `field_set`: `XposedHelpers.findField(class, member)`; field static di-set segera +
    ditulis ulang dari prefs **sebelum setiap method class itu dipanggil**; field instance
    di-set setelah semua constructor + ditulis ulang sebelum method (pada `thisObject`).
  - Nilai toggle dibaca dari `SharedPreferences("tinker_hook_config")` (provider nyata di
    proses target) **tiap kali** method dipanggil → perubahan dari overlay langsung berefek.
- **Rules editor (Mode B)**: baris rule `[class] [method] [return type] [nilai]`
  (`method_return`) atau `[class] [field] [type] [nilai]` (`field_set`); tipe nilai
  `bool|int|float|string`; tambah/hapus/hapus semua; preview "N rule didefinisikan → N toggle
  akan aktif di Modbridge provider hasil suntikan"; tersimpan per-target di
  `filesDir/modmenu/modmenu_hookrules_<pkg>.json` (`HookRuleStore`); **Preset Self-demo**
  built-in. Schema hasil suntikan: satu toggle per rule (`id = rule_1…`), bool→bool,
  int→int rentang nilai±16, float→float rentang ±1.0, string→enum satu nilai (informatif —
  schema v1 belum punya input teks di overlay).
- **Target terintegrasi (Tinker sendiri — self-demo)**: manifest Tinker sudah mendeklarasikan
  `<provider>` berauthority `com.tinker.app.tinker.modbridge` + `<meta-data
  com.tinker.modbridge.schema>` (SDK asli, prefs `tinker_modbridge`). Karena itu injector
  memperlakukan Tinker sebagai *target terintegrasi*: Mode B **mengganti deklarasi provider
  di tempat** — `android:name` → `com.tinker.modbridge.inject.InjectedModbridgeProvider`,
  `exported=true`, atribut `permission` dilepas — dan **menimpa nilai meta-data schema**
  dengan schema rules (jumlah provider di manifest tidak berubah, tidak ada authority dobel;
  `origin.apk` tetap memuat manifest asli). Setelah install ulang, provider Modbridge Tinker
  = provider suntikan (prefs `tinker_hook_config`), overlay membaca schema rules (toggle =
  id rule) dan hook module membaca prefs yang sama. Mode A pada target terintegrasi ditolak
  `authority_conflict` (stub tidak boleh menimpa SDK asli). Target tanpa SDK tidak terpengaruh
  jalur ini (provider + meta-data ditambahkan seperti biasa).
- **Padding 16 KB ala zipalign**: entry STORED yang perlu alignment (`origin.apk`,
  `liblspatch.so`, `resources.arsc`) memakai extra field `0xD935` (format `zipalign`).
  zip-rs menulis padding dengan header `0xa11e`; apksig/apksigner tidak mengenalnya dan
  memotong extra field itu saat re-sign → injector menormalkan header ID `0xa11e` → `0xD935`
  in-place (local + central directory) setelah ZIP selesai ditulis.
- **Self-demo hook** (target Tinker demo, `SelfDemoPreset`):
  1. `rule_1` `method_return` `com.tinker.app.modbridge.ModbridgeSelf.resolveFastLogMonoDp`
     → `16` (int) — ukuran font mono daftar log FastLog dipaksa 16 (terlihat di layar
     FastLog Own).
  2. `rule_2` `field_set` `com.tinker.app.core.log.TinkerLog.verboseEnabled` → `true` (bool)
     — `TinkerLog.v()` ikut mencatat event verbose → muncul di FastLog Own live.
  Keduanya method/field nyata di Rev G.1 (tidak berubah).
- **Batasan jujur Mode B**: hook hanya berefek untuk method/field yang didefinisikan
  rule-nya (bukan auto-detect); app dengan signature check / anti-tamper / proteksi lain bisa
  menolak APK hasil re-sign atau mendeteksi LSPatch; toggle tanpa rule tetap stub; field
  `final` / inlining JIT bisa membuat `field_set` tidak terlihat; hanya base.apk yang
  disuntik (app bundle multi-APK tidak didukung penuh); `rules.json` di-embed statis (tidak
  live-sync) — yang real-time adalah nilai toggle-nya.
- **Real-time reaction**: Opsi A — config embedded + hook statis; modul membaca nilai toggle
  dari provider sendiri (SharedPreferences `tinker_hook_config`) pada setiap invocation.

### Mode C — Dex Patch (Android 8–8.1, API 26–27) — rev G.2

Patch bytecode `method_return` di `classes*.dex` target agar membaca toggle Modbridge
secara real-time lewat helper `TinkerHookRuntime` — tanpa LSPatch, jadi jalan di API 26–27
(LSPatch butuh API 28+). Di API 28+ tetap tersedia sebagai alternatif ringan/eksperimental.

- **Helper `com.tinker.modbridge.inject.TinkerHookRuntime`** (Java murni,
  `native/inject-provider/.../TinkerHookRuntime.java`, ikut di-compile ke
  `modbridge_provider.dex` bersama `InjectedModbridgeProvider`): `getBoolean(String,boolean)`,
  `getInt(String,int)`, `getLong(String,long)`, `getFloat(String,float)`,
  `getString(String,String)`. Semua membaca `SharedPreferences("tinker_hook_config")` (prefs
  yang sama dengan `InjectedModbridgeProvider`) **tiap invocation** → real-time; konteks
  didapat via `ActivityThread.currentApplication()` (refleksi) dan semua kegagalan jatuh ke
  nilai default. `tools/build-inject-assets.sh` memverifikasi dex provider memuat kedua kelas.
- **Rule yang didukung**: hanya `method_return [class] [method] [tipe return] [nilai]` dengan
  tipe return `boolean`, `int`, `long`, `float`, `String` (`double`/tipe lain → skip
  `unsupported_return_type`). `field_set` **tidak didukung** di Mode C → skip
  `field_set_unsupported` + warning (bytecode field write tidak ditulis; butuh LSPatch API
  28+ atau SDK manual). Alasan skip lain: `no_code` (abstract/native), `has_try` (method
  punya try/catch table), `class_not_found`, `method_not_found`.
- **Patch (`native/rust/src/dex_patch.rs`)**: cari class di semua `classes*.dex` (multi-dex),
  cari method by nama + return descriptor; tulis ulang `code_item` dengan insns minimal:
  `const-string v0, "<ruleId>"` → muat default (`const/4`/`const/16`/`const`/`const-wide`)
  → `invoke-static {v0, v1[, v2]}, TinkerHookRuntime.get<Type>` → `move-result*` →
  `return`/`return-wide`/`return-object`; `registers_size`/`outs_size` disesuaikan
  (`max(orig, 2 atau 3)`), `ins_size` dipertahankan, `tries_size=0`, `debug_info_off=0`;
  register hasil tidak menimpa parameter (`v0` key, `v1`/`v2` default, hasil di `v0`).
- **Rewrite DEX penuh**: string/type/proto/field/method id di-remap (insert terurut untuk
  string rule id, tipe helper, proto, method helper) + seluruh operand instruksi Dalvik
  di-remap sesuai format opcode (termasuk payload `0x0100/0x0200/0x0300`, `const-string/jumbo`,
  `45cc/4rcc`), debug_info, annotations, encoded values, call sites, method handles; section
  data dibangun ulang mengikuti map_list asli + alignment ART (1 byte untuk class_data/
  string_data/debug_info/annotation/encoded_array, 4 byte lainnya); SHA-1 (bytes 12..32) dan
  Adler32 checksum (bytes 8..12) dihitung ulang dan diverifikasi (`verify_dex_checksum`);
  `dexdump -c` di CI melaporkan "Checksum verified".
- **Integrasi injector (`modbridge_injector.rs::inject_dex_patch`)**: butuh
  `modbridge_provider.dex` valid yang memuat `TinkerHookRuntime` (kalau tidak →
  `dex_inject_failed` detail `helper_class_missing`); baca semua `classes*.dex` (urut indeks);
  patch; bila 0 rule dipatch → `dex_patch_failed`; verifikasi checksum dex yang berubah
  (gagal → `dex_checksum_recompute_failed`); schema Modbridge dibuat Rust: `v:1`, `name`,
  `injected:true`, `stubs:false`, `hooks_active:<jumlah dipatch>`, **`"mode":"dex_patch"`**,
  toggle per rule (bool→bool; int/long→int rentang default±16; float→float ±1.0;
  string→enum satu nilai) — rule yang di-skip tetap punya toggle dengan `"stub":true` +
  `"skip_reason":"…"` dan label "… (skip: alasan)". Manifest: target tanpa SDK → tambah
  provider + meta-data; target terintegrasi (Tinker sendiri) → provider + schema diganti di
  tempat (sama seperti Mode B, warning "provider diganti"). `modbridge_provider.dex`
  disuntik sebagai `classes(N+1).dex` (Deflated); dex target ditulis ulang mempertahankan
  kompresi asli (STORED tetap STORED, align 16 KB); signature v1 lama dibuang; minSdk tidak
  diubah. Output JSON: `{"ok":true,"mode":"dex_patch","unsigned_path","package","authority",
  "rules_total","rules_patched","rules_skipped","skipped_reasons","patched_methods",
  "dex_patched","dex_entry","schema_json","toggles","input_bytes","output_bytes",
  "warnings"}`. JNI: `TinkerNative.injectDexPatch`; CLI: `inject_cli dexpatch <apk> <label>
  <rules.json> <provider.dex>`.
- **Self-demo Mode C (API 27)**: `rule_1` `method_return`
  `com.tinker.app.modbridge.ModbridgeSelf.resolveFastLogMonoDp` → `16` (int) → bytecode
  memanggil `TinkerHookRuntime.getInt("rule_1", 16)` → ukuran font mono FastLog berubah live
  dari toggle overlay. `rule_2` `field_set` `TinkerLog.verboseEnabled` → **di-skip +
  warning** di API 27 (tidak ada method boolean setara untuk `verboseEnabled` — hanya getter
  `isVerbose()`; `setVerbose(boolean)` bukan `method_return`), jadi verbose log butuh
  LSPatch (API 28+) atau SDK manual. Ini didokumentasikan apa adanya di UI (toggle
  "… (skip: field_set_unsupported)") dan di CI.
- **Batasan jujur Mode C**: hanya method yang didefinisikan rule & tanpa try/catch yang
  dipatch (method dengan `has_try` dilewati); `field_set` tidak didukung; `double`/return
  tipe lain tidak didukung; method yang di-inline JIT/optimized compiler atau dipanggil dari
  kode yang sudah ter-inline bisa tidak melewati bytecode hasil patch; semua panggilan
  helper bergantung pada `ActivityThread.currentApplication()` (kalau konteks belum ada →
  nilai default); hanya `method_return` non-overload-spesifik (semua overload dengan nama +
  return cocok yang dipatch).

### Perbaikan keystore PKCS12 / provider BC Android (rev G.2.1)

- **Gejala di HP API 27 (Android 8.1)** saat re-sign (semua mode + Submodul Rust):
  `Signing APK gagal: exception unwrapping private key - java.security.NoSuchAlgorithmException:
  no such algorithm: 1.2.840.113549.1.5.12 for provider BC` (`sign_failed · tahap: sign`).
- **Akar masalah**: `assets/signing/tinker-module-signer.p12` sebelumnya dibuat sebagai
  PKCS#12 v3 dengan enkripsi PBES2/PBKDF2 (OID `1.2.840.113549.1.5.12`). Provider "BC"
  bawaan Android 8.1 belum punya `SecretKeyFactory` untuk OID itu; JDK 17/CI lolos karena
  BC-nya lengkap.
- **Fix (Opsi A — keystore diganti, APK tidak membengkak)**: `tinker-module-signer.p12`
  di-regenerasi dengan PBE legacy 3DES (`openssl pkcs12 -certpbe PBE-SHA1-3DES -keypbe
  PBE-SHA1-3DES -macalg sha1`, tanpa PBES2/PBKDF2; alias `tinker-module`, password
  `tinker-module-debug`, kunci & sertifikat sama, cert SHA-256 `AC:92:CA:76:…:9F:BA:29`).
  Tidak ada dependency BouncyCastle yang ditambahkan ke APK (Opsi B tidak diperlukan → tidak
  ada kenaikan ukuran APK).
- **Verifikasi**: `keytool -list -v` + `openssl pkcs12 -info` (tanpa OID PBES2/PBKDF2);
  tes JVM `ModuleSignerTest.keystore_uses_legacy_pbe_without_pbes2_or_pbkdf2_oid` dan
  `keystore_loads_alias_and_private_key_with_default_pkcs12_provider`; job CI `unit-test`
  menjalankan cek OID ASN.1 + `keytool -list` + `tools/KeystoreCompatCheck.java` dengan
  `bcprov-jdk18on-1.78.1.jar` (load alias + ambil private key via provider BC seperti di
  Android). Berlaku untuk Mode A/B/C dan signer Submodul Rust (memakai `ModuleSigner` + p12
  yang sama).

### Chip status (fix rev G.1)

- Bug HP: baris status "Modbridge terdeteksi — 2 toggle" + chip "Apply tersedia" terhimpit →
  teks chip pecah vertikal ("App/ly/ters/edi/a") karena `Row { Text; TChip }` mengukur teks
  non-weight dengan lebar penuh lalu chip mendapat sisa 0.
- Fix: `TChip` selalu 1 baris (`maxLines=1`, `softWrap=false`, `overflow=Ellipsis`);
  `StatusRow` (SubcomposeLayout) mengukur lebar natural teks + chip → muat: teks `weight(1f)`
  + chip di kanan; tidak muat (layar sempit / font besar): chip pindah ke baris baru di bawah
  teks. Semua baris chip-saja (tab target, mode, template, enum) memakai `FlowRow`.
- Audit chip: Apply tersedia, Preview only, Belum pakai Modbridge SDK, Signature berbeda,
  Demo, Injected stub, Hooks aktif, Hook rules — label dipusatkan di `ModMenuChips`.
- Tidak ada infra UI-test/preview Compose di repo (tidak ada `androidTest` /
  `ui-tooling-preview`); keputusan layout diuji JVM di `ModMenuChipLayoutTest`.

### Tes rev G.1 / G.2.1

Kotlin JVM `./gradlew testDebugUnitTest` — **307 tes**, 0 gagal (Rev G.1: 289; Rev G.2.1 +18):

| Test | Jumlah | Fokus |
|------|--------|-------|
| `HookRulesTest` | 16 | validasi draft, id/label, schema per tipe, range, JSON rules/schema/store, preset Self-demo, schema `mode:"dex_patch"` + label "Dex patch — N method aktif" + roundtrip |
| `HookRuleStoreTest` | 5 | nama berkas `modmenu_hookrules_<pkg>.json`, save/load per target, korup → kosong |
| `ModbridgeInjectorTest` | 17 | bridge JSON stub/lspatch/dex_patch/error, staging input, alur Mode A/B/C (fake JNI+signer), asset hilang, sign gagal |
| `ModMenuInjectViewModelTest` | 36 | dialog 3 mode, gate API 25/27/28/30, Mode A/B/C, editor rules, preset, persist, retry, reset, self-demo Tinker, warning `field_set` Mode C, state `InjectedReady(dex_patch)`, label signature jujur |
| `ModMenuChipLayoutTest` | 9 | keputusan StatusRow muat/tidak muat, label chip 1 baris, judul error |
| `ModuleSignerTest` | 7 | (Rev G.2.1 +2) keystore tanpa OID PBES2/PBKDF2, load alias + private key via provider PKCS12 default |

Rust: `cargo test` **145 tes** (Rev G.1: 127; +18) — lib 118 (termasuk `dex_patch` 13:
patch int/bool/String/long/float, skip abstract/native/try-catch/unsupported, multi-dex,
remap id + checksum SHA-1/Adler32, helper class, lebar opcode move 12x/22x/32x, akumulator
field `class_data` static/instance; `modbridge_injector` 29 termasuk Mode C:
patch dex + provider/helper + schema `dex_patch` + toggle stub/skip_reason, multi-dex,
target terintegrasi ganti provider di tempat, error `rules_invalid`/`dex_patch_failed`/
`dex_inject_failed`/`io_error`) + integrasi 2 + 13 + 12; `clippy --all-targets -D warnings`
bersih. CI `build-apk` menambah langkah "Validasi Mode C — Dex Patch end-to-end": self-demo
di APK Tinker asli (rule_1 dipatch → `dexdump -c` "Checksum verified" + bytecode memanggil
`TinkerHookRuntime.getInt`; rule_2 `field_set` skip + warning; provider diganti di tempat;
schema `mode:"dex_patch"`; minSdk tetap 26; apksigner/zipalign 16 KB/unzip -t; nama dex
dibaca dari JSON karena APK nyata menaruh kelas app di `classes4.dex` dan helper di
`classes15.dex`; `unsigned-*.apk` dihapus dari folder artifact). `classes*.dex` dibaca
dengan batas 128 MiB (bukan 16 MiB) karena `classes.dex` debug ~17 MB. Artifact APK:
`tinker-revG2_1-debug-apk` (run 53292071642, `app-debug.apk` 14,282,478 B, sha256
`bcefb3d0e28038670e50ce5158c83085355e6c6d42134520256dd3d912ff221e`).

### Limitasi jujur (rev G.1 / G.2.1)

- Mode A = stub: toggle tersimpan tapi **tidak** mengubah perilaku app (UI menulis jujur).
- Mode B butuh Android 9+ (API 28, AppComponentFactory) dan hanya berefek untuk method/field
  yang di-rule; app dengan proteksi bisa menolak/mendeteksi (lihat di atas).
- Mode C (Dex Patch): hanya `method_return` (bool/int/long/float/String) pada method tanpa
  try/catch; `field_set` dilewati + warning di API 26–27 (self-demo `TinkerLog.verboseEnabled`
  termasuk yang dilewati); method abstract/native/ber-try-catch dilewati; tidak ada patch
  `field_set` bytecode di API 26–27.
- Injector hanya base.apk (split APK app bundle tidak ikut).
- Tidak ada bypass IAP/DRM/lisensi, tidak ada memory scan/ptrace/root/hook native lintas-UID,
  tidak ada network/telemetry, tidak ada auto-detect variabel hook.
- Keystore sama dengan Rev F (personal/debug, bukan secret).

### Beda dengan "Salin SDK (manual)"

"Salin SDK (manual)" = integrasi source (snippet `assets/modbridge/sdk/`: provider +
`observe()` + manifest) untuk app yang source-nya kamu punya. "Suntik SDK (paksa)" = injeksi
pasca-build ke APK jadi (stub provider atau LSPatch hook) — tidak butuh source, tapi re-sign
mengubah signature.

## Roadmap

| Rev | Isi |
|-----|-----|
| **A** | Walking skeleton: design system, icon, splash, Home, Settings, 2 placeholder, Rust `jniHello`, CI 3 job |
| **B** ✅ | Rustify T1 — analisis APK offline: statistik dex/native/kelas, kandidat hot-path, skor portabilitas, export JSON |
| **B.1** ✅ | Hotfix — parser id-table checked bounds, error `dex_parse_error`/`invalid_archive`/`dex_too_large`, panic hook + detail error di layar |
| **C** ✅ | FastLog — parser threadtime + ring 100k + filter di Rust, 3 mode (Own/Import/External), paging, benchmark Rust vs Kotlin naive, error card |
| **D** ✅ | FastLog fixes — Own = logger internal Tinker (tanpa izin), reset state antar mode, External permission-first + filter helper process, error proses terstruktur (kartu error), Import bersih; Rustify T1 polish — exclude/label framework, nama lengkap, tie-break bermakna, skor jujur |
| **E** ✅ | Rustify T2 — scaffold generator: pilih class → blueprint ZIP (Rust stub crate + kotlin-shell + docs), SAF export `.zip`. T3 transpile belum dikerjakan |
| **E.1** ✅ | Hotfix T2 — descriptor kanonik di report T1, restore laporan tidak lagi menghapus `cachedApkPath` (tombol "Scaffold Rust" aktif setelah centang), hitungan terpilih + Batalkan pilihan, Ganti APK/back reset laporan + cache, state generate anti-nyangkut |
| **F** ✅ | Submodul Rust — crate modul `tinker_opt` (`opt`) + artifact CI `tinker-module-opt`, inserter ZIP Rust (`insertModuleUnsigned`, `.so` STORED align 16 KB, buang signature lama, aturan ABI arm64-v8a), re-sign `apksig` v1+v2 dengan keystore personal debug, layar Submodul Rust + kartu ke-3 Home (`ic_module`) |
| **G** ✅ | Mod Menu — overlay debug app sendiri: Modbridge SDK (ContentProvider permission signature + schema meta-data), self-provider Tinker (`verbose_log`, `fastlog_mono_dp`), layar 3 mode (Auto discover / Preset / Custom) + target Terpasang/APK, overlay FGS `specialUse` (FAB coral draggable + panel + edge handle + notifikasi), kartu ke-4 Home (`ic_mod_menu`) |
| **G.1** ✅ | Suntik SDK (paksa) dua mode — Mode A Stub Provider (dex stub + provider + meta-data schema, re-sign p12) & Mode B LSPatch Hook v0.6 (Android 9+: loader LSPatch + `TinkerHookModule` + rules editor per-target + preset Self-demo + real-time on-invocation), AXML parser/editor Rust, fix chip status 1 baris (`StatusRow`), artifact `tinker-revG1-debug-apk` |
| **G.2.1** ✅ | Mode C Dex Patch (Android 8–8.1, API 26–27): patch bytecode `method_return` di `classes*.dex` + helper `TinkerHookRuntime` (prefs `tinker_hook_config`, real-time) + rewrite DEX penuh (remap id, checksum SHA-1/Adler32) + multi-dex + skip reasons + schema `mode:"dex_patch"`; dialog 3 mode + gate API + warning `field_set`; hotfix keystore PKCS12 legacy PBE 3DES (tanpa PBES2/PBKDF2, error BC API 27); label signature jujur `signed ✓ (v1+v2)`; artifact `tinker-revG2_1-debug-apk` |

> Catatan: rev D **tidak** menambah T2/T3, Room, network, atau menaikkan minSdk. Rev F =
> Submodul Rust (bukan transpile T3 — T3 tetap belum dikerjakan). minSdk tetap 26; FastLog,
> Rustify, Settings, dan design token tidak diubah rev F (Home hanya menambah kartu ke-3 +
> navigasi).

## License

MIT — lihat [LICENSE](LICENSE).
