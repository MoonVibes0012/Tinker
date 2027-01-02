#!/usr/bin/env bash
# Rev G.1 — bangun aset injeksi Modbridge (di-bundle ke APK Tinker, dipakai offline):
#
#   1. LSPatch v0.6 (release 398) loader artifacts — diambil dari jar CLI resmi
#      `jar-v0.6-398-release.jar` (sha256 dipin di bawah):
#        assets/lspatch/metaloader.dex
#        assets/lspatch/loader.dex
#        assets/lspatch/so/<abi>/liblspatch.so   (armeabi-v7a, arm64-v8a, x86, x86_64)
#      → app/src/main/assets/lspatch/...
#   2. Provider Modbridge suntikan (Java murni) — javac + d8 (target API 26):
#        native/inject-provider/.../InjectedModbridgeProvider.java
#        native/inject-provider/.../TinkerHookRuntime.java  (Rev G.2 — helper Mode C:
#          getBoolean/getInt/getLong/getFloat/getString membaca SharedPreferences
#          `tinker_hook_config` tiap invocation, dipanggil bytecode hasil Dex Patch)
#      → app/src/main/assets/modbridge/inject/modbridge_provider.dex
#   3. Modul hook LSPatch TinkerHookModule — javac (stub Xposed API compile-only)
#      + d8 + aapt2 link:
#      → app/src/main/assets/modbridge/inject/tinker_hook_module.apk
#        (classes.dex + assets/xposed_init + AndroidManifest biner)
#      → app/src/main/assets/modbridge/inject/tinker_hook_module.dex (salinan classes.dex)
#
# Pemakaian:
#   ANDROID_HOME=... tools/build-inject-assets.sh
# Env opsional:
#   LSPATCH_JAR=/path/ke/jar-v0.6-398-release.jar  (lewati unduhan)
#   TINKER_INJECT_CACHE=/path/cache                 (default native/inject/.cache)
#   ANDROID_BUILD_TOOLS=35.0.0 / ANDROID_PLATFORM=android-35
#
# Output ada di .gitignore (dibangun CI / lokal sebelum assembleDebug).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$ANDROID_HOME" ]; then
  echo "ERROR: ANDROID_HOME belum di-set" >&2
  exit 1
fi
BT_VERSION="${ANDROID_BUILD_TOOLS:-35.0.0}"
BT="$ANDROID_HOME/build-tools/$BT_VERSION"
PLATFORM="${ANDROID_PLATFORM:-android-35}"
ANDROID_JAR="$ANDROID_HOME/platforms/$PLATFORM/android.jar"
if [ ! -x "$BT/d8" ] || [ ! -x "$BT/aapt2" ]; then
  echo "ERROR: build-tools $BT_VERSION tidak lengkap di $BT" >&2
  exit 1
fi
if [ ! -f "$ANDROID_JAR" ]; then
  echo "ERROR: android.jar tidak ada: $ANDROID_JAR" >&2
  exit 1
fi

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"
  JAVA="$JAVA_HOME/bin/java"
else
  JAVAC="$(command -v javac)"
  JAVA="$(command -v java)"
fi
JAVAC_VERSION="$("$JAVAC" -version 2>&1 | head -1)"
echo "== build-inject-assets =="
echo "   javac : $JAVAC ($JAVAC_VERSION)"
echo "   sdk   : $ANDROID_HOME ($PLATFORM, build-tools $BT_VERSION)"

LSPATCH_URL="https://github.com/LSPosed/LSPatch/releases/download/v0.6/jar-v0.6-398-release.jar"
LSPATCH_SHA256="c179d884cb5dda151d6066320a2cf3658b4c15160306a0af2bd4c71faf6c3540"
CACHE="${TINKER_INJECT_CACHE:-$ROOT/native/inject/.cache}"
BUILD="$CACHE/build"
LSPATCH_JAR="${LSPATCH_JAR:-$CACHE/lspatch-v0.6-398.jar}"
mkdir -p "$CACHE" "$BUILD"

# ── 1. LSPatch loader artifacts ─────────────────────────────────────────────
if [ ! -f "$LSPATCH_JAR" ]; then
  echo "-- unduh LSPatch v0.6 jar → $LSPATCH_JAR"
  curl -fsSL --retry 3 --retry-delay 5 -o "$LSPATCH_JAR.part" "$LSPATCH_URL"
  mv "$LSPATCH_JAR.part" "$LSPATCH_JAR"
fi
ACTUAL_SHA="$(sha256sum "$LSPATCH_JAR" | awk '{print $1}')"
if [ "$ACTUAL_SHA" != "$LSPATCH_SHA256" ]; then
  echo "ERROR: sha256 LSPatch jar tidak cocok: $ACTUAL_SHA (harap $LSPATCH_SHA256)" >&2
  exit 1
fi
echo "-- LSPatch jar sha256 OK ($ACTUAL_SHA)"

LSP_OUT="$ROOT/app/src/main/assets/lspatch"
rm -rf "$LSP_OUT"
mkdir -p "$LSP_OUT/so"
unzip -q -j "$LSPATCH_JAR" "assets/lspatch/metaloader.dex" "assets/lspatch/loader.dex" -d "$LSP_OUT"
for abi in armeabi-v7a arm64-v8a x86 x86_64; do
  mkdir -p "$LSP_OUT/so/$abi"
  unzip -q -j "$LSPATCH_JAR" "assets/lspatch/so/$abi/liblspatch.so" -d "$LSP_OUT/so/$abi"
