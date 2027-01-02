// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md sections 4, 4.2 and 4.4: JSON, undo, IDs and timestamp tables.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use std::collections::BTreeSet;

use common::{
    KeyStep, NTSC_30, check_keys, import, insert, json, key_step, media, new_session, only_track,
    timestamps,
};
use proptest::prelude::*;
use salep_core::{ClipId, Command, Error, FitMode, Placement, Session, TrackId, VideoFrame};

/// The exact bytes of a project file. If this changes, saved projects change too:
/// raise `schemaVersion` and add a migration.
const GOLDEN: &str = r#"{
  "schemaVersion": 1,
  "name": "Test",
  "timebase": {
    "num": 30000,
    "den": 1001
  },
  "canvas": {
    "width": 1920,
    "height": 1080
  },
  "nextId": 4,
  "assets": [
    {
      "id": 2,
      "uri": "content://media/1",
      "name": "VID_0001.mp4",
      "originUs": 0,
      "durationUs": 10010000,
      "frameCount": 300,
      "audioOriginUs": 23000,
      "width": 1920,
      "height": 1080,
      "rotation": 90
    }
  ],
  "tracks": [
    {
      "id": 1,
      "kind": "video",
      "clips": [
        {
          "id": 3,
          "asset": 2,
          "start": 0,
          "length": 300,
          "sourceIn": 0,
          "placement": {
            "mode": "fit",
            "offsetX": 0,
            "offsetY": 0,
            "scale": 1000000
          }
        }
      ]
    }
  ]
}
"#;

fn golden_session() -> Session {
    let mut s = new_session(NTSC_30);
    let (mut asset, table) = media(NTSC_30, 300);
    asset.audio_origin_us = Some(23_000);
    asset.rotation = 90;
    let asset = s.add_asset(asset, table, None).unwrap();
    insert(&mut s, asset, 0, 300, 0);
    s
}

#[test]
fn the_file_format_is_fixed() {
    assert_eq!(json(&golden_session()), GOLDEN);
    assert_eq!(json(&Session::open(GOLDEN.as_bytes()).unwrap()), GOLDEN);
}

#[test]
fn damaged_files_are_refused() {
    let changes = [
        ("\"name\": \"Test\"", "\"name\": \" \""),
        ("  \"name\": \"Test\",\n", ""),
        ("\"num\": 30000", "\"num\": 29000"),
        (
            "\"width\": 1920,\n    \"height\": 1080\n  }",
            "\"width\": 1921,\n    \"height\": 1080\n  }",
        ),
        ("\"nextId\": 4", "\"nextId\": 3"),
        ("\"nextId\": 4", "\"nextId\": 9223372036854775808"),
        ("\"id\": 3", "\"id\": 2"),
        ("\"id\": 3", "\"id\": 0"),
        ("\"asset\": 2", "\"asset\": 1"),
        ("\"length\": 300", "\"length\": 301"),
        ("\"length\": 300", "\"length\": 0"),
        ("\"start\": 0", "\"start\": -1"),
        ("\"start\": 0", "\"start\": 0.5"),
        ("\"start\": 0", "\"start\": 0, \"start\": 1"),
        ("\"start\": 0", "\"start\": 0, \"extra\": 1"),
        ("\"rotation\": 90", "\"rotation\": 45"),
        ("\"frameCount\": 300", "\"frameCount\": 0"),
        ("\"scale\": 1000000", "\"scale\": 0"),
        ("      \"audioOriginUs\": 23000,\n", ""),
        ("\"kind\": \"video\"", "\"kind\": \"other\""),
    ];
    for (from, to) in changes {
        assert!(GOLDEN.contains(from), "{from}");
        let damaged = GOLDEN.replacen(from, to, 1);
        assert!(Session::open(damaged.as_bytes()).is_err(), "accepted {to}");
    }
    let newer = GOLDEN.replace(
        "\"schemaVersion\": 1",
        "\"schemaVersion\": 3, \"unknown\": []",
    );
    assert_eq!(
        Session::open(newer.as_bytes()).err(),
        Some(Error::UnsupportedSchema(3))
    );
    let older = GOLDEN.replace("\"schemaVersion\": 1", "\"schemaVersion\": 0");
    assert_eq!(
        Session::open(older.as_bytes()).err(),
        Some(Error::UnsupportedSchema(0))
    );
}

