// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md sections 2.1 to 2.4.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{NTSC_30, floor_div, timestamps};
use proptest::prelude::*;
use salep_core::{Error, Timebase, audio_lead};

fn timebase((num, den): (u32, u32)) -> Timebase {
    Timebase::new(num, den).unwrap()
}

fn any_timebase() -> impl Strategy<Value = Timebase> {
    prop::sample::select(Timebase::ALL.to_vec())
}

#[test]
fn only_the_eight_reduced_timebases_exist() {
    let expected = [
        (24_000, 1001),
        (24, 1),
        (25, 1),
        (30_000, 1001),
        (30, 1),
        (50, 1),
        (60_000, 1001),
        (60, 1),
    ];
    assert_eq!(Timebase::ALL.map(|t| (t.num(), t.den())), expected);
    for (num, den) in [(60, 2), (0, 1), (30, 0), (29, 1), (2997, 100), (120, 1)] {
        assert_eq!(
            Timebase::new(num, den),
            Err(Error::InvalidTimebase),
            "{num}/{den}"
        );
    }
}

#[test]
fn negative_frames_round_down_not_towards_zero() {
    // (timebase, frame, samples, microseconds)
    let cases = [
        (NTSC_30, -1, -1602, -33_367),  // exactly -1601.6 and -33366.67
        (NTSC_30, -2, -3204, -66_734),  // exactly -3203.2 and -66733.33
        (NTSC_30, -5, -8008, -166_834), // exactly -8008 and -166833.33
        (NTSC_30, 1, 1601, 33_366),
        ((60_000, 1001), -1, -801, -16_684), // exactly -800.8 and -16683.33
        ((24_000, 1001), -1, -2002, -41_709), // exactly -2002 and -41708.33
        ((25, 1), -1, -1920, -40_000),
        ((60, 1), -1, -800, -16_667),
        ((30, 1), 0, 0, 0),
    ];
    for (rate, frame, samples, us) in cases {
        assert_eq!(
            timebase(rate).samples(frame),
            samples,
            "samples({frame}) at {rate:?}"
        );
        assert_eq!(
            timebase(rate).microseconds(frame),
            us,
            "microseconds({frame}) at {rate:?}"
        );
    }
}

#[test]
fn audio_lead_rounds_down_when_audio_starts_first() {
    assert_eq!(audio_lead(0, 23_000), 1104);
    assert_eq!(audio_lead(0, 10), 0); // 0.48 samples
    assert_eq!(audio_lead(10, 0), -1); // -0.48 samples
    assert_eq!(
        audio_lead(i64::MIN, i64::MAX),
        floor_div((i128::from(u64::MAX)) * 48_000, 1_000_000)
    );
}

#[test]
fn an_hour_at_29_97_has_no_drift() {
    let t = timebase(NTSC_30);
    // 107892 frames are exactly 3599.9964 seconds.
    assert_eq!(t.microseconds(107_892), 3_599_996_400);
    assert_eq!(t.samples(107_892), 172_799_827); // exactly 172799827.2
}

