//! Tinker Rust submodule `opt` — prebuilt cdylib kecil (`libtinker_opt.so`).
//!
//! Modul ini adalah *optimization helper* sederhana: versi, ping, checksum
//! FNV-1a 64-bit, dan pembanding byte cepat. **Bukan klaim speedup**: modul
//! hanya aktif bila app target memanggil `System.loadLibrary("tinker_opt")`
//! atau memakai kode JNI-nya; `.so` yang disisipkan ke APK lain tetap inert
//! bila tidak pernah dimuat.
//!
//! Export:
//! - C ABI: [`tinker_opt_version`] → pointer statik NUL-terminated `"0.1.0"`.
//! - JNI opsional (kompatibel dengan `object com.tinker.opt.OptBridge` di app
//!   target): `ping`, `checksum`, `fastEquals`.
//! - [`JNI_OnLoad`] minimal → `JNI_VERSION_1_6` supaya `loadLibrary` aman.
//!
//! Modul ini tidak memakai `unsafe` di luar batas FFI/JNI yang diperlukan.

use std::ffi::c_void;
use std::os::raw::c_char;
use std::ptr;

use jni::objects::{JByteArray, JClass};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE, JNI_VERSION_1_6};
use jni::{JNIEnv, JavaVM};

/// Versi modul (sama dengan `Cargo.toml`).
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

/// Versi modul sebagai C string statik (NUL-terminated).
const VERSION_CSTR: &[u8] = concat!(env!("CARGO_PKG_VERSION"), "\0").as_bytes();

/// `const char *tinker_opt_version(void)` — C ABI. Pointer statik; pemanggil
/// tidak boleh membebaskan memori ini.
#[no_mangle]
pub extern "C" fn tinker_opt_version() -> *const c_char {
    VERSION_CSTR.as_ptr() as *const c_char
}

/// `JNI_OnLoad` minimal: cukup mengembalikan `JNI_VERSION_1_6`. Tidak ada
/// registrasi method dinamis — export JNI di bawah ditemukan lewat nama.
#[no_mangle]
pub extern "system" fn JNI_OnLoad(_vm: JavaVM, _reserved: *mut c_void) -> jint {
    JNI_VERSION_1_6
}

/// FNV-1a 64-bit (offset basis + prime standar). **Bukan** checksum
/// kriptografis — hanya untuk perbandingan cepat.
pub fn fnv1a64(bytes: &[u8]) -> u64 {
    const OFFSET_BASIS: u64 = 0xcbf2_9ce4_8422_2325;
    const PRIME: u64 = 0x0000_0100_0000_01b3;
    let mut hash = OFFSET_BASIS;
    for &byte in bytes {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(PRIME);
    }
    hash
}

/// Checksum heksadesimal 16 digit (lowercase).
pub fn checksum_hex(bytes: &[u8]) -> String {
    format!("{:016x}", fnv1a64(bytes))
}

/// Perbandingan byte cepat (kesetaraan isi).
pub fn fast_equals(a: &[u8], b: &[u8]) -> bool {
    a == b
}

/// Pesan `ping()` — menyertakan versi supaya pemanggil bisa memverifikasi
/// modul yang benar-benar dimuat.
pub fn ping_message() -> String {
    format!("pong:tinker_opt:{VERSION}")
}

fn jstring_or_null(env: &mut JNIEnv, value: String) -> jstring {
    match env.new_string(value) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// `OptBridge.ping(): String` → `"pong:tinker_opt:<versi>"`.
#[no_mangle]
pub extern "system" fn Java_com_tinker_opt_OptBridge_ping(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let out = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        jstring_or_null(&mut env, ping_message())
    }));
    out.unwrap_or(ptr::null_mut())
}

/// `OptBridge.checksum(data: ByteArray): String` → FNV-1a 64 hex (16 char).
#[no_mangle]
pub extern "system" fn Java_com_tinker_opt_OptBridge_checksum(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jstring {
    let out = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Ok(bytes) = env.convert_byte_array(&data) else {
            return ptr::null_mut();
        };
        jstring_or_null(&mut env, checksum_hex(&bytes))
    }));
    out.unwrap_or(ptr::null_mut())
}

/// `OptBridge.fastEquals(a: ByteArray, b: ByteArray): Boolean`.
#[no_mangle]
pub extern "system" fn Java_com_tinker_opt_OptBridge_fastEquals(
    env: JNIEnv,
    _class: JClass,
    a: JByteArray,
    b: JByteArray,
) -> jboolean {
    let out = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let (Ok(left), Ok(right)) = (
            env.convert_byte_array(&a),
            env.convert_byte_array(&b),
        ) else {
            return JNI_FALSE;
        };
        if fast_equals(&left, &right) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }));
    out.unwrap_or(JNI_FALSE)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CStr;

    #[test]
    fn version_c_abi_is_null_terminated_and_matches_crate_version() {
        let ptr = tinker_opt_version();
        assert!(!ptr.is_null());
        // Safety: pointer statik valid selama umur program.
        let text = unsafe { CStr::from_ptr(ptr) }.to_str().expect("utf-8");
        assert_eq!(text, VERSION);
        assert!(!text.is_empty());
    }

    #[test]
    fn fnv1a64_matches_reference_vectors() {
        assert_eq!(fnv1a64(b""), 0xcbf2_9ce4_8422_2325);
        assert_eq!(fnv1a64(b"a"), 0xaf63_dc4c_8601_ec8c);
        assert_eq!(fnv1a64(b"foobar"), 0x8594_4171_f739_67e8);
    }

    #[test]
    fn checksum_hex_is_sixteen_lowercase_hex_chars() {
        let hex = checksum_hex(b"tinker");
        assert_eq!(hex.len(), 16);
        assert!(hex.chars().all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));
        assert_ne!(checksum_hex(b"tinker"), checksum_hex(b"tinker "));
    }

    #[test]
    fn fast_equals_compares_content() {
        assert!(fast_equals(b"abc", b"abc"));
        assert!(!fast_equals(b"abc", b"abd"));
        assert!(!fast_equals(b"abc", b"ab"));
        assert!(fast_equals(b"", b""));
    }

    #[test]
    fn ping_message_carries_version() {
        assert_eq!(ping_message(), format!("pong:tinker_opt:{VERSION}"));
    }
}