#[test]
fn overlapping_or_unsorted_clips_are_refused() {
    let mut s = new_session((25, 1));
    let asset = import(&mut s, 50);
    insert(&mut s, asset, 0, 10, 0);
    insert(&mut s, asset, 10, 10, 0);
    let text = json(&s);
    for start in ["9", "0"] {
        let bad = text.replace("\"start\": 10", &format!("\"start\": {start}"));
        assert!(matches!(
            Session::open(bad.as_bytes()).err(),
            Some(Error::Overlap(_))
        ));
    }
    let swapped = text.replace("\"start\": 0", "\"start\": 30");
    assert!(Session::open(swapped.as_bytes()).is_err());
}

#[test]
fn commands_have_a_fixed_json_form() {
    let clip = ClipId(3);
    let cases = [
        (
            r#"{"type":"split","clip":3,"at":120}"#,
            Command::Split { clip, at: 120 },
        ),
        (
            r#"{"type":"moveClip","clip":3,"start":7}"#,
            Command::MoveClip { clip, start: 7 },
        ),
        (
            r#"{"type":"trimStart","clip":3,"to":7}"#,
            Command::TrimStart { clip, to: 7 },
        ),
        (
            r#"{"type":"trimEnd","clip":3,"to":7}"#,
            Command::TrimEnd { clip, to: 7 },
        ),
        (
            r#"{"type":"deleteClip","clip":3}"#,
            Command::DeleteClip { clip },
        ),
        (
            r#"{"type":"rippleDelete","clip":3}"#,
            Command::RippleDelete { clip },
        ),
        (
            r#"{"type":"rename","name":"Trip"}"#,
            Command::Rename {
                name: "Trip".to_owned(),
            },
        ),
        (
            r#"{"type":"setCanvas","width":16,"height":32}"#,
            Command::SetCanvas {
                width: 16,
                height: 32,
            },
        ),
        (
            r#"{"type":"setTimebase","num":30000,"den":1001}"#,
            Command::SetTimebase {
                num: 30_000,
                den: 1001,
            },
        ),
        (
            r#"{"type":"setPlacement","clip":3,"placement":{"mode":"fill","offsetX":1,"offsetY":2,"scale":3}}"#,
            Command::SetPlacement {
                clip,
                placement: Placement {
                    mode: FitMode::Fill,
                    offset_x: 1,
                    offset_y: 2,
                    scale: 3,
                    angle: 0,
                },
            },
        ),
        (
            r#"{"type":"insertClip","track":1,"asset":2,"start":3,"length":4,"sourceIn":5}"#,
            Command::InsertClip {
                track: TrackId(1),
                asset: salep_core::AssetId(2),
                start: 3,
                length: 4,
                source_in: 5,
            },
        ),
    ];
    for (text, command) in cases {
        assert_eq!(Command::from_json(text.as_bytes()).unwrap(), command);
    }
    for text in [
        r#"{"type":"split","clip":3}"#,
        r#"{"type":"split","clip":3,"at":1.5}"#,
        r#"{"type":"split","clip":3,"at":1,"extra":1}"#,
        "",
    ] {
        assert!(
            matches!(
                Command::from_json(text.as_bytes()),
                Err(Error::InvalidJson(_))
            ),
            "{text}"
        );
    }
}

fn picture(s: &Session, frame: i64) -> VideoFrame {
    s.resolve_video(only_track(s), frame).unwrap()
}

