fn main() {
    println!("cargo:rerun-if-changed=src/lib.rs");
    println!("cargo:rerun-if-changed=src/jni_bridge.rs");
    println!("cargo:rerun-if-changed=src/dex.rs");
    println!("cargo:rerun-if-changed=src/apk_analyzer.rs");
    println!("cargo:rerun-if-changed=src/scaffold_gen.rs");
    println!("cargo:rerun-if-changed=src/log_parser.rs");
    println!("cargo:rerun-if-changed=src/module_inserter.rs");
}
