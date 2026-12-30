//! Kontrak FFI tipis untuk `analyze_apk`: jalur error harus JSON terstruktur,
//! bukan panic. Tes happy-path berkas ada di unit modul `apk_analyzer`.

use tinker_native::apk_analyzer::analyze_apk;

fn parse(raw: &str) -> serde_json::Value {
    serde_json::from_str(raw).expect("analyzer selalu mengembalikan JSON valid")
}

#[test]
fn empty_path_returns_error_envelope() {
    let value = parse(&analyze_apk(""));

    assert_eq!(value["ok"], false);
    assert_eq!(value["error"]["code"], "empty_path");
}

#[test]
fn missing_file_returns_unreadable_not_panic() {
    let value = parse(&analyze_apk("/nonexistent/tinker-revB-missing.apk"));

    assert_eq!(value["ok"], false);
    assert_eq!(value["error"]["code"], "unreadable");
}
