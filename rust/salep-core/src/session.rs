// SPDX-License-Identifier: GPL-3.0-or-later
//! An open project: its current state, its history, and its timestamp tables.

use std::collections::{HashMap, VecDeque};
use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::animation::{KeyInfo, Property};
use crate::command::Command;
use crate::error::Error;
use crate::model::{
    Asset, AssetId, AssetKind, Canvas, Clip, ClipId, NewMedia, Project, Rotation, Track, TrackId,
    TrackKind,
};
use crate::placement::{self, Adjust, Gesture, Moved, Part};
use crate::resolve::{self, AudioSegment, Thumbnail, VideoFrame};
use crate::snap::{self, Grip, Span};
use crate::time::{Frame, Timebase, check_frame, narrow};

/// The format of v0.1.0: one video track and nothing else.
const FIRST_SCHEMA: u32 = 1;
/// Adds layers, angles and keys. It is only written for projects that use them.
const SECOND_SCHEMA: u32 = 2;
const UNDO_STEPS: usize = 200;

/// The project file. The order of the fields is the order in the file.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ProjectFile {
    schema_version: u32,
    name: String,
    timebase: Timebase,
    canvas: Canvas,
    next_id: u64,
    assets: Vec<Arc<Asset>>,
    tracks: Vec<Arc<Track>>,
}

/// Read first, because other versions can have other fields.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SchemaVersion {
    schema_version: u32,
}

/// What the app needs to draw the editor.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct State {
    project: ProjectFile,
    /// Where to draw keys, for clips that have any.
    keys: Vec<ClipKeys>,
    /// The app has to stop playback before the frame numbers change.
    undo_changes_rate: bool,
    redo_changes_rate: bool,
    length: Frame,
    revision: u64,
    can_undo: bool,
    can_redo: bool,
    media: Vec<Media>,
}

#[derive(Serialize)]
struct ClipKeys {
    clip: ClipId,
    /// Each frame once, without those that the clip hides.
    frames: Vec<Frame>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Media {
    asset: AssetId,
    length: Frame,
    has_index: bool,
    /// The size of the upright picture.
    width: u32,
    height: u32,
}

/// An open project.
///
/// Undo only moves between values of [`Project`]. Everything else here is outside the
/// history on purpose:
/// - `next_id` only goes up, so an ID is never used twice.
/// - `indexes` keeps every timestamp table until the project closes, so undoing and
///   redoing an import never has to read the media again.
#[derive(Debug)]
pub struct Session {
    next_id: u64,
    indexes: HashMap<AssetId, Vec<i64>>,
    revision: u64,
    current: Project,
    undo: VecDeque<Project>,
    redo: Vec<Project>,
}

impl Session {
    /// Starts a new project with one empty video track.
    pub fn create(name: &str, timebase: Timebase, canvas: Canvas) -> Result<Self, Error> {
        let track = Track::new(TrackId(1), TrackKind::Video);
        let project = Project {
            name: name.trim().to_owned(),
            timebase,
            canvas,
            assets: Vec::new(),
            tracks: vec![Arc::new(track)],
        };
        Self::new(2, project)
    }

    /// Opens a project file. Its timestamp tables have to be attached afterwards.
    pub fn open(json: &[u8]) -> Result<Self, Error> {
        let SchemaVersion { schema_version } = serde_json::from_slice(json)?;
        if !(FIRST_SCHEMA..=SECOND_SCHEMA).contains(&schema_version) {
            return Err(Error::UnsupportedSchema(schema_version));
        }
        let file: ProjectFile = serde_json::from_slice(json)?;
        let project = Project {
            name: file.name,
            timebase: file.timebase,
            canvas: file.canvas,
            assets: file.assets,
            tracks: file.tracks,
        };
        Self::new(file.next_id, project)
    }

    fn new(next_id: u64, project: Project) -> Result<Self, Error> {
        project.check(next_id)?;
        Ok(Self {
            next_id,
            indexes: HashMap::new(),
            revision: 0,
            current: project,
            undo: VecDeque::new(),
            redo: Vec::new(),
        })
    }

