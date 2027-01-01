// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md sections 4.3, 5 and 6: what the timeline asks while fingers are on it.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{NTSC_30, import, insert, json, media, new_session, only_track};
use proptest::prelude::*;
use salep_core::{
    AssetId, ClipId, Command, Error, Grip, MAX_FRAME, Session, Span, Thumbnail, Timebase, TrackId,
    VideoFrame,
};

/// Clips at 10..30, 50..70 and 90..100 from a 100-frame source at 25 fps.
fn three_clips() -> (Session, [ClipId; 3]) {
    let mut s = new_session((25, 1));
    let asset = import(&mut s, 100);
    let a = insert(&mut s, asset, 10, 20, 5);
    let b = insert(&mut s, asset, 50, 20, 40);
    let c = insert(&mut s, asset, 90, 10, 0);
    (s, [a, b, c])
}

fn span(start: i64, length: i64, source_in: i64) -> Span {
    Span {
        start,
        length,
        source_in,
    }
}

fn command(clip: ClipId, grip: Grip, to: i64) -> Command {
    match grip {
        Grip::Clip => Command::MoveClip { clip, start: to },
        Grip::Start => Command::TrimStart { clip, to },
        Grip::End => Command::TrimEnd { clip, to },
    }
}

#[test]
fn a_moved_clip_lands_where_it_fits() {
    let (s, [a, b, c]) = three_clips();
    let land = |clip, frame, threshold| s.drag(clip, Grip::Clip, frame, None, threshold).unwrap();

    // Free space is used as it is.
    assert_eq!(land(b, 65, 0), (65, span(65, 20, 40)));
    // 50 to 70 is taken by another clip. The nearest free starts are 30 and 70.
    assert_eq!(land(a, 45, 0).0, 30);
    assert_eq!(land(a, 55, 0).0, 70);
    // Exactly between the two, the earlier one wins.
    assert_eq!(land(a, 50, 0).0, 30);
    // Ten frames fit before the first clip, twenty do not.
    assert_eq!(land(c, 3, 0).0, 0);
    assert_eq!(land(b, 3, 0).0, 30);
    // Nothing is before the start, and there is always room at the end.
    assert_eq!(land(c, -500, 0).0, 0);
    assert_eq!(land(a, 5_000, 0).0, 5_000);
}

#[test]
fn a_dragged_edge_stops_at_its_limits() {
    let (s, [a, b, _]) = three_clips();
    let land = |clip, grip, frame| s.drag(clip, grip, frame, None, 0).unwrap();

    assert_eq!(land(a, Grip::Start, 12), (12, span(12, 18, 7)));
    assert_eq!(land(a, Grip::End, 25), (25, span(10, 15, 5)));
    // Five frames of the source come before the clip.
    assert_eq!(land(a, Grip::Start, -50), (5, span(5, 25, 0)));
    // One frame always stays.
    assert_eq!(land(a, Grip::Start, 80), (29, span(29, 1, 24)));
    assert_eq!(land(a, Grip::End, -9), (11, span(10, 1, 5)));
    // The next clip is in the way.
    assert_eq!(land(a, Grip::End, 300), (50, span(10, 40, 5)));
    // The clip before is in the way, although there is more source.
    assert_eq!(land(b, Grip::Start, 0), (30, span(30, 40, 20)));
    // The source ends at 110, but the next clip starts at 90.
    assert_eq!(land(b, Grip::End, 300).0, 90);

    let mut s = new_session((25, 1));
    let asset = import(&mut s, 30);
    let only = insert(&mut s, asset, 100, 10, 5);
    assert_eq!(s.drag(only, Grip::End, 500, None, 0).unwrap().0, 125);
    assert_eq!(s.drag(only, Grip::Start, 0, None, 0).unwrap().0, 95);
}

