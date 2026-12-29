//! Tinker native core (Rust).
//!
//! rev A: [`jni_hello`] — walking skeleton untuk JNI.
//! rev B: `apk_analyzer` (Rustify T1) + `dex` (parser header DEX).
//! rev C: `log_parser` (FastLog).

pub mod apk_analyzer;
pub mod dex;
pub mod jni_bridge;
pub mod log_parser;

/// Satu-satunya export logika di rev A: selalu `"ok"`.
pub fn jni_hello() -> &'static str {
    "ok"
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jni_hello_returns_ok() {
        assert_eq!(jni_hello(), "ok");
    }
}
