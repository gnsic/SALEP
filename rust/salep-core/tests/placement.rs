// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md section 3. Rectangles are in 1/256 canvas pixels.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

use proptest::prelude::*;
use salep_core::{Canvas, Error, FitMode, Placement, Rect, Rotation};

const PX: i64 = 256;

fn px(x: i64, y: i64, width: i64, height: i64) -> Rect {
    Rect {
        x: x * PX,
        y: y * PX,
        width: width * PX,
        height: height * PX,
    }
}

fn place(
    canvas: Canvas,
    width: u32,
    height: u32,
    rotation: Rotation,
    placement: &Placement,
) -> Rect {
    salep_core::place(canvas, width, height, rotation, placement).unwrap()
}

#[test]
fn an_impossible_size_is_an_error() {
    let canvas = Canvas {
        width: u32::MAX,
        height: u32::MAX,
    };
    let huge = Placement {
        mode: FitMode::Fill,
        scale: u32::MAX,
        ..Placement::default()
    };
    let result = salep_core::place(canvas, u32::MAX, 1, rotation(0), &huge);
    assert_eq!(result, Err(Error::FrameOutOfRange));
}

fn rotation(degrees: u16) -> Rotation {
    Rotation::try_from(degrees).unwrap()
}

fn mode(mode: FitMode) -> Placement {
    Placement {
        mode,
        ..Placement::default()
    }
}

#[test]
fn portrait_phone_video_exactly_fills_a_portrait_canvas() {
    let canvas = Canvas {
        width: 1080,
        height: 1920,
    };
    for degrees in [90, 270] {
        for m in [FitMode::Fit, FitMode::Fill] {
            let rect = place(canvas, 1920, 1080, rotation(degrees), &mode(m));
            assert_eq!(rect, px(0, 0, 1080, 1920), "{degrees} {m:?}");
        }
    }
}

#[test]
fn unrotated_landscape_on_a_portrait_canvas() {
    let canvas = Canvas {
        width: 1080,
        height: 1920,
    };
    for degrees in [0, 180] {
        let fit = place(canvas, 1920, 1080, rotation(degrees), &mode(FitMode::Fit));
        // 1080 * 1080 / 1920 = 607.5 px high.
        assert_eq!(
            fit,
            Rect {
                x: 0,
                y: 168_000,
                width: 1080 * PX,
                height: 155_520
            }
        );
        let fill = place(canvas, 1920, 1080, rotation(degrees), &mode(FitMode::Fill));
        // 1920 * 1920 / 1080 = 3413.33 px wide.
        assert_eq!(
            fill,
            Rect {
                x: -298_667,
                y: 0,
                width: 873_813,
                height: 1920 * PX
            }
        );
    }
}

#[test]
fn portrait_video_on_a_landscape_canvas() {
    let canvas = Canvas {
        width: 1920,
        height: 1080,
    };
    for degrees in [90, 270] {
        let fit = place(canvas, 1920, 1080, rotation(degrees), &mode(FitMode::Fit));
        assert_eq!(
            fit,
            Rect {
                x: 168_000,
                y: 0,
                width: 155_520,
                height: 1080 * PX
            }
        );
        let fill = place(canvas, 1920, 1080, rotation(degrees), &mode(FitMode::Fill));
        assert_eq!(
            fill,
            Rect {
                x: 0,
                y: -298_667,
                width: 1920 * PX,
                height: 873_813
            }
        );
    }
}

#[test]
fn only_quarter_turns_are_valid() {
    for degrees in [0, 90, 180, 270] {
        assert_eq!(u16::from(rotation(degrees)), degrees);
    }
    for degrees in [1, 45, 89, 91, 360, 450] {
        assert!(Rotation::try_from(degrees).is_err(), "{degrees}");
    }
}

#[test]
fn offset_and_scale_are_relative_to_the_canvas() {
    let placement = Placement {
        mode: FitMode::Fit,
        offset_x: 500_000,
        offset_y: -250_000,
        scale: 500_000,
        angle: 0,
    };
    let small = place(
        Canvas {
            width: 1000,
            height: 1000,
        },
        100,
        100,
        rotation(0),
        &placement,
    );
    assert_eq!(small, px(750, 0, 500, 500));
    let large = place(
        Canvas {
            width: 2000,
            height: 2000,
        },
        100,
        100,
        rotation(0),
        &placement,
    );
    assert_eq!(large, px(1500, 0, 1000, 1000));
}

fn side() -> impl Strategy<Value = u32> {
    (8u32..4_000).prop_map(|n| n * 2)
}

proptest! {
    /// Turning the stored picture is the same as storing it already turned.
    #[test]
    fn quarter_turns_swap_width_and_height(
        cw in side(), ch in side(), w in 1u32..9_000, h in 1u32..9_000,
        fill in any::<bool>(), scale in 1_000u32..5_000_000,
        offset_x in -2_000_000i32..2_000_000, offset_y in -2_000_000i32..2_000_000,
    ) {
        let canvas = Canvas { width: cw, height: ch };
        let mode = if fill { FitMode::Fill } else { FitMode::Fit };
        let p = Placement { mode, offset_x, offset_y, scale, angle: 0 };
        let upright = place(canvas, h, w, rotation(0), &p);
        prop_assert_eq!(place(canvas, w, h, rotation(90), &p), upright);
        prop_assert_eq!(place(canvas, w, h, rotation(270), &p), upright);
        prop_assert_eq!(place(canvas, w, h, rotation(180), &p), place(canvas, w, h, rotation(0), &p));
    }

    #[test]
    fn fit_stays_inside_and_fill_covers(
        cw in side(), ch in side(), w in 16u32..9_000, h in 16u32..9_000, turn in 0u16..4,
    ) {
        let canvas = Canvas { width: cw, height: ch };
        let (cw, ch) = (i64::from(cw) * PX, i64::from(ch) * PX);

        let fit = place(canvas, w, h, rotation(turn * 90), &mode(FitMode::Fit));
        prop_assert!(fit.width <= cw && fit.height <= ch);
        prop_assert!(fit.width == cw || fit.height == ch);

        let fill = place(canvas, w, h, rotation(turn * 90), &mode(FitMode::Fill));
        prop_assert!(fill.width >= cw && fill.height >= ch);
        prop_assert!(fill.width == cw || fill.height == ch);

        // Never stretched: the shape matches the upright picture to within rounding.
        let (dw, dh) = if turn % 2 == 1 { (h, w) } else { (w, h) };
        for r in [fit, fill] {
            let error = i128::from(r.width) * i128::from(dh) - i128::from(r.height) * i128::from(dw);
            prop_assert!(error.abs() <= i128::from(dw.max(dh)));
            // Centred to within one unit.
            prop_assert!((2 * r.x + r.width - cw).abs() <= 1 && (2 * r.y + r.height - ch).abs() <= 1);
        }
    }
}
