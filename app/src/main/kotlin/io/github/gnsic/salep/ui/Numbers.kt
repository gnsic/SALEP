// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import kotlin.math.abs

/** A number as people write it. It counts in hundredths, as Rust gives it. */
fun numberText(hundredths: Long): String {
    val rest = (abs(hundredths) % 100).toString().padStart(2, '0').trimEnd('0')
    return (if (hundredths < 0) "\u2212" else "") + abs(hundredths) / 100 + (if (rest.isEmpty()) "" else ".$rest")
}

/** What someone has typed, in hundredths, or null if it is no number. */
fun readNumber(text: String): Long? {
    val plain = text.trim().replace('\u2212', '-').replace(',', '.')
    if (!Regex("-?(\\d+\\.?\\d*|\\.\\d+)").matches(plain)) return null
    val (whole, rest) = plain.removePrefix("-").let { it.substringBefore('.') to it.substringAfter('.', "") }
    // The third digit rounds.
    val thousandths = (whole + rest.take(3).padEnd(3, '0')).toLongOrNull() ?: return null
    val hundredths = (thousandths + 5) / 10
    return if (plain.startsWith('-')) -hundredths else hundredths
}
