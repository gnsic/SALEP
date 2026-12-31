// SPDX-License-Identifier: GPL-3.0-or-later
//! The bridge between Kotlin's `NativeCore` and `salep-core`.
//!
//! Every function here matches one `external fun` in `NativeCore.kt`.

// JNI finds functions by exported name, and `no_mangle` counts as unsafe code.
#![allow(unsafe_code)]

use jni::EnvUnowned;
use jni::errors::{Error, ThrowRuntimeExAndDefault};
use jni::objects::{JObject, JString};

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_coreVersion<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    env.with_env(|env| -> Result<_, Error> { JString::from_str(env, salep_core::VERSION) })
        .resolve::<ThrowRuntimeExAndDefault>()
}
