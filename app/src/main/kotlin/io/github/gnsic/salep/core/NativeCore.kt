// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

/** Every call into Rust. Each function matches one in `rust/salep-jni/src/lib.rs`. */
object NativeCore {
    init {
        System.loadLibrary("salep_jni")
    }

    external fun coreVersion(): String
}
