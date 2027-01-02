// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md sections 2.4, 4.1 and 4.3: commands, resolving and snapping.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{import, insert, json, media, new_session, only_track};
use salep_core::{
    Canvas, ClipId, Command, Error, FitMode, Placement, Rect, Rotation, Session, VideoFrame,
};

/// (start, length, source in) of every clip.
fn layout(s: &Session) -> Vec<(i64, i64, i64)> {
    s.project().tracks[0]
        .clips
        .iter()
        .map(|c| (c.start, c.length, c.source_in))
        .collect()
}

/// Two clips at 10..30 and 50..70 from a 100-frame source at 25 fps.
fn two_clips() -> (Session, ClipId, ClipId) {
    let mut s = new_session((25, 1));
    let asset = import(&mut s, 100);
    let a = insert(&mut s, asset, 10, 20, 5);
    let b = insert(&mut s, asset, 50, 20, 40);
    (s, a, b)
}

/// The command must fail with `error` and change nothing at all.
fn rejected(s: &mut Session, command: Command, error: Error) {
    let (before, revision, undo) = (json(s), s.revision(), s.can_undo());
    assert_eq!(s.apply(&command), Err(error), "{command:?}");
    assert_eq!(
        (json(s), s.revision(), s.can_undo()),
        (before, revision, undo)
    );
}

#[test]
fn insert_keeps_clips_sorted() {
    let (mut s, ..) = two_clips();
    let asset = s.project().assets[0].id;
    insert(&mut s, asset, 0, 10, 0);
    insert(&mut s, asset, 30, 20, 0);
    assert_eq!(
        layout(&s),
        [(0, 10, 0), (10, 20, 5), (30, 20, 0), (50, 20, 40)]
    );
    assert_eq!(s.length(), 70);
}

#[test]
fn insert_rejects_bad_ranges() {
    let (mut s, a, b) = two_clips();
    let (track, asset) = (only_track(&s), s.project().assets[0].id);
    let new = |start, length, source_in| Command::InsertClip {
        track,
        asset,
        start,
        length,
        source_in,
    };
    rejected(&mut s, new(29, 5, 0), Error::Overlap(a));
    rejected(&mut s, new(45, 6, 0), Error::Overlap(b));
    rejected(&mut s, new(0, 80, 0), Error::Overlap(a));
    rejected(&mut s, new(80, 0, 0), Error::EmptyClip);
    rejected(&mut s, new(80, -3, 0), Error::EmptyClip);
    rejected(&mut s, new(-1, 5, 0), Error::FrameOutOfRange);
    rejected(&mut s, new(80, 5, -1), Error::SourceOutOfRange);
    rejected(&mut s, new(80, 5, 96), Error::SourceOutOfRange);
    rejected(&mut s, new(i64::MAX, 5, 0), Error::FrameOutOfRange);
    rejected(&mut s, new(80, i64::MAX, i64::MAX), Error::FrameOutOfRange);
    s.apply(&new(80, 5, 95)).unwrap();
}

#[test]
fn move_changes_only_the_start() {
    let (mut s, a, b) = two_clips();
    s.apply(&Command::MoveClip { clip: a, start: 70 }).unwrap();
    assert_eq!(layout(&s), [(50, 20, 40), (70, 20, 5)]);
    rejected(
        &mut s,
        Command::MoveClip { clip: a, start: 69 },
        Error::Overlap(b),
    );
    rejected(
        &mut s,
        Command::MoveClip { clip: a, start: -1 },
        Error::FrameOutOfRange,
    );
}

#[test]
fn trims_move_one_edge() {
    let (mut s, a, b) = two_clips();
    s.apply(&Command::TrimStart { clip: a, to: 12 }).unwrap();
    s.apply(&Command::TrimEnd { clip: a, to: 25 }).unwrap();
    assert_eq!(layout(&s)[0], (12, 13, 7));
    // Trims can also reveal more of the source.
    s.apply(&Command::TrimStart { clip: a, to: 5 }).unwrap();
    s.apply(&Command::TrimEnd { clip: a, to: 50 }).unwrap();
    assert_eq!(layout(&s)[0], (5, 45, 0));

    rejected(
        &mut s,
        Command::TrimStart { clip: a, to: 4 },
        Error::SourceOutOfRange,
    );
    rejected(
        &mut s,
        Command::TrimStart { clip: a, to: 50 },
        Error::EmptyClip,
    );
    rejected(
        &mut s,
        Command::TrimEnd { clip: a, to: 5 },
        Error::EmptyClip,
    );
    rejected(
        &mut s,
        Command::TrimEnd { clip: a, to: 51 },
        Error::Overlap(b),
    );
    rejected(
        &mut s,
        Command::TrimEnd { clip: b, to: 111 },
        Error::SourceOutOfRange,
    );
    rejected(
        &mut s,
        Command::TrimEnd {
            clip: b,
            to: i64::MAX,
        },
        Error::FrameOutOfRange,
    );
    s.apply(&Command::TrimEnd { clip: b, to: 110 }).unwrap();
}

