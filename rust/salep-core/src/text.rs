// SPDX-License-Identifier: GPL-3.0-or-later
//! Section 3.2: the words of a text clip and how they look.

use serde::{Deserialize, Serialize};

use crate::error::Error;

/// One of the fonts that every Android phone has.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Font {
    /// Without serifs.
    Sans,
    /// Without serifs, with thick lines.
    Bold,
    /// With serifs.
    Serif,
    /// Every letter is equally wide.
    Mono,
    /// Narrow letters.
    Condensed,
    /// Like handwriting.
    Cursive,
}

/// Where the lines of a text begin or end.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Align {
    /// Every line begins at the left.
    Left,
    /// Every line is in the middle.
    Center,
    /// Every line ends at the right.
    Right,
}

/// What a text clip says and how it looks.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Text {
    /// 1 to 500 characters, with line breaks.
    pub text: String,
    /// The font.
    pub font: Font,
    /// The height of the letters in millionths of the shorter side of the canvas.
    pub size: u32,
    /// Red, green and blue, 8 bits each.
    pub color: u32,
    /// Where the lines begin or end.
    pub align: Align,
}

impl Text {
    /// Sizes are from 1% of the canvas to all of it.
    pub(crate) fn check(&self) -> Result<(), Error> {
        let is_line = |c: char| c == '\n' || !c.is_control();
        let ok = !self.text.trim().is_empty()
            && self.text.chars().count() <= 500
            && self.text.chars().all(is_line)
            && (10_000..=1_000_000).contains(&self.size)
            && self.color <= 0xFF_FFFF;
        if ok { Ok(()) } else { Err(Error::InvalidText) }
    }
}
