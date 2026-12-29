# Tinker

[![Android CI](https://github.com/MoonVibes0012/Tinker/actions/workflows/android.yml/badge.svg)](https://github.com/MoonVibes0012/Tinker/actions/workflows/android.yml)

Personal productivity Android app — **offline-first**, tanpa backend, tanpa login, tanpa analytics.
Dua fitur: **Rustify** (analisis APK → blueprint Rust) dan **FastLog** (logcat viewer Rust-accelerated).

> **Status: rev C — FastLog aktif.** Viewer logcat Rust-accelerated: Own live + Import dump `.txt` + External PID (butuh grant `READ_LOGS` via adb).
> Rustify T1 (rev B.1) tetap seperti semula. Uji di HP terbuka untuk user.

## What

- **Design system** — token warna paper/ink/accent/mint, tipografi Fraunces + Inter + JetBrains Mono, radius & spacing 4dp
- **Home** — wordmark "Tinker", subtitle "oprek app-mu", 2 kartu fitur, gear → Settings
- **Rustify T1** — pilih APK via SAF (mime APK), analisis offline di Rust, laporan: stat 2×2, top-5 kandidat hot-path, top-5 skor portabilitas, Export JSON
- **FastLog** — 3 mode: Own live (pid sendiri, tanpa izin) · Import dump `.txt` via SAF (ring 100k, filter Rust); External PID app lain (butuh grant `READ_LOGS` via adb — jujur lewat banner); filter level/pid/search, footer statistik, benchmark Rust vs Kotlin naive, kartu error dengan detail JSON
- **Settings** — 4 grup: Appearance, FastLog, Rustify, About (nilai dari DataStore)
- **Icons** — Sparkle adaptive icon + monochrome layer (themed icon Android 13+)
- **Splash** — Sparkle di atas `paper` (core-splashscreen, fallback API 26–30)
- **Native** — crate Rust `tinker_native` (cdylib): `jniHello()` smoke + `analyzeApk(path) -> JSON` + `log*` FastLog (parser threadtime, ring 100k, filter, poll batch, import, benchmark)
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
│       │   ├── TinkerNative.kt          # JNI bridge (jniHello, analyzeApk)
│       │   ├── core/ui/theme/           # Color, Type, Shape, TinkerTheme
│       │   ├── core/ui/primitives/      # TButton, TCard, TChip
│       │   ├── core/util/               # Result, DispatcherProvider
│       │   ├── core/di/                 # AppModule (manual constructor DI)
│       │   ├── data/apk/                # ApkAnalyzerBridge (JSON), ApkPicker (SAF)
│       │   ├── data/logcat/             # LogcatBridge (JSON batch), LogcatReader (ProcessBuilder own/external, SAF import, probe READ_LOGS)
│       │   ├── data/prefs/               # PrefsStore (DataStore)
│       │   ├── feature/home/            # HomeScreen, HomeViewModel, HomeUiState
│       │   ├── feature/rustify/         # RustifyScreen, ViewModel, UiState (T1)
│       │   ├── feature/fastlog/         # FastLogScreen, ViewModel, UiState, LogEntry/LogStats
│       │   ├── feature/settings/        # SettingsScreen, SettingsViewModel
│       │   └── domain/model/            # ApkReport, DexInfo, HotCandidate, PortabilityEntry, LogEntry, LogStats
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
Artifact **`tinker-revC-debug-apk`** bisa di-download dari halaman run Actions
(APK debug ±10 MB — Compose debug dex + 3 variable font; release/R8 belum diaktifkan).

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

## FastLog (rev C)

Viewer logcat **Rust-accelerated**, 100% offline. Tiga mode dengan batasan
permission yang jujur:

| Mode | Sumber | Izin | Selalu jalan? |
|------|--------|------|----------------|
| **Own** (default) | `logcat -v threadtime --pid=<pid sendiri>` | — | ✅ |
| **Import** | dump `.txt` via SAF (≤256 MiB) | — (SAF per-berkas) | ✅ |
| **External** | `logcat -v threadtime --pid=<pid app lain>` | `READ_LOGS` (grant adb) | ⚠️ hanya setelah grant |

`READ_LOGS` berlevel `signature|privileged|development`: app third-party
**tidak bisa** membacanya lewat dialog izin biasa. Tanpa grant, mode External
hanya menampilkan banner (bukan data palsu, bukan crash):

```
Live log app lain butuh READ_LOGS. Grant via adb:
adb shell pm grant com.tinker.app android.permission.READ_LOGS
(debug build) — atau gunakan Import Dump.
```

Grant hanya untuk build debug/development dan hilang saat uninstall. Tombol
**Cek ulang izin** menjalankan ulang deteksi (`logcat -d -v threadtime -t 1`);
deteksi ini heuristik (exit 0 + output non-kosong + tanpa pesan penolakan).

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
- **Own live**: `ProcessBuilder("logcat", "-v", "threadtime", "--pid=<pid>")`
  di coroutine IO → batch baris (≤32 baris / 50 ms / saat buffer kosong) →
  `logIngest(chunk)` (JNI) → `logPollBatch` → UI. Start/Stop menghentikan
  proses; buffer tetap sampai Clear.
- **External**: alur sama dengan Own untuk PID app lain. Sebelum start,
  Kotlin mengulang `probeReadLogs()`; gagal → banner, proses tidak dijalankan.
  Daftar proses (opsional) dibaca dari `ps -A`; PID juga bisa diketik manual.
- **Footer**: `<buffer_len> lines · <X> ms <parse|poll> · Rust`. `parse` =
  `parse_ms` dari Rust saat import; `poll` = waktu panggilan `logPollBatch` +
  decode JSON, diukur Kotlin (`System.nanoTime`) untuk batch terakhir.
- **Error**: semua entry JNI dibungkus `catch_unwind` + panic hook rev B.1 →
  JSON `{"ok":false,"error":{code,message,detail,location,context}}`. Kode:
  `empty_path`, `empty_file`, `file_too_large`, `not_text`, `unreadable`,
  `invalid_pid`, `panic` (Rust) + `copy_failed`, `native_unavailable`,
  `bad_json`, `spawn_failed` (Kotlin). Kartu error punya **Lihat detail** /
  **Salin detail** (JSON lengkap) — bisa di-screenshot tanpa adb.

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

### Limitasi rev C

- **Format `threadtime` saja**; format lain (`brief`, `long`, `time`, `thread`,
  `-v json`) disimpan sebagai raw.
- **External butuh grant** `READ_LOGS` (debug build); tanpa root/Shizuku.
- **Buffer UI di-window** (5.000 terbaru; maks 20.000 setelah "Muat lebih
  lama"); baris lebih lama bisa dimuat ulang selama belum ter-evict dari ring
  Rust (100k).
- `logcat` dijalankan sebagai proses terpisah; batas kernel logcat tetap
  berlaku dan baris yang sangat panjang bisa terpotong di sumber.
- Benchmark mengukur parse + ring, bukan render Compose di layar.

## Roadmap

| Rev | Isi |
|-----|-----|
| **A** | Walking skeleton: design system, icon, splash, Home, Settings, 2 placeholder, Rust `jniHello`, CI 3 job |
| **B** ✅ | Rustify T1 — analisis APK offline: statistik dex/native/kelas, kandidat hot-path, skor portabilitas, export JSON |
| **B.1** ✅ | Hotfix — parser id-table checked bounds, error `dex_parse_error`/`invalid_archive`/`dex_too_large`, panic hook + detail error di layar |
| **C** ✅ | FastLog — parser threadtime + ring 100k + filter di Rust, 3 mode (Own/Import/External), paging, benchmark Rust vs Kotlin naive, error card |
| **D** | Rustify T2 scaffold + T3 partial transpile; polish |

> Catatan: rev C **hanya** FastLog. Scaffold T2 / transpile T3 belum dikerjakan.

## License

MIT — lihat [LICENSE](LICENSE).
