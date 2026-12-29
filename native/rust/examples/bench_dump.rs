//! Benchmark parse dump di host (bukan HP):
//! `cargo run --release --example bench_dump -- <dump.txt> [kotlin_ms]`
//! → JSON `log_benchmark_import` (rust_ms vs kotlin_ms, lines, file_bytes).

fn main() {
    let mut args = std::env::args().skip(1);
    let Some(path) = args.next() else {
        eprintln!("pemakaian: bench_dump <dump.txt> [kotlin_ms]");
        std::process::exit(2);
    };
    let kotlin_ms: f64 = args.next().and_then(|v| v.parse().ok()).unwrap_or(0.0);
    println!("{}", tinker_native::log_parser::log_benchmark_import(&path, kotlin_ms));
}
