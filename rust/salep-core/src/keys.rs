// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 2.7: values that change over time.
//!
//! [`Keys`] knows nothing about what its values mean, so anything that can be blended can be
//! animated: an effect or a volume needs only a [`Value`] of its own.

use serde::{Deserialize, Serialize};

use crate::error::Error;
use crate::placement::round;
use crate::time::{Frame, MAX_FRAME};

/// The end of a curve in time and in value, for the numbers that are stored.
const THOUSAND: i128 = 1_000;
/// The same while a curve is worked out.
const ONE: i128 = 1 << 32;

/// How a value gets from one key to the next.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "RawCurve", into = "RawCurve")]
pub enum Curve {
    /// Always equally fast.
    #[default]
    Linear,
    /// It stays, and then jumps.
    Hold,
    /// Along a cubic Bézier curve. [`Curve::bezier`] makes one.
    Bezier(Bezier),
}

/// The two handles of a cubic Bézier curve from (0, 0) to (1000, 1000): time and value of the
/// first one, and of the second one.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Bezier([i32; 4]);

/// A curve as it is in a file.
#[derive(Serialize, Deserialize)]
#[serde(untagged)]
enum RawCurve {
    Named(Name),
    Bezier([i32; 4]),
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
enum Name {
    Linear,
    Hold,
}

impl TryFrom<RawCurve> for Curve {
    type Error = Error;

    fn try_from(raw: RawCurve) -> Result<Self, Error> {
        match raw {
            RawCurve::Named(Name::Linear) => Ok(Self::Linear),
            RawCurve::Named(Name::Hold) => Ok(Self::Hold),
            RawCurve::Bezier([x1, y1, x2, y2]) => Self::bezier(x1, y1, x2, y2),
        }
    }
}

impl From<Curve> for RawCurve {
    fn from(curve: Curve) -> Self {
        match curve {
            Curve::Linear => Self::Named(Name::Linear),
            Curve::Hold => Self::Named(Name::Hold),
            Curve::Bezier(Bezier(numbers)) => Self::Bezier(numbers),
        }
    }
}

impl Curve {
    /// A cubic Bézier curve with the same numbers as in CSS, but in thousandths.
    ///
    /// `x1` and `x2` are from 0 to 1000, because otherwise time would run backwards. `y1` and
    /// `y2` may overshoot by as much as the whole way.
    pub fn bezier(x1: i32, y1: i32, x2: i32, y2: i32) -> Result<Self, Error> {
        let (time, value) = (0..=1_000, -1_000..=2_000);
        if [x1, x2].iter().all(|x| time.contains(x)) && [y1, y2].iter().all(|y| value.contains(y)) {
            Ok(Self::Bezier(Bezier([x1, y1, x2, y2])))
        } else {
            Err(Error::InvalidCurve)
        }
    }

    #[allow(clippy::trivially_copy_pass_by_ref)] // Serde passes a reference.
    fn is_linear(&self) -> bool {
        *self == Self::Linear
    }

