// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md section 2.6: changing the frame rate of a project.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{NTSC_30, audio, heard, import, insert, json, media, new_session, only_track};
use proptest::prelude::*;
use salep_core::{Clip, ClipId, Command, Error, Grip, NewAsset, Session, Timebase, VideoFrame};

type Rate = (u32, u32);

fn of(t: Timebase) -> Rate {
    (t.num(), t.den())
}

fn set_rate(s: &mut Session, (num, den): Rate) -> Result<(), Error> {
    s.apply(&Command::SetTimebase { num, den })
}

fn clips(s: &Session) -> &[Clip] {
    &s.project().tracks[0].clips
}

/// Start, length, source in and hold of every clip.
fn spans(s: &Session) -> Vec<(i64, i64, i64, i64)> {
    clips(s)
        .iter()
        .map(|c| (c.start, c.length, c.source_in, c.hold))
        .collect()
}

fn state(s: &Session) -> String {
    String::from_utf8(s.state_json().unwrap()).unwrap()
}

/// A 30 fps video that ends at any microsecond, with sound that starts 5 ms after the picture.
fn video(duration_us: i64) -> (NewAsset, Vec<i64>) {
    let (mut asset, _) = media((30, 1), 1);
    asset.duration_us = duration_us;
    asset.audio_origin_us = Some(5_000);
    let table = (0..).map(|i| i * 1_000_000 / 30);
    (asset, table.take_while(|us| *us < duration_us).collect())
}

/// Puts all of a video after the last clip.
fn append(s: &mut Session, duration_us: i64) {
    let (asset, table) = video(duration_us);
    let place = Some((only_track(s), s.length()));
    s.add_asset(asset, table, place).unwrap();
}

fn picture(s: &Session, frame: i64) -> (i64, i64) {
    match s.resolve_video(only_track(s), frame).unwrap() {
        VideoFrame::Picture {
            source_frame,
            output_us,
            ..
        } => (source_frame, output_us),
        other => panic!("frame {frame} is {other:?}"),
    }
}

#[test]
fn every_cut_moves_to_the_nearest_frame_of_the_new_rate() {
    let mut s = new_session((30, 1));
    let asset = import(&mut s, 300);
    insert(&mut s, asset, 10, 21, 5);
    insert(&mut s, asset, 31, 20, 100);
    insert(&mut s, asset, 90, 10, 0);

    set_rate(&mut s, (60, 1)).unwrap();
    assert_eq!(of(s.timebase()), (60, 1));
    assert_eq!(
        spans(&s),
        [(20, 42, 10, 0), (62, 40, 200, 0), (180, 20, 0, 0)]
    );

    // At 25 fps, the cuts are at 8.33, 25.83, 42.5, 75 and 83.33 frames. The media of the second
    // clip would start at -57.5, which becomes -57.
    set_rate(&mut s, (25, 1)).unwrap();
    assert_eq!(spans(&s), [(8, 18, 4, 0), (26, 17, 83, 0), (75, 8, 0, 0)]);
}

#[test]
fn an_empty_project_can_change_its_rate_and_then_take_a_video() {
    let mut s = new_session((24, 1));
    set_rate(&mut s, (50, 1)).unwrap();
    let mut s = Session::open(&s.to_json().unwrap()).unwrap();
    append(&mut s, 2_000_000);
    assert_eq!(spans(&s), [(0, 100, 0, 0)]);
    assert_eq!(picture(&s, 50), (30, 1_000_000));
}

#[test]
fn preview_sound_and_timecode_follow_the_new_rate() {
    let mut s = new_session((25, 1));
    append(&mut s, 4_000_000);
    set_rate(&mut s, (50, 1)).unwrap();
    assert_eq!(s.length(), 200);
    assert_eq!(s.sample_at(50).unwrap(), 48_000);
    assert_eq!(s.frame_at_sample(48_000).unwrap(), 50);
    assert_eq!(s.timebase().timecode(75).unwrap(), "00:00:01:25");
    assert_eq!(picture(&s, 50), (30, 1_000_000));
}

