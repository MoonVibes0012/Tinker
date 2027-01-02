//! Rev G.1 — CLI tipis untuk memvalidasi `modbridge_injector` di CI / lokal
//! (tanpa Android): dipakai step CI "Validasi injector Rust" terhadap
//! `app-debug.apk` + aapt2 dump + apksigner verify.
//!
//!   inject_cli stub    <apk> <label> <provider.dex>
//!   inject_cli lspatch <apk> <module.apk> <rules.json> <lspatchDir> <provider.dex>
//!   inject_cli dexpatch <apk> <label> <rules.json> <provider.dex>   (Rev G.2 — Mode C)
//!
//! Mencetak JSON hasil injeksi (kontrak sama dengan JNI) ke stdout.

use std::env;
use std::process::ExitCode;

fn main() -> ExitCode {
    let args: Vec<String> = env::args().collect();
    let out = match args.get(1).map(|s| s.as_str()) {
        Some("stub") if args.len() == 5 => {
            tinker_native::modbridge_injector::inject_stub_json(&args[2], &args[3], &args[4])
        }
        Some("lspatch") if args.len() == 7 => tinker_native::modbridge_injector::inject_lspatch_json(
            &args[2], &args[3], &args[4], &args[5], &args[6],
        ),
        Some("dexpatch") if args.len() == 6 => tinker_native::modbridge_injector::inject_dex_patch_json(
            &args[2], &args[3], &args[4], &args[5],
        ),
        _ => {
            eprintln!(
                "pemakaian:\n  inject_cli stub <apk> <label> <provider.dex>\n  inject_cli lspatch <apk> <module.apk> <rules.json> <lspatchDir> <provider.dex>\n  inject_cli dexpatch <apk> <label> <rules.json> <provider.dex>"
            );
            return ExitCode::from(2);
        }
    };
    println!("{out}");
    if out.contains("\"ok\":true") {
        ExitCode::SUCCESS
    } else {
        ExitCode::from(1)
    }
}
