# Third-party notices

## Fonts (bundled di `app/src/main/res/font/`)

| Font | Lisensi | Sumber |
|------|---------|--------|
| Fraunces | SIL Open Font License 1.1 | https://github.com/google/fonts/tree/main/ofl/fraunces |
| Inter | SIL Open Font License 1.1 | https://github.com/google/fonts/tree/main/ofl/inter |
| JetBrains Mono | SIL Open Font License 1.1 | https://github.com/google/fonts/tree/main/ofl/jetbrainsmono |

Font di-bundle (bukan downloadable font) supaya app tetap offline-first.

## LSPatch (rev G.1 — Mode B "Suntik SDK (paksa)")

| Komponen | Versi | Lisensi | Sumber |
|----------|-------|---------|--------|
| LSPatch (`jar-v0.6-398-release.jar` → `metaloader.dex`, `loader.dex`, `liblspatch.so` 4 ABI) | v0.6 release 398 | GPL-3.0 | https://github.com/LSPosed/LSPatch/releases/tag/v0.6 |

- Jar resmi diunduh saat build CI oleh `tools/build-inject-assets.sh` dengan sha256 dipin
  `c179d884cb5dda151d6066320a2cf3658b4c15160306a0af2bd4c71faf6c3540`; artefak loader
  diekstrak ke `app/src/main/assets/lspatch/` (gitignored) lalu dikemas ke APK debug Tinker.
- Loader LSPatch dipakai **tanpa modifikasi** dan disuntikkan ke APK target oleh injector
  Tinker sendiri (`native/rust/src/modbridge_injector.rs`), mengikuti format keluaran CLI
  resmi LSPatch v0.6-398. Proyek Tinker (MIT) bukan bagian dari LSPosed/LSPatch.
- `loader.dex` LSPatch memuat API Xposed (`de.robv.android.xposed.*`) yang dipakai modul
  `TinkerHookModule`; API tersebut berasal dari LSPosed (GPL-3.0) dan hanya ada di dalam
  artefak loader LSPatch di atas.
- Stub kompilasi `native/inject-module/stubs/` (signature kelas Xposed minimal) ditulis
  sendiri untuk kebutuhan `javac` Tinker, bukan salinan kode LSPosed, dan tidak ikut ke dex
  modul.