    fn file(&self) -> ProjectFile {
        ProjectFile {
            schema_version: if self.current.needs_version_2() {
                SECOND_SCHEMA
            } else {
                FIRST_SCHEMA
            },
            name: self.current.name.clone(),
            timebase: self.timebase(),
            canvas: self.current.canvas,
            next_id: self.next_id,
            assets: self.current.assets.clone(),
            tracks: self.current.tracks.clone(),
        }
    }

    /// The project file. The same edits always give the same bytes.
    pub fn to_json(&self) -> Result<Vec<u8>, Error> {
        let mut json = serde_json::to_vec_pretty(&self.file())?;
        json.push(b'\n');
        Ok(json)
    }

    /// The project and everything else the app needs to draw the editor, as JSON.
    pub fn state_json(&self) -> Result<Vec<u8>, Error> {
        let media = |asset: &Arc<Asset>| {
            let (width, height) = asset.upright();
            Ok(Media {
                asset: asset.id,
                length: asset.check(self.timebase())?,
                has_index: asset.kind != AssetKind::Video || self.indexes.contains_key(&asset.id),
                width,
                height,
            })
        };
        let clips = self.current.tracks.iter().flat_map(|t| &t.clips);
        let keys = |clip: &Clip| ClipKeys {
            clip: clip.id,
            frames: clip.visible_keys(),
        };
        Ok(serde_json::to_vec(&State {
            project: self.file(),
            undo_changes_rate: self.changes_rate(self.undo.back()),
            redo_changes_rate: self.changes_rate(self.redo.last()),
            keys: clips
                .filter(|c| !c.animation.is_empty())
                .map(keys)
                .collect(),
            length: self.length(),
            revision: self.revision,
            can_undo: self.can_undo(),
            can_redo: self.can_redo(),
            media: self
                .current
                .assets
                .iter()
                .map(media)
                .collect::<Result<_, Error>>()?,
        })?)
    }

    /// The frame rate.
    pub fn timebase(&self) -> Timebase {
        self.current.timebase
    }

    /// The first audio sample of a frame, for playback.
    pub fn sample_at(&self, frame: Frame) -> Result<i64, Error> {
        check_frame(frame)?;
        narrow(self.current.timebase.samples(frame))
    }

    /// The frame to show while `sample` is heard.
    pub fn frame_at_sample(&self, sample: i64) -> Result<Frame, Error> {
        let frame = narrow(self.current.timebase.frame_at_sample(sample))?;
        check_frame(frame)?;
        Ok(frame)
    }

    fn changes_rate(&self, to: Option<&Project>) -> bool {
        to.is_some_and(|project| project.timebase != self.timebase())
    }

    /// The current state.
    pub fn project(&self) -> &Project {
        &self.current
    }

    /// The ID the next new item will get.
    pub fn next_id(&self) -> u64 {
        self.next_id
    }

    /// Goes up by one with every change, including undo and redo.
    pub fn revision(&self) -> u64 {
        self.revision
    }

    /// Frames up to the end of the last clip.
    pub fn length(&self) -> Frame {
        self.current.length()
    }

    /// Whether [`Session::undo`] would work.
    pub fn can_undo(&self) -> bool {
        !self.undo.is_empty()
    }

    /// Whether [`Session::redo`] would work.
    pub fn can_redo(&self) -> bool {
        !self.redo.is_empty()
    }

    /// Imports media. `timestamps` are the video timestamps exactly as the file has them,
    /// in any order. Images and sound have none.
    ///
    /// With `place`, a clip of it also goes where [`Session::place`] says for that track and
    /// frame. Both are one undo step.
    pub fn add_asset(
        &mut self,
        new: impl Into<NewMedia>,
        timestamps: Vec<i64>,
        place: Option<(TrackId, Frame)>,
    ) -> Result<AssetId, Error> {
        self.import(new.into(), timestamps, |project, asset| {
            let Some((track, frame)) = place else {
                return Ok(None);
            };
            let Span {
                start,
                length,
                source_in,
            } = snap::place(project.track(track)?, asset, project.timebase, frame)?;
            Ok(Some(Command::InsertClip {
                track,
                asset: asset.id,
                start,
                length,
                source_in,
            }))
        })
    }

