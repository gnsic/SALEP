// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 4.3: which frame a drag lands on.

use crate::error::Error;
use crate::model::{ClipId, Project};
use crate::time::{Frame, MAX_FRAME, check_frame};

pub(crate) fn snap(
    project: &Project,
    frame: Frame,
    length: Frame,
    playhead: Option<Frame>,
    threshold: Frame,
    exclude: Option<ClipId>,
) -> Result<Frame, Error> {
    if !(-MAX_FRAME..=MAX_FRAME).contains(&frame) {
        return Err(Error::FrameOutOfRange);
    }
    check_frame(length)?;
    check_frame(threshold)?;

    let clips = project
        .tracks
        .iter()
        .flat_map(|t| &t.clips)
        .filter(|c| Some(c.id) != exclude);
    let edges = clips.flat_map(|c| [c.start, c.end()]);
    let nearest = edges
        .chain(playhead)
        .chain([0])
        // The start can land on the target, or the end can.
        .flat_map(|target| [target, target - length])
        .filter(|start| *start >= 0 && (start - frame).abs() <= threshold)
        .min_by_key(|start| ((start - frame).abs(), *start));
    Ok(nearest.unwrap_or(frame.max(0)))
}
