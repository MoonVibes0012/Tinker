//! JNI bridge untuk `com.tinker.app.TinkerNative` (Kotlin `object`).

use jni::objects::JObject;
use jni::sys::jstring;
use jni::JNIEnv;

/// `TinkerNative.jniHello(): String` → `"ok"`.
///
/// Nama fungsi mengikuti konvensi JNI: `Java_<package>_<class>_<method>`.
#[no_mangle]
pub extern "system" fn Java_com_tinker_app_TinkerNative_jniHello(
    env: JNIEnv<'_>,
    _this: JObject<'_>,
) -> jstring {
    match env.new_string(crate::jni_hello()) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