#[test]
fn drags_snap_only_to_places_they_can_reach() {
    let (s, [a, b, c]) = three_clips();
    let land = |clip, grip, frame, playhead| s.drag(clip, grip, frame, playhead, 4).unwrap().0;

    assert_eq!(land(a, Grip::Clip, 33, None), 30);
    assert_eq!(land(a, Grip::Clip, 112, Some(110)), 110);
    // The end snaps too: 20 frames that end at 87 land on the clip at 90.
    assert_eq!(land(a, Grip::Clip, 73, None), 70);
    assert_eq!(land(b, Grip::Start, 47, Some(45)), 45);
    assert_eq!(land(b, Grip::End, 87, None), 90);
    // Frame 50 is where the clip itself is, and it has no other target near.
    assert_eq!(land(b, Grip::Clip, 52, None), 52);
    // The playhead is near, but inside another clip.
    assert_eq!(land(c, Grip::Clip, 28, Some(27)), 30);
    // The playhead is near, but past the last frame that can stay.
    assert_eq!(land(a, Grip::Start, 28, Some(31)), 28);

    assert_eq!(
        s.drag(ClipId(99), Grip::Clip, 0, None, 0),
        Err(Error::UnknownClip(ClipId(99)))
    );
    for (frame, playhead, threshold) in [
        (i64::MAX, None, 0),
        (i64::MIN, None, 0),
        (0, Some(-1), 0),
        (0, None, -1),
    ] {
        assert_eq!(
            s.drag(a, Grip::Clip, frame, playhead, threshold),
            Err(Error::FrameOutOfRange)
        );
    }
}

#[test]
fn a_new_clip_fills_the_gap_or_goes_to_the_end() {
    let (mut s, _) = three_clips();
    let track = only_track(&s);
    let asset = s.project().assets[0].id;
    let short = import(&mut s, 7);
    let place = |asset, frame| s.place(track, asset, frame).unwrap();

    // The whole video does not fit, so it stops at the next clip.
    assert_eq!(place(asset, 30), span(30, 20, 0));
    assert_eq!(place(asset, 34), span(34, 16, 0));
    assert_eq!(place(short, 34), span(34, 7, 0));
    assert_eq!(place(short, 0), span(0, 7, 0));
    // There is no gap here.
    assert_eq!(place(asset, 10), span(100, 100, 0));
    assert_eq!(place(asset, 69), span(100, 100, 0));
    // Past the end, it still leaves no gap.
    assert_eq!(place(short, 400), span(100, 7, 0));

    assert_eq!(
        s.place(TrackId(77), asset, 0),
        Err(Error::UnknownTrack(TrackId(77)))
    );
    assert_eq!(
        s.place(track, AssetId(77), 0),
        Err(Error::UnknownAsset(AssetId(77)))
    );
    assert_eq!(s.place(track, asset, -1), Err(Error::FrameOutOfRange));
}

fn strip(s: &Session, asset: AssetId, clip: Span, from: i64, to: i64, step: i64) -> Vec<Thumbnail> {
    let mut out = vec![];
    s.filmstrip(asset, clip, from, to, step, &mut out).unwrap();
    out
}

