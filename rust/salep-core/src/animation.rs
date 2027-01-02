// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 2.7: what can change over time in a clip, and how its keys are edited.

use serde::{Deserialize, Serialize};

use crate::error::Error;
use crate::keys::{Angle, Curve, KeyList, Keys, Position, Scale};
use crate::model::Clip;
use crate::placement::Placement;
use crate::time::{Frame, check_frame};

/// The keys of a clip. A value with keys takes the place of the same one in its placement.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Animation {
    /// Both offsets.
    #[serde(default, skip_serializing_if = "Keys::is_empty")]
    pub position: Keys<Position>,
    /// The size.
    #[serde(default, skip_serializing_if = "Keys::is_empty")]
    pub scale: Keys<Scale>,
    /// The turn.
    #[serde(default, skip_serializing_if = "Keys::is_empty")]
    pub angle: Keys<Angle>,
}

/// One of the values in [`Animation`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Property {
    /// Both offsets.
    Position,
    /// The size.
    Scale,
    /// The turn.
    Angle,
}

/// New values for some properties. The others stay as they are.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Values {
    /// Both offsets.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub position: Option<Position>,
    /// The size.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub scale: Option<Scale>,
    /// The turn.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub angle: Option<Angle>,
}

/// What the app shows about the keys of one property at one frame.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeyInfo {
    /// Whether there are keys at all.
    pub is_animated: bool,
    /// Whether one is exactly here.
    pub is_key: bool,
    /// The nearest key before this frame that the clip doesn't hide.
    pub previous: Option<Frame>,
    /// The nearest one after it.
    pub next: Option<Frame>,
    /// How the value changes from here on, if it is on its way to another key.
    pub curve: Option<Curve>,
}

impl Animation {
    /// Whether nothing changes.
    pub fn is_empty(&self) -> bool {
        self.lists().iter().all(|keys| keys.len() == 0)
    }

    fn lists(&self) -> [&dyn KeyList; 3] {
        [&self.position, &self.scale, &self.angle]
    }

    fn lists_mut(&mut self) -> [&mut dyn KeyList; 3] {
        [&mut self.position, &mut self.scale, &mut self.angle]
    }

    fn list(&self, property: Property) -> &dyn KeyList {
        match property {
            Property::Position => &self.position,
            Property::Scale => &self.scale,
            Property::Angle => &self.angle,
        }
    }

    fn list_mut(&mut self, property: Property) -> &mut dyn KeyList {
        match property {
            Property::Position => &mut self.position,
            Property::Scale => &mut self.scale,
            Property::Angle => &mut self.angle,
        }
    }

    /// The frames of all keys, for each property in turn.
    fn frames(&self) -> impl Iterator<Item = Frame> {
        let lists = self.lists().into_iter();
        lists.flat_map(|keys| (0..keys.len()).filter_map(|n| keys.frame(n)))
    }

    pub(crate) fn check(&self) -> Result<(), Error> {
        self.lists().iter().try_for_each(|keys| keys.check())
    }

    /// Moves all keys, because their clip starts `by` frames earlier.
    pub(crate) fn shift(&mut self, by: Frame) {
        for keys in self.lists_mut() {
            keys.shift(by);
        }
    }

    /// Section 2.6: puts every key where `convert` says.
    pub(crate) fn change_rate(
        &mut self,
        convert: &dyn Fn(Frame) -> Result<Frame, Error>,
    ) -> Result<(), Error> {
        let mut lists = self.lists_mut().into_iter();
        lists.try_for_each(|keys| keys.change_rate(convert))
    }
}

impl Placement {
    fn position(&self) -> Position {
        Position {
            x: self.offset_x,
            y: self.offset_y,
        }
    }

    fn scale_value(&self) -> Scale {
        // Every scale that is allowed fits.
        Scale(i32::try_from(self.scale).unwrap_or(i32::MAX))
    }

    /// This placement with other values. One that is out of range still is.
    fn with(mut self, values: Values) -> Self {
        if let Some(Position { x, y }) = values.position {
            (self.offset_x, self.offset_y) = (x, y);
        }
        if let Some(Scale(scale)) = values.scale {
            self.scale = u32::try_from(scale).unwrap_or(0);
        }
        if let Some(Angle(angle)) = values.angle {
            self.angle = angle;
        }
        self
    }

    /// One of its values.
    fn only(&self, property: Property) -> Values {
        let mut values = Values::default();
        match property {
            Property::Position => values.position = Some(self.position()),
            Property::Scale => values.scale = Some(self.scale_value()),
            Property::Angle => values.angle = Some(Angle(self.angle)),
        }
        values
    }
}

impl Clip {
    /// Where its picture goes at a timeline frame. This does not allocate.
    pub fn placement_at(&self, frame: Frame) -> Placement {
        let at = frame - self.start;
        self.placement.with(Values {
            position: self.animation.position.value_at(at),
            scale: self.animation.scale.value_at(at),
            angle: self.animation.angle.value_at(at),
        })
    }

    /// The largest scale that any of its frames has, or a little more.
    pub(crate) fn largest_scale(&self) -> u32 {
        let largest = self.animation.scale.reach(self.length, |scale| scale.0);
        largest.map_or(self.placement.scale, |n| u32::try_from(n).unwrap_or(0))
    }

    /// The frames of its keys that can be seen, each once and in order.
    pub(crate) fn visible_keys(&self) -> Vec<Frame> {
        let frames = self.animation.frames().map(|at| self.start + at);
        let mut frames: Vec<_> = frames.filter(|frame| self.contains(*frame)).collect();
        frames.sort_unstable();
        frames.dedup();
        frames
    }