    /// Imports media like [`Session::add_asset`] and does [`Command::AddToLayer`] with it, in one
    /// undo step.
    pub fn add_to_layer(
        &mut self,
        new: impl Into<NewMedia>,
        timestamps: Vec<i64>,
        start: Frame,
    ) -> Result<AssetId, Error> {
        self.import(new.into(), timestamps, |_, asset| {
            let asset = asset.id;
            Ok(Some(Command::AddToLayer { asset, start }))
        })
    }

    fn import(
        &mut self,
        new: NewMedia,
        timestamps: Vec<i64>,
        then: impl FnOnce(&Project, &Asset) -> Result<Option<Command>, Error>,
    ) -> Result<AssetId, Error> {
        let id = AssetId(self.next_id);
        let (asset, table) = new_asset(id, new, timestamps)?;
        let (mut project, mut next_id) = (self.current.clone(), self.next_id + 1);
        let asset = Arc::new(asset);
        project.assets.push(asset.clone());
        if let Some(command) = then(&project, &asset)? {
            command.run(&mut project, &mut next_id)?;
        }
        self.commit(project, next_id)?;
        if let Some(table) = table {
            self.indexes.insert(id, table);
        }
        Ok(id)
    }

    /// Gives an asset its timestamp table after the project was opened. This is not an
    /// edit. `timestamps` are the same values that were given to [`Session::add_asset`].
    pub fn attach_index(&mut self, id: AssetId, timestamps: Vec<i64>) -> Result<(), Error> {
        let asset = self.current.asset(id)?;
        if self.indexes.contains_key(&id) {
            return Err(Error::IndexAlreadyAttached(id));
        }
        let (origin_us, table) = normalise(timestamps)?;
        let matches = origin_us == asset.origin_us
            && count(&table) == asset.frame_count
            && table.last().is_some_and(|last| *last < asset.duration_us);
        if !matches {
            return Err(Error::IndexMismatch(id));
        }
        self.indexes.insert(id, table);
        Ok(())
    }

    /// Makes one edit, or fails and changes nothing.
    pub fn apply(&mut self, command: &Command) -> Result<(), Error> {
        let (mut project, mut next_id) = (self.current.clone(), self.next_id);
        command.run(&mut project, &mut next_id)?;
        self.commit(project, next_id)
    }

    /// Removes empty layers from a new state, checks it and makes it current. A state that is no different is not an
    /// undo step.
    fn commit(&mut self, mut project: Project, next_id: u64) -> Result<(), Error> {
        project.remove_empty_layers();
        project.check(next_id)?;
        if project == self.current {
            return Ok(());
        }
        self.next_id = next_id;
        self.undo
            .push_back(std::mem::replace(&mut self.current, project));
        if self.undo.len() > UNDO_STEPS {
            self.undo.pop_front();
        }
        self.redo.clear();
        self.revision += 1;
        Ok(())
    }

    /// Goes back one edit.
    pub fn undo(&mut self) -> Result<(), Error> {
        let project = self.undo.pop_back().ok_or(Error::NothingToUndo)?;
        self.redo
            .push(std::mem::replace(&mut self.current, project));
        self.revision += 1;
        Ok(())
    }

    /// Repeats the last edit that was undone.
    pub fn redo(&mut self) -> Result<(), Error> {
        let project = self.redo.pop().ok_or(Error::NothingToRedo)?;
        self.undo
            .push_back(std::mem::replace(&mut self.current, project));
        self.revision += 1;
        Ok(())
    }

    /// Where a drag to `frame` lands.
    ///
    /// `length` is the length of the clip being moved, or 0 for a single point such as an
    /// edge or the playhead. Leave out `playhead` when dragging the playhead itself.
    pub fn snap(
        &self,
        frame: Frame,
        length: Frame,
        playhead: Option<Frame>,
        threshold: Frame,
        exclude: Option<ClipId>,
    ) -> Result<Frame, Error> {
        snap::snap(&self.current, frame, length, playhead, threshold, exclude)
    }

