//! Tinker native core (Rust).
//!
//! rev A: [`jni_hello`] — walking skeleton untuk JNI.
//! rev B: `apk_analyzer` (Rustify T1) + `dex` (parser header DEX).
//! rev B.1: panic hook global — pesan + lokasi panic disimpan supaya JNI
//! bisa mengembalikan detail ke UI (tanpa perlu `adb logcat`).
//! rev C: `log_parser` (FastLog).
//! rev F: `module_inserter` (Submodul Rust — sisip `.so` + metadata ke APK).
//! rev G.1: `axml` + `modbridge_injector` (Suntik SDK paksa — Mode A stub, Mode B LSPatch).
//! rev G.2: `dex_patch` — Mode C "Dex Patch" (Android 8–8.1): patch bytecode
//! `method_return` + remap id table + recompute SHA-1/Adler32.

pub mod apk_analyzer;
pub mod axml;
pub mod dex;
pub mod dex_patch;
pub mod jni_bridge;
pub mod log_parser;
pub mod modbridge_injector;
pub mod module_inserter;
pub mod scaffold_gen;

use std::panic::PanicHookInfo;
use std::sync::{Mutex, Once, OnceLock};

/// Satu-satunya export logika di rev A: selalu `"ok"`.
pub fn jni_hello() -> &'static str {
    "ok"
}

/// Data panic terakhir yang ditangkap hook global.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PanicRecord {
    /// Pesan panic (payload `&str` / `String`).
    pub payload: String,
    /// `file:line` sumber panic, atau `"unknown"`.
    pub location: String,
}

static HOOK_ONCE: Once = Once::new();
static LAST_PANIC: OnceLock<Mutex<Option<PanicRecord>>> = OnceLock::new();

fn panic_slot() -> &'static Mutex<Option<PanicRecord>> {
    LAST_PANIC.get_or_init(|| Mutex::new(None))
}

fn payload_text(info: &PanicHookInfo<'_>) -> String {
    if let Some(text) = info.payload().downcast_ref::<&str>() {
        (*text).to_string()
    } else if let Some(text) = info.payload().downcast_ref::<String>() {
        text.clone()
    } else {
        "panic tanpa payload teks".to_string()
    }
}

/// Pasang hook panic sekali (aman dipanggil berulang). Hook menyimpan pesan +
/// lokasi ke slot global lalu meneruskan ke hook sebelumnya (stderr/logcat).
pub fn install_panic_hook() {
    HOOK_ONCE.call_once(|| {
        let previous = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            let record = PanicRecord {
                payload: payload_text(info),
                location: info
                    .location()
                    .map(|loc| format!("{}:{}", loc.file(), loc.line()))
                    .unwrap_or_else(|| "unknown".to_string()),
            };
            if let Ok(mut slot) = panic_slot().lock() {
                *slot = Some(record);
            }
            previous(info);
        }));
    });
}

/// Ambil (dan kosongkan) panic terakhir yang ditangkap hook.
pub fn take_last_panic() -> Option<PanicRecord> {
    panic_slot().lock().ok().and_then(|mut slot| slot.take())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jni_hello_returns_ok() {
        assert_eq!(jni_hello(), "ok");
    }

    #[test]
    fn panic_hook_captures_payload_and_location() {
        install_panic_hook();
        let _ = take_last_panic();

        let caught = std::panic::catch_unwind(|| {
            panic!("boom dari tes");
        });
        assert!(caught.is_err());

        let record = take_last_panic().expect("hook harus menyimpan panic");
        assert!(record.payload.contains("boom dari tes"));
        assert!(record.location.contains("src/lib.rs:"), "lokasi: {}", record.location);
        // Sekali ambil → kosong lagi.
        assert!(take_last_panic().is_none());
    }
}