#[test]
fn a_rate_change_is_one_undo_step() {
    let mut s = new_session(NTSC_30);
    append(&mut s, 3_333_333);
    append(&mut s, 1_234_567);
    let before = json(&s);
    set_rate(&mut s, (24, 1)).unwrap();
    let after = json(&s);
    assert_ne!(before, after);

    s.undo().unwrap();
    assert_eq!(json(&s), before);
    assert_eq!(of(s.timebase()), NTSC_30);
    s.redo().unwrap();
    assert_eq!(json(&s), after);
    assert_eq!(of(s.timebase()), (24, 1));

    // The same rate again is no edit.
    let revision = s.revision();
    set_rate(&mut s, (24, 1)).unwrap();
    assert_eq!(s.revision(), revision);
}

/// Playback counts frames, so the app has to stop it before the rate changes.
#[test]
fn the_state_says_whether_undo_and_redo_change_the_rate() {
    let flags = |undo: bool, redo: bool| {
        format!(r#""undoChangesRate":{undo},"redoChangesRate":{redo},"length":"#)
    };
    let mut s = new_session((25, 1));
    assert!(state(&s).contains(&flags(false, false)), "{}", state(&s));
    import(&mut s, 50);
    assert!(state(&s).contains(&flags(false, false)));
    set_rate(&mut s, (30, 1)).unwrap();
    assert!(state(&s).contains(&flags(true, false)));
    s.undo().unwrap();
    assert!(state(&s).contains(&flags(false, true)));
}

#[test]
fn the_last_picture_stays_where_the_media_ends_within_a_frame() {
    // 10.03 seconds are 240.72 frames at 24 fps, so 241 of them have a sampling point in it.
    let mut s = new_session((24, 1));
    append(&mut s, 10_030_000);
    append(&mut s, 1_000_000);
    assert_eq!(spans(&s), [(0, 241, 0, 0), (241, 24, 0, 0)]);

    // At 60 fps the cut is at 602.5, but only 602 frames start early enough.
    set_rate(&mut s, (60, 1)).unwrap();
    assert_eq!(spans(&s), [(0, 603, 0, 1), (603, 60, 0, 0)]);
    assert_eq!(picture(&s, 601).0, picture(&s, 602).0);
    assert!(json(&s).contains("\"sourceIn\": 0,\n          \"hold\": 1,\n"));
    let opened = Session::open(&s.to_json().unwrap()).unwrap();
    assert_eq!(json(&opened), json(&s));

    // Going back needs it no longer, so the file is as it was.
    set_rate(&mut s, (24, 1)).unwrap();
    assert_eq!(spans(&s), [(0, 241, 0, 0), (241, 24, 0, 0)]);
    assert!(!json(&s).contains("hold"));
}

#[test]
fn a_held_clip_can_be_edited() {
    let mut s = new_session((24, 1));
    append(&mut s, 10_030_000);
    set_rate(&mut s, (60, 1)).unwrap();
    let id = clips(&s)[0].id;
    let end_at = |s: &Session, id: ClipId, to: i64| s.drag(id, Grip::End, to, None, 0).unwrap().0;

    // A finger that only touches the end must not cut anything off, and can't get further.
    assert_eq!(end_at(&s, id, 603), 603);
    assert_eq!(end_at(&s, id, 900), 603);
    let to = end_at(&s, id, 600);
    s.apply(&Command::TrimEnd { clip: id, to }).unwrap();
    assert_eq!(end_at(&s, id, 900), 603);
    s.undo().unwrap();

    s.apply(&Command::Split { clip: id, at: 300 }).unwrap();
    s.apply(&Command::MoveClip {
        clip: id,
        start: 700,
    })
    .unwrap();
    assert_eq!(spans(&s), [(300, 303, 300, 1), (700, 300, 0, 1)]);
    assert_eq!(
        s.apply(&Command::TrimEnd {
            clip: clips(&s)[0].id,
            to: 604
        }),
        Err(Error::SourceOutOfRange)
    );
    Session::open(&s.to_json().unwrap()).unwrap();
}

#[test]
fn only_a_hold_lets_a_clip_pass_the_end_of_its_media() {
    let mut s = new_session(NTSC_30);
    let asset = import(&mut s, 300);
    insert(&mut s, asset, 0, 300, 0);
    let with = |length: &str, hold: &str| {
        let text = json(&s)
            .replace("\"length\": 300", &format!("\"length\": {length}"))
            .replace(
                "\"sourceIn\": 0",
                &format!("\"sourceIn\": 0, \"hold\": {hold}"),
            );
        Session::open(text.as_bytes()).map(|_| ())
    };
    assert_eq!(with("301", "1"), Ok(()));
    assert_eq!(with("302", "1"), Err(Error::SourceOutOfRange));
    assert_eq!(with("300", "-1"), Err(Error::FrameOutOfRange));
    assert_eq!(
        with("300", "9223372036854775807"),
        Err(Error::FrameOutOfRange)
    );
}

#[test]
fn a_rate_that_does_not_fit_changes_nothing() {
    let mut s = new_session((60, 1));
    let asset = import(&mut s, 100);
    insert(&mut s, asset, 0, 1, 0);
    insert(&mut s, asset, 1, 1, 50);
    let before = json(&s);
    for bad in [(12, 1), (0, 0), (30, 0), (60, 2)] {
        assert_eq!(set_rate(&mut s, bad), Err(Error::InvalidTimebase));
    }
    // At 30 fps the second clip would start and end at frame 1.
    assert_eq!(set_rate(&mut s, (30, 1)), Err(Error::EmptyClip));
    assert_eq!((json(&s), of(s.timebase())), (before, (60, 1)));

    // One frame at 60 fps ends before the first sampling point at 23.976 fps.
    let mut s = new_session((60, 1));
    import(&mut s, 1);
    assert_eq!(set_rate(&mut s, (24_000, 1001)), Err(Error::AssetTooShort));
    assert_eq!(of(s.timebase()), (60, 1));
}

#[test]
fn the_playhead_stays_on_its_cut() {
    for old in Timebase::ALL {
        for new in Timebase::ALL {
            let mut s = new_session(of(old));
            append(&mut s, 7_654_321);
            append(&mut s, 3_000_000);
            let cut = clips(&s)[1].start;
            set_rate(&mut s, of(new)).unwrap();
            assert_eq!(s.frame_from(old, cut), Ok(clips(&s)[1].start));
        }
    }
    let s = new_session((25, 1));
    assert_eq!(
        s.frame_from(Timebase::ALL[0], -1),
        Err(Error::FrameOutOfRange)
    );
    assert_eq!(
        s.frame_from(Timebase::ALL[0], i64::MAX),
        Err(Error::FrameOutOfRange)
    );
}

/// A piece of a video: its duration, how much of it is used, and the gap before it.
#[derive(Debug, Clone)]
struct Part {
    duration_us: i64,
    source_in: prop::sample::Index,
    length: prop::sample::Index,
    whole: bool,
    gap: i64,
}

fn parts() -> impl Strategy<Value = Vec<Part>> {
    let index = any::<prop::sample::Index>;
    let part = (
        50_000i64..3_000_000,
        index(),
        index(),
        any::<bool>(),
        prop_oneof![Just(0i64), 0i64..100],
    );
    prop::collection::vec(
        part.prop_map(|(duration_us, source_in, length, whole, gap)| Part {
            duration_us,
            source_in,
            length,
            whole,
            gap,
        }),
        1..8,
    )
}

fn any_rate() -> impl Strategy<Value = Timebase> {
    prop::sample::select(Timebase::ALL.to_vec())
}

fn project_of(rate: Timebase, parts: &[Part]) -> Session {
    let mut s = new_session(of(rate));
    for part in parts {
        let (asset, table) = video(part.duration_us);
        let asset = s.add_asset(asset, table, None).unwrap();
        let usable = usize::try_from(rate.usable_length(part.duration_us)).unwrap();
        let source_in = if part.whole {
            0
        } else {
            part.source_in.index(usable)
        };
        let length = if part.whole {
            usable
        } else {
            part.length.index(usable - source_in) + 1
        };
        let start = s.length() + part.gap;
        let frames = |n: usize| i64::try_from(n).unwrap();
        insert(&mut s, asset, start, frames(length), frames(source_in));
    }
    s
}

/// Twice the distance between two frames of two rates, in units of one new frame, is at most 1.
fn is_nearest(old: Timebase, was: i64, new: Timebase, is: i64) -> bool {
    let was = i128::from(was) * i128::from(old.den()) * i128::from(new.num());
    let frame = i128::from(new.den()) * i128::from(old.num());
    2 * (i128::from(is) * frame - was).abs() <= frame
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(400))]

    #[test]
    fn a_rate_change_keeps_every_clip(old in any_rate(), new in any_rate(), parts in parts()) {
        let mut s = project_of(old, &parts);
        let (before, text) = (clips(&s).to_vec(), json(&s));
        let result = set_rate(&mut s, of(new));
        if result.is_err() {
            // Only a clip that is not longer than a frame can have none left.
            prop_assert_eq!(result, Err(Error::EmptyClip));
            let frame = i128::from(new.den()) * i128::from(old.num());
            let is_short = |c: &Clip| i128::from(c.length) * i128::from(old.den()) * i128::from(new.num()) <= frame;
            prop_assert!(before.iter().any(is_short));
            prop_assert_eq!(json(&s), text);
            return Ok(());
        }

        let after = clips(&s).to_vec();
        prop_assert_eq!(after.len(), before.len());
        for (was, is) in before.iter().zip(&after) {
            prop_assert_eq!((is.id, is.asset, is.placement), (was.id, was.asset, was.placement));
            prop_assert!(is.length >= 1 && is.source_in >= 0);
            prop_assert!(is_nearest(old, was.start, new, is.start));
            prop_assert!(is_nearest(old, was.end(), new, is.end()));
            // Picture and sound both depend on this, so neither moves against the other.
            prop_assert!(is_nearest(old, was.start - was.source_in, new, is.start - is.source_in));
            // It is held only as long as needed, and every frame has a picture.
            let asset = s.project().assets.iter().find(|a| a.id == is.asset).unwrap();
            let usable = i64::try_from(new.usable_length(asset.duration_us)).unwrap();
            prop_assert_eq!(is.hold, if old == new { 0 } else { (is.source_in + is.length - usable).max(0) });
            for frame in is.start..is.end() {
                picture(&s, frame);
            }
        }
        for (was, is) in before.windows(2).zip(after.windows(2)) {
            prop_assert!(is[0].end() <= is[1].start);
            if was[0].end() == was[1].start {
                prop_assert_eq!(is[0].end(), is[1].start, "a new gap");
            }
        }

        let (bytes, changed) = (s.to_json().unwrap(), old != new);
        prop_assert_eq!(Session::open(&bytes).unwrap().to_json().unwrap(), bytes.clone());
        if changed {
            s.undo().unwrap();
            prop_assert_eq!(json(&s), text);
            s.redo().unwrap();
            prop_assert_eq!(s.to_json().unwrap(), bytes);
        }
    }

    #[test]
    fn a_faster_rate_and_back_changes_nothing(a in any_rate(), b in any_rate(), parts in parts()) {
        let (fast, slow) = if a.usable_length(1_000_000_000) > b.usable_length(1_000_000_000) { (a, b) } else { (b, a) };
        let mut s = project_of(slow, &parts);
        let before = json(&s);
        set_rate(&mut s, of(fast)).unwrap();
        set_rate(&mut s, of(slow)).unwrap();
        prop_assert_eq!(json(&s), before);
    }

    /// Both halves of a split must go on exactly where the other one stopped.
    #[test]
    fn a_split_stays_seamless(
        old in any_rate(), new in any_rate(), parts in parts(),
        which in any::<prop::sample::Index>(), at in any::<prop::sample::Index>(),
    ) {
        let mut whole = project_of(old, &parts);
        let clip = clips(&whole)[which.index(parts.len())].clone();
        prop_assume!(clip.length > 1);
        let at = clip.start + 1 + i64::try_from(at.index(usize::try_from(clip.length - 1).unwrap())).unwrap();
        let mut split = Session::open(&whole.to_json().unwrap()).unwrap();
        for (asset, part) in whole.project().assets.iter().zip(&parts) {
            split.attach_index(asset.id, video(part.duration_us).1).unwrap();
        }
        split.apply(&Command::Split { clip: clip.id, at }).unwrap();
        // A very short half can have no frame left.
        prop_assume!(set_rate(&mut split, of(new)).is_ok());
        set_rate(&mut whole, of(new)).unwrap();

        prop_assert_eq!(split.length(), whole.length());
        let end = whole.length();
        prop_assert_eq!(heard(&audio(&split, 0, end)), heard(&audio(&whole, 0, end)));
        for frame in 0..end {
            let track = only_track(&whole);
            prop_assert_eq!(split.resolve_video(track, frame), whole.resolve_video(track, frame));
        }
    }
}