proptest! {
    #[test]
    fn conversions_are_true_floors(t in any_timebase(), n in any::<i64>()) {
        let (num, den, n) = (i128::from(t.num()), i128::from(t.den()), i128::from(n));
        let frame = i64::try_from(n).unwrap();
        for (result, scale) in [(t.samples(frame), 48_000), (t.microseconds(frame), 1_000_000)] {
            let exact = n * den * scale;
            // The defining property of floor: result <= exact / num < result + 1.
            prop_assert!(result * num <= exact && exact < (result + 1) * num);
            prop_assert_eq!(result, floor_div(exact, num));
        }
    }

    #[test]
    fn truncation_would_be_wrong_for_negative_offsets(n in 1i64..10_000_000) {
        let t = timebase(NTSC_30);
        let exact = -i128::from(n) * 1001 * 48_000;
        let truncated = exact / 30_000;
        let expected = if exact % 30_000 == 0 { truncated } else { truncated - 1 };
        prop_assert_eq!(t.samples(-n), expected);
    }

    #[test]
    fn usable_length_counts_sampling_points_before_the_end(t in any_timebase(), us in 0i64..3_000_000) {
        let (num, den) = (i128::from(t.num()), i128::from(t.den()));
        let inside = |k: i128| (7 * k + 3) * den * 1_000_000 < 7 * num * i128::from(us);
        prop_assert_eq!(t.usable_length(us), (0..).take_while(|k| inside(*k)).count() as i128);
    }

    #[test]
    fn a_clip_at_the_project_rate_keeps_every_frame(t in any_timebase(), frames in 1i64..5_000) {
        let us = frames * i64::from(t.den()) * 1_000_000 / i64::from(t.num());
        prop_assert_eq!(t.usable_length(us), i128::from(frames));
    }

    /// Variable frame rate: compare with a plain search over exact fractions.
    #[test]
    fn source_frame_is_the_last_one_at_or_before_three_sevenths(
        t in any_timebase(),
        gaps in prop::collection::vec(1i64..90_000, 0..120),
        k in 0i64..200,
    ) {
        let mut table = vec![0];
        for gap in gaps {
            table.push(table[table.len() - 1] + gap);
        }
        let limit = (7 * i128::from(k) + 3) * i128::from(t.den()) * 1_000_000;
        let expected = table.iter().rposition(|ts| i128::from(*ts) * 7 * i128::from(t.num()) <= limit);
        prop_assert_eq!(t.source_frame(k, &table), expected);
    }
}

#[test]
fn the_sampling_point_is_three_sevenths_into_the_frame() {
    let t = timebase((25, 1));
    assert_eq!(t.source_frame(0, &[0, 17_142]), Some(1)); // the point is 17142.857
    assert_eq!(t.source_frame(0, &[0, 17_143]), Some(0));
    assert_eq!(t.source_frame(0, &[]), None);
    assert_eq!(t.source_frame(-1, &[0]), None);
}

/// 1001 is a multiple of 7, so at 23.976 fps some sampling points are whole microseconds.
/// For frame 3 it is exactly 143000.
#[test]
fn a_sampling_point_exactly_on_a_boundary() {
    let t = timebase((24_000, 1001));
    // A source frame that starts exactly there is shown.
    assert_eq!(t.source_frame(3, &[0, 143_000]), Some(1));
    assert_eq!(t.source_frame(3, &[0, 143_001]), Some(0));
    // Media that ends exactly there has nothing left to show.
    assert_eq!(t.usable_length(143_000), 3);
    assert_eq!(t.usable_length(143_001), 4);
}

#[test]
fn sixty_to_thirty_is_steady() {
    // The middle of a 30 fps frame is exactly on a 60 fps boundary, where rounding
    // decides the winner. Three sevenths is not, so every second frame is used.
    let table = timestamps((60, 1), 6_000);
    let t = timebase((30, 1));
    for k in 0..3_000 {
        assert_eq!(
            t.source_frame(k, &table),
            Some(2 * usize::try_from(k).unwrap()),
            "frame {k}"
        );
    }
}

/// The table in section 2.4: 80 pairs of rates, 3,000 frames each.
#[test]
fn rounded_timestamps_rarely_change_the_frame() {
    const FRAMES: i64 = 3_000;
    let mut sources: Vec<(i128, i128)> = Timebase::ALL
        .iter()
        .map(|t| (t.num().into(), t.den().into()))
        .collect();
    sources.extend([(120, 1), (240, 1)]);

    for t in Timebase::ALL {
        let (pn, pd) = (i128::from(t.num()), i128::from(t.den()));
        for (sn, sd) in &sources {
            let count = i128::from(FRAMES) * pd * sn / (pn * sd) + 5;
            let nearest = |scale: i128, i: i128| (2 * i * sd * scale + sn) / (2 * sn);
            let us: Vec<i64> = (0..count)
                .map(|i| nearest(1_000_000, i).try_into().unwrap())
                .collect();
            let khz90: Vec<i64> = (0..count)
                .map(|i| {
                    (nearest(90_000, i) * 1_000_000 / 90_000)
                        .try_into()
                        .unwrap()
                })
                .collect();

            for (label, table) in [("us", us), ("90 kHz", khz90)] {
                let wrong = (0..FRAMES)
                    .filter(|k| {
                        let ideal = (7 * i128::from(*k) + 3) * pd * sn / (7 * pn * sd);
                        t.source_frame(*k, &table) != Some(usize::try_from(ideal).unwrap())
                    })
                    .count();
                let mixed = (pd == 1) != (*sd == 1);
                let allowed = if mixed { 10 } else { 0 }; // 10 of 3000 is 0.33%
                assert!(
                    wrong <= allowed,
                    "{sn}/{sd} in {pn}/{pd}, {label}: {wrong} wrong"
                );
            }
        }
    }
}

