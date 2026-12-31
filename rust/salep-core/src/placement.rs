// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 3: where a clip's picture goes on the canvas.

use serde::{Deserialize, Serialize};

use crate::error::Error;
use crate::model::{Canvas, Rotation};
use crate::time::narrow;

const MILLION: i128 = 1_000_000;
/// Rectangles are measured in 1/256 pixels.
const UNITS: i128 = 256;

/// How the picture is sized before `scale`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum FitMode {
    /// The whole picture is visible.
    Fit,
    /// The whole canvas is covered.
    Fill,
}

/// A clip's position and size, relative to the canvas.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Placement {
    /// The starting size.
    pub mode: FitMode,
    /// Millionths of the canvas width, to the right.
    pub offset_x: i32,
    /// Millionths of the canvas height, downwards.
    pub offset_y: i32,
    /// Millionths, applied on top of `mode`.
    pub scale: u32,
}

impl Default for Placement {
    fn default() -> Self {
        Self {
            mode: FitMode::Fit,
            offset_x: 0,
            offset_y: 0,
            scale: 1_000_000,
        }
    }
}

impl Placement {
    /// Offsets reach ten canvases away. Scale is from 0.1% to 100 times.
    pub(crate) fn check(&self) -> Result<(), Error> {
        let near = -10_000_000..=10_000_000;
        let ok = near.contains(&self.offset_x)
            && near.contains(&self.offset_y)
            && (1_000..=100_000_000).contains(&self.scale);
        if ok {
            Ok(())
        } else {
            Err(Error::InvalidPlacement)
        }
    }
}

/// A rectangle in 1/256 canvas pixels, from the top left corner of the canvas.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Rect {
    /// Distance from the left edge.
    pub x: i64,
    /// Distance from the top edge.
    pub y: i64,
    /// Width of the upright picture.
    pub width: i64,
    /// Height of the upright picture.
    pub height: i64,
}

/// The rectangle of the **upright** picture.
///
/// `width` and `height` are the size as stored in the file, before `rotation`. This only
/// fails for sizes far beyond what a project can hold.
pub fn place(
    canvas: Canvas,
    width: u32,
    height: u32,
    rotation: Rotation,
    placement: &Placement,
) -> Result<Rect, Error> {
    // A quarter turn swaps the sides. Everything below uses only the upright size.
    let (width, height) = if rotation.is_sideways() {
        (height, width)
    } else {
        (width, height)
    };
    let (width, height) = (i128::from(width.max(1)), i128::from(height.max(1)));
    let (canvas_w, canvas_h) = (i128::from(canvas.width), i128::from(canvas.height));

    // Compare canvas_w / width with canvas_h / height without dividing.
    let width_ratio_is_smaller = canvas_w * height <= canvas_h * width;
    let match_width = match placement.mode {
        FitMode::Fit => width_ratio_is_smaller,
        FitMode::Fill => !width_ratio_is_smaller,
    };
    let (top, bottom) = if match_width {
        (canvas_w, width)
    } else {
        (canvas_h, height)
    };

    let size = |side: i128| {
        round(
            side * top * UNITS * i128::from(placement.scale),
            bottom * MILLION,
        )
        .max(1)
    };
    let position = |canvas_side: i128, size: i128, offset: i32| {
        (canvas_side * UNITS - size).div_euclid(2)
            + round(canvas_side * UNITS * i128::from(offset), MILLION)
    };
    let (w, h) = (size(width), size(height));
    Ok(Rect {
        x: narrow(position(canvas_w, w, placement.offset_x))?,
        y: narrow(position(canvas_h, h, placement.offset_y))?,
        width: narrow(w)?,
        height: narrow(h)?,
    })
}

/// Divides and rounds to the nearest whole number. `b` is positive.
fn round(a: i128, b: i128) -> i128 {
    (2 * a + b).div_euclid(2 * b)
}
