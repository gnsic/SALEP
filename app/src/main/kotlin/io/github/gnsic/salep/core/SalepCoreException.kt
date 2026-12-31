// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

/**
 * Rust refused a call and changed nothing.
 *
 * [code] never changes for the same kind of problem, so the app can choose its own words.
 * The message is for developers. Rust creates this class, so `proguard-rules.pro` keeps it.
 */
class SalepCoreException(val code: String, message: String) : RuntimeException(message)
