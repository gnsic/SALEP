// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 3: where a clip's picture goes on the canvas.

use serde::{Deserialize, Serialize};

use crate::error::Error;
use crate::keys::{Angle, Position, Value};
use crate::model::{Canvas, Rotation};
use crate::time::narrow;
use crate::turn::{self, Turn, turn};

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
    /// Clockwise around its middle, in thousandths of a degree.
    #[serde(default, skip_serializing_if = "is_upright")]
    pub angle: i32,
}

#[allow(clippy::trivially_copy_pass_by_ref)] // Serde passes a reference.
fn is_upright(angle: &i32) -> bool {
    *angle == 0
}

impl Default for Placement {
    fn default() -> Self {
        Self {
            mode: FitMode::Fit,
            offset_x: 0,
            offset_y: 0,
            scale: 1_000_000,
            angle: 0,
        }
    }
}

impl Rect {
    /// Whether nothing of the canvas is left around it, when it is turned around its middle.
    pub(crate) fn covers(&self, turn: Turn, canvas: Canvas) -> bool {
        let (width, height) = (i128::from(self.width), i128::from(self.height));
        // Everything is doubled, so that the middle is a whole number too.
        let from_middle = |corner: u32, at: i64, length: i128| {
            2 * (i128::from(corner) * UNITS - i128::from(at)) - length
        };
        let is_inside = |x: u32, y: u32| {
            let (x, y) = (
                from_middle(x, self.x, width),
                from_middle(y, self.y, height),
            );
            let (across, down) = turn.back(x, y);
            across.abs() <= width * turn::ONE && down.abs() <= height * turn::ONE
        };
        let Canvas {
            width: w,
            height: h,
        } = canvas;
        is_inside(0, 0) && is_inside(w, 0) && is_inside(0, h) && is_inside(w, h)
    }
}

impl Placement {
    /// Offsets reach ten canvases away. Scale is from 0.1% to 100 times, and angles are up to
    /// 100 turns.
    pub(crate) fn check(&self) -> Result<(), Error> {
        let near = -10_000_000..=10_000_000;
        let ok = near.contains(&self.offset_x)
            && near.contains(&self.offset_y)
            && (1_000..=100_000_000).contains(&self.scale)
            && Angle(self.angle).is_valid();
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

/// The rectangle of the **upright** picture, before it is turned by `angle`.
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

/// What fingers do to a picture.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Gesture {
    /// How far they move it to the right, in 1/256 canvas pixels.
    pub dx: i64,
    /// The same, downwards.
    pub dy: i64,
    /// How many millionths as large they make it.
    pub zoom: i64,
    /// How far they turn it clockwise, in thousandths of a degree.
    pub turn: i64,
}

/// Where fingers move a picture.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Moved {
    /// What to save when they let go.
    pub placement: Placement,
    /// Its rectangle there, before it is turned.
    pub rect: Rect,
    /// How far it is turned there.
    pub turn: Turn,
    /// Whether its outermost pixels are blended, as in [`VideoFrame`](crate::VideoFrame).
    pub is_soft: bool,
    /// The upright line it snapped to, in 1/256 pixels from the left edge of the canvas.
    pub guide_x: Option<i64>,
    /// The level line it snapped to, from the top edge.
    pub guide_y: Option<i64>,
    /// The placement in numbers for people.
    pub shown: Shown,
}

/// A placement in the units that people use, each in hundredths.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Shown {
    /// Pixels from the middle of the canvas to the middle of the picture, to the right.
    pub x: i64,
    /// The same, downwards.
    pub y: i64,
    /// Percent.
    pub scale: i64,
    /// Degrees.
    pub angle: i64,
    /// Pixels.
    pub width: i64,
    /// Pixels.
    pub height: i64,
}

/// A number that can be changed on its own.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Part {
    /// [`Shown::x`].
    X,
    /// [`Shown::y`].
    Y,
    /// [`Shown::scale`].
    Scale,
    /// [`Shown::angle`].
    Angle,
}

/// How a number in [`Shown`] changes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Adjust {
    /// By so many hundredths.
    By(i64),
    /// To so many hundredths.
    To(i64),
}

/// Angles snap to an eighth of a turn when they are this close, in thousandths of a degree.
const EIGHTH: i128 = 45_000;
const ANGLE_THRESHOLD: i128 = 3_000;

/// The angle after turning by `by`. One that isn't turned stays exactly as it is.
fn turn_by(from: i32, by: i64, snaps: bool) -> i32 {
    let to = i128::from(from) + i128::from(by);
    let eighth = round(to, EIGHTH) * EIGHTH;
    let snaps = snaps && by != 0 && (eighth - to).abs() <= ANGLE_THRESHOLD;
    Angle::nearest(if snaps { eighth } else { to }).0
}

