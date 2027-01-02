// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md section 2.7: values that change over time.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

use proptest::prelude::*;
use salep_core::{Angle, Curve, Error, Key, Keys, MAX_FRAME, Position, Scale};

const SMOOTH: [i32; 4] = [420, 0, 580, 1000];

fn bezier([x1, y1, x2, y2]: [i32; 4]) -> Curve {
    Curve::bezier(x1, y1, x2, y2).unwrap()
}

/// Turns from one angle to another.
fn turn(from: (i64, i32), to: (i64, i32), curve: Curve) -> Keys<Angle> {
    let key = |(at, value): (i64, i32), curve| Key {
        at,
        value: Angle(value),
        curve,
    };
    Keys::new(vec![key(from, curve), key(to, Curve::Linear)]).unwrap()
}

fn angle(keys: &Keys<Angle>, at: i64) -> i32 {
    keys.value_at(at).unwrap().0
}

#[test]
fn a_value_stays_before_the_first_key_and_after_the_last() {
    let keys = turn((10, 100), (20, 300), Curve::Linear);
    assert_eq!([-5, 9, 10].map(|at| angle(&keys, at)), [100; 3]);
    assert_eq!([20, 21, MAX_FRAME].map(|at| angle(&keys, at)), [300; 3]);
    assert_eq!(Keys::<Angle>::new(Vec::new()).unwrap().value_at(0), None);
}

#[test]
fn a_linear_value_is_exact_and_rounded_to_the_nearest() {
    let keys = turn((0, 0), (3, 10), Curve::Linear);
    assert_eq!([0, 1, 2, 3].map(|at| angle(&keys, at)), [0, 3, 7, 10]);
    let back = turn((0, 0), (3, -10), Curve::Linear);
    assert_eq!([1, 2].map(|at| angle(&back, at)), [-3, -7]);
}

#[test]
fn a_held_value_jumps_at_the_next_key() {
    let keys = turn((0, 5), (10, 90), Curve::Hold);
    assert_eq!([0, 9, 10].map(|at| angle(&keys, at)), [5, 5, 90]);
}

#[test]
fn a_smooth_value_starts_and_ends_slowly() {
    let keys = turn((0, 0), (100, 1_000_000), bezier(SMOOTH));
    // The numbers of `ease-in-out` in CSS, which browsers agree on.
    for (at, expected) in [(25, 129_162), (50, 500_000), (75, 870_838)] {
        let seen = angle(&keys, at);
        assert!((seen - expected).abs() <= 2, "{at}: {seen}");
    }
}

#[test]
fn a_curve_can_overshoot_but_a_value_stays_in_its_range() {
    let overshoot = bezier([340, 1560, 640, 1000]);
    let highest = |keys: &Keys<Angle>| (0..=100).map(|at| angle(keys, at)).max().unwrap();
    assert!(highest(&turn((0, 0), (100, 1_000), overshoot)) > 1_050);
    let limit = 36_000_000;
    assert_eq!(highest(&turn((0, 0), (100, limit), overshoot)), limit);

    let scale = |at, value| Key {
        at,
        value: Scale(value),
        curve: bezier([0, -1000, 0, -1000]),
    };
    let keys = Keys::new(vec![scale(0, 1_000), scale(50, 2_000_000)]).unwrap();
    let lowest = (0..50).map(|at| keys.value_at(at).unwrap().0).min();
    assert_eq!(lowest, Some(1_000), "no picture is smaller than that");
}

#[test]
fn both_sides_of_a_position_follow_one_curve() {
    let key = |at, x, y| Key {
        at,
        value: Position { x, y },
        curve: bezier(SMOOTH),
    };
    let keys = Keys::new(vec![key(0, 0, 0), key(40, 1_000_000, -500_000)]).unwrap();
    for at in 0..=40 {
        let Position { x, y } = keys.value_at(at).unwrap();
        assert!(
            (x + 2 * y).abs() <= 2,
            "{at}: it leaves the line at {x}, {y}"
        );
    }
}

/// Otherwise time could run backwards within a curve, and there would be no single answer.
#[test]
fn a_curve_never_goes_back_in_time() {
    for x in [0, 1, 999, 1000] {
        assert!(Curve::bezier(x, 0, 1000 - x, 1000).is_ok(), "{x}");
    }
    for x in [-1, 1001, i32::MIN, i32::MAX] {
        assert_eq!(Curve::bezier(x, 0, 500, 0), Err(Error::InvalidCurve));
        assert_eq!(Curve::bezier(500, 0, x, 0), Err(Error::InvalidCurve));
    }
}

#[test]
fn an_overshoot_has_limits() {
    for y in [-1000, 2000] {
        assert!(Curve::bezier(0, y, 1000, y).is_ok(), "{y}");
    }
    for y in [-1001, 2001, i32::MIN, i32::MAX] {
        assert_eq!(Curve::bezier(0, y, 1000, 0), Err(Error::InvalidCurve));
        assert_eq!(Curve::bezier(0, 0, 1000, y), Err(Error::InvalidCurve));
    }
}