#[test]
fn thumbnails_are_a_power_of_two_apart() {
    let (s, _) = three_clips();
    let asset = s.project().assets[0].id;
    let clip = span(10, 20, 5);
    let frames = |from, to, step| -> Vec<(i64, i64, i64)> {
        strip(&s, asset, clip, from, to, step)
            .iter()
            .map(|t| (t.start, t.end, t.source_frame))
            .collect()
    };

    // One for every frame.
    assert_eq!(frames(12, 15, 1), [(12, 13, 7), (13, 14, 8), (14, 15, 9)]);
    // Five frames are needed, so they are eight apart, at source frames 8, 16 and 24. The
    // first one starts with the clip, so it shows nothing that was trimmed away.
    assert_eq!(
        frames(0, 1_000, 5),
        [(10, 13, 5), (13, 21, 8), (21, 29, 16), (29, 30, 24)]
    );
    assert_eq!(frames(0, 1_000, 8), frames(0, 1_000, 5));
    // Only what is in view, including what is partly in view.
    assert_eq!(frames(14, 22, 8), [(13, 21, 8), (21, 29, 16)]);
    assert_eq!(frames(0, 10, 1), []);
    assert_eq!(frames(30, 50, 1), []);
    // Zooming out keeps every other thumbnail.
    let fine: Vec<i64> = frames(0, 99, 4).iter().map(|f| f.2).collect();
    assert_eq!(fine, [5, 8, 12, 16, 20, 24]);

    let first = strip(&s, asset, clip, 13, 14, 1)[0];
    assert_eq!(first.source_us, 8 * 40_000);

    let mut out = vec![];
    for (clip, from, to, step) in [
        (clip, -1, 5, 1),
        (clip, 0, MAX_FRAME + 1, 1),
        (clip, 0, 5, 0),
        (clip, 0, 5, MAX_FRAME + 1),
        (span(-1, 5, 0), 0, 5, 1),
        (span(0, -5, 0), 0, 5, 1),
        (span(0, 5, -1), 0, 5, 1),
        // More thumbnails than any screen can show.
        (span(0, MAX_FRAME, 0), 0, MAX_FRAME, 1),
    ] {
        assert_eq!(
            s.filmstrip(asset, clip, from, to, step, &mut out),
            Err(Error::FrameOutOfRange),
            "{clip:?} {from} {to} {step}"
        );
    }
    assert_eq!(
        s.filmstrip(AssetId(9), clip, 0, 5, 1, &mut out),
        Err(Error::UnknownAsset(AssetId(9)))
    );
}

#[test]
fn a_video_without_its_times_has_no_thumbnails() {
    let (s, _) = three_clips();
    let asset = s.project().assets[0].id;
    let opened = Session::open(json(&s).as_bytes()).unwrap();
    assert_eq!(strip(&opened, asset, span(10, 20, 5), 0, 50, 1), []);
}

#[test]
fn ruler_marks_are_round() {
    let step = |rate: (u32, u32), at_least| {
        let timebase = Timebase::new(rate.0, rate.1).unwrap();
        timebase.ruler_step(at_least).unwrap()
    };
    // Parts of a second always add up to a whole one.
    for (at_least, wanted) in [
        (1, 1),
        (2, 2),
        (4, 5),
        (7, 10),
        (11, 15),
        (16, 30),
        (30, 30),
    ] {
        assert_eq!(step(NTSC_30, at_least), wanted);
    }
    for (at_least, wanted) in [(5, 6), (9, 12), (13, 24), (25, 48)] {
        assert_eq!(step((24, 1), at_least), wanted);
    }
    assert_eq!(step((25, 1), 2), 5);
    // Seconds, minutes, hours.
    for (seconds, wanted) in [
        (3, 5),
        (6, 10),
        (11, 15),
        (16, 30),
        (31, 60),
        (61, 120),
        (121, 300),
        (601, 900),
        (901, 1800),
        (1801, 3600),
        (3601, 7200),
        (7201, 14_400),
    ] {
        assert_eq!(step((60, 1), seconds * 60), wanted * 60, "{seconds} s");
    }
    for bad in [0, -1, MAX_FRAME + 1] {
        assert_eq!(
            Timebase::ALL[0].ruler_step(bad),
            Err(Error::FrameOutOfRange)
        );
    }
    assert!(Timebase::ALL[7].ruler_step(MAX_FRAME).unwrap() >= MAX_FRAME);
}

/// A track of clips and gaps, made of (gap before, length, source in).
fn track() -> impl Strategy<Value = Vec<(i64, i64, i64)>> {
    prop::collection::vec((0i64..25, 1i64..30, 0i64..30), 1..7)
}

fn session(track: &[(i64, i64, i64)]) -> Session {
    let mut s = new_session((25, 1));
    let asset = import(&mut s, 60);
    let mut at = 0;
    for (gap, length, source_in) in track {
        insert(&mut s, asset, at + gap, *length, *source_in);
        at += gap + length;
    }
    s
}