/// Where a picture goes when fingers move, zoom and turn it.
///
/// `size` is the stored width and height and the rotation, as in [`place`]. Everything is worked
/// out from the returned placement, so what is shown while dragging is what gets saved.
pub(crate) fn move_by(
    canvas: Canvas,
    size: (u32, u32, Rotation),
    from: &Placement,
    gesture: Gesture,
    threshold: i64,
) -> Result<Moved, Error> {
    if gesture.zoom < 1 {
        return Err(Error::InvalidPlacement);
    }
    let scale = round(i128::from(from.scale) * i128::from(gesture.zoom), MILLION);
    let scale =
        u32::try_from(scale.clamp(1_000, 100_000_000)).map_err(|_| Error::InvalidPlacement)?;
    let in_the_middle = Placement {
        mode: from.mode,
        offset_x: 0,
        offset_y: 0,
        scale,
        angle: turn_by(from.angle, gesture.turn, threshold > 0),
    };
    let turn = turn(Angle(in_the_middle.angle));
    let (width, height, rotation) = size;
    let middle = place(canvas, width, height, rotation, &in_the_middle)?;
    let (outer_width, outer_height) = turn.outer_size(middle.width.into(), middle.height.into());

    let offset = |side: u32, at: i64, length: i64, outer: i128, offset: i32, by: i64| {
        let side = i128::from(side) * UNITS;
        let start = round(side * i128::from(offset), MILLION);
        let to = start + i128::from(by);
        let outer_at = i128::from(at) + (i128::from(length) - outer).div_euclid(2);
        // The middle, the left or top edge, and the right or bottom edge, each with its line.
        let targets = [
            (0, side.div_euclid(2)),
            (-outer_at, 0),
            (side - outer_at - outer, side),
        ];
        let near = targets
            .into_iter()
            .filter(|(t, _)| threshold > 0 && (t - to).abs() <= i128::from(threshold))
            .filter(|(t, _)| 2 * t.abs() <= side)
            .min_by_key(|(t, _)| (t - to).abs());
        // Its middle stays on the canvas. One that was put further away can only come closer.
        let (low, high) = (offset.min(-500_000), offset.max(500_000));
        let to = near.map_or(to, |(target, _)| target);
        // What doesn't move keeps the value that was set, even if pixels are not as exact.
        let offset = if to == start {
            offset
        } else {
            let offset = round(to * MILLION, side).clamp(low.into(), high.into());
            i32::try_from(offset).map_err(|_| Error::InvalidPlacement)?
        };
        let guide = near.map(|(_, line)| narrow(line)).transpose()?;
        Ok::<_, Error>((offset, guide))
    };
    let (w, h) = (canvas.width, canvas.height);
    let (offset_x, guide_x) = offset(
        w,
        middle.x,
        middle.width,
        outer_width,
        from.offset_x,
        gesture.dx,
    )?;
    let (offset_y, guide_y) = offset(
        h,
        middle.y,
        middle.height,
        outer_height,
        from.offset_y,
        gesture.dy,
    )?;
    let placement = Placement {
        offset_x,
        offset_y,
        ..in_the_middle
    };
    Ok(Moved {
        guide_x,
        guide_y,
        ..moved(canvas, size, placement)?
    })
}

/// Everything there is to know about a placement.
fn moved(
    canvas: Canvas,
    (width, height, rotation): (u32, u32, Rotation),
    placement: Placement,
) -> Result<Moved, Error> {
    let rect = place(canvas, width, height, rotation, &placement)?;
    let pixels = |length: i64| narrow(round(i128::from(length) * HUNDRED, UNITS));
    let offset = |offset: i32, side: u32| {
        narrow(round(
            i128::from(offset) * i128::from(side) * HUNDRED,
            MILLION,
        ))
    };
    let turn = turn(Angle(placement.angle));
    Ok(Moved {
        placement,
        rect,
        turn,
        is_soft: turn != Turn::NONE,
        guide_x: None,
        guide_y: None,
        shown: Shown {
            x: offset(placement.offset_x, canvas.width)?,
            y: offset(placement.offset_y, canvas.height)?,
            scale: narrow(round(placement.scale.into(), SCALE_STEP))?,
            angle: narrow(round(placement.angle.into(), ANGLE_STEP))?,
            width: pixels(rect.width)?,
            height: pixels(rect.height)?,
        },
    })
}

const HUNDRED: i128 = 100;
/// 0.01% in millionths.
const SCALE_STEP: i128 = 100;
/// 0.01 degrees in thousandths.
const ANGLE_STEP: i128 = 10;

/// Changes one number of a placement, to the nearest value that is possible. A number that
/// already looks like that stays exactly as it is.
pub(crate) fn adjust(
    canvas: Canvas,
    size: (u32, u32, Rotation),
    from: &Placement,
    part: Part,
    change: Adjust,
) -> Result<Moved, Error> {
    let now = moved(canvas, size, *from)?;
    let shown = match part {
        Part::X => now.shown.x,
        Part::Y => now.shown.y,
        Part::Scale => now.shown.scale,
        Part::Angle => now.shown.angle,
    };
    let to = match change {
        Adjust::By(by) => i128::from(shown) + i128::from(by),
        Adjust::To(to) => i128::from(to),
    };
    if to == i128::from(shown) {
        return Ok(now);
    }
    let offset = |side: u32| round(to * MILLION, i128::from(side) * HUNDRED);
    let mut placement = *from;
    match part {
        Part::X => placement.offset_x = Position::nearest(offset(canvas.width)),
        Part::Y => placement.offset_y = Position::nearest(offset(canvas.height)),
        Part::Scale => {
            let scale = (to * SCALE_STEP).clamp(1_000, 100_000_000);
            placement.scale = u32::try_from(scale).map_err(|_| Error::InvalidPlacement)?;
        }
        Part::Angle => placement.angle = Angle::nearest(to * ANGLE_STEP).0,
    }
    moved(canvas, size, placement)
}

/// The size of letters in 1/256 canvas pixels. `size` is in millionths of the shorter side.
pub(crate) fn text_size(canvas: Canvas, size: u32, scale: u32) -> Result<i64, Error> {
    let side = i128::from(canvas.width.min(canvas.height)) * UNITS;
    let scaled = side * i128::from(size) * i128::from(scale);
    narrow(round(scaled, MILLION * MILLION).max(1))
}

/// Divides and rounds to the nearest whole number. `b` is positive.
pub(crate) fn round(a: i128, b: i128) -> i128 {
    (2 * a + b).div_euclid(2 * b)
}
