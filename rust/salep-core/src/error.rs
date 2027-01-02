// SPDX-License-Identifier: GPL-3.0-or-later
use std::fmt;

use crate::model::{AssetId, ClipId, TrackId};

/// Why a request was refused. A refused request changes nothing.
#[derive(Debug, Clone, PartialEq, Eq)]
#[allow(missing_docs)] // Each variant is explained by its message below.
pub enum Error {
    InvalidTimebase,
    InvalidName,
    InvalidCanvas,
    InvalidPlacement,
    InvalidRotation,
    InvalidCurve,
    InvalidKeys,
    UnknownKey,
    KeyOverlap,
    KeyOutsideClip,
    InvalidAsset(&'static str),
    InvalidTimestamps(&'static str),
    InvalidText,
    InvalidVolume,
    InvalidLayers,
    TooManyLayers,
    /// Holds the layer that is of another kind.
    WrongLayer(TrackId),
    AssetTooShort,
    FrameOutOfRange,
    SourceOutOfRange,
    EmptyClip,
    /// Holds the clip that is in the way.
    Overlap(ClipId),
    SplitOutsideClip,
    UnknownAsset(AssetId),
    UnknownTrack(TrackId),
    UnknownClip(ClipId),
    IndexMismatch(AssetId),
    IndexAlreadyAttached(AssetId),
    NothingToUndo,
    NothingToRedo,
    InvalidIds,
    UnsupportedSchema(u32),
    InvalidJson(String),
}

impl Error {
    /// A fixed name for the kind of error. The app uses it to choose its own words.
    pub fn code(&self) -> &'static str {
        match self {
            Self::InvalidTimebase => "invalidTimebase",
            Self::InvalidName => "invalidName",
            Self::InvalidCanvas => "invalidCanvas",
            Self::InvalidPlacement => "invalidPlacement",
            Self::InvalidRotation => "invalidRotation",
            Self::InvalidCurve => "invalidCurve",
            Self::InvalidKeys => "invalidKeys",
            Self::UnknownKey => "unknownKey",
            Self::KeyOverlap => "keyOverlap",
            Self::KeyOutsideClip => "keyOutsideClip",
            Self::InvalidAsset(_) => "invalidAsset",
            Self::InvalidTimestamps(_) => "invalidTimestamps",
            Self::InvalidText => "invalidText",
            Self::InvalidVolume => "invalidVolume",
            Self::InvalidLayers => "invalidLayers",
            Self::TooManyLayers => "tooManyLayers",
            Self::WrongLayer(_) => "wrongLayer",
            Self::AssetTooShort => "assetTooShort",
            Self::FrameOutOfRange => "frameOutOfRange",
            Self::SourceOutOfRange => "sourceOutOfRange",
            Self::EmptyClip => "emptyClip",
            Self::Overlap(_) => "overlap",
            Self::SplitOutsideClip => "splitOutsideClip",
            Self::UnknownAsset(_) => "unknownAsset",
            Self::UnknownTrack(_) => "unknownTrack",
            Self::UnknownClip(_) => "unknownClip",
            Self::IndexMismatch(_) => "indexMismatch",
            Self::IndexAlreadyAttached(_) => "indexAlreadyAttached",
            Self::NothingToUndo => "nothingToUndo",
            Self::NothingToRedo => "nothingToRedo",
            Self::InvalidIds => "invalidIds",
            Self::UnsupportedSchema(_) => "unsupportedSchema",
            Self::InvalidJson(_) => "invalidJson",
        }
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidTimebase => write!(f, "this frame rate is not supported"),
            Self::InvalidName => write!(f, "a name must have 1 to 100 characters on one line"),
            Self::InvalidCanvas => {
                write!(f, "canvas sides must be even and from 16 to 16384 pixels")
            }
            Self::InvalidPlacement => write!(f, "the offset, scale or angle is out of range"),
            Self::InvalidRotation => write!(f, "rotation must be 0, 90, 180 or 270 degrees"),
            Self::InvalidCurve => write!(f, "the handles of the curve are out of range"),
            Self::InvalidKeys => write!(f, "keyframes are out of order or out of range"),
            Self::UnknownKey => write!(f, "there is no keyframe"),
            Self::KeyOverlap => write!(f, "another keyframe is in the way"),
            Self::KeyOutsideClip => write!(f, "a keyframe must be inside its clip"),
            Self::InvalidAsset(why) => write!(f, "the media cannot be used: {why}"),
            Self::InvalidTimestamps(why) => write!(f, "the frame timestamps cannot be used: {why}"),
            Self::InvalidText => write!(
                f,
                "a text must have 1 to 500 characters, and a size and colour in range"
            ),
            Self::InvalidVolume => write!(f, "the volume must be from 0 to 200"),
            Self::InvalidLayers => write!(f, "a layer is missing, empty or out of order"),
            Self::TooManyLayers => write!(f, "a project can have up to 16 layers"),
            Self::WrongLayer(id) => write!(f, "layer {} is of another kind", id.0),
            Self::AssetTooShort => write!(f, "the media is shorter than one project frame"),
            Self::FrameOutOfRange => write!(f, "the frame number is out of range"),
            Self::SourceOutOfRange => write!(f, "the clip reaches past the end of its media"),
            Self::EmptyClip => write!(f, "a clip must be at least one frame long"),
            Self::Overlap(id) => write!(f, "clip {} is in the way", id.0),
            Self::SplitOutsideClip => write!(f, "the split must be inside the clip"),
            Self::UnknownAsset(id) => write!(f, "there is no asset {}", id.0),
            Self::UnknownTrack(id) => write!(f, "there is no track {}", id.0),
            Self::UnknownClip(id) => write!(f, "there is no clip {}", id.0),
            Self::IndexMismatch(id) => write!(f, "the timestamps do not match asset {}", id.0),
            Self::IndexAlreadyAttached(id) => {
                write!(f, "asset {} already has its timestamps", id.0)
            }
            Self::NothingToUndo => write!(f, "there is nothing to undo"),
            Self::NothingToRedo => write!(f, "there is nothing to redo"),
            Self::InvalidIds => write!(f, "an ID is repeated or was never given out"),
            Self::UnsupportedSchema(v) => write!(f, "project format {v} is not supported"),
            Self::InvalidJson(why) => write!(f, "the JSON cannot be read: {why}"),
        }
    }
}

impl std::error::Error for Error {}

impl From<serde_json::Error> for Error {
    fn from(error: serde_json::Error) -> Self {
        Self::InvalidJson(error.to_string())
    }
}