#[test]
fn undoing_an_import_keeps_its_id_reserved_and_its_table() {
    let mut s = new_session((25, 1));
    let a = import(&mut s, 50);
    insert(&mut s, a, 0, 50, 0);
    let shown = picture(&s, 20);
    assert!(matches!(
        shown,
        VideoFrame::Picture {
            source_frame: 20,
            ..
        }
    ));

    // Undo the insert and the import, then redo both. Nothing is attached again.
    s.undo().unwrap();
    s.undo().unwrap();
    assert!(s.project().assets.is_empty());
    s.redo().unwrap();
    s.redo().unwrap();
    assert_eq!(picture(&s, 20), shown);

    // Undo again and import something else. It must get a new ID and its own table.
    s.undo().unwrap();
    s.undo().unwrap();
    let next = s.next_id();
    let (asset, _) = media((25, 1), 50);
    let b = s.add_asset(asset, timestamps((50, 1), 100), None).unwrap();
    assert_ne!(a, b);
    assert_eq!((b.0, s.next_id()), (next, next + 1));
    insert(&mut s, b, 0, 50, 0);
    assert!(matches!(
        picture(&s, 20),
        VideoFrame::Picture {
            source_frame: 40,
            ..
        }
    ));
}

#[test]
fn an_import_onto_a_track_is_one_undo_step() {
    let mut s = new_session(NTSC_30);
    let track = only_track(&s);
    let empty = json(&s);

    // 100 frames at 50 fps last 2 seconds, which is 60 frames at 29.97 fps.
    let (video, table) = media((50, 1), 100);
    let first = s
        .add_asset(video.clone(), table.clone(), Some((track, 0)))
        .unwrap();
    assert_eq!(s.revision(), 1);
    let clips = &s.project().tracks[0].clips;
    assert_eq!(
        (clips[0].start, clips[0].length, clips[0].source_in),
        (0, 60, 0)
    );
    assert_eq!((clips[0].asset, clips[0].id.0), (first, first.0 + 1));

    // With the playhead on a clip, the next one goes after the last clip.
    let clip = clips[0].id;
    s.apply(&Command::MoveClip { clip, start: 100 }).unwrap();
    let second = s
        .add_asset(video.clone(), table.clone(), Some((track, 100)))
        .unwrap();
    let clips = &s.project().tracks[0].clips;
    assert_eq!(
        (clips[1].start, clips[1].length, clips[1].asset),
        (160, 60, second)
    );
    // With the playhead in a gap it starts there, and stops at the next clip.
    let third = s.add_asset(video, table, Some((track, 70))).unwrap();
    let clips = &s.project().tracks[0].clips;
    assert_eq!(
        (clips[0].start, clips[0].length, clips[0].asset),
        (70, 30, third)
    );

    for _ in 0..4 {
        s.undo().unwrap();
    }
    assert!(!s.can_undo());
    assert_eq!(
        without_next_id(&s),
        without_next_id(&Session::open(empty.as_bytes()).unwrap())
    );
}

#[test]
fn a_refused_import_changes_nothing() {
    let mut s = new_session(NTSC_30);
    let before = json(&s);
    let (video, table) = media((50, 1), 100);
    let error = s
        .add_asset(video, table, Some((TrackId(9), 0)))
        .unwrap_err();
    assert_eq!(error, Error::UnknownTrack(TrackId(9)));

    // One frame at 60 fps ends before the first sampling point at 23.976 fps.
    let mut slow = new_session((24_000, 1001));
    let track = only_track(&slow);
    let (video, table) = media((60, 1), 1);
    assert_eq!(
        slow.add_asset(video, table, Some((track, 0))),
        Err(Error::AssetTooShort)
    );
    assert_eq!((json(&s), slow.can_undo()), (before, false));
}

#[test]
fn next_id_survives_undo_save_and_open() {
    let mut s = golden_session();
    assert_eq!(s.next_id(), 4);
    s.undo().unwrap();
    s.undo().unwrap();
    assert_eq!(s.next_id(), 4);
    let opened = Session::open(&s.to_json().unwrap()).unwrap();
    assert_eq!(opened.next_id(), 4);
}

#[test]
fn a_rejected_command_uses_no_id() {
    let mut s = golden_session();
    let clip = s.project().tracks[0].clips[0].id;
    s.apply(&Command::Split { clip, at: 0 }).unwrap_err();
    let (track, asset) = (only_track(&s), s.project().assets[0].id);
    s.apply(&Command::InsertClip {
        track,
        asset,
        start: 5,
        length: 5,
        source_in: 0,
    })
    .unwrap_err();
    assert_eq!(s.next_id(), 4);
}