#[test]
fn split_keeps_the_picture_and_the_placement() {
    let (mut s, a, _) = two_clips();
    let fill = Placement {
        mode: FitMode::Fill,
        ..Placement::default()
    };
    s.apply(&Command::SetPlacement {
        clip: a,
        placement: fill,
    })
    .unwrap();
    for at in [10, 30, 9, 31] {
        rejected(
            &mut s,
            Command::Split { clip: a, at },
            Error::SplitOutsideClip,
        );
    }
    s.apply(&Command::Split { clip: a, at: 17 }).unwrap();
    assert_eq!(layout(&s), [(10, 7, 5), (17, 13, 12), (50, 20, 40)]);
    let clips = &s.project().tracks[0].clips;
    assert_eq!(clips[0].id, a);
    assert_ne!(clips[1].id, a);
    assert_eq!((&clips[0].placement, &clips[1].placement), (&fill, &fill));
}

#[test]
fn delete_leaves_a_gap_and_ripple_closes_it() {
    let (mut s, a, b) = two_clips();
    s.apply(&Command::DeleteClip { clip: a }).unwrap();
    assert_eq!(layout(&s), [(50, 20, 40)]);
    rejected(
        &mut s,
        Command::DeleteClip { clip: a },
        Error::UnknownClip(a),
    );

    let (mut s, a, _) = two_clips();
    s.apply(&Command::RippleDelete { clip: a }).unwrap();
    // The 20 frames before the clip that follows stay a gap of 20 frames.
    assert_eq!(layout(&s), [(30, 20, 40)]);

    let (mut s, ..) = two_clips();
    s.apply(&Command::RippleDelete { clip: b }).unwrap();
    assert_eq!(layout(&s), [(10, 20, 5)]);
}

#[test]
fn a_canvas_change_touches_no_clips() {
    let (mut s, ..) = two_clips();
    let before = s.project().tracks.clone();
    s.apply(&Command::SetCanvas {
        width: 1080,
        height: 1920,
    })
    .unwrap();
    assert_eq!(
        s.project().canvas,
        Canvas {
            width: 1080,
            height: 1920
        }
    );
    assert_eq!(s.project().tracks, before);
    for (width, height) in [
        (1081, 1920),
        (1080, 1919),
        (0, 1080),
        (14, 1080),
        (16_386, 1080),
    ] {
        rejected(
            &mut s,
            Command::SetCanvas { width, height },
            Error::InvalidCanvas,
        );
    }
}

#[test]
fn placement_has_limits() {
    let (mut s, a, _) = two_clips();
    let base = Placement::default();
    for placement in [
        Placement { scale: 999, ..base },
        Placement {
            scale: 100_000_001,
            ..base
        },
        Placement {
            offset_x: 10_000_001,
            ..base
        },
        Placement {
            offset_y: -10_000_001,
            ..base
        },
        Placement {
            offset_y: i32::MIN,
            ..base
        },
    ] {
        rejected(
            &mut s,
            Command::SetPlacement { clip: a, placement },
            Error::InvalidPlacement,
        );
    }
}

#[test]
fn media_is_checked_on_import() {
    let mut s = new_session((25, 1));
    let (good, table) = media((25, 1), 10);
    let before = json(&s);

    let mut bad = |change: fn(&mut salep_core::NewAsset), table: Vec<i64>| {
        let mut asset = good.clone();
        change(&mut asset);
        let error = s.add_asset(asset, table, None).unwrap_err();
        assert_eq!(json(&s), before);
        error
    };
    assert!(matches!(
        bad(|a| a.width = 0, table.clone()),
        Error::InvalidAsset(_)
    ));
    assert!(matches!(
        bad(|a| a.height = 70_000, table.clone()),
        Error::InvalidAsset(_)
    ));
    assert!(matches!(
        bad(|a| a.uri.clear(), table.clone()),
        Error::InvalidAsset(_)
    ));
    // The last frame starts at 360000 us.
    assert!(matches!(
        bad(|a| a.duration_us = 360_000, table.clone()),
        Error::InvalidAsset(_)
    ));
    assert!(matches!(
        bad(|a| a.duration_us = i64::MAX, table.clone()),
        Error::InvalidAsset(_)
    ));
    assert!(matches!(bad(|_| (), vec![]), Error::InvalidTimestamps(_)));
    assert!(matches!(
        bad(|_| (), vec![0, 40, 40]),
        Error::InvalidTimestamps(_)
    ));
    assert!(matches!(
        bad(|_| (), vec![i64::MIN, i64::MAX]),
        Error::InvalidTimestamps(_)
    ));
    // 3/7 of a frame at 25 fps is 17142.86 us.
    assert_eq!(
        bad(|a| a.duration_us = 17_142, vec![0]),
        Error::AssetTooShort
    );
}