    /// Where a clip would be if the finger that drags it let go at `frame`, and the frame to put
    /// in the matching command. That command never fails.
    ///
    /// It snaps like [`Session::snap`]. Places that are taken, or past the end of the media,
    /// become the nearest one that is possible.
    pub fn drag(
        &self,
        clip: ClipId,
        grip: Grip,
        frame: Frame,
        playhead: Option<Frame>,
        threshold: Frame,
    ) -> Result<(Frame, Span), Error> {
        snap::drag(
            &self.current,
            self.timebase(),
            clip,
            grip,
            frame,
            playhead,
            threshold,
        )
    }

    /// Where a new clip of an asset goes. In a gap it starts at `frame` and stops at the next
    /// clip. Otherwise it goes after the last clip.
    pub fn place(&self, track: TrackId, asset: AssetId, frame: Frame) -> Result<Span, Error> {
        let track = self.current.track(track)?;
        snap::place(track, self.current.asset(asset)?, self.timebase(), frame)
    }

    /// Replaces `out` with the pictures in the filmstrip of a clip, for the frames from `from`
    /// up to but not including `to`. There are none while the asset has no timestamp table.
    ///
    /// Each one stands for the smallest power of two of frames that is at least `at_least`. The
    /// clip does not have to exist, so this also works for one that is being dragged.
    pub fn filmstrip(
        &self,
        asset: AssetId,
        clip: Span,
        from: Frame,
        to: Frame,
        at_least: Frame,
        out: &mut Vec<Thumbnail>,
    ) -> Result<(), Error> {
        let table = self.indexes.get(&asset).map(Vec::as_slice);
        let asset = self.current.asset(asset)?;
        resolve::filmstrip(asset, table, self.timebase(), clip, from, to, at_least, out)
    }

    /// What a track shows at a frame. This does not allocate.
    pub fn resolve_video(&self, track: TrackId, frame: Frame) -> Result<VideoFrame, Error> {
        let index = |id| self.indexes.get(&id).map(Vec::as_slice);
        resolve::video(&self.current, self.timebase(), index, track, frame)
    }

    /// The lowest track that has to be drawn at a frame. A video that covers the whole canvas
    /// hides everything below it. This does not allocate.
    pub fn lowest_visible(&self, frame: Frame) -> Result<TrackId, Error> {
        let index = |id| self.indexes.get(&id).map(Vec::as_slice);
        resolve::lowest_visible(&self.current, self.timebase(), index, frame)
    }

    /// Where the picture of a clip goes when fingers move, zoom and turn it from where it is at a
    /// frame.
    ///
    /// Within `threshold`, in 1/256 canvas pixels, it snaps to the middle and the edges of the
    /// canvas. If that is more than 0, an angle that is turned snaps to every 45 degrees. The
    /// centre of the picture stays on the canvas, so it can't get lost.
    pub fn move_picture(
        &self,
        clip: ClipId,
        frame: Frame,
        gesture: Gesture,
        threshold: i64,
    ) -> Result<Moved, Error> {
        check_frame(frame)?;
        let clip = self.picture(clip)?;
        let size = resolve::stored_size(&self.current, clip)?;
        let from = clip.placement_at(frame);
        let moved = placement::move_by(self.current.canvas, size, &from, gesture, threshold)?;
        Ok(with_edges(moved, clip))
    }

    /// Where the picture of a clip goes when one number of its placement at a frame changes. The
    /// result is the nearest one that is possible.
    pub fn adjust_picture(
        &self,
        clip: ClipId,
        frame: Frame,
        part: Part,
        change: Adjust,
    ) -> Result<Moved, Error> {
        check_frame(frame)?;
        let clip = self.picture(clip)?;
        let size = resolve::stored_size(&self.current, clip)?;
        let from = clip.placement_at(frame);
        let moved = placement::adjust(self.current.canvas, size, &from, part, change)?;
        Ok(with_edges(moved, clip))
    }

    /// The keys of one property around a frame.
    pub fn key_info(
        &self,
        clip: ClipId,
        property: Property,
        frame: Frame,
    ) -> Result<KeyInfo, Error> {
        self.picture(clip)?.key_info(property, frame)
    }