done
ls -la "$LSP_OUT" "$LSP_OUT/so/arm64-v8a"

# ── 2. Provider Modbridge suntikan → modbridge_provider.dex ────────────────
INJECT_OUT="$ROOT/app/src/main/assets/modbridge/inject"
rm -rf "$INJECT_OUT"
mkdir -p "$INJECT_OUT"
PROV_CLASSES="$BUILD/provider-classes"
PROV_DEX="$BUILD/provider-dex"
rm -rf "$PROV_CLASSES" "$PROV_DEX"
mkdir -p "$PROV_CLASSES" "$PROV_DEX"
echo "-- compile provider (javac, source/target 8)"
"$JAVAC" -nowarn -Xlint:-options -source 8 -target 8 -encoding UTF-8 \
  -classpath "$ANDROID_JAR" -d "$PROV_CLASSES" \
  $(find "$ROOT/native/inject-provider/src/main/java" -name '*.java')
echo "-- d8 provider (min-api 26)"
"$BT/d8" --min-api 26 --lib "$ANDROID_JAR" --output "$PROV_DEX" \
  $(find "$PROV_CLASSES" -name '*.class')
cp "$PROV_DEX/classes.dex" "$INJECT_OUT/modbridge_provider.dex"
# Rev G.2: pastikan dex provider memuat provider + helper TinkerHookRuntime (dipakai Mode C).
for cls in "Lcom/tinker/modbridge/inject/InjectedModbridgeProvider;" "Lcom/tinker/modbridge/inject/TinkerHookRuntime;"; do
  if ! grep -aqF "$cls" "$INJECT_OUT/modbridge_provider.dex"; then
    echo "ERROR: $cls tidak ada di modbridge_provider.dex (helper Mode C wajib ada)" >&2
    exit 1
  fi
done
echo "-- provider dex memuat InjectedModbridgeProvider + TinkerHookRuntime"

# ── 3. Modul hook LSPatch → tinker_hook_module.apk (+ .dex) ────────────────
STUB_CLASSES="$BUILD/module-stubs"
MOD_CLASSES="$BUILD/module-classes"
MOD_DEX="$BUILD/module-dex"
MOD_RES="$BUILD/module-res"
rm -rf "$STUB_CLASSES" "$MOD_CLASSES" "$MOD_DEX" "$MOD_RES"
mkdir -p "$STUB_CLASSES" "$MOD_CLASSES" "$MOD_DEX" "$MOD_RES"
echo "-- compile stub Xposed API (compile-only, TIDAK ikut ke dex)"
"$JAVAC" -nowarn -Xlint:-options -source 8 -target 8 -encoding UTF-8 \
  -classpath "$ANDROID_JAR" -d "$STUB_CLASSES" \
  $(find "$ROOT/native/inject-module/stubs" -name '*.java')
echo "-- compile TinkerHookModule"
"$JAVAC" -nowarn -Xlint:-options -source 8 -target 8 -encoding UTF-8 \
  -classpath "$ANDROID_JAR:$STUB_CLASSES" -d "$MOD_CLASSES" \
  $(find "$ROOT/native/inject-module/src/main/java" -name '*.java')
echo "-- d8 modul (min-api 26)"
"$BT/d8" --min-api 26 --lib "$ANDROID_JAR" --output "$MOD_DEX" \
  $(find "$MOD_CLASSES" -name '*.class')
echo "-- aapt2 link manifest modul"
"$BT/aapt2" link -o "$MOD_RES/module-res.apk" \
  --manifest "$ROOT/native/inject-module/AndroidManifest.xml" \
  -I "$ANDROID_JAR"

echo "-- paket modul (AndroidManifest biner + classes.dex + assets/xposed_init)"
python3 - "$MOD_RES/module-res.apk" "$MOD_DEX/classes.dex" "$INJECT_OUT" <<'PY'
import sys, zipfile

res_apk, dex_path, out_dir = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(res_apk) as z:
    manifest = z.read("AndroidManifest.xml")
with open(dex_path, "rb") as f:
    dex = f.read()

out = out_dir + "/tinker_hook_module.apk"
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    zi = zipfile.ZipInfo("AndroidManifest.xml", (2026, 1, 1, 0, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    z.writestr(zi, manifest)
    zi = zipfile.ZipInfo("classes.dex", (2026, 1, 1, 0, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    z.writestr(zi, dex)
    zi = zipfile.ZipInfo("assets/xposed_init", (2026, 1, 1, 0, 0, 0))
    zi.compress_type = zipfile.ZIP_DEFLATED
    z.writestr(zi, "com.tinker.modbridge.hook.TinkerHookModule\n")
with open(out_dir + "/tinker_hook_module.dex", "wb") as f:
    f.write(dex)
print("   module apk:", out, len(open(out, "rb").read()), "bytes; dex:", len(dex), "bytes")
PY

echo "== selesai =="
ls -la "$INJECT_OUT" "$LSP_OUT"
