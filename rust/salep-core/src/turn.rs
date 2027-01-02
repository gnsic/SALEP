// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 3.2: sine and cosine in whole numbers.

use crate::keys::Angle;
use crate::placement::round;

/// [`Turn`] counts in this.
pub(crate) const ONE: i128 = 1 << 30;
/// The same while a sine is worked out.
const FINE: i128 = 1 << 60;
/// Pi, times [`FINE`].
const PI: i128 = 3_622_009_729_038_561_421;
/// A quarter turn, in thousandths of a degree.
const QUARTER: i32 = 90_000;

/// How far something is turned clockwise, as sine and cosine. Both count in 1/2^30.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Turn {
    /// The sine.
    pub sin: i64,
    /// The cosine.
    pub cos: i64,
}

/// The sine and cosine of an angle, to the nearest whole number. Quarter turns are exact.
pub fn turn(angle: Angle) -> Turn {
    let angle = angle.0.rem_euclid(4 * QUARTER);
    let (quarters, rest) = (angle.div_euclid(QUARTER), angle.rem_euclid(QUARTER));
    // Close to zero, the series needs fewer steps.
    let (sin, cos) = if 2 * rest > QUARTER {
        let (sin, cos) = series(QUARTER - rest);
        (cos, sin)
    } else {
        series(rest)
    };
    let (sin, cos) = match quarters {
        0 => (sin, cos),
        1 => (cos, -sin),
        2 => (-sin, -cos),
        _ => (-cos, sin),
    };
    Turn { sin, cos }
}

/// Sine and cosine of up to an eighth of a turn.
fn series(angle: i32) -> (i64, i64) {
    let x = round(i128::from(angle) * PI, 2 * i128::from(QUARTER));
    // x - x^3/3! + x^5/5! ... and 1 - x^2/2! + x^4/4! ...
    let sum = |first: i128, mut step: i128| {
        let (mut term, mut sum) = (first, first);
        while term != 0 {
            term = -round(round(term * x, FINE) * x, FINE * step * (step + 1));
            sum += term;
            step += 2;
        }
        // It is at most `ONE`.
        i64::try_from(round(sum, FINE.div_euclid(ONE))).unwrap_or(0)
    };
    (sum(x, 2), sum(FINE, 1))
}

impl Turn {
    /// No turn at all.
    pub(crate) const NONE: Self = Self {
        sin: 0,
        cos: 1 << 30,
    };

    /// Turns a distance back. The result counts in 1/2^30 of what `x` and `y` count in.
    pub(crate) fn back(self, x: i128, y: i128) -> (i128, i128) {
        let (sin, cos) = (i128::from(self.sin), i128::from(self.cos));
        (x * cos + y * sin, y * cos - x * sin)
    }

    /// The size of the upright box around a turned rectangle.
    pub(crate) fn outer_size(self, width: i128, height: i128) -> (i128, i128) {
        let (sin, cos) = (i128::from(self.sin).abs(), i128::from(self.cos).abs());
        (
            round(width * cos + height * sin, ONE),
            round(width * sin + height * cos, ONE),
        )
    }
}
