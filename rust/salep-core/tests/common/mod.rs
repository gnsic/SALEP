// SPDX-License-Identifier: GPL-3.0-or-later
//! Helpers shared by the integration tests.
#![allow(dead_code, clippy::unwrap_used, clippy::expect_used, clippy::panic)]

use proptest::prelude::*;
use salep_core::{
    Angle, AssetId, AudioSegment, Canvas, Clip, ClipId, Command, Curve, NewAsset, Position,
    Property, Scale, Session, Timebase, TrackId, Values,
};

pub const NTSC_30: (u32, u32) = (30_000, 1001);

/// `floor(a / b)` for positive `b`, written without `div_euclid`, so tests do not
/// repeat the code they check.
pub fn floor_div(a: i128, b: i128) -> i128 {
    let q = a / b;
    if a % b != 0 && a < 0 { q - 1 } else { q }
}

/// Timestamps of a constant-rate clip, rounded to the nearest microsecond.
pub fn timestamps(rate: (u32, u32), frames: i64) -> Vec<i64> {
    let (num, den) = (i64::from(rate.0), i64::from(rate.1));
    (0..frames)
        .map(|i| (2 * i * den * 1_000_000 + num) / (2 * num))
        .collect()
}

/// A clip that lasts exactly `frames` frames at `rate`.
pub fn media(rate: (u32, u32), frames: i64) -> (NewAsset, Vec<i64>) {
    let duration = frames * i64::from(rate.1) * 1_000_000 / i64::from(rate.0);
    let asset = NewAsset {
        uri: "content://media/1".to_owned(),
        name: "VID_0001.mp4".to_owned(),
        duration_us: duration,
        audio_origin_us: Some(0),
        width: 1920,
        height: 1080,
        rotation: 0,
    };
    (asset, timestamps(rate, frames))
}

pub fn new_session(rate: (u32, u32)) -> Session {
    let canvas = Canvas {
        width: 1920,
        height: 1080,
    };
    Session::create("Test", Timebase::new(rate.0, rate.1).unwrap(), canvas).unwrap()
}

pub fn only_track(session: &Session) -> TrackId {
    session.project().tracks[0].id
}

/// Imports a clip with the project's own frame rate.
pub fn import(session: &mut Session, frames: i64) -> AssetId {
    let rate = (session.timebase().num(), session.timebase().den());
    let (asset, table) = media(rate, frames);
    session.add_asset(asset, table, None).unwrap()
}

pub fn insert(
    session: &mut Session,
    asset: AssetId,
    start: i64,
    length: i64,
    source_in: i64,
) -> ClipId {
    let track = only_track(session);
    session
        .apply(&Command::InsertClip {
            track,
            asset,
            start,
            length,
            source_in,
        })
        .unwrap();
    let clips = &session.project().tracks[0].clips;
    clips.iter().find(|c| c.start == start).unwrap().id
}

pub fn json(session: &Session) -> String {
    String::from_utf8(session.to_json().unwrap()).unwrap()
}

pub fn audio(session: &Session, start: i64, end: i64) -> Vec<AudioSegment> {
    let mut out = Vec::new();
    session
        .resolve_audio(only_track(session), start, end, &mut out)
        .unwrap();
    out
}

/// Every audible sample as (timeline sample, asset, source sample).
pub fn heard(segments: &[AudioSegment]) -> Vec<(i64, AssetId, i64)> {
    segments
        .iter()
        .flat_map(|s| {
            (0..s.count).map(move |i| (s.timeline_sample + i, s.asset, s.source_sample + i))
        })
        .collect()
}

/// One random edit of the keys of a clip. Frames count from its start.
#[derive(Debug, Clone)]
pub struct KeyStep {
    kind: u8,
    property: Property,
    at: i64,
    value: i32,
}

pub fn key_step() -> impl Strategy<Value = KeyStep> {
    let property = prop::sample::select(vec![Property::Position, Property::Scale, Property::Angle]);
    // Adding and setting are more likely, so that there is something to change.
    (0u8..9, property, -3i64..40, -100i32..2_000).prop_map(|(kind, property, at, value)| KeyStep {
        kind,
        property,
        at,
        value,
    })
}

impl KeyStep {
    /// The command for a clip that starts at `start`.
    pub fn command(&self, clip: ClipId, start: i64) -> Command {
        let KeyStep {
            property, value, ..
        } = *self;
        let frame = start + self.at;
        let mut values = Values::default();
        match property {
            Property::Position => {
                values.position = Some(Position {
                    x: value * 900,
                    y: -value * 9_000,
                });
            }
            Property::Scale => values.scale = Some(Scale(value * 2_000)),
            Property::Angle => values.angle = Some(Angle(value * 30_000)),
        }
        match self.kind {
            0..=2 => Command::AddKey {
                clip,
                frame,
                property,
            },
            3 | 4 => Command::SetValues {
                clip,
                frame,
                values,
            },
            5 => Command::DeleteKey {
                clip,
                frame,
                property,
            },
            6 => Command::ClearKeys {
                clip,
                frame,
                property,
            },
            7 => Command::MoveKeys {
                clip,
                from: frame,
                to: frame + i64::from(value % 9),
            },
            _ => {
                let curve = Curve::bezier(value.clamp(0, 1_000), value, 300, 1_900);
                let curve = curve.unwrap_or(Curve::Hold);
                Command::SetCurve {
                    clip,
                    frame,
                    property,
                    curve,
                }
            }
        }
    }
}

/// Keys are always in order, and what is shown is always possible.
pub fn check_keys(clip: &Clip) {
    let animation = &clip.animation;
    let lists: [Vec<i64>; 3] = [
        animation.position.iter().map(|k| k.at).collect(),
        animation.scale.iter().map(|k| k.at).collect(),
        animation.angle.iter().map(|k| k.at).collect(),
    ];
    assert!(lists.iter().all(|l| l.is_sorted_by(|a, b| a < b)));
    for frame in clip.start..clip.end() {
        let shown = clip.placement_at(frame);
        assert!((1_000..=100_000_000).contains(&shown.scale));
        assert!(shown.offset_x.abs() <= 10_000_000 && shown.offset_y.abs() <= 10_000_000);
        assert!(shown.angle.abs() <= 36_000_000);
    }
}
