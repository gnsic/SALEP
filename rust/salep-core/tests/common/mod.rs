// SPDX-License-Identifier: GPL-3.0-or-later
//! Helpers shared by the integration tests.
#![allow(dead_code, clippy::unwrap_used, clippy::expect_used, clippy::panic)]

use salep_core::{
    AssetId, AudioSegment, Canvas, ClipId, Command, NewAsset, Session, Timebase, TrackId,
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