#[test]
fn an_opened_project_needs_its_tables_once() {
    let mut s = Session::open(GOLDEN.as_bytes()).unwrap();
    let asset = s.project().assets[0].id;
    assert!(matches!(picture(&s, 0), VideoFrame::Missing { asset: a, .. } if a == asset));

    let table = timestamps(NTSC_30, 300);
    let late: Vec<i64> = table.iter().map(|t| t + 5).collect();
    assert_eq!(
        s.attach_index(asset, table[..299].to_vec()),
        Err(Error::IndexMismatch(asset))
    );
    assert_eq!(
        s.attach_index(asset, late),
        Err(Error::IndexMismatch(asset))
    );
    let mut long = table.clone();
    long[299] = 10_010_000; // starts at the end of the video
    assert_eq!(
        s.attach_index(asset, long),
        Err(Error::IndexMismatch(asset))
    );
    assert!(matches!(picture(&s, 0), VideoFrame::Missing { .. }));

    s.attach_index(asset, table.clone()).unwrap();
    assert!(matches!(
        picture(&s, 0),
        VideoFrame::Picture {
            source_frame: 0,
            ..
        }
    ));
    assert_eq!(
        s.attach_index(asset, table),
        Err(Error::IndexAlreadyAttached(asset))
    );
    assert_eq!(
        s.attach_index(salep_core::AssetId(99), vec![0]),
        Err(Error::UnknownAsset(salep_core::AssetId(99)))
    );
    assert!(!s.can_undo(), "attaching a table is not an edit");
}

#[test]
fn undo_is_capped_at_200_steps() {
    let mut s = new_session((25, 1));
    let asset = import(&mut s, 50);
    let clip = insert(&mut s, asset, 0, 10, 0);
    for start in 1..=250 {
        s.apply(&Command::MoveClip { clip, start }).unwrap();
    }
    for start in (50..250).rev() {
        s.undo().unwrap();
        assert_eq!(s.project().tracks[0].clips[0].start, start);
    }
    assert_eq!(s.undo(), Err(Error::NothingToUndo));
    for _ in 0..200 {
        s.redo().unwrap();
    }
    assert_eq!(s.redo(), Err(Error::NothingToRedo));
    assert_eq!(s.project().tracks[0].clips[0].start, 250);
}

#[test]
fn undo_and_redo_report_what_is_possible() {
    let mut s = new_session((25, 1));
    let flags = |s: &Session| (s.revision(), s.can_undo(), s.can_redo());
    assert_eq!(flags(&s), (0, false, false));
    import(&mut s, 50);
    assert_eq!(flags(&s), (1, true, false));
    s.undo().unwrap();
    assert_eq!(flags(&s), (2, false, true));
    s.redo().unwrap();
    assert_eq!(flags(&s), (3, true, false));
    // A new edit throws away what was undone.
    s.undo().unwrap();
    s.apply(&Command::SetCanvas {
        width: 640,
        height: 480,
    })
    .unwrap();
    assert_eq!(flags(&s), (5, true, false));
}

#[test]
fn names_are_trimmed_and_checked() {
    let mut s = new_session((25, 1));
    let rename = |s: &mut Session, name: &str| {
        s.apply(&Command::Rename {
            name: name.to_owned(),
        })
    };
    rename(&mut s, "  Café 🎬 \n").unwrap();
    assert_eq!(s.project().name, "Café 🎬");
    // The limit counts characters, not bytes.
    rename(&mut s, &"é".repeat(100)).unwrap();
    for bad in ["", " \t ", "two\nlines", "nul\0", &"é".repeat(101)] {
        assert_eq!(rename(&mut s, bad), Err(Error::InvalidName), "{bad:?}");
    }
    s.undo().unwrap();
    assert_eq!(s.project().name, "Café 🎬");

    let canvas = s.project().canvas;
    assert_eq!(
        Session::create(" ", s.timebase(), canvas).err(),
        Some(Error::InvalidName)
    );
}

