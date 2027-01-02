// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md section 3.2: pictures that are turned.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{json, media, new_session};
use proptest::prelude::*;
use salep_core::{
    Angle, ClipId, Command, Error, FitMode, Gesture, Moved, Placement, Session, TrackId, Turn,
    VideoFrame, turn,
};

const ONE: i64 = 1 << 30;
const PX: i64 = 256;
const MILLION: i64 = 1_000_000;

fn at(degrees: i32) -> (i64, i64) {
    let Turn { sin, cos } = turn(Angle(degrees * 1_000));
    (sin, cos)
}

#[test]
fn quarter_turns_are_exact() {
    for turns in [-3, -1, 0, 1, 7] {
        assert_eq!(at(turns * 360), (0, ONE));
        assert_eq!(at(turns * 360 + 90), (ONE, 0));
        assert_eq!(at(turns * 360 + 180), (0, -ONE));
        assert_eq!(at(turns * 360 + 270), (-ONE, 0));
    }
}

/// Worked out with 50 digits by another program.
#[test]
fn sine_and_cosine_are_right_to_the_last_digit() {
    for (angle, sin, cos) in [
        (1, 18_740, 1_073_741_824),
        (1_000, 18_739_379, 1_073_578_288),
        (10_000, 186_453_311, 1_057_429_273),
        (30_000, 536_870_912, 929_887_697),
        (44_999, 759_236_873, 759_263_376),
        (45_000, 759_250_125, 759_250_125),
        (60_000, 929_887_697, 536_870_912),
        (89_999, 1_073_741_824, 18_740),
        (123_456, 895_832_933, -591_950_050),
    ] {
        assert_eq!(turn(Angle(angle)), Turn { sin, cos }, "{angle}");
        assert_eq!(turn(Angle(-angle)), Turn { sin: -sin, cos }, "-{angle}");
    }
}

fn angled(angle: i32) -> Placement {
    Placement {
        angle,
        ..Placement::default()
    }
}

/// A video below and one above it, both as large as the canvas.
fn two_videos() -> (Session, TrackId, TrackId, ClipId) {
    let mut s = new_session((25, 1));
    let (video, times) = media((25, 1), 100);
    let main = s.project().tracks[0].id;
    let asset = s.add_asset(video, times, Some((main, 0))).unwrap();
    s.apply(&Command::AddToLayer { asset, start: 0 }).unwrap();
    let upper = &s.project().tracks[1];
    let (upper, clip) = (upper.id, upper.clips[0].id);
    (s, main, upper, clip)
}

fn place(s: &mut Session, clip: ClipId, placement: Placement) {
    s.apply(&Command::SetPlacement { clip, placement }).unwrap();
}

#[test]
fn an_angle_has_limits() {
    let (mut s, _, _, clip) = two_videos();
    for angle in [-36_000_000, 36_000_000] {
        place(&mut s, clip, angled(angle));
    }
    for angle in [-36_000_001, 36_000_001] {
        let placement = angled(angle);
        let command = Command::SetPlacement { clip, placement };
        assert_eq!(s.apply(&command), Err(Error::InvalidPlacement));
    }
}

/// v0.1.0 doesn't know angles, so it must not take the file for a damaged one.
#[test]
fn only_a_turned_picture_changes_the_file() {
    let mut s = new_session((25, 1));
    let (video, times) = media((25, 1), 100);
    let main = s.project().tracks[0].id;
    s.add_asset(video, times, Some((main, 0))).unwrap();
    let before = json(&s);
    assert!(before.contains("\"schemaVersion\": 1,") && !before.contains("angle"));

    let clip = s.project().tracks[0].clips[0].id;
    place(&mut s, clip, angled(-1_500));
    let turned = json(&s);
    assert!(turned.contains("\"schemaVersion\": 2,"));
    assert!(
        turned.contains("\"scale\": 1000000,\n            \"angle\": -1500\n"),
        "{turned}"
    );
    assert_eq!(json(&Session::open(turned.as_bytes()).unwrap()), turned);
    place(&mut s, clip, angled(0));
    assert_eq!(json(&s), before);
}