#[test]
fn decode_order_and_a_late_start_are_normalised() {
    let mut s = new_session((25, 1));
    let (asset, _) = media((25, 1), 4);
    // B-frames: decode order differs from display order, and the video starts at 7 ms.
    let id = s
        .add_asset(asset, vec![7_000, 127_000, 47_000, 87_000], None)
        .unwrap();
    assert_eq!(s.project().assets[0].origin_us, 7_000);
    assert_eq!(s.project().assets[0].frame_count, 4);
    insert(&mut s, id, 0, 4, 0);
    for (frame, file_us) in [(0, 7_000), (1, 47_000), (2, 87_000), (3, 127_000)] {
        let VideoFrame::Picture {
            source_frame,
            source_us,
            ..
        } = s.resolve_video(only_track(&s), frame).unwrap()
        else {
            panic!("no picture at {frame}")
        };
        assert_eq!((source_frame, source_us), (frame, file_us));
    }
}

#[test]
fn resolve_video_reports_pictures_and_gaps() {
    let mut s = new_session((25, 1));
    let (mut portrait, table) = media((25, 1), 100);
    portrait.rotation = 90;
    let asset = s.add_asset(portrait, table, None).unwrap();
    insert(&mut s, asset, 10, 20, 5);
    s.apply(&Command::SetCanvas {
        width: 1080,
        height: 1920,
    })
    .unwrap();
    let track = only_track(&s);

    assert_eq!(
        s.resolve_video(track, 9).unwrap(),
        VideoFrame::Gap { output_us: 360_000 }
    );
    assert_eq!(
        s.resolve_video(track, 30).unwrap(),
        VideoFrame::Gap {
            output_us: 1_200_000
        }
    );
    assert_eq!(
        s.resolve_video(track, 12).unwrap(),
        VideoFrame::Picture {
            asset,
            source_frame: 7,
            source_us: 280_000,
            rect: Rect {
                x: 0,
                y: 0,
                width: 1080 * 256,
                height: 1920 * 256
            },
            rotation: Rotation::Quarter,
            turn: salep_core::turn(salep_core::Angle(0)),
            is_soft: false,
            output_us: 480_000,
        }
    );
    assert_eq!(s.resolve_video(track, -1), Err(Error::FrameOutOfRange));
    assert_eq!(
        s.resolve_video(track, i64::MAX),
        Err(Error::FrameOutOfRange)
    );
}

#[test]
fn a_command_that_changes_nothing_adds_no_undo_step() {
    let (mut s, a, _) = two_clips();
    s.undo().unwrap();
    s.redo().unwrap();
    s.undo().unwrap();
    let revision = s.revision();
    s.apply(&Command::MoveClip { clip: a, start: 10 }).unwrap();
    assert_eq!(s.revision(), revision);
    assert!(s.can_redo());
}

#[test]
fn snapping() {
    // Edges at 10, 30, 50, 70.
    let (s, a, _) = two_clips();
    let snap = |frame, length, playhead, threshold, exclude| {
        s.snap(frame, length, playhead, threshold, exclude).unwrap()
    };
    // A single point.
    assert_eq!(snap(33, 0, None, 3, None), 30);
    assert_eq!(snap(34, 0, None, 3, None), 34);
    assert_eq!(snap(2, 0, None, 3, None), 0);
    assert_eq!(snap(41, 0, Some(42), 3, None), 42);
    assert_eq!(snap(41, 0, None, 3, None), 41);
    // Both 30 and 50 are close enough: the nearer one wins, even though it is later.
    assert_eq!(snap(45, 0, None, 20, None), 50);
    // Halfway between 30 and 50: the earlier frame wins.
    assert_eq!(snap(40, 0, None, 10, None), 30);
    // A whole clip: its end (at 48) is nearest to 50.
    assert_eq!(snap(28, 20, None, 5, Some(a)), 30);
    // Its start at 72 is 2 from 70; its end at 92 is near nothing.
    assert_eq!(snap(72, 20, None, 5, Some(a)), 70);
    // The dragged clip's own edges are ignored.
    assert_eq!(snap(12, 20, None, 3, Some(a)), 12);
    assert_eq!(snap(12, 20, None, 3, None), 10);
    // A drag past the start of the timeline stops at 0.
    assert_eq!(snap(-40, 20, None, 3, Some(a)), 0);
    // The end would snap to 10, but that puts the start before 0.
    assert_eq!(snap(4, 15, None, 9, Some(a)), 0);
    assert_eq!(s.snap(0, -1, None, 3, None), Err(Error::FrameOutOfRange));
    assert_eq!(s.snap(0, 0, None, -1, None), Err(Error::FrameOutOfRange));
    assert_eq!(
        s.snap(i64::MAX, 1, None, 1, None),
        Err(Error::FrameOutOfRange)
    );
}
