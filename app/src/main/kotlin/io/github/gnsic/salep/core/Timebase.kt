// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

/** The frame rates Rust supports. */
enum class Timebase(val label: String, val num: Int, val den: Int) {
    FPS_23_976("23.976", 24_000, 1001),
    FPS_24("24", 24, 1),
    FPS_25("25", 25, 1),
    FPS_29_97("29.97", 30_000, 1001),
    FPS_30("30", 30, 1),
    FPS_50("50", 50, 1),
    FPS_59_94("59.94", 60_000, 1001),
    FPS_60("60", 60, 1);

    /** The frame that is nearest in time to [frame] of [other]. Cuts are rounded in the same way. */
    fun frameFrom(other: Timebase, frame: Long): Long = NativeCore.frameFrom(other.num, other.den, num, den, frame)
}
