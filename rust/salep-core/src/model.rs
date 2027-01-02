// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 4: the project and the rules that are always true.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::error::Error;
use crate::placement::Placement;
use crate::time::{Frame, MAX_FRAME, Timebase, check_frame, narrow};

macro_rules! id {
    ($(#[$doc:meta])* $name:ident) => {
        $(#[$doc])*
        #[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
        #[serde(transparent)]
        pub struct $name(pub u64);
    };
}
id!(
    /** Identifies imported media. */
    AssetId
);
id!(
    /** Identifies a track. */
    TrackId
);
id!(
    /** Identifies a clip. */
    ClipId
);

/// The size of the finished picture, in pixels.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Canvas {
    /// Pixels across.
    pub width: u32,
    /// Pixels down.
    pub height: u32,
}

impl Canvas {
    pub(crate) fn check(self) -> Result<(), Error> {
        let ok = |side: u32| (16..=16_384).contains(&side) && side.is_multiple_of(2);
        if ok(self.width) && ok(self.height) {
            Ok(())
        } else {
            Err(Error::InvalidCanvas)
        }
    }
}

/// The clockwise turn that makes stored pixels upright.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "u16", into = "u16")]
pub enum Rotation {
    /// Already upright.
    None,
    /// 90 degrees.
    Quarter,
    /// 180 degrees.
    Half,
    /// 270 degrees.
    ThreeQuarters,
}

impl Rotation {
    /// Whether upright width and height are the stored height and width.
    pub fn is_sideways(self) -> bool {
        matches!(self, Self::Quarter | Self::ThreeQuarters)
    }
}

impl TryFrom<u16> for Rotation {
    type Error = Error;

    fn try_from(degrees: u16) -> Result<Self, Error> {
        match degrees {
            0 => Ok(Self::None),
            90 => Ok(Self::Quarter),
            180 => Ok(Self::Half),
            270 => Ok(Self::ThreeQuarters),
            _ => Err(Error::InvalidRotation),
        }
    }
}

impl From<Rotation> for u16 {
    fn from(rotation: Rotation) -> Self {
        match rotation {
            Rotation::None => 0,
            Rotation::Quarter => 90,
            Rotation::Half => 180,
            Rotation::ThreeQuarters => 270,
        }
    }
}

/// What the app knows about media before importing it. The first video timestamp and
/// the frame count come from the timestamp table.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct NewAsset {
    /// Where the media is.
    pub uri: String,
    /// The file name to show.
    pub name: String,
    /// Length of the video track.
    pub duration_us: i64,
    /// First audio timestamp in the file, or `None` without audio.
    #[serde(deserialize_with = "Option::deserialize")] // `null` must be written out
    pub audio_origin_us: Option<i64>,
    /// Stored width, before rotation.
    pub width: u32,
    /// Stored height, before rotation.
    pub height: u32,
    /// Clockwise degrees: 0, 90, 180 or 270.
    pub rotation: u16,
}

impl NewAsset {
    /// Reads the JSON sent by the app.
    pub fn from_json(json: &[u8]) -> Result<Self, Error> {
        Ok(serde_json::from_slice(json)?)
    }
}

/// Imported media.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Asset {
    /// Its ID.
    pub id: AssetId,
    /// Where the media is.
    pub uri: String,
    /// The file name to show.
    pub name: String,
    /// First video timestamp in the file.
    pub origin_us: i64,
    /// Length of the video track.
    pub duration_us: i64,
    /// Number of source frames.
    pub frame_count: i64,
    /// First audio timestamp in the file, or `None` without audio.
    #[serde(deserialize_with = "Option::deserialize")] // `null` must be written out
    pub audio_origin_us: Option<i64>,
    /// Stored width, before rotation.
    pub width: u32,
    /// Stored height, before rotation.
    pub height: u32,
    /// The turn that makes it upright.
    pub rotation: Rotation,
}

impl Asset {
    /// The width and height of the upright picture.
    pub(crate) fn upright(&self) -> (u32, u32) {
        if self.rotation.is_sideways() {
            (self.height, self.width)
        } else {
            (self.width, self.height)
        }
    }

    /// Checks the asset and returns its usable length in project frames.
    pub(crate) fn check(&self, timebase: Timebase) -> Result<Frame, Error> {
        let sides = 1..=65_535;
        if self.uri.is_empty() {
            return Err(Error::InvalidAsset("it has no location"));
        }
        if !sides.contains(&self.width) || !sides.contains(&self.height) {
            return Err(Error::InvalidAsset("its size is out of range"));
        }
        if self.frame_count < 1 {
            return Err(Error::InvalidAsset("it has no frames"));
        }
        match i64::try_from(timebase.usable_length(self.duration_us)) {
            Ok(0) => Err(Error::AssetTooShort),
            Ok(length) if length <= MAX_FRAME => Ok(length),
            _ => Err(Error::InvalidAsset("it is too long")),
        }
    }
}

/// Part of an asset, placed on a track.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Clip {
    /// Its ID.
    pub id: ClipId,
    /// The media it shows.
    pub asset: AssetId,
    /// First timeline frame.
    pub start: Frame,
    /// Length in frames.
    pub length: Frame,
    /// Frames skipped at the start of the media.
    pub source_in: Frame,
    /// How many frames it may go on after its media has ended. The last picture stays, in
    /// silence. Only a change of the frame rate makes this, see [`Clip::change_rate`].
    #[serde(default, skip_serializing_if = "is_zero")]
    pub hold: Frame,
    /// Where its picture goes.
    pub placement: Placement,
}

