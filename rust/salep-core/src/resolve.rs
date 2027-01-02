// SPDX-License-Identifier: GPL-3.0-or-later
//! What to draw and what to play at a given frame.

use crate::error::Error;
use crate::keys::Angle;
use crate::model::{Asset, AssetId, Clip, ClipId, Project, Rotation, TrackId, TrackKind};
use crate::placement::{Rect, place, text_size};
use crate::snap::Span;
use crate::time::{Frame, Timebase, audio_lead, check_frame, narrow};
use crate::turn::{Turn, turn};

/// What a track shows at one frame. `output_us` is the time of that frame.
///
/// `turn` turns a picture around the middle of its `rect`. With `is_soft`, its outermost pixels are
/// blended with what is below.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[allow(missing_docs)]
pub enum VideoFrame {
    /// Nothing: draw black.
    Gap { output_us: i64 },
    /// The asset has no timestamp table yet.
    Missing { asset: AssetId, output_us: i64 },
    /// One source frame.
    Picture {
        asset: AssetId,
        /// Counted in display order from 0.
        source_frame: i64,
        /// The timestamp exactly as the file has it.
        source_us: i64,
        /// Where the upright picture goes.
        rect: Rect,
        /// The turn that makes the stored pixels upright.
        rotation: Rotation,
        turn: Turn,
        is_soft: bool,
        output_us: i64,
    },
    /// An upright image. It can be transparent.
    Image {
        asset: AssetId,
        /// Where it goes.
        rect: Rect,
        turn: Turn,
        is_soft: bool,
        output_us: i64,
    },
    /// The words of a clip.
    Text {
        clip: ClipId,
        /// The height of the letters in 1/256 canvas pixels.
        size: i64,
        /// The largest that `size` gets in the whole clip.
        largest: i64,
        /// The lines are as wide as this, and in the middle of its height.
        rect: Rect,
        turn: Turn,
        is_soft: bool,
        output_us: i64,
    },
}

/// A run of audio samples from one asset. Times without a segment are silent.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AudioSegment {
    /// Where the samples come from.
    pub asset: AssetId,
    /// First sample on the timeline.
    pub timeline_sample: i64,
    /// First sample, counted from the start of the audio track. Samples before 0 or
    /// after the end of the track are silent.
    pub source_sample: i64,
    /// Number of samples.
    pub count: i64,
}

/// One picture in a filmstrip. It stands for the timeline frames from `start` up to but not
/// including `end`, and shows the first of them.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Thumbnail {
    /// The frame it shows.
    pub start: Frame,
    /// The frame that the next one shows, or the end of the clip.
    pub end: Frame,
    /// The source frame, counted in display order from 0.
    pub source_frame: i64,
    /// Its timestamp exactly as the file has it.
    pub source_us: i64,
}

/// More would not fit on any screen.
const MAX_THUMBNAILS: i64 = 10_000;

pub(crate) fn video<'a>(
    project: &Project,
    timebase: Timebase,
    index: impl FnOnce(AssetId) -> Option<&'a [i64]>,
    track: TrackId,
    frame: Frame,
) -> Result<VideoFrame, Error> {
    check_frame(frame)?;
    let output_us = narrow(timebase.microseconds(frame))?;
    let track = project.track(track)?;
    let Some(clip) = track.clip_at(frame).filter(|_| track.kind.is_picture()) else {
        return Ok(VideoFrame::Gap { output_us });
    };
    let (width, height, rotation) = stored_size(project, clip)?;
    let placement = clip.placement_at(frame);
    let rect = place(project.canvas, width, height, rotation, &placement)?;
    let turn = turn(Angle(placement.angle));
    let is_soft = turn != Turn::NONE || !clip.animation.is_empty();
    if let Some(text) = &clip.text {
        return Ok(VideoFrame::Text {
            clip: clip.id,
            size: text_size(project.canvas, text.size, placement.scale)?,
            largest: text_size(project.canvas, text.size, clip.largest_scale())?,
            rect,
            turn,
            is_soft,
            output_us,
        });
    }
    let asset = project.asset(clip.asset)?;
    if track.kind == TrackKind::Image {
        return Ok(VideoFrame::Image {
            asset: asset.id,
            rect,
            turn,
            is_soft,
            output_us,
        });
    }
    let missing = VideoFrame::Missing {
        asset: asset.id,
        output_us,
    };
    let Some(table) = index(asset.id) else {
        return Ok(missing);
    };

    let k = frame - clip.start + clip.source_in;
    let Some(position) = timebase.source_frame(k, table) else {
        return Ok(missing);
    };
    let Some(us) = table.get(position) else {
        return Ok(missing);
    };
    Ok(VideoFrame::Picture {
        asset: asset.id,
        source_frame: i64::try_from(position).map_err(|_| Error::FrameOutOfRange)?,
        source_us: us + asset.origin_us,
        rect,
        rotation,
        turn,
        is_soft,
        output_us,
    })
}

