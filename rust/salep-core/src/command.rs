// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 4.1: the edits a user can make.

use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::error::Error;
use crate::model::{AssetId, Canvas, Clip, ClipId, Project, Track, TrackId};
use crate::placement::Placement;
use crate::time::{Frame, Timebase, check_frame};

/// One edit. Importing media is separate, because it also needs a timestamp table.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(
    tag = "type",
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    deny_unknown_fields
)]
#[allow(missing_docs)] // The fields are the ones in `Clip`.
pub enum Command {
    /// Places part of an asset, fitted to the canvas.
    InsertClip {
        track: TrackId,
        asset: AssetId,
        start: Frame,
        length: Frame,
        source_in: Frame,
    },
    /// Changes where a clip starts.
    MoveClip { clip: ClipId, start: Frame },
    /// Moves a clip's first frame to `to`. The picture under the other frames stays.
    TrimStart { clip: ClipId, to: Frame },
    /// Moves a clip's end to `to`, the first frame after it.
    TrimEnd { clip: ClipId, to: Frame },
    /// Cuts a clip in two. The second part starts at `at` and gets a new ID.
    Split { clip: ClipId, at: Frame },
    /// Removes a clip and leaves a gap.
    DeleteClip { clip: ClipId },
    /// Removes a clip and moves later clips on its track earlier by its length.
    RippleDelete { clip: ClipId },
    /// Changes the project's name. Spaces around it are removed.
    Rename { name: String },
    /// Changes the canvas size.
    SetCanvas { width: u32, height: u32 },
    /// Changes the frame rate. Every cut moves to the nearest frame of the new one.
    SetTimebase { num: u32, den: u32 },
    /// Changes where a clip's picture goes.
    SetPlacement { clip: ClipId, placement: Placement },
}

impl Command {
    /// Reads the JSON sent by the app.
    pub fn from_json(json: &[u8]) -> Result<Self, Error> {
        Ok(serde_json::from_slice(json)?)
    }

    /// Edits `project`, taking new IDs from `next_id`. The caller must throw both away if
    /// this fails, and check the result if it does not.
    pub(crate) fn run(&self, project: &mut Project, next_id: &mut u64) -> Result<(), Error> {
        match *self {
            Self::InsertClip {
                track,
                asset,
                start,
                length,
                source_in,
            } => {
                project.asset(asset)?;
                let track = track_mut(project, track)?;
                let id = ClipId(*next_id);
                *next_id += 1;
                let clip = Clip {
                    id,
                    asset,
                    start,
                    length,
                    source_in,
                    hold: 0,
                    placement: Placement::default(),
                    text: None,
                };
                insert_checked(track, clip)
            }
            Self::MoveClip { clip, start } => {
                check_frame(start)?;
                edit(project, clip, |c| c.start = start)
            }
            Self::TrimStart { clip, to } => {
                check_frame(to)?;
                edit(project, clip, |c| {
                    let by = to - c.start;
                    c.start = to;
                    c.source_in += by;
                    c.length -= by;
                })
            }
            Self::TrimEnd { clip, to } => {
                check_frame(to)?;
                edit(project, clip, |c| c.length = to - c.start)
            }
            Self::Split { clip, at } => {
                let (track, position) = find(project, clip)?;
                let first = track
                    .clips
                    .get_mut(position)
                    .ok_or(Error::UnknownClip(clip))?;
                if at <= first.start || at >= first.end() {
                    return Err(Error::SplitOutsideClip);
                }
                let by = at - first.start;
                let second = Clip {
                    id: ClipId(*next_id),
                    start: at,
                    length: first.length - by,
                    source_in: first.source_in + by,
                    ..first.clone()
                };
                *next_id += 1;
                first.length = by;
                track.insert(second)
            }
            Self::DeleteClip { clip } => {
                let (track, position) = find(project, clip)?;
                track.clips.remove(position);
                Ok(())
            }
            Self::RippleDelete { clip } => {
                let (track, position) = find(project, clip)?;
                let removed = track.clips.remove(position);
                for later in track.clips.iter_mut().skip(position) {
                    later.start -= removed.length;
                }
                Ok(())
            }
            Self::Rename { ref name } => {
                name.trim().clone_into(&mut project.name);
                Ok(())
            }
            Self::SetCanvas { width, height } => {
                project.canvas = Canvas { width, height };
                Ok(())
            }
            Self::SetTimebase { num, den } => set_timebase(project, Timebase::new(num, den)?),
            Self::SetPlacement { clip, placement } => {
                edit(project, clip, |c| c.placement = placement)
            }
        }
    }
}

fn set_timebase(project: &mut Project, new: Timebase) -> Result<(), Error> {
    let old = std::mem::replace(&mut project.timebase, new);
    if old == new {
        return Ok(());
    }
    // Clips that were in order still are, and only touch where they did before.
    for track in &mut project.tracks {
        for clip in &mut Arc::make_mut(track).clips {
            let asset = project.assets.iter().find(|a| a.id == clip.asset);
            let usable = asset.ok_or(Error::UnknownAsset(clip.asset))?.check(new)?;
            clip.change_rate(old, new, usable)?;
        }
    }
    Ok(())
}

fn track_mut(project: &mut Project, id: TrackId) -> Result<&mut Track, Error> {
    let track = project
        .tracks
        .iter_mut()
        .find(|t| t.id == id)
        .ok_or(Error::UnknownTrack(id))?;
    Ok(Arc::make_mut(track))
}

/// The track that holds a clip, and the clip's position in it.
fn find(project: &mut Project, id: ClipId) -> Result<(&mut Track, usize), Error> {
    for track in &mut project.tracks {
        if let Some(position) = track.clips.iter().position(|c| c.id == id) {
            return Ok((Arc::make_mut(track), position));
        }
    }
    Err(Error::UnknownClip(id))
}

/// Changes one clip and puts it back in order.
fn edit(project: &mut Project, id: ClipId, change: impl FnOnce(&mut Clip)) -> Result<(), Error> {
    let (track, position) = find(project, id)?;
    let mut clip = track.clips.remove(position);
    change(&mut clip);
    insert_checked(track, clip)
}

/// Looking for overlaps only makes sense once the clip has a real length and end.
fn insert_checked(track: &mut Track, clip: Clip) -> Result<(), Error> {
    if clip.length < 1 {
        return Err(Error::EmptyClip);
    }
    check_frame(clip.start)?;
    check_frame(clip.length)?;
    check_frame(clip.end())?;
    track.insert(clip)
}
