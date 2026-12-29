package com.tinker.app

/**
 * JNI bridge ke crate Rust `tinker_native` (libtinker_native.so).
 * rev A: satu export — [jniHello] → "ok".
 */
object TinkerNative {
    init {
        System.loadLibrary("tinker_native")
    }

    external fun jniHello(): String
}
