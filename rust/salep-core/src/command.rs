// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 4.1: the edits a user can make.

use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::animation::{Animation, Property, Values};
use crate::error::Error;
use crate::keys::Curve;
use crate::model::{
    AssetId, Canvas, Clip, ClipId, Project, Track, TrackId, TrackKind, still_length,
};
use crate::placement::Placement;
use crate::text::Text;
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
    /// Changes where a clip's picture goes. Values with keys stay as they are.
    SetPlacement { clip: ClipId, placement: Placement },
    /// Changes some values at a frame. Those with keys get one there, the others change in the
    /// whole clip.
    SetValues {
        clip: ClipId,
        frame: Frame,
        values: Values,
    },
    /// Makes a key of what is seen at a frame.
    AddKey {
        clip: ClipId,
        frame: Frame,
        property: Property,
    },
    /// Removes a key. The last one leaves its value.
    DeleteKey {
        clip: ClipId,
        frame: Frame,
        property: Property,
    },
    /// Removes all keys of a value, which stays as it is at a frame.
    ClearKeys {
        clip: ClipId,
        frame: Frame,
        property: Property,
    },
    /// Moves all keys of a clip that are at one frame. Their order stays the same.
    MoveKeys {
        clip: ClipId,
        from: Frame,
        to: Frame,
    },
    /// Changes how a value gets from the key at or before a frame to the next one.
    SetCurve {
        clip: ClipId,
        frame: Frame,
        property: Property,
        curve: Curve,
    },
    /// Places all of an asset on the highest layer that is free there, or on a new one. An
    /// image takes 5 seconds. A video never goes on the lowest layer for video.
    AddToLayer { asset: AssetId, start: Frame },
    /// Places a text for 5 seconds, on a layer chosen like in [`Self::AddToLayer`].
    AddText { text: Text, start: Frame },
    /// Changes what a text says and how it looks.
    SetText { clip: ClipId, text: Text },
    /// Swaps a layer with the next one above or below. Pictures stay above sound.
    MoveTrack { track: TrackId, up: bool },
    /// Removes a layer and its clips. The last one for video stays, but empty.
    DeleteTrack { track: TrackId },
    /// Changes how loud a layer is, in percent.
    SetVolume { track: TrackId, volume: u32 },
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
                    animation: Animation::default(),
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
                let is_timed = project.clip(clip)?.0.kind.is_timed();
                edit(project, clip, |c| {
                    let by = to - c.start;
                    c.start = to;
                    c.source_in += if is_timed { by } else { 0 };
                    c.length -= by;
                    c.animation.shift(by);
                })
            }
            Self::TrimEnd { clip, to } => {
                check_frame(to)?;
                edit(project, clip, |c| c.length = to - c.start)
            }
            Self::Split { clip, at } => {
                let (track, position) = find(project, clip)?;
                let is_timed = track.kind.is_timed();
                let first = track
                    .clips
                    .get_mut(position)
                    .ok_or(Error::UnknownClip(clip))?;
                if at <= first.start || at >= first.end() {
                    return Err(Error::SplitOutsideClip);
                }
                let by = at - first.start;
                let mut second = Clip {
                    id: ClipId(*next_id),
                    start: at,
                    length: first.length - by,
                    source_in: first.source_in + if is_timed { by } else { 0 },
                    ..first.clone()
                };
                second.animation.shift(by);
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
            Self::SetPlacement { clip, placement } => edit_picture(project, clip, |c| {
                c.placement = placement;
                Ok(())
            }),
            Self::SetValues {
                clip,
                frame,
                values,
            } => edit_picture(project, clip, |c| c.set_values(frame, values)),
            Self::AddKey {
                clip,
                frame,
                property,
            } => edit_picture(project, clip, |c| c.add_key(frame, property)),
            Self::DeleteKey {
                clip,
                frame,
                property,
            } => edit_picture(project, clip, |c| c.delete_key(frame, property)),
            Self::ClearKeys {
                clip,
                frame,
                property,
            } => edit_picture(project, clip, |c| c.clear_keys(frame, property)),
            Self::MoveKeys { clip, from, to } => {
                edit_picture(project, clip, |c| c.move_keys(from, to))
            }
            Self::SetCurve {
                clip,
                frame,
                property,
                curve,
            } => edit_picture(project, clip, |c| c.set_curve(frame, property, curve)),
            Self::AddToLayer { asset, start } => {
                let asset = project.asset(asset)?;
                let (id, kind) = (asset.id, asset.kind.track_kind());
                let length = asset.new_length(project.timebase)?;
                add_to_layer(project, next_id, kind, (id, None), start, length)
            }
            Self::AddText { ref text, start } => {
                let length = still_length(project.timebase);
                let what = (AssetId::NONE, Some(text.clone()));
                add_to_layer(project, next_id, TrackKind::Text, what, start, length)
            }
            Self::SetText { clip, ref text } => {
                let track = project.clip(clip)?.0;
                if track.kind != TrackKind::Text {
                    return Err(Error::WrongLayer(track.id));
                }
                edit(project, clip, |c| c.text = Some(text.clone()))
            }
            Self::MoveTrack { track, up } => {
                move_track(project, track, up);
                project.track(track).map(|_| ())
            }
            Self::DeleteTrack { track } => {
                // An empty layer goes away with the next commit, unless it has to stay.
                let track = track_mut(project, track)?;
                *track = Track::new(track.id, track.kind);
                Ok(())
            }
            Self::SetVolume { track, volume } => {
                track_mut(project, track)?.volume = volume;
                Ok(())
            }
        }
    }
}

