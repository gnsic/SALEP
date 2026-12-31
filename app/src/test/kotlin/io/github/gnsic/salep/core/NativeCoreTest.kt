// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import io.github.gnsic.salep.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Test

/** Calls the real Rust library on this computer's JVM. */
class NativeCoreTest {
    @Test
    fun coreVersionMatchesTheApp() {
        assertEquals(BuildConfig.VERSION_NAME, NativeCore.coreVersion())
    }
}