#[test]
fn keys_are_sorted_and_in_range() {
    let key = |at, value| Key {
        at,
        value: Angle(value),
        curve: Curve::Linear,
    };
    let refused = |keys| assert_eq!(Keys::new(keys), Err(Error::InvalidKeys));
    refused(vec![key(5, 0), key(5, 0)]);
    refused(vec![key(5, 0), key(4, 0)]);
    refused(vec![key(MAX_FRAME + 1, 0)]);
    refused(vec![key(-MAX_FRAME - 1, 0)]);
    refused(vec![key(0, 36_000_001)]);
    assert!(
        Keys::new(vec![
            key(-MAX_FRAME, -36_000_000),
            key(MAX_FRAME, 36_000_000)
        ])
        .is_ok()
    );
    let scale = |value| {
        Keys::new(vec![Key {
            at: 0,
            value: Scale(value),
            curve: Curve::Linear,
        }])
    };
    assert!(scale(1_000).is_ok() && scale(100_000_000).is_ok());
    assert!(scale(999).is_err() && scale(100_000_001).is_err());
    let position = |x, y| {
        let value = Position { x, y };
        Keys::new(vec![Key {
            at: 0,
            value,
            curve: Curve::Linear,
        }])
    };
    assert!(position(10_000_000, -10_000_000).is_ok());
    assert!(position(10_000_001, 0).is_err() && position(0, -10_000_001).is_err());
}

#[test]
fn keys_have_a_fixed_json_form() {
    let json = r#"[{"at":-2,"value":[1,-2],"curve":[420,0,580,1000]},{"at":0,"value":[3,4],"curve":"hold"},{"at":7,"value":[5,6]}]"#;
    let keys: Keys<Position> = serde_json::from_str(json).unwrap();
    assert_eq!(serde_json::to_string(&keys).unwrap(), json);
    assert_eq!(
        serde_json::from_str::<Curve>("\"linear\"").unwrap(),
        Curve::Linear
    );
    assert_eq!(serde_json::to_string(&Curve::Linear).unwrap(), "\"linear\"");

    for damaged in [
        r#"[{"at":0,"value":[1,2],"curve":[-1,0,580,1000]}]"#,
        r#"[{"at":0,"value":[1,2],"curve":[420,0,1001,1000]}]"#,
        r#"[{"at":0,"value":[1,2],"curve":[420,99999,580,1000]}]"#,
        r#"[{"at":0,"value":[1,2],"curve":[420,0,580]}]"#,
        r#"[{"at":0,"value":[1,2],"curve":"bouncy"}]"#,
        r#"[{"at":0.5,"value":[1,2]}]"#,
        r#"[{"at":0,"value":[1]}]"#,
        r#"[{"at":0,"value":[1,2],"other":1}]"#,
        r#"[{"at":1,"value":[1,2]},{"at":0,"value":[1,2]}]"#,
    ] {
        assert!(
            serde_json::from_str::<Keys<Position>>(damaged).is_err(),
            "{damaged}"
        );
    }
}

fn any_curve() -> impl Strategy<Value = Curve> {
    let (x, y) = (0i32..=1000, -1000i32..=2000);
    prop_oneof![
        1 => Just(Curve::Linear),
        1 => Just(Curve::Hold),
        4 => (x.clone(), y.clone(), x, y).prop_map(|(a, b, c, d)| bezier([a, b, c, d])),
    ]
}

const LIMIT: i32 = 36_000_000;

proptest! {
    /// Nothing overflows or leaves its range, however far apart the keys are.
    #[test]
    fn every_curve_starts_and_ends_at_its_keys(
        from in -MAX_FRAME..MAX_FRAME, length in 1..MAX_FRAME, share in 0i64..1_000,
        a in -LIMIT..=LIMIT, b in -LIMIT..=LIMIT, curve in any_curve(),
    ) {
        let to = (from + length).min(MAX_FRAME);
        let keys = turn((from, a), (to, b), curve);
        prop_assert_eq!(angle(&keys, from), a);
        prop_assert_eq!(angle(&keys, to), b);
        let between = angle(&keys, from + (to - from) / 1_000 * share);
        prop_assert!((-LIMIT..=LIMIT).contains(&between));
    }

    /// A curve that doesn't overshoot goes only one way.
    #[test]
    fn a_curve_without_overshoot_never_turns_back(
        x1 in 0i32..=1000, x2 in 0i32..=1000, y1 in 0i32..=1000, y2 in 0i32..=1000,
        length in 1i64..400,
    ) {
        let (low, high) = (y1.min(y2), y1.max(y2));
        let keys = turn((0, 0), (length, 1_000_000), bezier([x1, low, x2, high]));
        let all: Vec<i32> = (0..=length).map(|at| angle(&keys, at)).collect();
        prop_assert!(all.is_sorted(), "{all:?}");
    }

    /// These numbers say that the value keeps up with time.
    #[test]
    fn a_straight_curve_is_linear(x1 in 0i32..=1000, x2 in 0i32..=1000, length in 1i64..400) {
        let curved = turn((0, 0), (length, 1_000_000), bezier([x1, x1, x2, x2]));
        let straight = turn((0, 0), (length, 1_000_000), Curve::Linear);
        for at in 0..=length {
            prop_assert!((angle(&curved, at) - angle(&straight, at)).abs() <= 1);
        }
    }

    /// A frame looks the same whether it comes after the one before or after a jump.
    #[test]
    fn a_value_depends_only_on_its_frame(
        curve in any_curve(), a in -LIMIT..=LIMIT, b in -LIMIT..=LIMIT, by in -1_000i64..1_000,
    ) {
        let (keys, moved) = (turn((0, a), (90, b), curve), turn((by, a), (90 + by, b), curve));
        let forwards: Vec<i32> = (0..=90).map(|at| angle(&keys, at)).collect();
        let mut backwards: Vec<i32> = (0..=90).rev().map(|at| angle(&moved, at + by)).collect();
        backwards.reverse();
        prop_assert_eq!(forwards, backwards);
    }
}