    /// Where the keys at `from` would be if the finger that drags them let go at `to`, as the
    /// frame for [`Command::MoveKeys`]. That command never fails.
    pub fn drag_key(
        &self,
        clip: ClipId,
        from: Frame,
        to: Frame,
        playhead: Option<Frame>,
        threshold: Frame,
    ) -> Result<Frame, Error> {
        snap::drag_key(self.picture(clip)?, from, to, playhead, threshold)
    }

    /// A clip that can be seen.
    fn picture(&self, clip: ClipId) -> Result<&Clip, Error> {
        let (track, clip) = self.current.clip(clip)?;
        if track.kind.is_picture() {
            Ok(clip)
        } else {
            Err(Error::WrongLayer(track.id))
        }
    }

    /// Replaces `out` with what a track plays from `start` up to but not including `end`.
    pub fn resolve_audio(
        &self,
        track: TrackId,
        start: Frame,
        end: Frame,
        out: &mut Vec<AudioSegment>,
    ) -> Result<(), Error> {
        resolve::audio(&self.current, self.timebase(), track, start, end, out)
    }
}

/// An animated picture always has soft edges, so that they don't change while it moves.
fn with_edges(moved: Moved, clip: &Clip) -> Moved {
    Moved {
        is_soft: moved.is_soft || !clip.animation.is_empty(),
        ..moved
    }
}

/// The asset for new media, and its timestamp table if it is a video.
fn new_asset(
    id: AssetId,
    new: NewMedia,
    timestamps: Vec<i64>,
) -> Result<(Asset, Option<Vec<i64>>), Error> {
    let still = Asset {
        id,
        kind: AssetKind::Image,
        uri: String::new(),
        name: String::new(),
        origin_us: 0,
        duration_us: 0,
        frame_count: 0,
        audio_origin_us: None,
        width: 0,
        height: 0,
        rotation: Rotation::None,
    };
    if !matches!(new, NewMedia::Video(_)) && !timestamps.is_empty() {
        return Err(Error::InvalidTimestamps("only a video has them"));
    }
    match new {
        NewMedia::Video(new) => {
            let (origin_us, table) = normalise(timestamps)?;
            let asset = Asset {
                id,
                kind: AssetKind::Video,
                uri: new.uri,
                name: new.name,
                origin_us,
                duration_us: new.duration_us,
                frame_count: count(&table),
                audio_origin_us: new.audio_origin_us,
                width: new.width,
                height: new.height,
                rotation: Rotation::try_from(new.rotation)?,
            };
            if table.last().is_some_and(|last| *last >= asset.duration_us) {
                return Err(Error::InvalidAsset("a frame starts after its end"));
            }
            Ok((asset, Some(table)))
        }
        NewMedia::Image(new) => {
            let asset = Asset {
                uri: new.uri,
                name: new.name,
                width: new.width,
                height: new.height,
                ..still
            };
            Ok((asset, None))
        }
        NewMedia::Audio(new) => {
            let asset = Asset {
                kind: AssetKind::Audio,
                uri: new.uri,
                name: new.name,
                duration_us: new.duration_us,
                audio_origin_us: Some(new.audio_origin_us),
                ..still
            };
            Ok((asset, None))
        }
    }
}

/// Sorts timestamps into display order and shifts them so the first is 0. Returns the
/// first original value too.
fn normalise(mut timestamps: Vec<i64>) -> Result<(i64, Vec<i64>), Error> {
    timestamps.sort_unstable();
    let (Some(first), Some(last)) = (timestamps.first().copied(), timestamps.last()) else {
        return Err(Error::InvalidTimestamps("there are none"));
    };
    if last.checked_sub(first).is_none() {
        return Err(Error::InvalidTimestamps("they are too far apart"));
    }
    if timestamps.windows(2).any(|pair| pair[0] == pair[1]) {
        return Err(Error::InvalidTimestamps("two frames have the same time"));
    }
    timestamps.iter_mut().for_each(|t| *t -= first);
    Ok((first, timestamps))
}

fn count(table: &[i64]) -> i64 {
    i64::try_from(table.len()).unwrap_or(i64::MAX)
}
