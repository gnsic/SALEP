// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 4: the project and the rules that are always true.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::animation::Animation;
use crate::error::Error;
use crate::placement::Placement;
use crate::text::Text;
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

impl AssetId {
    /// Stands for "no media". IDs start at 1, so this is never a real one.
    pub const NONE: Self = Self(0);

    fn none() -> Self {
        Self::NONE
    }

    fn is_none(&self) -> bool {
        *self == Self::NONE
    }
}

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

/// What the app knows about an image before importing it.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct NewImage {
    /// Where the image is.
    pub uri: String,
    /// The file name to show.
    pub name: String,
    /// Width of the upright image.
    pub width: u32,
    /// Height of the upright image.
    pub height: u32,
}

/// What the app knows about a file with sound before importing it.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct NewAudio {
    /// Where the sound is.
    pub uri: String,
    /// The file name to show.
    pub name: String,
    /// How long it is heard.
    pub duration_us: i64,
    /// First timestamp in the file. It is negative if the file starts with samples that are
    /// not meant to be heard.
    pub audio_origin_us: i64,
}

/// Media of any kind, before importing it.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum NewMedia {
    /// A video.
    Video(NewAsset),
    /// An image.
    Image(NewImage),
    /// Sound.
    Audio(NewAudio),
}

impl NewMedia {
    /// Reads the JSON sent by the app. Without a `kind`, it is a video.
    pub fn from_json(json: &[u8]) -> Result<Self, Error> {
        #[derive(Deserialize)]
        struct Kind {
            kind: Option<String>,
        }
        let Kind { kind } = serde_json::from_slice(json)?;
        if kind.is_some() {
            Ok(serde_json::from_slice(json)?)
        } else {
            NewAsset::from_json(json).map(Self::Video)
        }
    }
}

impl From<NewAsset> for NewMedia {
    fn from(new: NewAsset) -> Self {
        Self::Video(new)
    }
}

impl From<NewImage> for NewMedia {
    fn from(new: NewImage) -> Self {
        Self::Image(new)
    }
}

impl From<NewAudio> for NewMedia {
    fn from(new: NewAudio) -> Self {
        Self::Audio(new)
    }
}

/// What imported media is.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum AssetKind {
    /// Pictures with times, and maybe sound.
    #[default]
    Video,
    /// One still picture.
    Image,
    /// Only sound.
    Audio,
}

impl AssetKind {
    /// The layers it can be on.
    pub(crate) fn track_kind(self) -> TrackKind {
        match self {
            Self::Video => TrackKind::Video,
            Self::Image => TrackKind::Image,
            Self::Audio => TrackKind::Audio,
        }
    }

    #[allow(clippy::trivially_copy_pass_by_ref)] // Serde passes a reference.
    fn is_video(&self) -> bool {
        *self == Self::Video
    }
}

/// Imported media.
///
/// An image has no times, and sound has no size. Those fields are then 0.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Asset {
    /// Its ID.
    pub id: AssetId,
    /// What it is.
    #[serde(default, skip_serializing_if = "AssetKind::is_video")]
    pub kind: AssetKind,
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

    /// How long a new clip of it is, if there is room.
    pub(crate) fn new_length(&self, timebase: Timebase) -> Result<Frame, Error> {
        let usable = self.check(timebase)?;
        Ok(match self.kind {
            AssetKind::Image => still_length(timebase),
            AssetKind::Video | AssetKind::Audio => usable,
        })
    }

    /// Checks the asset and returns its usable length in project frames. An image lasts for as
    /// long as anyone wants.
    pub(crate) fn check(&self, timebase: Timebase) -> Result<Frame, Error> {
        let sides = match self.kind {
            AssetKind::Video | AssetKind::Image => 1..=65_535,
            AssetKind::Audio => 0..=0,
        };
        if self.uri.is_empty() {
            return Err(Error::InvalidAsset("it has no location"));
        }
        if !sides.contains(&self.width) || !sides.contains(&self.height) {
            return Err(Error::InvalidAsset("its size is out of range"));
        }
        if self.kind.is_video() && self.frame_count < 1 {
            return Err(Error::InvalidAsset("it has no frames"));
        }
        let unused = match self.kind {
            AssetKind::Video => true,
            AssetKind::Image => {
                (self.origin_us, self.duration_us, self.frame_count) == (0, 0, 0)
                    && self.audio_origin_us.is_none()
                    && self.rotation == Rotation::None
            }
            AssetKind::Audio => {
                (self.origin_us, self.frame_count) == (0, 0) && self.rotation == Rotation::None
            }
        };
        if !unused {
            return Err(Error::InvalidAsset("it has values of another kind"));
        }
        if self.kind == AssetKind::Image {
            return Ok(MAX_FRAME);
        }
        if self.kind == AssetKind::Audio && self.audio_origin_us.is_none() {
            return Err(Error::InvalidAsset("it has no sound"));
        }
        match i64::try_from(timebase.usable_length(self.duration_us)) {
            Ok(0) => Err(Error::AssetTooShort),
            Ok(length) if length <= MAX_FRAME => Ok(length),
            _ => Err(Error::InvalidAsset("it is too long")),
        }
    }
}