fn grip() -> impl Strategy<Value = Grip> {
    prop_oneof![Just(Grip::Clip), Just(Grip::Start), Just(Grip::End)]
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(600))]

    /// What is shown while dragging is exactly what letting go does.
    #[test]
    fn a_drag_can_always_be_committed(
        track in track(),
        pick in 0usize..7,
        grip in grip(),
        frame in -40i64..260,
        playhead in prop::option::of(0i64..250),
        threshold in 0i64..12,
    ) {
        let mut s = session(&track);
        let clip = s.project().tracks[0].clips[pick % track.len()].clone();
        let (to, shown) = s.drag(clip.id, grip, frame, playhead, threshold).unwrap();
        s.apply(&command(clip.id, grip, to)).unwrap();
        let after = s.project().tracks[0].clips.iter().find(|c| c.id == clip.id).unwrap();
        prop_assert_eq!(shown, span(after.start, after.length, after.source_in));
        // Letting go is one step, or none if nothing changed.
        if *after != clip {
            s.undo().unwrap();
            let clips = &s.project().tracks[0].clips;
            prop_assert_eq!(clips.iter().find(|c| c.id == clip.id), Some(&clip));
        }
    }

    /// Without snapping, no place that is allowed is nearer to the finger.
    #[test]
    fn a_drag_lands_as_near_as_possible(
        track in track(),
        pick in 0usize..7,
        grip in grip(),
        frame in -40i64..260,
    ) {
        let s = session(&track);
        let clip = s.project().tracks[0].clips[pick % track.len()].id;
        let (to, _) = s.drag(clip, grip, frame, None, 0).unwrap();
        let bytes = s.to_json().unwrap();
        for nearer in (frame - (to - frame).abs() + 1)..(frame + (to - frame).abs()) {
            let mut copy = Session::open(&bytes).unwrap();
            prop_assert!(copy.apply(&command(clip, grip, nearer)).is_err(), "{} is free", nearer);
        }
    }

    /// Everywhere on a track, a new clip can go where `place` says.
    #[test]
    fn a_placed_clip_always_fits(track in track(), frame in 0i64..300) {
        let mut s = session(&track);
        let (track, asset) = (only_track(&s), s.project().assets[0].id);
        let Span { start, length, source_in } = s.place(track, asset, frame).unwrap();
        s.apply(&Command::InsertClip { track, asset, start, length, source_in }).unwrap();
    }

    /// The filmstrip shows the frames that the preview shows, without holes or overlaps.
    #[test]
    fn thumbnails_match_the_preview(
        rate in 0usize..8,
        source in 0usize..8,
        start in 0i64..50,
        trim in 0i64..20,
        length in 1i64..60,
        from in 0i64..120,
        view in 1i64..120,
        at_least in 1i64..40,
    ) {
        let of = |t: Timebase| (t.num(), t.den());
        let mut s = new_session(of(Timebase::ALL[rate]));
        let (new, table) = media(of(Timebase::ALL[source]), 300);
        let asset = s.add_asset(new, table, None).unwrap();
        insert(&mut s, asset, start, length, trim);
        let (clip, to) = (span(start, length, trim), from + view);
        let thumbnails = strip(&s, asset, clip, from, to, at_least);

        let mut next = None;
        for t in &thumbnails {
            let VideoFrame::Picture { source_frame, source_us, .. } =
                s.resolve_video(only_track(&s), t.start).unwrap()
            else {
                panic!("no picture at {}", t.start)
            };
            prop_assert_eq!((t.source_frame, t.source_us), (source_frame, source_us));
            prop_assert!(t.end > t.start && t.end - t.start <= at_least.unsigned_abs().next_power_of_two().cast_signed());
            prop_assert!(next.is_none_or(|n| n == t.start));
            next = Some(t.end);
        }
        // Together they cover everything in view.
        let (first, last) = (from.max(start), to.min(start + length));
        if first < last {
            prop_assert!(thumbnails[0].start <= first && next.unwrap() >= last);
        } else {
            prop_assert!(thumbnails.is_empty());
        }
    }
}