    fn contains(&self, frame: Frame) -> bool {
        (self.start..self.end()).contains(&frame)
    }

    /// Counts a frame like [`Key::at`](crate::Key::at).
    fn key_frame(&self, frame: Frame) -> Result<Frame, Error> {
        check_frame(frame)?;
        if self.contains(frame) {
            Ok(frame - self.start)
        } else {
            Err(Error::KeyOutsideClip)
        }
    }

    /// Changes values. Those that have keys get one at this frame, unless they are the same.
    pub(crate) fn set_values(&mut self, frame: Frame, values: Values) -> Result<(), Error> {
        check_frame(frame)?;
        let now = self.placement_at(frame);
        let still = |property| self.animation.list(property).len() == 0;
        let position = values.position.filter(|v| *v != now.position());
        let scale = values.scale.filter(|v| *v != now.scale_value());
        let angle = values.angle.filter(|v| *v != Angle(now.angle));
        let without_keys = Values {
            position: position.filter(|_| still(Property::Position)),
            scale: scale.filter(|_| still(Property::Scale)),
            angle: angle.filter(|_| still(Property::Angle)),
        };
        let with_keys = Values {
            position: position.filter(|_| !still(Property::Position)),
            scale: scale.filter(|_| !still(Property::Scale)),
            angle: angle.filter(|_| !still(Property::Angle)),
        };
        self.placement = self.placement.with(without_keys);
        if with_keys == Values::default() {
            return Ok(());
        }
        self.put_keys(self.key_frame(frame)?, with_keys);
        Ok(())
    }

    fn put_keys(&mut self, at: Frame, values: Values) {
        if let Some(position) = values.position {
            self.animation.position.set(at, position);
        }
        if let Some(scale) = values.scale {
            self.animation.scale.set(at, scale);
        }
        if let Some(angle) = values.angle {
            self.animation.angle.set(at, angle);
        }
    }

    /// Makes a key of the value that is seen at a frame.
    pub(crate) fn add_key(&mut self, frame: Frame, property: Property) -> Result<(), Error> {
        let at = self.key_frame(frame)?;
        self.put_keys(at, self.placement_at(frame).only(property));
        Ok(())
    }

    /// Removes a key. The last one leaves its value.
    pub(crate) fn delete_key(&mut self, frame: Frame, property: Property) -> Result<(), Error> {
        let at = self.key_frame(frame)?;
        let now = self.placement_at(frame);
        let keys = self.animation.list_mut(property);
        if !keys.remove(at) {
            return Err(Error::UnknownKey);
        }
        if keys.len() == 0 {
            self.placement = self.placement.with(now.only(property));
        }
        Ok(())
    }

    /// Removes all keys of a property. It keeps the value it has at this frame.
    pub(crate) fn clear_keys(&mut self, frame: Frame, property: Property) -> Result<(), Error> {
        check_frame(frame)?;
        let now = self.placement_at(frame);
        self.placement = self.placement.with(now.only(property));
        self.animation.list_mut(property).clear();
        Ok(())
    }

    /// Changes the way from the last key at or before this frame to the next one.
    pub(crate) fn set_curve(
        &mut self,
        frame: Frame,
        property: Property,
        curve: Curve,
    ) -> Result<(), Error> {
        let at = self.key_frame(frame)?;
        let keys = self.animation.list_mut(property);
        let n = on_the_way(keys, at).ok_or(Error::UnknownKey)?;
        keys.set_curve(n, curve);
        Ok(())
    }

    /// Where the keys at a frame can go: the first and the last frame.
    pub(crate) fn room_for_keys(&self, from: Frame) -> Result<(Frame, Frame), Error> {
        let at = self.key_frame(from)?;
        if !self.animation.frames().any(|other| other == at) {
            return Err(Error::UnknownKey);
        }
        let before = self.animation.frames().filter(|other| *other < at).max();
        let after = self.animation.frames().filter(|other| *other > at).min();
        let first = before.map_or(0, |n| n + 1).max(0);
        let last = after.unwrap_or(self.length).min(self.length) - 1;
        Ok((self.start + first, self.start + last))
    }

    /// Moves all keys at one frame to another one.
    pub(crate) fn move_keys(&mut self, from: Frame, to: Frame) -> Result<(), Error> {
        let (first, last) = self.room_for_keys(from)?;
        let (from, at) = (from - self.start, self.key_frame(to)?);
        if !(first..=last).contains(&to) {
            return Err(Error::KeyOverlap);
        }
        for keys in self.animation.lists_mut() {
            keys.move_key(from, at);
        }
        Ok(())
    }

    /// What there is to show about a property at a frame.
    pub(crate) fn key_info(&self, property: Property, frame: Frame) -> Result<KeyInfo, Error> {
        check_frame(frame)?;
        let at = frame - self.start;
        let keys = self.animation.list(property);
        let next = keys.first_after(at);
        let here = next.checked_sub(1).and_then(|n| keys.frame(n)) == Some(at);
        let earlier = if here {
            next.checked_sub(2)
        } else {
            next.checked_sub(1)
        };
        let visible = |n: Option<usize>| {
            let frame = self.start + keys.frame(n?)?;
            Some(frame).filter(|frame| self.contains(*frame))
        };
        Ok(KeyInfo {
            is_animated: keys.len() > 0,
            is_key: here,
            previous: visible(earlier),
            next: visible(Some(next)),
            curve: on_the_way(keys, at).and_then(|n| keys.curve(n)),
        })
    }
}

/// The last key at or before a frame, if another one comes after it.
fn on_the_way(keys: &dyn KeyList, at: Frame) -> Option<usize> {
    let next = keys.first_after(at);
    next.checked_sub(1).filter(|_| next < keys.len())
}
