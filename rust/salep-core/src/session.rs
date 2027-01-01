// SPDX-License-Identifier: GPL-3.0-or-later
//! An open project: its current state, its history, and its timestamp tables.

use std::collections::{HashMap, VecDeque};
use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::command::Command;
use crate::error::Error;
use crate::model::{
    Asset, AssetId, Canvas, ClipId, NewAsset, Project, Rotation, Track, TrackId, TrackKind,
};
use crate::resolve::{self, AudioSegment, VideoFrame};
use crate::snap;
use crate::time::{Frame, Timebase};

const SCHEMA_VERSION: u32 = 1;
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
    length: Frame,
    revision: u64,
    can_undo: bool,
    can_redo: bool,
    media: Vec<Media>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Media {
    asset: AssetId,
    length: Frame,
    has_index: bool,
}

/// An open project.
///
/// Undo only moves between values of [`Project`]. Everything else here is outside the
/// history on purpose:
/// - `timebase` is locked when the project is created.
/// - `next_id` only goes up, so an ID is never used twice.
/// - `indexes` keeps every timestamp table until the project closes, so undoing and
///   redoing an import never has to read the media again.
#[derive(Debug)]
pub struct Session {
    timebase: Timebase,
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
        let track = Track {
            id: TrackId(1),
            kind: TrackKind::Video,
            clips: Vec::new(),
        };
        let project = Project {
            name: name.trim().to_owned(),
            canvas,
            assets: Vec::new(),
            tracks: vec![Arc::new(track)],
        };
        Self::new(timebase, 2, project)
    }

    /// Opens a project file. Its timestamp tables have to be attached afterwards.
    pub fn open(json: &[u8]) -> Result<Self, Error> {
        let SchemaVersion { schema_version } = serde_json::from_slice(json)?;
        if schema_version != SCHEMA_VERSION {
            return Err(Error::UnsupportedSchema(schema_version));
        }
        let file: ProjectFile = serde_json::from_slice(json)?;
        let project = Project {
            name: file.name,
            canvas: file.canvas,
            assets: file.assets,
            tracks: file.tracks,
        };
        Self::new(file.timebase, file.next_id, project)
    }

    fn new(timebase: Timebase, next_id: u64, project: Project) -> Result<Self, Error> {
        project.check(timebase, next_id)?;
        Ok(Self {
            timebase,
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
            schema_version: SCHEMA_VERSION,
            name: self.current.name.clone(),
            timebase: self.timebase,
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
            Ok(Media {
                asset: asset.id,
                length: asset.check(self.timebase)?,
                has_index: self.indexes.contains_key(&asset.id),
            })
        };
        Ok(serde_json::to_vec(&State {
            project: self.file(),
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

    /// The locked frame rate.
    pub fn timebase(&self) -> Timebase {
        self.timebase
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
    /// in any order.
    ///
    /// With `append_to`, a clip of the whole video also goes after the last clip on that
    /// track. Both are one undo step.
    pub fn add_asset(
        &mut self,
        new: NewAsset,
        timestamps: Vec<i64>,
        append_to: Option<TrackId>,
    ) -> Result<AssetId, Error> {
        let (origin_us, table) = normalise(timestamps)?;
        let id = AssetId(self.next_id);
        let asset = Asset {
            id,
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
        let length = asset.check(self.timebase)?;
        let (mut project, mut next_id) = (self.current.clone(), self.next_id + 1);
        project.assets.push(Arc::new(asset));
        if let Some(track) = append_to {
            let start = project.track(track)?.end();
            let command = Command::InsertClip {
                track,
                asset: id,
                start,
                length,
                source_in: 0,
            };
            command.run(&mut project, &mut next_id)?;
        }
        self.commit(project, next_id)?;
        self.indexes.insert(id, table);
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

    /// Checks a new state and makes it current. A state that is no different is not an
    /// undo step.
    fn commit(&mut self, project: Project, next_id: u64) -> Result<(), Error> {
        project.check(self.timebase, next_id)?;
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

    /// What a track shows at a frame. This does not allocate.
    pub fn resolve_video(&self, track: TrackId, frame: Frame) -> Result<VideoFrame, Error> {
        let index = |id| self.indexes.get(&id).map(Vec::as_slice);
        resolve::video(&self.current, self.timebase, index, track, frame)
    }

    /// Replaces `out` with what a track plays from `start` up to but not including `end`.
    pub fn resolve_audio(
        &self,
        track: TrackId,
        start: Frame,
        end: Frame,
        out: &mut Vec<AudioSegment>,
    ) -> Result<(), Error> {
        resolve::audio(&self.current, self.timebase, track, start, end, out)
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
