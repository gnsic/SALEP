// SPDX-License-Identifier: GPL-3.0-or-later
//! SALEP's editing engine. It has no Android or JNI code.
//!
//! The rules it follows are in `ARCHITECTURE.md`. Section numbers in comments refer to it.

#![forbid(unsafe_code)]
#![deny(clippy::float_arithmetic, clippy::as_conversions, missing_docs)]

mod animation;
mod command;
mod error;
mod keys;
mod model;
mod placement;
mod resolve;
mod session;
mod snap;
mod text;
mod time;
mod turn;

pub use animation::{Animation, KeyInfo, Property, Values};
pub use command::Command;
pub use error::Error;
pub use keys::{Angle, Bezier, Curve, Key, Keys, Position, Scale, Value};
pub use model::{
    Asset, AssetId, AssetKind, Canvas, Clip, ClipId, NewAsset, NewAudio, NewImage, NewMedia,
    Project, Rotation, Track, TrackId, TrackKind,
};
pub use placement::{Adjust, FitMode, Gesture, Moved, Part, Placement, Rect, Shown, place};
pub use resolve::{AudioSegment, Thumbnail, VideoFrame};
pub use session::Session;
pub use snap::{Grip, Span};
pub use text::{Align, Font, Text};
pub use time::{Frame, MAX_FRAME, SAMPLE_RATE, Timebase, audio_lead};
pub use turn::{Turn, turn};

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