/// How long a new clip of an image or a text is: 5 seconds, to the nearest frame.
pub(crate) fn still_length(timebase: Timebase) -> Frame {
    let (num, den) = (i64::from(timebase.num()), i64::from(timebase.den()));
    (2 * 5 * num + den).div_euclid(2 * den)
}

/// Part of an asset or a text, placed on a track.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Clip {
    /// Its ID.
    pub id: ClipId,
    /// The media it shows, or [`AssetId::NONE`] for a text.
    #[serde(default = "AssetId::none", skip_serializing_if = "AssetId::is_none")]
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
    /// How that changes over time. Sound has none.
    #[serde(default, skip_serializing_if = "Animation::is_empty")]
    pub animation: Animation,
    /// What it says, only on a text layer.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text: Option<Text>,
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
        self.change_key_rate(old, new, start)?;
        self.start = start;
        self.length = end - start;
        self.source_in = start - origin;
        // The last frame can reach a little past the end of the media. At the new rate, that
        // can be a frame or two of its own. Without them there would be a black gap.
        self.hold = (end - origin - usable).max(0);
        Ok(())
    }

    /// The same for an image or a text. It has no time of its own, so only its edges matter.
    pub(crate) fn change_still_rate(&mut self, old: Timebase, new: Timebase) -> Result<(), Error> {
        let end = narrow(new.frame_from(old, self.end()))?;
        let start = narrow(new.frame_from(old, self.start))?;
        self.change_key_rate(old, new, start)?;
        self.start = start;
        self.length = end - start;
        Ok(())
    }

    /// Keys belong to a moment on the timeline too. `start` is the new start of the clip.
    fn change_key_rate(&mut self, old: Timebase, new: Timebase, start: Frame) -> Result<(), Error> {
        let old_start = self.start;
        self.animation
            .change_rate(&|at| Ok(narrow(new.frame_from(old, old_start + at))? - start))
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
        self.placement.check()?;
        self.animation.check()
    }
}

/// What a track holds.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum TrackKind {
    /// Video with its own sound.
    Video,
    /// Still pictures.
    Image,
    /// Only sound.
    Audio,
    /// Words.
    Text,
}

impl TrackKind {
    /// What its clips are made of, or `None` for text.
    pub(crate) fn asset_kind(self) -> Option<AssetKind> {
        match self {
            Self::Video => Some(AssetKind::Video),
            Self::Image => Some(AssetKind::Image),
            Self::Audio => Some(AssetKind::Audio),
            Self::Text => None,
        }
    }

    /// Whether its clips go on with time. All others look the same at every moment.
    pub(crate) fn is_timed(self) -> bool {
        matches!(self, Self::Video | Self::Audio)
    }

    /// Whether it can be seen.
    pub(crate) fn is_picture(self) -> bool {
        self != Self::Audio
    }
}

/// The volume that changes nothing, in percent.
const FULL_VOLUME: u32 = 100;
const MAX_VOLUME: u32 = 200;

/// More could need more sound decoders than a phone has.
const MAX_LAYERS: usize = 16;

fn full_volume() -> u32 {
    FULL_VOLUME
}

#[allow(clippy::trivially_copy_pass_by_ref)] // Serde passes a reference.
fn is_full_volume(volume: &u32) -> bool {
    *volume == FULL_VOLUME
}

/// One layer: clips of one kind in order of `start`, never overlapping.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Track {
    /// Its ID.
    pub id: TrackId,
    /// What it holds.
    pub kind: TrackKind,
    /// How loud its sound is, in percent. 0 is silent.
    #[serde(default = "full_volume", skip_serializing_if = "is_full_volume")]
    pub volume: u32,
    /// The clips.
    pub clips: Vec<Clip>,
}

impl Track {
    /// A new layer without clips.
    pub(crate) fn new(id: TrackId, kind: TrackKind) -> Self {
        Self {
            id,
            kind,
            volume: FULL_VOLUME,
            clips: Vec::new(),
        }
    }