/// Section 4.1: puts a new clip on the highest layer of its kind that is free there, or on a
/// new layer on top. New layers for sound go below all others.
fn add_to_layer(
    project: &mut Project,
    next_id: &mut u64,
    kind: TrackKind,
    (asset, text): (AssetId, Option<Text>),
    start: Frame,
    length: Frame,
) -> Result<(), Error> {
    check_frame(start)?;
    let mut new_id = || {
        let id = *next_id;
        *next_id += 1;
        id
    };
    let main = project.lowest_video();
    let free =
        |t: &&Arc<Track>| t.kind == kind && Some(t.id) != main && t.is_free(start, start + length);
    let track = if let Some(track) = project.tracks.iter().rev().find(free) {
        track.id
    } else {
        let id = TrackId(new_id());
        let position = if kind.is_picture() {
            project.tracks.len()
        } else {
            0
        };
        let track = Arc::new(Track::new(id, kind));
        project.tracks.insert(position, track);
        id
    };
    let clip = Clip {
        id: ClipId(new_id()),
        asset,
        start,
        length,
        source_in: 0,
        hold: 0,
        placement: Placement::default(),
        animation: Animation::default(),
        text,
    };
    insert_checked(track_mut(project, track)?, clip)
}

/// Swaps a layer with its neighbour, if that is also a picture or also sound.
fn move_track(project: &mut Project, track: TrackId, up: bool) {
    let tracks = &mut project.tracks;
    let from = tracks.iter().position(|t| t.id == track);
    let to = from.and_then(|n| {
        if up {
            n.checked_add(1)
        } else {
            n.checked_sub(1)
        }
    });
    if let (Some(from), Some(to)) = (from, to) {
        let kind = |n: usize| tracks.get(n).map(|t| t.kind.is_picture());
        if kind(from) == kind(to) {
            tracks.swap(from, to);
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
        let track = Arc::make_mut(track);
        for clip in &mut track.clips {
            if !track.kind.is_timed() {
                clip.change_still_rate(old, new)?;
                continue;
            }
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

/// Changes how a clip looks, but not where it is on the timeline.
fn edit_picture(
    project: &mut Project,
    id: ClipId,
    change: impl FnOnce(&mut Clip) -> Result<(), Error>,
) -> Result<(), Error> {
    let (track, position) = find(project, id)?;
    if !track.kind.is_picture() {
        return Err(Error::WrongLayer(track.id));
    }
    change(
        track
            .clips
            .get_mut(position)
            .ok_or(Error::UnknownClip(id))?,
    )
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