#[test]
fn error_codes_are_stable_and_different() {
    let (asset, clip) = (salep_core::AssetId(1), ClipId(1));
    let codes = [
        (Error::InvalidTimebase, "invalidTimebase"),
        (Error::InvalidName, "invalidName"),
        (Error::InvalidCanvas, "invalidCanvas"),
        (Error::InvalidPlacement, "invalidPlacement"),
        (Error::InvalidRotation, "invalidRotation"),
        (Error::InvalidCurve, "invalidCurve"),
        (Error::InvalidKeys, "invalidKeys"),
        (Error::UnknownKey, "unknownKey"),
        (Error::KeyOverlap, "keyOverlap"),
        (Error::KeyOutsideClip, "keyOutsideClip"),
        (Error::InvalidAsset(""), "invalidAsset"),
        (Error::InvalidTimestamps(""), "invalidTimestamps"),
        (Error::InvalidText, "invalidText"),
        (Error::InvalidVolume, "invalidVolume"),
        (Error::InvalidLayers, "invalidLayers"),
        (Error::TooManyLayers, "tooManyLayers"),
        (Error::WrongLayer(TrackId(1)), "wrongLayer"),
        (Error::AssetTooShort, "assetTooShort"),
        (Error::FrameOutOfRange, "frameOutOfRange"),
        (Error::SourceOutOfRange, "sourceOutOfRange"),
        (Error::EmptyClip, "emptyClip"),
        (Error::Overlap(clip), "overlap"),
        (Error::SplitOutsideClip, "splitOutsideClip"),
        (Error::UnknownAsset(asset), "unknownAsset"),
        (Error::UnknownTrack(TrackId(1)), "unknownTrack"),
        (Error::UnknownClip(clip), "unknownClip"),
        (Error::IndexMismatch(asset), "indexMismatch"),
        (Error::IndexAlreadyAttached(asset), "indexAlreadyAttached"),
        (Error::NothingToUndo, "nothingToUndo"),
        (Error::NothingToRedo, "nothingToRedo"),
        (Error::InvalidIds, "invalidIds"),
        (Error::UnsupportedSchema(2), "unsupportedSchema"),
        (Error::InvalidJson(String::new()), "invalidJson"),
    ];
    for (error, code) in &codes {
        assert_eq!(error.code(), *code);
    }
    let different: BTreeSet<_> = codes.iter().map(|(_, code)| code).collect();
    assert_eq!(different.len(), codes.len());
}

#[test]
fn errors_explain_themselves() {
    assert_eq!(
        Error::Overlap(ClipId(7)).to_string(),
        "clip 7 is in the way"
    );
}