#[test]
fn a_turned_picture_is_resolved() {
    let (mut s, main, upper, clip) = two_videos();
    place(&mut s, clip, angled(30_000));
    let shown = |track| match s.resolve_video(track, 5).unwrap() {
        VideoFrame::Picture {
            rect,
            turn,
            is_soft,
            ..
        } => (rect, turn, is_soft),
        other => panic!("{other:?}"),
    };
    let (rect, upright, is_soft) = shown(main);
    assert_eq!((upright, is_soft), (turn(Angle(0)), false));
    assert_eq!(shown(upper), (rect, turn(Angle(30_000)), true));
}

#[test]
fn a_turned_video_hides_only_what_it_covers() {
    let (mut s, main, upper, clip) = two_videos();
    // The corners of the canvas are 960 and 540 pixels from the middle. At 45 degrees, they are
    // 1060.7 pixels out, and a quarter turn needs 16/9 of the size.
    for (angle, scale, expected) in [
        (180_000, 1_000_000, upper),
        (1_000, 1_000_000, main),
        (45_000, 1_960_000, main),
        (45_000, 1_965_000, upper),
        (-45_000, 1_965_000, upper),
        (90_000, 1_777_000, main),
        (90_000, 1_778_000, upper),
    ] {
        place(
            &mut s,
            clip,
            Placement {
                scale,
                ..angled(angle)
            },
        );
        assert_eq!(s.lowest_visible(5), Ok(expected), "{angle} {scale}");
    }
}

fn moved(s: &Session, clip: ClipId, gesture: Gesture, threshold: i64) -> Moved {
    s.move_picture(clip, 0, gesture, threshold * PX).unwrap()
}

const STILL: Gesture = Gesture {
    dx: 0,
    dy: 0,
    zoom: MILLION,
    turn: 0,
};

#[test]
fn two_fingers_turn_a_picture() {
    let (mut s, _, _, clip) = two_videos();
    place(&mut s, clip, angled(10_000));
    let by = |turn, threshold| moved(&s, clip, Gesture { turn, ..STILL }, threshold);
    let result = by(-20_500, 0);
    assert_eq!(result.placement, angled(-10_500));
    assert_eq!(result.turn, turn(Angle(-10_500)));
    assert_eq!(by(i64::from(i32::MAX), 0).placement.angle, 36_000_000);
    assert_eq!(by(i64::MIN, 0).placement.angle, -36_000_000);
}

#[test]
fn an_angle_snaps_to_every_eighth_of_a_turn() {
    let (mut s, _, _, clip) = two_videos();
    place(&mut s, clip, angled(10_000));
    let angle = |turn, threshold| {
        moved(&s, clip, Gesture { turn, ..STILL }, threshold)
            .placement
            .angle
    };
    assert_eq!(angle(32_000, 8), 45_000);
    assert_eq!(angle(-7_000, 8), 0);
    assert_eq!(angle(-143_000, 8), -135_000);
    assert_eq!(angle(20_000, 8), 30_000);
    assert_eq!(angle(-8_000, 0), 2_000, "without a threshold nothing snaps");
}

/// Someone who chose 44 degrees and only moves the picture wants to keep them.
#[test]
fn moving_does_not_change_an_angle() {
    let (mut s, _, _, clip) = two_videos();
    place(&mut s, clip, angled(44_000));
    let gesture = Gesture {
        dx: 30 * PX,
        ..STILL
    };
    assert_eq!(moved(&s, clip, gesture, 8).placement.angle, 44_000);
}

#[test]
fn the_outermost_corners_of_a_turned_picture_snap() {
    let (mut s, _, _, clip) = two_videos();
    // A quarter turn makes it 540 pixels wide and 960 high.
    place(
        &mut s,
        clip,
        Placement {
            scale: 500_000,
            ..angled(90_000)
        },
    );
    let result = moved(
        &s,
        clip,
        Gesture {
            dx: -687 * PX,
            dy: 57 * PX,
            ..STILL
        },
        5,
    );
    // The left side is at the left edge, 690 from where it was, and the bottom at the bottom edge.
    assert_eq!(result.placement.offset_x, -359_375);
    assert_eq!(result.placement.offset_y, 55_556);
    assert_eq!((result.guide_x, result.guide_y), (Some(0), Some(1080 * PX)));
}