#[test]
fn timecode_counts_whole_frames() {
    let cases = [
        ((25, 1), 0, "00:00:00:00"),
        ((25, 1), 24, "00:00:00:24"),
        ((25, 1), 25, "00:00:01:00"),
        ((24_000, 1001), 24, "00:00:01:00"),
        (NTSC_30, 30 * 3600 + 30 * 61 + 7, "01:01:01:07"),
        ((60_000, 1001), 59, "00:00:00:59"),
        ((60, 1), 60 * 3600 * 100, "100:00:00:00"),
    ];
    for (rate, frame, text) in cases {
        assert_eq!(timebase(rate).timecode(frame).unwrap(), text);
    }
    assert_eq!(timebase((25, 1)).timecode(-1), Err(Error::FrameOutOfRange));
}

#[test]
fn the_clock_changes_frames_exactly_at_their_first_sample() {
    // At 29.97 fps, frame 1 starts at sample 1601.6, which is rounded down.
    let t = timebase(NTSC_30);
    let cases = [
        (0, 0),
        (1600, 0),
        (1601, 1),
        (3202, 1),
        (3203, 2),
        (-1, -1),
        (-1602, -1),
        (-1603, -2),
    ];
    for (sample, frame) in cases {
        assert_eq!(t.frame_at_sample(sample), frame, "sample {sample}");
    }
}

proptest! {
    /// Playback turns frames into samples for the sound and back again for the picture.
    #[test]
    fn a_sample_belongs_to_exactly_one_frame(t in any_timebase(), sample in -(1i64 << 50)..1i64 << 50) {
        let frame = i64::try_from(t.frame_at_sample(sample)).unwrap();
        prop_assert!(t.samples(frame) <= i128::from(sample));
        prop_assert!(t.samples(frame + 1) > i128::from(sample));
    }
}

/// Section 2.6. Both the rate and the position are small enough here to check by hand.
#[test]
fn frames_of_another_rate_become_the_nearest_frame() {
    // (new rate, old rate, old frame, new frame)
    let cases = [
        ((60, 1), (30, 1), 7, 14),
        ((30, 1), (60, 1), 14, 7),
        // Halfway between two frames, the later one wins, also before the start.
        ((30, 1), (60, 1), 1, 1),
        ((30, 1), (60, 1), -1, 0),
        ((30, 1), (60, 1), -3, -1),
        // 100 frames at 24 fps are 104.17 frames at 25 fps.
        ((25, 1), (24, 1), 100, 104),
        ((25, 1), (24, 1), -100, -104),
        // An hour: 107,892.1 frames at 29.97 fps.
        (NTSC_30, (30, 1), 108_000, 107_892),
        ((25, 1), (25, 1), -12_345, -12_345),
    ];
    for (new, old, from, to) in cases {
        assert_eq!(
            timebase(new).frame_from(timebase(old), from),
            to,
            "{old:?} to {new:?}, frame {from}"
        );
    }
}

proptest! {
    #[test]
    fn the_nearest_frame_is_at_most_half_a_frame_away(
        new in any_timebase(), old in any_timebase(), n in -(1i64 << 41)..1i64 << 41,
    ) {
        let there = new.frame_from(old, n);
        // Both times with the same denominator, so nothing is rounded.
        let was = i128::from(n) * i128::from(old.den()) * i128::from(new.num());
        let frame = i128::from(new.den()) * i128::from(old.num());
        let distance = there * frame - was;
        prop_assert!(-frame < 2 * distance && 2 * distance <= frame);
        // A faster rate loses nothing.
        if frame <= i128::from(old.den()) * i128::from(new.num()) {
            let there = i64::try_from(there).unwrap();
            prop_assert_eq!(old.frame_from(new, there), i128::from(n));
        }
    }
}