#[test]
fn the_state_for_the_app() {
    let mut s = golden_session();
    s.undo().unwrap();
    let state = String::from_utf8(s.state_json().unwrap()).unwrap();
    assert!(
        state.starts_with(r#"{"project":{"schemaVersion":1,"#),
        "{state}"
    );
    assert!(
        state.ends_with(
            r#""length":0,"revision":3,"canUndo":true,"canRedo":true,"media":[{"asset":2,"length":300,"hasIndex":true,"width":1080,"height":1920}]}"#
        ),
        "{state}"
    );
}

/// One step of a random editing session. Numbers pick existing items where they can.
#[derive(Debug, Clone)]
enum Step {
    Import {
        frames: i64,
        turn: u16,
        audio: Option<i64>,
        append: bool,
    },
    Insert {
        pick: usize,
        start: i64,
        length: i64,
        source_in: i64,
    },
    Move {
        pick: usize,
        start: i64,
    },
    TrimStart {
        pick: usize,
        by: i64,
    },
    TrimEnd {
        pick: usize,
        by: i64,
    },
    Split {
        pick: usize,
        by: i64,
    },
    Delete {
        pick: usize,
        ripple: bool,
    },
    Canvas {
        width: u32,
        height: u32,
    },
    Place {
        pick: usize,
        fill: bool,
        scale: u32,
    },
    Key {
        pick: usize,
        step: KeyStep,
    },
    Undo,
    Redo,
}

fn step() -> impl Strategy<Value = Step> {
    let pick = 0usize..8;
    prop_oneof![
        1 => (1i64..60, 0u16..4, prop::option::of(-50_000i64..50_000), any::<bool>())
            .prop_map(|(frames, turn, audio, append)| Step::Import { frames, turn, audio, append }),
        4 => (pick.clone(), -2i64..400, 0i64..30, -1i64..30)
            .prop_map(|(pick, start, length, source_in)| Step::Insert { pick, start, length, source_in }),
        2 => (pick.clone(), -2i64..400).prop_map(|(pick, start)| Step::Move { pick, start }),
        1 => (pick.clone(), -10i64..10).prop_map(|(pick, by)| Step::TrimStart { pick, by }),
        1 => (pick.clone(), -10i64..10).prop_map(|(pick, by)| Step::TrimEnd { pick, by }),
        2 => (pick.clone(), -1i64..20).prop_map(|(pick, by)| Step::Split { pick, by }),
        1 => (pick.clone(), any::<bool>()).prop_map(|(pick, ripple)| Step::Delete { pick, ripple }),
        1 => (4u32..1_000, 4u32..1_000, 0u32..8).prop_map(|(w, h, odd)| Step::Canvas { width: w * 2 + odd / 7, height: h * 2 }),
        4 => (pick.clone(), key_step()).prop_map(|(pick, step)| Step::Key { pick, step }),
        1 => (pick, any::<bool>(), 0u32..3_000_000)
            .prop_map(|(pick, fill, scale)| Step::Place { pick, fill, scale }),
        2 => Just(Step::Undo),
        2 => Just(Step::Redo),
    ]
}

/// Starts with media and a clip, because most edits need something to work on.
fn steps() -> impl Strategy<Value = Vec<Step>> {
    prop::collection::vec(step(), 1..60).prop_map(|random| {
        let mut steps = vec![
            Step::Import {
                frames: 59,
                turn: 1,
                audio: Some(-5),
                append: false,
            },
            Step::Import {
                frames: 40,
                turn: 0,
                audio: None,
                append: false,
            },
            Step::Insert {
                pick: 0,
                start: 20,
                length: 29,
                source_in: 10,
            },
        ];
        steps.extend(random);
        steps
    })
}

fn run(s: &mut Session, step: &Step) -> Result<(), Error> {
    let clip = |pick: usize| {
        let clips = &s.project().tracks[0].clips;
        clips
            .get(pick % clips.len().max(1))
            .map(|c| (c.id, c.start, c.start + c.length))
            .unwrap_or((ClipId(999), 0, 1))
    };
    let command = match *step {
        Step::Import {
            frames,
            turn,
            audio,
            append,
        } => {
            let (mut asset, table) = media((25, 1), frames);
            asset.rotation = turn * 90;
            asset.audio_origin_us = audio;
            let track = append.then(|| (only_track(s), s.length() / 2));
            return s.add_asset(asset, table, track).map(|_| ());
        }
        Step::Undo => return s.undo(),
        Step::Redo => return s.redo(),
        Step::Insert {
            pick,
            start,
            length,
            source_in,
        } => {
            let assets = &s.project().assets;
            let asset = assets
                .get(pick % assets.len().max(1))
                .map_or(salep_core::AssetId(999), |a| a.id);
            Command::InsertClip {
                track: only_track(s),
                asset,
                start,
                length,
                source_in,
            }
        }
        Step::Move { pick, start } => Command::MoveClip {
            clip: clip(pick).0,
            start,
        },
        Step::TrimStart { pick, by } => Command::TrimStart {
            clip: clip(pick).0,
            to: clip(pick).1 + by,
        },
        Step::TrimEnd { pick, by } => Command::TrimEnd {
            clip: clip(pick).0,
            to: clip(pick).2 + by,
        },
        Step::Split { pick, by } => Command::Split {
            clip: clip(pick).0,
            at: clip(pick).1 + by,
        },
        Step::Delete {
            pick,
            ripple: false,
        } => Command::DeleteClip { clip: clip(pick).0 },
        Step::Delete { pick, ripple: true } => Command::RippleDelete { clip: clip(pick).0 },
        Step::Canvas { width, height } => Command::SetCanvas { width, height },
        Step::Key { pick, ref step } => step.command(clip(pick).0, clip(pick).1),
        Step::Place { pick, fill, scale } => Command::SetPlacement {
            clip: clip(pick).0,
            placement: Placement {
                mode: if fill { FitMode::Fill } else { FitMode::Fit },
                scale,
                ..Placement::default()
            },
        },
    };
    s.apply(&command)
}

/// The rules in section 4, checked without using the core's own validation.
fn check_rules(s: &Session) {
    let p = s.project();
    let mut ids = BTreeSet::new();
    for id in p
        .assets
        .iter()
        .map(|a| a.id.0)
        .chain(p.tracks.iter().map(|t| t.id.0))
    {
        assert!(ids.insert(id));
    }
    for track in &p.tracks {
        let mut end = 0;
        for c in &track.clips {
            assert!(ids.insert(c.id.0));
            check_keys(c);
            assert!(c.start >= end && c.length >= 1 && c.source_in >= 0);
            end = c.start + c.length;
            let asset = p.assets.iter().find(|a| a.id == c.asset).unwrap();
            // Test media runs at the project rate, so frames equal usable length.
            assert!(c.source_in + c.length <= asset.frame_count);
            // Every imported asset still has its table: no frame may be missing.
            for frame in [c.start, end - 1] {
                let VideoFrame::Picture {
                    asset,
                    source_frame,
                    ..
                } = picture(s, frame)
                else {
                    panic!("no picture at {frame}")
                };
                assert_eq!(
                    (asset, source_frame),
                    (c.asset, c.source_in + frame - c.start)
                );
            }
        }
    }
    assert!(ids.iter().all(|id| (1..s.next_id()).contains(id)));
}

/// The project file without `nextId`, which undo leaves alone on purpose.
fn without_next_id(s: &Session) -> String {
    json(s)
        .lines()
        .filter(|l| !l.contains("\"nextId\""))
        .collect::<Vec<_>>()
        .join("\n")
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(400))]

    #[test]
    fn random_editing_keeps_every_rule(steps in steps()) {
        let mut s = new_session((25, 1));
        let mut twin = new_session((25, 1));
        let mut used = BTreeSet::new();
        for step in &steps {
            let (before, next, assets) = (json(&s), s.next_id(), s.project().assets.len());
            let result = run(&mut s, step);
            check_rules(&s);

            // The same steps always give the same bytes and the same errors.
            prop_assert_eq!(&run(&mut twin, step), &result);
            prop_assert_eq!(json(&twin), json(&s));

            // A failed step changes nothing. IDs only ever go up.
            if result.is_err() {
                prop_assert_eq!(json(&s), before);
            }
            prop_assert!(s.next_id() >= next);
            if matches!(step, Step::Import { .. }) && result.is_ok() {
                prop_assert_eq!(s.project().assets.len(), assets + 1);
                prop_assert!(used.insert(s.project().assets[assets].id), "an asset ID was used twice");
            }

            // Saving and opening is lossless.
            let bytes = s.to_json().unwrap();
            prop_assert_eq!(Session::open(&bytes).unwrap().to_json().unwrap(), bytes);
        }
    }

    #[test]
    fn undo_and_redo_walk_the_same_states(steps in steps()) {
        let mut s = new_session((25, 1));
        let mut states = vec![without_next_id(&s)];
        for step in steps.iter().filter(|s| !matches!(s, Step::Undo | Step::Redo)) {
            let revision = s.revision();
            let _ = run(&mut s, step);
            if s.revision() != revision {
                states.push(without_next_id(&s));
            }
        }
        let next = s.next_id();
        for state in states.iter().rev().skip(1) {
            s.undo().unwrap();
            prop_assert_eq!(&without_next_id(&s), state);
            prop_assert_eq!(s.next_id(), next);
            check_rules(&s);
        }
        prop_assert_eq!(s.undo(), Err(Error::NothingToUndo));
        for state in states.iter().skip(1) {
            s.redo().unwrap();
            prop_assert_eq!(&without_next_id(&s), state);
            prop_assert_eq!(s.next_id(), next);
            check_rules(&s);
        }
        prop_assert_eq!(s.redo(), Err(Error::NothingToRedo));
    }
}
