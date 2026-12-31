// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md section 2.5.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{NTSC_30, audio, floor_div, heard, import, insert, media, new_session, only_track};
use proptest::prelude::*;
use salep_core::{AudioSegment, Command, Timebase};

#[test]
fn a_later_clip_uses_the_floor_of_a_negative_offset() {
    let mut s = new_session(NTSC_30);
    let asset = import(&mut s, 300);
    insert(&mut s, asset, 1, 10, 0);
    // sourceIn - start is -1, so the offset is -1602. Truncation would give -1601.
    assert_eq!(
        audio(&s, 0, 11),
        [AudioSegment {
            asset,
            timeline_sample: 1601,
            source_sample: -1,
            count: 17_617 - 1601
        }]
    );
}

#[test]
fn audio_that_starts_late_or_early_is_shifted() {
    for (video, sound, source) in [
        (0, 23_000, -1104),
        (23_000, 0, 1104),
        (10, 0, 1),
        (0, 10, 0),
    ] {
        let mut s = new_session(NTSC_30);
        let (mut asset, mut table) = media(NTSC_30, 60);
        asset.audio_origin_us = Some(sound);
        table.iter_mut().for_each(|t| *t += video);
        let asset = s.add_asset(asset, table, None).unwrap();
        insert(&mut s, asset, 0, 60, 0);
        assert_eq!(
            audio(&s, 0, 1)[0].source_sample,
            source,
            "video {video}, audio {sound}"
        );
    }
}

#[test]
fn gaps_and_silent_media_have_no_segments() {
    let mut s = new_session((25, 1));
    let (mut silent, table) = media((25, 1), 50);
    silent.audio_origin_us = None;
    let silent = s.add_asset(silent, table, None).unwrap();
    let asset = import(&mut s, 50);
    insert(&mut s, silent, 0, 10, 0);
    insert(&mut s, asset, 20, 10, 5);
    assert_eq!(audio(&s, 0, 20), []);
    assert_eq!(
        audio(&s, 0, 100),
        [AudioSegment {
            asset,
            timeline_sample: 38_400,
            source_sample: 9_600,
            count: 19_200
        }]
    );
    assert_eq!(audio(&s, 10, 10), []);
}

fn clip() -> impl Strategy<Value = (Timebase, i64, i64, i64, i64, i64)> {
    (
        prop::sample::select(Timebase::ALL.to_vec()),
        0i64..200_000,      // start
        2i64..40,           // length
        0i64..2_000,        // source in
        -90_000i64..90_000, // video origin
        -90_000i64..90_000, // audio origin
    )
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(128))]

    /// Every sample against the formula in the spec, with an independent floor.
    #[test]
    fn segments_follow_the_formula((t, start, length, source_in, video, sound) in clip()) {
        let rate = (t.num(), t.den());
        let mut s = new_session(rate);
        let (mut asset, mut table) = media(rate, 2_100);
        asset.audio_origin_us = Some(sound);
        table.iter_mut().for_each(|x| *x += video);
        let asset = s.add_asset(asset, table, None).unwrap();
        insert(&mut s, asset, start, length, source_in);

        let samples = |n: i64| {
            i64::try_from(floor_div(i128::from(n) * i128::from(t.den()) * 48_000, t.num().into())).unwrap()
        };
        let lead = i64::try_from(floor_div(i128::from(sound - video) * 48_000, 1_000_000)).unwrap();
        let first = samples(start);
        prop_assert_eq!(audio(&s, 0, start + length + 5), [AudioSegment {
            asset,
            timeline_sample: first,
            source_sample: first + samples(source_in - start) - lead,
            count: samples(start + length) - first,
        }]);
    }

    /// Splitting without moving changes nothing that is heard, wherever the cut is.
    #[test]
    fn a_split_is_silent((t, start, length, source_in, video, sound) in clip(), cut in 1i64..40) {
        let rate = (t.num(), t.den());
        let mut s = new_session(rate);
        let (mut asset, mut table) = media(rate, 2_100);
        asset.audio_origin_us = Some(sound);
        table.iter_mut().for_each(|x| *x += video);
        let asset = s.add_asset(asset, table, None).unwrap();
        let clip = insert(&mut s, asset, start, length, source_in);

        let before = heard(&audio(&s, start, start + length));
        s.apply(&Command::Split { clip, at: start + 1 + (cut - 1) % (length - 1) }).unwrap();
        prop_assert_eq!(s.project().tracks[0].clips.len(), 2);
        prop_assert_eq!(heard(&audio(&s, start, start + length)), before);
    }

    /// Trimming the start removes samples but never shifts the ones that remain.
    #[test]
    fn a_trim_does_not_shift_the_rest((t, start, length, source_in, _, _) in clip(), by in 1i64..40) {
        let mut s = new_session((t.num(), t.den()));
        let asset = import(&mut s, 2_100);
        let clip = insert(&mut s, asset, start, length, source_in);
        let to = start + 1 + (by - 1) % (length - 1);
        let before = heard(&audio(&s, to, start + length));
        s.apply(&Command::TrimStart { clip, to }).unwrap();
        prop_assert_eq!(heard(&audio(&s, start, start + length)), before);
    }

    /// Playback asks for audio in pieces. The pieces must join exactly.
    #[test]
    fn pieces_join_without_gaps((t, start, length, source_in, _, _) in clip(), step in 1i64..9) {
        let mut s = new_session((t.num(), t.den()));
        let asset = import(&mut s, 2_100);
        insert(&mut s, asset, start, length, source_in);
        let end = start + length;
        let mut pieces = Vec::new();
        let mut at = start;
        while at < end {
            pieces.extend(heard(&audio(&s, at, (at + step).min(end))));
            at += step;
        }
        prop_assert_eq!(pieces, heard(&audio(&s, start, end)));
    }
}

#[test]
fn bad_ranges_are_errors() {
    let s = new_session((25, 1));
    let track = only_track(&s);
    let mut out = Vec::new();
    assert!(s.resolve_audio(track, -1, 5, &mut out).is_err());
    assert!(s.resolve_audio(track, 5, 4, &mut out).is_err());
    assert!(s.resolve_audio(track, 0, i64::MAX, &mut out).is_err());
}