#[allow(clippy::trivially_copy_pass_by_ref)] // Serde passes a reference.
fn is_zero(frames: &Frame) -> bool {
    *frames == 0
}

impl Clip {
    /// The first frame after the clip.
    pub fn end(&self) -> Frame {
        self.start + self.length
    }

    /// Section 2.6: the same clip on the nearest frames of another rate. `usable` is the usable
    /// length of its asset at the new rate.
    ///
    /// Clips that touch share an edge, and the parts of a clip that was split share an origin.
    /// Converting those, and not the length or `source_in`, keeps both together.
    pub(crate) fn change_rate(
        &mut self,
        old: Timebase,
        new: Timebase,
        usable: Frame,
    ) -> Result<(), Error> {
        let convert = |frame| narrow(new.frame_from(old, frame));
        let (start, end) = (convert(self.start)?, convert(self.end())?);
        let origin = convert(self.start - self.source_in)?;
        self.start = start;
        self.length = end - start;
        self.source_in = start - origin;
        // The last frame can reach a little past the end of the media. At the new rate, that
        // can be a frame or two of its own. Without them there would be a black gap.
        self.hold = (end - origin - usable).max(0);
        Ok(())
    }

    /// Checks the clip against the usable length of its asset.
    pub(crate) fn check(&self, usable: Frame) -> Result<(), Error> {
        if self.length < 1 {
            return Err(Error::EmptyClip);
        }
        check_frame(self.start)?;
        check_frame(self.length)?;
        check_frame(self.end())?;
        check_frame(self.hold)?;
        // Subtracting cannot overflow, but adding `source_in` could.
        if self.source_in < 0 || self.source_in > usable + self.hold - self.length {
            return Err(Error::SourceOutOfRange);
        }
        self.placement.check()
    }
}

/// What a track holds.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum TrackKind {
    /// Video with its own sound.
    Video,
}

/// Clips in order of `start`, never overlapping.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Track {
    /// Its ID.
    pub id: TrackId,
    /// What it holds.
    pub kind: TrackKind,
    /// The clips.
    pub clips: Vec<Clip>,
}

impl Track {
    /// The first frame after the last clip.
    pub(crate) fn end(&self) -> Frame {
        self.clips.last().map_or(0, Clip::end)
    }

    /// The clip that covers `frame`.
    pub(crate) fn clip_at(&self, frame: Frame) -> Option<&Clip> {
        let next = self.clips.partition_point(|c| c.start <= frame);
        self.clips
            .get(next.checked_sub(1)?)
            .filter(|c| frame < c.end())
    }

    /// Puts a clip in its sorted place, unless another clip is in the way.
    pub(crate) fn insert(&mut self, clip: Clip) -> Result<(), Error> {
        if let Some(other) = self
            .clips
            .iter()
            .find(|c| c.start < clip.end() && clip.start < c.end())
        {
            return Err(Error::Overlap(other.id));
        }
        let position = self.clips.partition_point(|c| c.start < clip.start);
        self.clips.insert(position, clip);
        Ok(())
    }
}

/// Everything undo can change.
///
/// Copies share their assets and tracks, so keeping many of them is cheap.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Project {
    /// The name shown in the project list.
    pub name: String,
    /// The frame rate that every frame number in the project counts in.
    pub timebase: Timebase,
    /// Size of the finished picture.
    pub canvas: Canvas,
    /// Imported media, in the order it was added.
    pub assets: Vec<Arc<Asset>>,
    /// Tracks, bottom first.
    pub tracks: Vec<Arc<Track>>,
}

impl Project {
    pub(crate) fn asset(&self, id: AssetId) -> Result<&Asset, Error> {
        self.assets
            .iter()
            .find(|a| a.id == id)
            .map(AsRef::as_ref)
            .ok_or(Error::UnknownAsset(id))
    }

    pub(crate) fn track(&self, id: TrackId) -> Result<&Track, Error> {
        self.tracks
            .iter()
            .find(|t| t.id == id)
            .map(AsRef::as_ref)
            .ok_or(Error::UnknownTrack(id))
    }

    /// Frames up to the end of the last clip.
    pub(crate) fn length(&self) -> Frame {
        self.tracks.iter().map(|t| t.end()).max().unwrap_or(0)
    }

    /// Checks every rule in section 4.
    pub(crate) fn check(&self, next_id: u64) -> Result<(), Error> {
        let blank = self.name.trim().is_empty();
        if blank || self.name.chars().count() > 100 || self.name.contains(char::is_control) {
            return Err(Error::InvalidName);
        }
        self.canvas.check()?;
        let mut ids = BTreeSet::new();
        // IDs also have to fit in Kotlin's signed `Long`.
        let mut new_id = |id: u64| {
            let ok = id >= 1 && id < next_id && ids.insert(id);
            if ok { Ok(()) } else { Err(Error::InvalidIds) }
        };
        if i64::try_from(next_id).is_err() {
            return Err(Error::InvalidIds);
        }

        let mut usable = BTreeMap::new();
        for asset in &self.assets {
            new_id(asset.id.0)?;
            usable.insert(asset.id, asset.check(self.timebase)?);
        }
        for track in &self.tracks {
            new_id(track.id.0)?;
            let mut previous: Option<&Clip> = None;
            for clip in &track.clips {
                new_id(clip.id.0)?;
                clip.check(
                    *usable
                        .get(&clip.asset)
                        .ok_or(Error::UnknownAsset(clip.asset))?,
                )?;
                if let Some(p) = previous.filter(|p| p.end() > clip.start) {
                    return Err(Error::Overlap(p.id));
                }
                previous = Some(clip);
            }
        }
        Ok(())
    }
}
