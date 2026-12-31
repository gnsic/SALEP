// SPDX-License-Identifier: GPL-3.0-or-later
//! SALEP's editing engine. It has no Android or JNI code.

#![forbid(unsafe_code)]
#![deny(clippy::float_arithmetic)]

/// The version shared by the Rust core and the Android app.
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

#[cfg(test)]
mod tests {
    use super::VERSION;

    #[test]
    fn version_is_three_numbers() {
        let parts: Vec<u32> = VERSION.split('.').map(|p| p.parse().unwrap()).collect();
        assert_eq!(parts.len(), 3);
    }
}
