#!/usr/bin/env bash
# Bangun modul Rust prebuilt `opt` → libtinker_opt.so (arm64-v8a) + module.json.
#
# Pemakaian:
#   tools/build-modules.sh          # cargo ndk build + salin .so ke assets + tulis module.json
#   tools/build-modules.sh --meta   # hanya tulis module.json dari .so yang sudah ada di assets
#
# Prasyarat: Rust + target aarch64-linux-android + cargo-ndk + Android NDK.
# `ANDROID_NDK_HOME` (atau `ANDROID_HOME/ndk/<versi>`) harus menunjuk NDK.
# Hasil build TIDAK di-commit (.so masuk .gitignore); CI membangunnya sebagai
# artifact `tinker-module-opt` lalu menjalankan `--meta` setelah menyalin .so.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CRATE_DIR="$ROOT/native/rust-modules/opt"
ASSET_DIR="$ROOT/app/src/main/assets/modules"
SO_ASSET="$ASSET_DIR/arm64-v8a/libtinker_opt.so"
JSON_ASSET="$ASSET_DIR/opt/module.json"

META_ONLY=0
if [ "${1:-}" = "--meta" ]; then META_ONLY=1; fi

if [ "$META_ONLY" -eq 0 ]; then
  cd "$CRATE_DIR"
  cargo ndk -t arm64-v8a build --release
  mkdir -p "$(dirname "$SO_ASSET")"
  cp "$CRATE_DIR/target/aarch64-linux-android/release/libtinker_opt.so" "$SO_ASSET"
fi

if [ ! -f "$SO_ASSET" ]; then
  echo "libtinker_opt.so belum ada di $SO_ASSET — jalankan tanpa --meta (butuh cargo-ndk + NDK)." >&2
  exit 1
fi

VERSION="$(sed -n 's/^version *= *"\([^"]*\)".*/\1/p' "$CRATE_DIR/Cargo.toml" | head -1)"
[ -n "$VERSION" ] || { echo "versi Cargo.toml tidak terbaca" >&2; exit 1; }

if stat -c%s "$SO_ASSET" >/dev/null 2>&1; then
  SIZE="$(stat -c%s "$SO_ASSET")"
  SHA256="$(sha256sum "$SO_ASSET" | awk '{print $1}')"
else
  SIZE="$(stat -f%z "$SO_ASSET")"
  SHA256="$(shasum -a 256 "$SO_ASSET" | awk '{print $1}')"
fi

mkdir -p "$(dirname "$JSON_ASSET")"
cat > "$JSON_ASSET" <<JSON
{
  "id": "opt",
  "name": "Optimization helper",
  "version": "$VERSION",
  "abi": "arm64-v8a",
  "size": $SIZE,
  "sha256": "$SHA256",
  "exports": [
    "tinker_opt_version (C ABI)",
    "OptBridge.ping",
    "OptBridge.checksum",
    "OptBridge.fastEquals",
    "JNI_OnLoad"
  ]
}
JSON
echo "Modul opt: $SO_ASSET ($SIZE B, sha256 $SHA256)"
echo "Metadata : $JSON_ASSET"
