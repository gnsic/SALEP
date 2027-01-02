// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 4.3: where a drag lands, and where a new clip goes.

use crate::error::Error;
use crate::model::{Asset, Clip, ClipId, Project, Track};
use crate::time::{Frame, MAX_FRAME, Timebase, check_frame};

/// The part of a clip that a finger holds.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Grip {
    /// The whole clip, to move it.
    Clip,
    /// Its first frame, to trim it.
    Start,
    /// Its end, to trim it.
    End,
}

/// Which part of its media a clip shows, and when.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Span {
    /// First timeline frame.
    pub start: Frame,
    /// Length in frames.
    pub length: Frame,
    /// Frames skipped at the start of the media.
    pub source_in: Frame,
}

pub(crate) fn snap(
    project: &Project,
    frame: Frame,
    length: Frame,
    playhead: Option<Frame>,
    threshold: Frame,
    exclude: Option<ClipId>,
) -> Result<Frame, Error> {
    let anywhere = [(0, MAX_FRAME)];
    snap_within(
        project, &anywhere, frame, length, playhead, threshold, exclude,
    )
    .map(|snapped| snapped.unwrap_or(frame.max(0)))
}

/// Where the keys at `from` land when a finger drags them to `to`. They stay between their
/// neighbours, and snap to the playhead.
pub(crate) fn drag_key(
    clip: &Clip,
    from: Frame,
    to: Frame,
    playhead: Option<Frame>,
    threshold: Frame,
) -> Result<Frame, Error> {
    if !(-MAX_FRAME..=MAX_FRAME).contains(&to) {
        return Err(Error::FrameOutOfRange);
    }
    check_frame(threshold)?;
    check_frame(playhead.unwrap_or(0))?;
    let (first, last) = clip.room_for_keys(from)?;
    let near = |p: &Frame| (first..=last).contains(p) && (p - to).abs() <= threshold;
    Ok(playhead.filter(near).unwrap_or(to.clamp(first, last)))
}

/// The nearest target that lies in one of `places`, or `None` if none is near enough.
fn snap_within(
    project: &Project,
    places: &[(Frame, Frame)],
    frame: Frame,
    length: Frame,
    playhead: Option<Frame>,
    threshold: Frame,
    exclude: Option<ClipId>,
) -> Result<Option<Frame>, Error> {
    if !(-MAX_FRAME..=MAX_FRAME).contains(&frame) {
        return Err(Error::FrameOutOfRange);
    }
    check_frame(length)?;
    check_frame(threshold)?;
    check_frame(playhead.unwrap_or(0))?;

    let clips = project
        .tracks
        .iter()
        .flat_map(|t| &t.clips)
        .filter(|c| Some(c.id) != exclude);
    let edges = clips.flat_map(|c| [c.start, c.end()]);
    Ok(edges
        .chain(playhead)
        .chain([0])
        // The start can land on the target, or the end can.
        .flat_map(|target| [target, target - length])
        .filter(|start| (start - frame).abs() <= threshold)
        .filter(|start| places.iter().any(|(a, b)| (a..=b).contains(&start)))
        .min_by_key(|start| ((start - frame).abs(), *start)))
}

/// Where a clip would be if the finger that drags it let go at `frame`. The result is always
/// an edit that can be made: first a snap target, otherwise the nearest place that is free.
pub(crate) fn drag(
    project: &Project,
    timebase: Timebase,
    id: ClipId,
    grip: Grip,
    frame: Frame,
    playhead: Option<Frame>,
    threshold: Frame,
) -> Result<(Frame, Span), Error> {
    let (track, clip) = project.clip(id)?;
    let is_timed = track.kind.is_timed();
    let before = track.clips.iter().take_while(|c| c.id != id).last();
    let free_from = before.map_or(0, |c| c.end());
    let free_to = track
        .clips
        .iter()
        .find(|c| c.start > clip.start)
        .map_or(MAX_FRAME, |c| c.start);
    // Where the first frame of the media would be.
    let origin = clip.start - clip.source_in;

    let (places, length) = match grip {
        Grip::Clip => (free_places(track, id, clip.length), clip.length),
        Grip::Start => {
            let first = if is_timed { origin } else { 0 };
            (vec![(free_from.max(first), clip.end() - 1)], 0)
        }
        // Images and text go on for as long as there is room.
        Grip::End if !is_timed => (vec![(clip.start + 1, free_to)], 0),
        Grip::End => {
            let usable = project.asset(clip.asset)?.check(timebase)? + clip.hold;
            (vec![(clip.start + 1, free_to.min(origin + usable))], 0)
        }
    };
    let snapped = snap_within(
        project,
        &places,
        frame,
        length,
        playhead,
        threshold,
        Some(id),
    )?;
    let to = snapped
        .or_else(|| {
            let nearest = places.iter().map(|(a, b)| frame.clamp(*a, *b));
            nearest.min_by_key(|to| ((to - frame).abs(), *to))
        })
        // Only for a clip that could not stay where it is either, which the rules exclude.
        .ok_or(Error::FrameOutOfRange)?;
    let span = match grip {
        Grip::Clip => Span {
            start: to,
            length: clip.length,
            source_in: clip.source_in,
        },
        Grip::Start => Span {
            start: to,
            length: clip.end() - to,
            source_in: if is_timed { to - origin } else { 0 },
        },
        Grip::End => Span {
            start: clip.start,
            length: to - clip.start,
            source_in: clip.source_in,
        },
    };
    Ok((to, span))
}

/// The first and last start that `length` frames can have in each gap between the other clips.
fn free_places(track: &Track, without: ClipId, length: Frame) -> Vec<(Frame, Frame)> {
    let mut places = Vec::with_capacity(track.clips.len());
    let mut from = 0;
    for clip in track.clips.iter().filter(|c| c.id != without) {
        if clip.start - length >= from {
            places.push((from, clip.start - length));
        }
        from = clip.end();
    }
    if MAX_FRAME - length >= from {
        places.push((from, MAX_FRAME - length));
    }
    places
}

/// Where a new clip of `asset` goes, as long as [`Asset::new_length`]. In a gap it starts at `frame` and stops at the next
/// clip. Otherwise it goes after the last clip.
pub(crate) fn place(
    track: &Track,
    asset: &Asset,
    timebase: Timebase,
    frame: Frame,
) -> Result<Span, Error> {
    check_frame(frame)?;
    let usable = asset.new_length(timebase)?;
    let next = track.clips.iter().find(|c| c.start > frame);
    let (start, length) = match next {
        Some(next) if track.clip_at(frame).is_none() => (frame, usable.min(next.start - frame)),
        _ => (track.end(), usable),
    };
    Ok(Span {
        start,
        length,
        source_in: 0,
    })
}