    /// Checks the layer itself, without its clips.
    fn check(&self) -> Result<(), Error> {
        if self.volume > MAX_VOLUME {
            return Err(Error::InvalidVolume);
        }
        if !self.kind.is_timed() && self.volume != FULL_VOLUME {
            return Err(Error::WrongLayer(self.id));
        }
        Ok(())
    }

    /// Checks that a clip is of this layer's kind, and returns how much of its media it can use.
    fn usable(
        &self,
        clip: &Clip,
        assets: &BTreeMap<AssetId, (AssetKind, Frame)>,
    ) -> Result<Frame, Error> {
        let Some(wanted) = self.kind.asset_kind() else {
            return match &clip.text {
                Some(text) if clip.asset == AssetId::NONE => text.check().map(|()| MAX_FRAME),
                _ => Err(Error::WrongLayer(self.id)),
            };
        };
        let (kind, usable) = *assets
            .get(&clip.asset)
            .ok_or(Error::UnknownAsset(clip.asset))?;
        let fits = self.kind.is_picture() || clip.animation.is_empty();
        if kind == wanted && clip.text.is_none() && fits {
            Ok(usable)
        } else {
            Err(Error::WrongLayer(self.id))
        }
    }

    /// Whether nothing is there from `start` up to but not including `end`.
    pub(crate) fn is_free(&self, start: Frame, end: Frame) -> bool {
        !self.clips.iter().any(|c| c.start < end && start < c.end())
    }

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

    /// A clip and its track.
    pub(crate) fn clip(&self, id: ClipId) -> Result<(&Track, &Clip), Error> {
        self.tracks
            .iter()
            .find_map(|t| Some((t.as_ref(), t.clips.iter().find(|c| c.id == id)?)))
            .ok_or(Error::UnknownClip(id))
    }

    /// Removes layers without clips. If no video is left, the lowest layer for it stays.
    pub(crate) fn remove_empty_layers(&mut self) {
        let has_video = |t: &Arc<Track>| t.kind == TrackKind::Video && !t.clips.is_empty();
        let keep = if self.tracks.iter().any(has_video) {
            None
        } else {
            self.lowest_video()
        };
        self.tracks
            .retain(|t| !t.clips.is_empty() || Some(t.id) == keep);
    }

    /// The lowest layer for video.
    pub(crate) fn lowest_video(&self) -> Option<TrackId> {
        let mut videos = self.tracks.iter().filter(|t| t.kind == TrackKind::Video);
        videos.next().map(|t| t.id)
    }

    /// Whether v0.1.0 could not read this.
    pub(crate) fn needs_version_2(&self) -> bool {
        let is_plain = |t: &Arc<Track>| t.kind == TrackKind::Video && t.volume == FULL_VOLUME;
        self.tracks.len() != 1
            || !self.tracks.iter().all(is_plain)
            || !self.assets.iter().all(|a| a.kind.is_video())
            || self
                .tracks
                .iter()
                .flat_map(|t| &t.clips)
                .any(|c| c.placement.angle != 0 || !c.animation.is_empty())
    }

    /// There is always a layer for video, only that one can be empty, and sound is below all
    /// pictures.
    fn check_layers(&self) -> Result<(), Error> {
        if self.tracks.len() > MAX_LAYERS {
            return Err(Error::TooManyLayers);
        }
        let is_sound = |t: &&Arc<Track>| t.kind == TrackKind::Audio;
        let is_video = |t: &&Arc<Track>| t.kind == TrackKind::Video;
        let videos = self.tracks.iter().filter(is_video).count();
        let mut empty = self.tracks.iter().filter(|t| t.clips.is_empty());
        let ok = videos > 0
            && empty.all(|t| t.kind == TrackKind::Video && videos == 1)
            && !self
                .tracks
                .iter()
                .skip_while(is_sound)
                .any(|t| is_sound(&t));
        if ok {
            Ok(())
        } else {
            Err(Error::InvalidLayers)
        }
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
            usable.insert(asset.id, (asset.kind, asset.check(self.timebase)?));
        }
        self.check_layers()?;
        for track in &self.tracks {
            new_id(track.id.0)?;
            track.check()?;
            let mut previous: Option<&Clip> = None;
            for clip in &track.clips {
                new_id(clip.id.0)?;
                clip.check(track.usable(clip, &usable)?)?;
                if !track.kind.is_timed() && (clip.source_in, clip.hold) != (0, 0) {
                    return Err(Error::SourceOutOfRange);
                }
                if let Some(p) = previous.filter(|p| p.end() > clip.start) {
                    return Err(Error::Overlap(p.id));
                }
                previous = Some(clip);
            }
        }
        Ok(())
    }
}