    /// How much of the way is done after `n` of `d` frames, as a fraction.
    fn share(self, n: i128, d: i128) -> (i128, i128) {
        match self {
            Self::Linear => (n, d),
            Self::Hold => (0, 1),
            Self::Bezier(bezier) => (bezier.at((n * ONE).div_euclid(d)), ONE),
        }
    }
}

impl Bezier {
    /// The value at a time. Both count in [`ONE`].
    fn at(self, time: i128) -> i128 {
        let [x1, y1, x2, y2] = self.0.map(i128::from);
        // Where a part `s` of the curve ends, times `ONE * ONE * THOUSAND`.
        let end = |first: i128, second: i128, s: i128| {
            let rest = ONE - s;
            3 * rest * rest * s * first + 3 * rest * s * s * second + s * s * s * THOUSAND
        };
        // Time never goes back, so halving finds the first place that is late enough.
        let (mut low, mut high) = (0, ONE);
        while low < high {
            let middle = (low + high).div_euclid(2);
            if end(x1, x2, middle) < time * ONE * ONE * THOUSAND {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        round(end(y1, y2, low), ONE * ONE * THOUSAND)
    }
}

/// Something that can be between two others.
pub trait Value: Copy + PartialEq {
    /// Whether it is in its range.
    fn is_valid(&self) -> bool;

    /// Every number of `from`, blended with the same number of `to`. The result is always valid.
    fn blend(from: Self, to: Self, mix: impl Fn(i32, i32) -> i128) -> Self;
}

/// The nearest number that is in a range.
fn within(value: i128, low: i32, high: i32) -> i32 {
    // It always fits after this.
    i32::try_from(value.clamp(low.into(), high.into())).unwrap_or(low)
}

/// The offsets of a [`Placement`](crate::Placement).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(from = "[i32; 2]", into = "[i32; 2]")]
pub struct Position {
    /// Millionths of the canvas width, to the right.
    pub x: i32,
    /// Millionths of the canvas height, downwards.
    pub y: i32,
}

impl From<[i32; 2]> for Position {
    fn from([x, y]: [i32; 2]) -> Self {
        Self { x, y }
    }
}

impl From<Position> for [i32; 2] {
    fn from(position: Position) -> Self {
        [position.x, position.y]
    }
}

impl Position {
    /// Ten canvases away.
    const MOST: i32 = 10_000_000;
}

impl Value for Position {
    fn is_valid(&self) -> bool {
        let near = -Self::MOST..=Self::MOST;
        near.contains(&self.x) && near.contains(&self.y)
    }

    fn blend(from: Self, to: Self, mix: impl Fn(i32, i32) -> i128) -> Self {
        Self {
            x: within(mix(from.x, to.x), -Self::MOST, Self::MOST),
            y: within(mix(from.y, to.y), -Self::MOST, Self::MOST),
        }
    }
}

/// The scale of a [`Placement`](crate::Placement) in millionths.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(transparent)]
pub struct Scale(pub i32);

impl Scale {
    /// 0.1%.
    const LEAST: i32 = 1_000;
    /// 100 times.
    const MOST: i32 = 100_000_000;
}

impl Value for Scale {
    fn is_valid(&self) -> bool {
        (Self::LEAST..=Self::MOST).contains(&self.0)
    }

    fn blend(from: Self, to: Self, mix: impl Fn(i32, i32) -> i128) -> Self {
        Self(within(mix(from.0, to.0), Self::LEAST, Self::MOST))
    }
}

/// The angle of a [`Placement`](crate::Placement): clockwise, in thousandths of a degree.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(transparent)]
pub struct Angle(pub i32);

impl Angle {
    /// 100 turns.
    const MOST: i32 = 36_000_000;

    /// The nearest angle that is possible.
    pub(crate) fn nearest(angle: i128) -> Self {
        Self(within(angle, -Self::MOST, Self::MOST))
    }
}

impl Value for Angle {
    fn is_valid(&self) -> bool {
        (-Self::MOST..=Self::MOST).contains(&self.0)
    }

    fn blend(from: Self, to: Self, mix: impl Fn(i32, i32) -> i128) -> Self {
        Self::nearest(mix(from.0, to.0))
    }
}

/// A value at one frame.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Key<V> {
    /// Timeline frames from the start of its clip. It can be before the clip or after it, where
    /// a trim has hidden it.
    pub at: Frame,
    /// The value there.
    pub value: V,
    /// How it goes on to the next key.
    #[serde(default, skip_serializing_if = "Curve::is_linear")]
    pub curve: Curve,
}

/// The keys of one value, in order. Two are never at the same frame.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "Vec<Key<V>>", into = "Vec<Key<V>>")]
#[serde(bound(
    serialize = "V: Value + Serialize",
    deserialize = "V: Value + Deserialize<'de>"
))]
pub struct Keys<V: Value>(Vec<Key<V>>);

impl<V: Value> TryFrom<Vec<Key<V>>> for Keys<V> {
    type Error = Error;

    fn try_from(keys: Vec<Key<V>>) -> Result<Self, Error> {
        Self::new(keys)
    }
}

impl<V: Value> From<Keys<V>> for Vec<Key<V>> {
    fn from(keys: Keys<V>) -> Self {
        keys.0
    }
}

impl<V: Value> Keys<V> {
    /// Checks that keys are in order and in range.
    pub fn new(keys: Vec<Key<V>>) -> Result<Self, Error> {
        let near = -MAX_FRAME..=MAX_FRAME;
        let in_range = |key: &Key<V>| near.contains(&key.at) && key.value.is_valid();
        if keys.iter().all(in_range) && keys.is_sorted_by(|a, b| a.at < b.at) {
            Ok(Self(keys))
        } else {
            Err(Error::InvalidKeys)
        }
    }

    /// The value at a frame, counted like [`Key::at`]. Without keys there is none.
    ///
    /// It depends on nothing but the keys and the frame. This does not allocate.
    pub fn value_at(&self, at: Frame) -> Option<V> {
        let next = self.0.partition_point(|key| key.at <= at);
        let before = next.checked_sub(1).and_then(|n| self.0.get(n));
        match (before, self.0.get(next)) {
            (Some(a), Some(b)) => {
                let (n, d) = (i128::from(at - a.at), i128::from(b.at - a.at));
                let (done, all) = a.curve.share(n, d);
                Some(V::blend(a.value, b.value, |from, to| {
                    let way = i128::from(to) - i128::from(from);
                    i128::from(from) + round(way * done, all)
                }))
            }
            (Some(only), None) | (None, Some(only)) => Some(only.value),
            (None, None) => None,
        }
    }
}