/// The stored width and height of a clip's picture, and the turn that makes it upright. A text
/// is as large as the canvas.
pub(crate) fn stored_size(project: &Project, clip: &Clip) -> Result<(u32, u32, Rotation), Error> {
    if clip.text.is_some() {
        let canvas = project.canvas;
        return Ok((canvas.width, canvas.height, Rotation::None));
    }
    let asset = project.asset(clip.asset)?;
    Ok((asset.width, asset.height, asset.rotation))
}

/// The lowest track that has to be drawn. Only a video can hide what is below it, because
/// images and text can be transparent.
pub(crate) fn lowest_visible<'a>(
    project: &Project,
    timebase: Timebase,
    index: impl Fn(AssetId) -> Option<&'a [i64]>,
    frame: Frame,
) -> Result<TrackId, Error> {
    check_frame(frame)?;
    for track in project.tracks.iter().rev() {
        if track.kind != TrackKind::Video {
            continue;
        }
        let shown = video(project, timebase, &index, track.id, frame)?;
        if matches!(shown, VideoFrame::Picture { rect, turn, .. } if rect.covers(turn, project.canvas))
        {
            return Ok(track.id);
        }
    }
    let mut pictures = project.tracks.iter().filter(|t| t.kind.is_picture());
    pictures.next().map(|t| t.id).ok_or(Error::InvalidLayers)
}

/// The thumbnails of a clip that are in view from `from` up to but not including `to`.
///
/// Each stands for the smallest power of two of frames that is at least `at_least`. They are
/// counted from the start of the media, so moving or trimming a clip keeps the same ones, and
/// zooming out keeps every other one. Only the first can start later, with the clip itself.
#[allow(clippy::too_many_arguments)] // They are all numbers from one call over the bridge.
pub(crate) fn filmstrip(
    asset: &Asset,
    table: Option<&[i64]>,
    timebase: Timebase,
    clip: Span,
    from: Frame,
    to: Frame,
    at_least: Frame,
    out: &mut Vec<Thumbnail>,
) -> Result<(), Error> {
    out.clear();
    for frame in [clip.start, clip.length, clip.source_in, from, to, at_least] {
        check_frame(frame)?;
    }
    let step = u64::try_from(at_least)
        .ok()
        .filter(|n| *n > 0)
        .and_then(u64::checked_next_power_of_two)
        .and_then(|n| i64::try_from(n).ok())
        .ok_or(Error::FrameOutOfRange)?;
    let (first, last) = (from.max(clip.start), to.min(clip.start + clip.length));
    if (last - first) / step > MAX_THUMBNAILS {
        return Err(Error::FrameOutOfRange);
    }
    let Some(table) = table.filter(|_| first < last) else {
        return Ok(());
    };

    // Added to a timeline frame, this gives the frame of the media.
    let shift = clip.source_in - clip.start;
    let mut mark = (first + shift).div_euclid(step) * step;
    while mark - shift < last {
        let k = mark.max(clip.source_in);
        mark += step;
        let Some(position) = timebase.source_frame(k, table) else {
            continue;
        };
        let Some(us) = table.get(position) else {
            continue;
        };
        out.push(Thumbnail {
            start: k - shift,
            end: (mark - shift).min(clip.start + clip.length),
            source_frame: i64::try_from(position).map_err(|_| Error::FrameOutOfRange)?,
            source_us: us + asset.origin_us,
        });
    }
    Ok(())
}

pub(crate) fn audio(
    project: &Project,
    timebase: Timebase,
    track: TrackId,
    start: Frame,
    end: Frame,
    out: &mut Vec<AudioSegment>,
) -> Result<(), Error> {
    out.clear();
    check_frame(start)?;
    check_frame(end)?;
    if end < start {
        return Err(Error::FrameOutOfRange);
    }
    let track = project.track(track)?;
    if !track.kind.is_timed() {
        return Ok(());
    }
    let clips = &track.clips;
    let first = clips.partition_point(|c| c.end() <= start);
    for clip in clips.iter().skip(first).take_while(|c| c.start < end) {
        let asset = project.asset(clip.asset)?;
        let Some(audio_origin_us) = asset.audio_origin_us else {
            continue;
        };
        let from = timebase.samples(clip.start.max(start));
        let to = timebase.samples(clip.end().min(end));
        // This offset is the same for every part of a clip that was split or trimmed,
        // which is what makes cuts seamless. Do not compute it from `source_in` alone.
        let offset = timebase.samples(clip.source_in - clip.start)
            - audio_lead(asset.origin_us, audio_origin_us);
        out.push(AudioSegment {
            asset: asset.id,
            timeline_sample: narrow(from)?,
            source_sample: narrow(from + offset)?,
            count: narrow(to - from)?,
        });
    }
    Ok(())
}
