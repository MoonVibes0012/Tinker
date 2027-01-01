# Tinker

[![Android CI](https://github.com/MoonVibes0012/Tinker/actions/workflows/android.yml/badge.svg)](https://github.com/MoonVibes0012/Tinker/actions/workflows/android.yml)

Personal productivity Android app — **offline-first**, tanpa backend, tanpa login, tanpa analytics.
Tiga fitur: **Rustify** (analisis APK → blueprint Rust), **FastLog** (logcat viewer Rust-accelerated), dan **Submodul Rust** (sisipkan modul `.so` prebuilt ke APK + re-sign, rev F).

> **Status: rev F — Submodul Rust.** Pilih APK target → pilih modul Rust prebuilt (`opt`) → sisipkan `.so` + metadata → re-sign dengan kunci personal (v1 + v2) → simpan via SAF. Batas jujur ada di [§Submodul Rust](#submodul-rust-rev-f): re-sign mengubah signature (app asli harus di-uninstall, data hilang), modul hanya aktif bila app target memuatnya via JNI, hanya arm64-v8a, dan `opt` bukan klaim speedup.

## What

- **Design system** — token warna paper/ink/accent/mint, tipografi Fraunces + Inter + JetBrains Mono, radius & spacing 4dp
- **Home** — wordmark "Tinker", subtitle "oprek app-mu", 3 kartu fitur (Rustify, FastLog, Submodul Rust rev F), gear → Settings
- **Rustify T1** — pilih APK via SAF (mime APK), analisis offline di Rust, laporan: stat 2×2, top-5 kandidat hot-path, top-5 skor portabilitas (nama lengkap + label framework/library, kandidat app diprioritaskan), Export JSON
- **FastLog** — 3 mode: Own = log internal Tinker (tanpa izin, selalu jalan) · Import dump `.txt` via SAF (ring 100k, filter Rust) · External PID app lain (butuh grant `READ_LOGS` via adb — cek izin dulu, banner jelas); filter level/pid/search, footer statistik per mode, benchmark Rust vs Kotlin naive, kartu error terstruktur dengan detail JSON
- **Submodul Rust (rev F)** — pilih APK target via SAF (scan ABI ringan Kotlin) → pilih modul `opt` (arm64-v8a) → JNI `insertModuleUnsigned` menyisipkan `libtinker_opt.so` (STORED, align 16 KB) + `assets/tinker_modules/opt/module.json` → `ModuleSigner` (apksig, v1 + v2, minSdk 26) → simpan `.apk` via SAF. Lihat [§Submodul Rust](#submodul-rust-rev-f)
- **Settings** — 4 grup: Appearance, FastLog, Rustify, About (nilai dari DataStore)
- **Icons** — Sparkle adaptive icon + monochrome layer (themed icon Android 13+)
- **Splash** — Sparkle di atas `paper` (core-splashscreen, fallback API 26–30)
- **Native** — crate Rust `tinker_native` (cdylib): `jniHello()` smoke + `analyzeApk(path) -> JSON` + `log*` FastLog + `generateBlueprint` (T2) + `insertModuleUnsigned` (rev F); crate terpisah `native/rust-modules/opt` → `libtinker_opt.so` (modul prebuilt, rev F)
- **CI** — 4 job: `unit-test`, `build-native`, `build-module-opt` (artifact `tinker-module-opt`), `build-apk` (artifact APK debug `tinker-revF-debug-apk`, sudah berisi aset modul)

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
├── tools/build-modules.sh               # rev F: build modul opt + tulis module.json / --meta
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

### CI (cara utama build APK)

Push ke `main` → GitHub Actions menjalankan `unit-test`, `build-native`,
`build-module-opt`, lalu `build-apk` (needs ketiganya).
Artifact **`tinker-revF-debug-apk`** bisa di-download dari halaman run Actions
(APK debug ±10 MB — Compose debug dex + 3 variable font; release/R8 belum diaktifkan).
Artifact modul: **`tinker-module-opt`** (`libtinker_opt.so` arm64-v8a).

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

> Catatan: rev D **tidak** menambah T2/T3, Room, network, atau menaikkan minSdk. Rev F =
> Submodul Rust (bukan transpile T3 — T3 tetap belum dikerjakan). minSdk tetap 26; FastLog,
> Rustify, Settings, dan design token tidak diubah rev F (Home hanya menambah kartu ke-3 +
> navigasi).

## License

MIT — lihat [LICENSE](LICENSE).
