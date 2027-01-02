// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md sections 3.2 and 4: layers of video, images, sound and text.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{json, new_session};
use salep_core::{Error, Session};

/// The exact bytes of a project file with every kind of layer. If this changes, saved projects
/// change too: raise `schemaVersion` and add a migration.
const GOLDEN: &str = r#"{
  "schemaVersion": 2,
  "name": "Test",
  "timebase": {
    "num": 25,
    "den": 1
  },
  "canvas": {
    "width": 1920,
    "height": 1080
  },
  "nextId": 12,
  "assets": [
    {
      "id": 2,
      "uri": "content://media/1",
      "name": "VID_0001.mp4",
      "originUs": 0,
      "durationUs": 4000000,
      "frameCount": 100,
      "audioOriginUs": 0,
      "width": 1920,
      "height": 1080,
      "rotation": 0
    },
    {
      "id": 4,
      "kind": "image",
      "uri": "content://media/2",
      "name": "logo.png",
      "originUs": 0,
      "durationUs": 0,
      "frameCount": 0,
      "audioOriginUs": null,
      "width": 640,
      "height": 480,
      "rotation": 0
    },
    {
      "id": 7,
      "kind": "audio",
      "uri": "content://media/3",
      "name": "song.m4a",
      "originUs": 0,
      "durationUs": 8000000,
      "frameCount": 0,
      "audioOriginUs": -21334,
      "width": 0,
      "height": 0,
      "rotation": 0
    }
  ],
  "tracks": [
    {
      "id": 8,
      "kind": "audio",
      "volume": 40,
      "clips": [
        {
          "id": 9,
          "asset": 7,
          "start": 10,
          "length": 190,
          "sourceIn": 10,
          "placement": {
            "mode": "fit",
            "offsetX": 0,
            "offsetY": 0,
            "scale": 1000000
          }
        }
      ]
    },
    {
      "id": 1,
      "kind": "video",
      "clips": [
        {
          "id": 3,
          "asset": 2,
          "start": 0,
          "length": 100,
          "sourceIn": 0,
          "placement": {
            "mode": "fit",
            "offsetX": 0,
            "offsetY": 0,
            "scale": 1000000
          }
        }
      ]
    },
    {
      "id": 5,
      "kind": "image",
      "clips": [
        {
          "id": 6,
          "asset": 4,
          "start": 20,
          "length": 125,
          "sourceIn": 0,
          "placement": {
            "mode": "fit",
            "offsetX": 300000,
            "offsetY": -300000,
            "scale": 250000
          }
        }
      ]
    },
    {
      "id": 10,
      "kind": "text",
      "clips": [
        {
          "id": 11,
          "start": 30,
          "length": 50,
          "sourceIn": 0,
          "placement": {
            "mode": "fit",
            "offsetX": 0,
            "offsetY": 400000,
            "scale": 1000000
          },
          "text": {
            "text": "Grüße 🎬\nfrom the beach",
            "font": "serif",
            "size": 80000,
            "color": 16763904,
            "align": "center"
          }
        }
      ]
    }
  ]
}
"#;

fn open(text: &str) -> Result<Session, Error> {
    Session::open(text.as_bytes())
}

/// The golden file with one thing changed.
fn with(from: &str, to: &str) -> String {
    assert!(GOLDEN.contains(from), "{from}");
    GOLDEN.replacen(from, to, 1)
}

#[test]
fn every_kind_of_layer_is_saved() {
    let s = open(GOLDEN).unwrap();
    assert_eq!(json(&s), GOLDEN);
    assert_eq!(s.length(), 200);
}

/// So that v0.1.0 can still open it, and nothing on disk changes without a reason.
#[test]
fn a_project_without_layers_keeps_the_first_format() {
    assert!(json(&new_session((25, 1))).contains("\"schemaVersion\": 1,"));
}

#[test]
fn only_the_first_two_formats_are_known() {
    for version in [0, 3] {
        let text = with(
            "\"schemaVersion\": 2",
            &format!("\"schemaVersion\": {version}"),
        );
        assert_eq!(open(&text).err(), Some(Error::UnsupportedSchema(version)));
    }
}

