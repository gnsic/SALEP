// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 2. Every conversion starts from an absolute frame number and uses whole numbers.

use serde::{Deserialize, Serialize};

use crate::error::Error;

/// A position or length in whole project frames.
pub type Frame = i64;

/// The last frame a timeline can reach: over 580 years at 60 fps. Staying below it
/// keeps every time in a project well inside 64 bits.
pub const MAX_FRAME: Frame = 1 << 40;

/// Project audio samples per second.
pub const SAMPLE_RATE: u32 = 48_000;

const MICROS: i128 = 1_000_000;

/// A project's frame rate: `num / den` frames per second. It never changes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "RawTimebase")]
pub struct Timebase {
    num: u32,
    den: u32,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RawTimebase {
    num: u32,
    den: u32,
}

impl TryFrom<RawTimebase> for Timebase {
    type Error = Error;

    fn try_from(raw: RawTimebase) -> Result<Self, Error> {
        Self::new(raw.num, raw.den)
    }
}

impl Timebase {
    /// Every supported frame rate, slowest first.
    pub const ALL: [Self; 8] = [
        Self {
            num: 24_000,
            den: 1001,
        },
        Self { num: 24, den: 1 },
        Self { num: 25, den: 1 },
        Self {
            num: 30_000,
            den: 1001,
        },
        Self { num: 30, den: 1 },
        Self { num: 50, den: 1 },
        Self {
            num: 60_000,
            den: 1001,
        },
        Self { num: 60, den: 1 },
    ];

    /// Accepts only the fractions in [`Timebase::ALL`].
    pub fn new(num: u32, den: u32) -> Result<Self, Error> {
        let wanted = Self { num, den };
        if Self::ALL.contains(&wanted) {
            Ok(wanted)
        } else {
            Err(Error::InvalidTimebase)
        }
    }

    /// The top of the fraction.
    pub fn num(self) -> u32 {
        self.num
    }

    /// The bottom of the fraction.
    pub fn den(self) -> u32 {
        self.den
    }

    /// `floor(n * den * scale / num)`. `n` is often negative, so this must not use `/`,
    /// which rounds towards zero.
    fn scaled(self, n: Frame, scale: i128) -> i128 {
        (i128::from(n) * i128::from(self.den) * scale).div_euclid(i128::from(self.num))
    }

    /// The time of frame `n` in microseconds, rounded down.
    pub fn microseconds(self, n: Frame) -> i128 {
        self.scaled(n, MICROS)
    }

    /// The time of frame `n` in audio samples, rounded down.
    pub fn samples(self, n: Frame) -> i128 {
        self.scaled(n, i128::from(SAMPLE_RATE))
    }

    /// The frame that sample `s` belongs to: the last one with [`Timebase::samples`] at or
    /// before it.
    pub fn frame_at_sample(self, s: i64) -> i128 {
        // floor(n * d / num) <= s is the same as n * d < (s + 1) * num.
        let per_frame = i128::from(self.den) * i128::from(SAMPLE_RATE);
        ((i128::from(s) + 1) * i128::from(self.num) - 1).div_euclid(per_frame)
    }

    /// Section 2.6: the frame that is nearest in time to frame `n` of another rate. Exactly
    /// between two, it is the later one.
    pub fn frame_from(self, other: Self, n: Frame) -> i128 {
        // floor(n * (other.den / other.num) * (num / den) + 1/2)
        let frame = i128::from(other.num) * i128::from(self.den);
        let time = i128::from(n) * i128::from(other.den) * i128::from(self.num);
        (2 * time + frame).div_euclid(2 * frame)
    }

    /// Section 2.4: the last source frame at or before 3/7 of the way into frame `k`.
    ///
    /// `timestamps` are microseconds from the first source frame, in order.
    pub fn source_frame(self, k: Frame, timestamps: &[i64]) -> Option<usize> {
        let point = (7 * i128::from(k) + 3) * i128::from(self.den) * MICROS;
        let shown = |us: &i64| i128::from(*us) * 7 * i128::from(self.num) <= point;
        timestamps.partition_point(shown).checked_sub(1)
    }

    /// How many project frames a source of this duration can fill: the number of
    /// sampling points before its end.
    pub fn usable_length(self, duration_us: i64) -> i128 {
        let end = 7 * i128::from(self.num) * i128::from(duration_us);
        // The largest whole number of sevenths of a frame strictly before the end.
        let sevenths = (end - 1).div_euclid(i128::from(self.den) * MICROS);
        ((sevenths - 3).div_euclid(7) + 1).max(0)
    }

    /// The smallest round distance between marks on a ruler that is at least `at_least` frames:
    /// a whole fraction of a second, or a usual number of seconds, minutes or hours. It counts
    /// like [`Timebase::timecode`].
    pub fn ruler_step(self, at_least: Frame) -> Result<Frame, Error> {
        check_frame(at_least)?;
        if at_least < 1 {
            return Err(Error::FrameOutOfRange);
        }
        let fps = i64::from(self.num.div_ceil(self.den));
        let parts = (1..fps).filter(|part| fps % part == 0);
        let (seconds, hour) = ([1, 2, 5, 10, 15, 30], 3600);
        let times = [1, 60]
            .into_iter()
            .flat_map(|unit| seconds.map(|n| n * unit * fps));
        // From an hour on, twice as far each time.
        let hours = std::iter::successors(Some(hour * fps), |step| step.checked_mul(2));
        parts
            .chain(times)
            .chain(hours)
            .find(|step| *step >= at_least)
            .ok_or(Error::FrameOutOfRange)
    }

    /// `HH:MM:SS:FF`, counting whole frames without dropping numbers.
    pub fn timecode(self, frame: Frame) -> Result<String, Error> {
        check_frame(frame)?;
        let fps = i64::from(self.num.div_ceil(self.den));
        let (seconds, frames) = (frame / fps, frame % fps);
        let (hours, minutes, seconds) = (seconds / 3600, seconds / 60 % 60, seconds % 60);
        Ok(format!("{hours:02}:{minutes:02}:{seconds:02}:{frames:02}"))
    }
}

/// Section 2.5: how many samples after the first video frame the audio starts. It is
/// negative when the audio starts first.
pub fn audio_lead(origin_us: i64, audio_origin_us: i64) -> i128 {
    let difference = i128::from(audio_origin_us) - i128::from(origin_us);
    (difference * i128::from(SAMPLE_RATE)).div_euclid(MICROS)
}

/// Checks that a timeline position is from 0 to [`MAX_FRAME`].
pub(crate) fn check_frame(frame: Frame) -> Result<(), Error> {
    if (0..=MAX_FRAME).contains(&frame) {
        Ok(())
    } else {
        Err(Error::FrameOutOfRange)
    }
}

/// Converts a result to 64 bits. This cannot fail for frames up to [`MAX_FRAME`].
pub(crate) fn narrow(value: i128) -> Result<i64, Error> {
    i64::try_from(value).map_err(|_| Error::FrameOutOfRange)
}