#[test]
fn guides_show_where_a_picture_snaps() {
    let (mut s, _, _, clip) = two_videos();
    place(
        &mut s,
        clip,
        Placement {
            scale: 500_000,
            ..Placement::default()
        },
    );
    let guides = |dx: i64, dy: i64| {
        let gesture = Gesture {
            dx: dx * PX,
            dy: dy * PX,
            ..STILL
        };
        let Moved {
            guide_x, guide_y, ..
        } = moved(&s, clip, gesture, 5);
        (guide_x, guide_y)
    };
    assert_eq!(guides(3, 40), (Some(960 * PX), None));
    assert_eq!(guides(-478, 100), (Some(0), None));
    assert_eq!(guides(482, -268), (Some(1920 * PX), Some(0)));
    assert_eq!(guides(40, 3), (None, Some(540 * PX)));
    let Moved {
        guide_x, guide_y, ..
    } = moved(&s, clip, STILL, 0);
    assert_eq!(
        (guide_x, guide_y),
        (None, None),
        "nothing snaps without a threshold"
    );
}

/// Typed numbers can put it outside. Touching it must not make it jump back.
#[test]
fn a_picture_beside_the_canvas_does_not_jump_back() {
    let (mut s, _, _, clip) = two_videos();
    place(
        &mut s,
        clip,
        Placement {
            offset_x: 1_200_000,
            offset_y: -900_000,
            ..Placement::default()
        },
    );
    let offsets = |dx: i64| {
        let p = moved(
            &s,
            clip,
            Gesture {
                dx: dx * PX,
                ..STILL
            },
            0,
        )
        .placement;
        (p.offset_x, p.offset_y)
    };
    assert_eq!(offsets(0), (1_200_000, -900_000));
    assert_eq!(offsets(-192), (1_100_000, -900_000));
    assert_eq!(
        offsets(192),
        (1_200_000, -900_000),
        "it gets no further away"
    );
}

proptest! {
    #[test]
    fn a_turn_keeps_its_length(angle in -36_000_000i32..=36_000_000) {
        let Turn { sin, cos } = turn(Angle(angle));
        let (sin, cos) = (i128::from(sin), i128::from(cos));
        prop_assert!((sin * sin + cos * cos - (1 << 60)).abs() <= 1 << 31);
    }

    #[test]
    fn a_quarter_turn_swaps_sine_and_cosine(angle in -35_000_000i32..=35_000_000) {
        let (a, b) = (turn(Angle(angle)), turn(Angle(angle + 90_000)));
        prop_assert_eq!((b.sin, b.cos), (a.cos, -a.sin));
    }

    /// What is hidden would really be invisible: every corner of the canvas is in the picture.
    #[test]
    fn a_hidden_layer_could_not_be_seen(
        angle in -360_000i32..360_000, scale in 500_000u32..3_000_000,
        offset_x in -300_000i32..300_000, offset_y in -300_000i32..300_000,
    ) {
        let (mut s, _, upper, clip) = two_videos();
        place(&mut s, clip, Placement { mode: FitMode::Fit, offset_x, offset_y, scale, angle });
        let VideoFrame::Picture { rect, turn, .. } = s.resolve_video(upper, 5).unwrap() else { panic!() };
        let wide = |n: i64| i128::from(n);
        // Twice the distances from the middle of the picture, seen from the picture.
        let farthest = |x: i64, y: i64| {
            let (x, y) = (wide(2 * x * PX - 2 * rect.x - rect.width), wide(2 * y * PX - 2 * rect.y - rect.height));
            let across = (x * wide(turn.cos) + y * wide(turn.sin)).abs();
            let down = (y * wide(turn.cos) - x * wide(turn.sin)).abs();
            (across - wide(rect.width) * wide(ONE)).max(down - wide(rect.height) * wide(ONE))
        };
        let out = [(0, 0), (1920, 0), (0, 1080), (1920, 1080)].map(|(x, y)| farthest(x, y));
        let is_covered = out.iter().all(|far| *far <= 0);
        prop_assert_eq!(s.lowest_visible(5).unwrap() == upper, is_covered);
    }
}
