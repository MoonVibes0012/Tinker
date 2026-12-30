# RENCANA — Rev C: FastLog (logcat viewer Rust-accelerated)

- Tanggal: 2026-12-30
- Status: SELESAI di gate VM/CI; uji perangkat menunggu user
- Basis: `abbe5c6` (rev B.1, fork `prehutao1-wq/Tinker` branch `main`)
- Ruang lingkup: `native/rust/src/log_parser.rs`, `jni_bridge.rs`,
  `data/logcat/`, `feature/fastlog/`, `domain/model/LogEntry|LogStats`,
  manifest, README, AGENTS_GUIDE, CI artifact. **Tidak** menyentuh Rustify,
  Home (kecuali subtitle kartu FastLog), Settings, design tokens, minSdk.

## Acceptance criteria

- [x] M1 Own live (`logcat --pid=<pid sendiri>`) tanpa izin, start/stop.
- [x] M2 Import dump `.txt` via SAF → cache → Rust parse → ring 100k.
- [x] M3 External: `READ_LOGS` dideklarasi (tools:ignore) + deteksi; tanpa
      grant → banner jujur (adb grant / Import Dump), tanpa crash/data palsu.
- [x] Parser threadtime byte-level (tanpa regex), raw fallback, cap 64 KiB.
- [x] Ring 100k evict oldest + budget 64 MiB; stats lengkap; Mutex.
- [x] Filter level/pid/query; paging poll batch (maks 5.000/panggilan).
- [x] JNI: Start/Stop/Ingest/Import/Poll/SetFilter/Clear/Stats/Benchmark,
      catch_unwind + panic hook → JSON error terstruktur.
- [x] Benchmark Rust vs baseline naive Kotlin, angka nyata di README.
- [x] UI: header+subteks, mode chips, filter chips+search, list mono 13
      berwarna per level, footer stats, error card (lihat/salin detail),
      benchmark strip, window 5.000 + "Muat lebih lama".
- [x] `cargo test` + `cargo clippy --all-targets -- -D warnings` hijau.
- [x] `./gradlew testDebugUnitTest` hijau.
- [x] CI 3/3 hijau (dispatch manual — push fork tidak memicu Actions).
- [ ] Uji HP (user): Own live, Import dump nyata, External tanpa/dengan grant.

## Non-goal (dilarang di rev C)

Scaffold T2 / transpile T3, Room/network/upload, regex di hot path parser,
menaikkan minSdk 26, mengubah design token/Home/Settings.

## Bukti gate lokal

| Gate | Hasil |
|---|---|
| `cargo test` | 50 unit + 2 integration lulus |
| `cargo clippy --all-targets -- -D warnings` | bersih |
| `./gradlew testDebugUnitTest` | 30 tes JVM lulus |
| Benchmark 409 baris (VM) | Rust 2,32 ms vs Kotlin naive 2,88–3,72 ms |
| Benchmark 100k baris (VM) | Rust 80,1 ms vs Kotlin naive 299–383 ms |

## Risiko & rollback

- Ring buffer byte budget memicu eviction lebih awal dari 100k untuk baris
  raksasa — tercermin di `dropped_evicted` (jujur, bukan bug).
- Deteksi READ_LOGS heuristik; kalau false-negative user tetap bisa memakai
  Import; kalau false-positive, `logcat` keluar dengan pesan permission →
  ditangkap `pump` sebagai pesan proses → banner.
- Rollback: revert commit rev C; Rustify tidak disentuh sehingga tidak ada
  regresi yang diharapkan.
