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

impl Rect {
    /// Whether nothing of the canvas is left around it.
    pub(crate) fn covers(&self, canvas: Canvas) -> bool {
        let covers = |at: i64, length: i64, side: u32| {
            at <= 0 && i128::from(at) + i128::from(length) >= i128::from(side) * UNITS
        };
        covers(self.x, self.width, canvas.width) && covers(self.y, self.height, canvas.height)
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

/// Where a picture goes when fingers move it by `by` and make it `zoom` millionths as large.
///
/// `size` is the stored width and height and the rotation, as in [`place`]. Everything is worked
/// out from the returned placement, so what is shown while dragging is what gets saved.
pub(crate) fn move_by(
    canvas: Canvas,
    size: (u32, u32, Rotation),
    from: &Placement,
    by: (i64, i64),
    zoom: i64,
    threshold: i64,
) -> Result<(Placement, Rect), Error> {
    if zoom < 1 {
        return Err(Error::InvalidPlacement);
    }
    let scale = round(i128::from(from.scale) * i128::from(zoom), MILLION);
    let scale =
        u32::try_from(scale.clamp(1_000, 100_000_000)).map_err(|_| Error::InvalidPlacement)?;
    let in_the_middle = Placement {
        mode: from.mode,
        offset_x: 0,
        offset_y: 0,
        scale,
    };
    let (width, height, rotation) = size;
    let middle = place(canvas, width, height, rotation, &in_the_middle)?;
    let offset = |side: u32, at: i64, length: i64, offset: i32, by: i64| {
        let side = i128::from(side) * UNITS;
        let to = round(side * i128::from(offset), MILLION) + i128::from(by);
        // The middle, the left or top edge, and the right or bottom edge.
        let targets = [
            0,
            -i128::from(at),
            side - i128::from(at) - i128::from(length),
        ];
        let near = targets
            .into_iter()
            .filter(|t| (t - to).abs() <= i128::from(threshold) && 2 * t.abs() <= side)
            .min_by_key(|t| (t - to).abs());
        let offset = round(near.unwrap_or(to) * MILLION, side).clamp(-500_000, 500_000);
        i32::try_from(offset).map_err(|_| Error::InvalidPlacement)
    };
    let placement = Placement {
        offset_x: offset(canvas.width, middle.x, middle.width, from.offset_x, by.0)?,
        offset_y: offset(canvas.height, middle.y, middle.height, from.offset_y, by.1)?,
        ..in_the_middle
    };
    let rect = place(canvas, width, height, rotation, &placement)?;
    Ok((placement, rect))
}

/// The size of letters in 1/256 canvas pixels. `size` is in millionths of the shorter side.
pub(crate) fn text_size(canvas: Canvas, size: u32, placement: &Placement) -> Result<i64, Error> {
    let side = i128::from(canvas.width.min(canvas.height)) * UNITS;
    let scaled = side * i128::from(size) * i128::from(placement.scale);
    narrow(round(scaled, MILLION * MILLION).max(1))
}

/// Divides and rounds to the nearest whole number. `b` is positive.
pub(crate) fn round(a: i128, b: i128) -> i128 {
    (2 * a + b).div_euclid(2 * b)
}
