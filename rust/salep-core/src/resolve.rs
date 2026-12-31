// SPDX-License-Identifier: GPL-3.0-or-later
//! What to draw and what to play at a given frame.

use crate::error::Error;
use crate::model::{AssetId, Project, Rotation, TrackId};
use crate::placement::{Rect, place};
use crate::time::{Frame, Timebase, audio_lead, check_frame, narrow};

/// What a track shows at one frame. `output_us` is the time of that frame.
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

pub(crate) fn video<'a>(
    project: &Project,
    timebase: Timebase,
    index: impl FnOnce(AssetId) -> Option<&'a [i64]>,
    track: TrackId,
    frame: Frame,
) -> Result<VideoFrame, Error> {
    check_frame(frame)?;
    let output_us = narrow(timebase.microseconds(frame))?;
    let Some(clip) = project.track(track)?.clip_at(frame) else {
        return Ok(VideoFrame::Gap { output_us });
    };
    let asset = project.asset(clip.asset)?;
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
        rect: place(
            project.canvas,
            asset.width,
            asset.height,
            asset.rotation,
            &clip.placement,
        )?,
        rotation: asset.rotation,
        output_us,
    })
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
    let clips = &project.track(track)?.clips;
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