#[test]
fn damaged_layers_are_refused() {
    let changes = [
        // A clip that does not fit its layer.
        ("\"asset\": 4", "\"asset\": 2"),
        ("\"asset\": 4", "\"asset\": 7"),
        ("\"asset\": 7", "\"asset\": 2"),
        ("\"asset\": 2", "\"asset\": 4"),
        ("          \"asset\": 4,\n", ""),
        ("\"id\": 11,", "\"id\": 11, \"asset\": 4,"),
        ("\"kind\": \"text\"", "\"kind\": \"image\""),
        (
            "\"kind\": \"image\",\n      \"clips\"",
            "\"kind\": \"text\",\n      \"clips\"",
        ),
        // Media that says something impossible about itself.
        ("\"width\": 640", "\"width\": 0"),
        ("\"width\": 0", "\"width\": 10"),
        ("\"durationUs\": 0", "\"durationUs\": 1"),
        ("\"audioOriginUs\": -21334", "\"audioOriginUs\": null"),
        ("\"audioOriginUs\": null", "\"audioOriginUs\": 0"),
        ("\"durationUs\": 8000000", "\"durationUs\": 0"),
        // Still pictures skip nothing, and sound has an end.
        (
            "\"length\": 125,\n          \"sourceIn\": 0",
            "\"length\": 125,\n          \"sourceIn\": 1",
        ),
        (
            "\"length\": 50,\n          \"sourceIn\": 0",
            "\"length\": 50,\n          \"sourceIn\": 1",
        ),
        (
            "\"length\": 50,\n          \"sourceIn\": 0",
            "\"length\": 50,\n          \"sourceIn\": 0, \"hold\": 1",
        ),
        ("\"length\": 190", "\"length\": 191"),
        // Text.
        ("Grüße 🎬\\nfrom the beach", " \\n "),
        ("Grüße 🎬\\nfrom the beach", "a\\tb"),
        ("\"font\": \"serif\"", "\"font\": \"other\""),
        ("\"size\": 80000", "\"size\": 9999"),
        ("\"size\": 80000", "\"size\": 1000001"),
        ("\"color\": 16763904", "\"color\": 16777216"),
        ("\"align\": \"center\"", "\"align\": \"middle\""),
        (
            "\"align\": \"center\"",
            "\"align\": \"center\", \"extra\": 1",
        ),
        // Volume.
        ("\"volume\": 40", "\"volume\": 201"),
        ("\"volume\": 40", "\"volume\": -1"),
        (
            "\"kind\": \"image\",\n      \"clips\"",
            "\"kind\": \"image\", \"volume\": 50,\n      \"clips\"",
        ),
    ];
    for (from, to) in changes {
        assert!(open(&with(from, to)).is_err(), "accepted {to}");
    }
    let long = "a".repeat(501);
    assert!(open(&with("Grüße 🎬\\nfrom the beach", &long)).is_err());
    assert!(open(&with("Grüße 🎬\\nfrom the beach", &long[1..])).is_ok());
}

/// Cuts a layer out of the golden file.
fn without_layer(id: u64) -> String {
    let start = GOLDEN
        .find(&format!("    {{\n      \"id\": {id},\n      \"kind\""))
        .unwrap();
    let end = start + GOLDEN[start..].find("\n    }").unwrap() + "\n    }".len();
    let end = end + usize::from(GOLDEN[end..].starts_with(',')) + 1;
    format!("{}{}", &GOLDEN[..start], &GOLDEN[end..])
}

#[test]
fn layers_are_complete_and_in_order() {
    // Always one layer for video, where the next one goes.
    assert_eq!(open(&without_layer(1)).err(), Some(Error::InvalidLayers));
    assert!(open(&without_layer(5)).is_ok());

    // Sound is below all pictures.
    let layer = |id| {
        let start = GOLDEN
            .find(&format!("    {{\n      \"id\": {id},\n      \"kind\""))
            .unwrap();
        let end = start + GOLDEN[start..].find("\n    }").unwrap() + "\n    }".len();
        &GOLDEN[start..end]
    };
    let swapped = GOLDEN
        .replacen(layer(8), "FIRST", 1)
        .replacen(layer(1), layer(8), 1)
        .replacen("FIRST", layer(1), 1);
    assert_eq!(open(&swapped).err(), Some(Error::InvalidLayers));
}
