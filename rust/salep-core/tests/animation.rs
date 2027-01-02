// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md section 2.7: pictures that change over time.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{json, media, new_session};
use proptest::prelude::*;
use salep_core::{
    Adjust, Align, Angle, Clip, ClipId, Command, Curve, Error, FitMode, Font, Gesture, KeyInfo,
    NewAudio, NewImage, Part, Placement, Position, Property, Scale, Session, Text, TrackId, Turn,
    Values, VideoFrame, turn,
};

/// Written by hand. A file like this must open for ever.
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
  "nextId": 4,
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
          "start": 10,
          "length": 90,
          "sourceIn": 10,
          "placement": {
            "mode": "fit",
            "offsetX": 0,
            "offsetY": 0,
            "scale": 1000000,
            "angle": 45000
          },
          "animation": {
            "position": [
              {
                "at": -10,
                "value": [
                  -600000,
                  0
                ],
                "curve": [
                  420,
                  0,
                  580,
                  1000
                ]
              },
              {
                "at": 50,
                "value": [
                  0,
                  0
                ]
              }
            ],
            "scale": [
              {
                "at": 20,
                "value": 1000000,
                "curve": "hold"
              },
              {
                "at": 40,
                "value": 2000000
              }
            ]
          }
        }
      ]
    }
  ]
}
"#;

fn smooth() -> Curve {
    Curve::bezier(420, 0, 580, 1_000).unwrap()
}

fn open(text: &str) -> Result<Session, Error> {
    Session::open(text.as_bytes())
}

/// One video of 100 frames, from frame 0.
fn start() -> (Session, ClipId) {
    let mut s = new_session((25, 1));
    let (video, times) = media((25, 1), 100);
    let track = s.project().tracks[0].id;
    s.add_asset(video, times, Some((track, 0))).unwrap();
    let clip = s.project().tracks[0].clips[0].id;
    (s, clip)
}

fn clip(s: &Session, id: ClipId) -> &Clip {
    let mut clips = s.project().tracks.iter().flat_map(|t| &t.clips);
    clips.find(|c| c.id == id).unwrap()
}

fn position(x: i32, y: i32) -> Values {
    Values {
        position: Some(Position { x, y }),
        ..Values::default()
    }
}

fn scale(scale: i32) -> Values {
    Values {
        scale: Some(Scale(scale)),
        ..Values::default()
    }
}

fn angle(angle: i32) -> Values {
    Values {
        angle: Some(Angle(angle)),
        ..Values::default()
    }
}

fn set(s: &mut Session, clip: ClipId, frame: i64, values: Values) {
    let command = Command::SetValues {
        clip,
        frame,
        values,
    };
    s.apply(&command).unwrap();
}

fn add(s: &mut Session, clip: ClipId, frame: i64, property: Property) {
    let command = Command::AddKey {
        clip,
        frame,
        property,
    };
    s.apply(&command).unwrap();
}

fn curve(s: &mut Session, clip: ClipId, frame: i64, property: Property, curve: Curve) {
    let command = Command::SetCurve {
        clip,
        frame,
        property,
        curve,
    };
    s.apply(&command).unwrap();
}

/// Starts to animate the scale at a frame.
fn add_scale(s: &mut Session, clip: ClipId, frame: i64, to: i32) {
    add(s, clip, frame, Property::Scale);
    set(s, clip, frame, scale(to));
}

fn scales(s: &Session, id: ClipId) -> Vec<(i64, i32, Curve)> {
    let keys = clip(s, id).animation.scale.iter();
    keys.map(|k| (k.at, k.value.0, k.curve)).collect()
}

fn scale_at(s: &Session, id: ClipId, frame: i64) -> u32 {
    clip(s, id).placement_at(frame).scale
}

fn set_rate(s: &mut Session, num: u32) {
    s.apply(&Command::SetTimebase { num, den: 1 }).unwrap();
}

// Saving

#[test]
fn keys_are_saved() {
    let (mut s, clip) = start();
    set(&mut s, clip, 0, angle(45_000));
    for frame in [0, 60] {
        add(&mut s, clip, frame, Property::Position);
    }
    set(&mut s, clip, 0, position(-600_000, 0));
    curve(&mut s, clip, 0, Property::Position, smooth());
    add_scale(&mut s, clip, 30, 1_000_000);
    add_scale(&mut s, clip, 50, 2_000_000);
    curve(&mut s, clip, 30, Property::Scale, Curve::Hold);
    // The first key is hidden now, but its curve still is the same.
    s.apply(&Command::TrimStart { clip, to: 10 }).unwrap();
    assert_eq!(json(&s), GOLDEN);
    assert_eq!(json(&open(GOLDEN).unwrap()), GOLDEN);
}

#[test]
fn damaged_keys_are_refused() {
    for (from, to) in [
        ("\"at\": -10", "\"at\": 50"),
        ("\"at\": -10", "\"at\": 60"),
        ("\"at\": -10", "\"at\": -1099511627777"),
        ("\"at\": -10", "\"at\": 0.5"),
        ("\"at\": 20", "\"at\": 20, \"extra\": 1"),
        ("\"value\": 2000000", "\"value\": 0"),
        ("-600000", "-10000001"),
        ("\"hold\"", "\"other\""),
        ("420,", "-1,"),
        ("580,", "1001,"),
        ("420,", "420, 0,"),
        ("\"scale\": [", "\"size\": ["),
    ] {
        assert!(GOLDEN.contains(from), "{from}");
        let damaged = GOLDEN.replacen(from, to, 1);
        assert!(open(&damaged).is_err(), "accepted {to}");
    }
}

#[test]
fn only_keys_in_use_change_the_file() {
    let (mut s, clip) = start();
    let before = json(&s);
    assert!(before.contains("\"schemaVersion\": 1,"));
    add(&mut s, clip, 5, Property::Scale);
    assert!(json(&s).contains("\"schemaVersion\": 2,"));
    let (frame, property) = (5, Property::Scale);
    s.apply(&Command::DeleteKey {
        clip,
        frame,
        property,
    })
    .unwrap();
    assert_eq!(json(&s), before);
}

/// Words, sound and pictures all hold the same kind of clip, but sound can't be seen.
#[test]
fn sound_has_no_keys() {
    let mut s = new_session((25, 1));
    let sound = NewAudio {
        uri: "content://media/2".to_owned(),
        name: "song.m4a".to_owned(),
        duration_us: 2_000_000,
        audio_origin_us: 0,
    };
    s.add_to_layer(sound, Vec::new(), 0).unwrap();
    let layer = &s.project().tracks[0];
    let (track, clip) = (layer.id, layer.clips[0].id);
    let (frame, property) = (0, Property::Angle);
    for command in [
        Command::SetValues {
            clip,
            frame,
            values: angle(1),
        },
        Command::AddKey {
            clip,
            frame,
            property,
        },
        Command::DeleteKey {
            clip,
            frame,
            property,
        },
        Command::ClearKeys {
            clip,
            frame,
            property,
        },
        Command::SetCurve {
            clip,
            frame,
            property,
            curve: Curve::Hold,
        },
        Command::MoveKeys {
            clip,
            from: 0,
            to: 1,
        },
    ] {
        assert_eq!(s.apply(&command), Err(Error::WrongLayer(track)));
    }
    let wrong = Some(Error::WrongLayer(track));
    assert_eq!(s.key_info(clip, property, 0).err(), wrong);
    assert_eq!(
        s.adjust_picture(clip, 0, Part::X, Adjust::By(1)).err(),
        wrong
    );
    let plain = "\"scale\": 1000000\n          }";
    let text = json(&s);
    assert!(text.contains(plain));
    let keys = r#", "animation": {"angle": [{"at": 0, "value": 0}]}"#;
    let animated = text.replace(plain, &format!("{plain}{keys}"));
    assert_eq!(open(&animated).err(), wrong);
}

// Commands

#[test]
fn key_commands_have_a_fixed_json_form() {
    let (clip, frame) = (ClipId(3), 7);
    for (text, command) in [
        (
            r#"{"type":"setValues","clip":3,"frame":7,"values":{"position":[1,-2],"scale":3000,"angle":4}}"#,
            Command::SetValues {
                clip,
                frame,
                values: Values {
                    position: Some(Position { x: 1, y: -2 }),
                    scale: Some(Scale(3_000)),
                    angle: Some(Angle(4)),
                },
            },
        ),
        (
            r#"{"type":"setValues","clip":3,"frame":7,"values":{"angle":4}}"#,
            Command::SetValues {
                clip,
                frame,
                values: angle(4),
            },
        ),
        (
            r#"{"type":"addKey","clip":3,"frame":7,"property":"position"}"#,
            Command::AddKey {
                clip,
                frame,
                property: Property::Position,
            },
        ),
        (
            r#"{"type":"deleteKey","clip":3,"frame":7,"property":"scale"}"#,
            Command::DeleteKey {
                clip,
                frame,
                property: Property::Scale,
            },
        ),
        (
            r#"{"type":"clearKeys","clip":3,"frame":7,"property":"angle"}"#,
            Command::ClearKeys {
                clip,
                frame,
                property: Property::Angle,
            },
        ),
        (
            r#"{"type":"moveKeys","clip":3,"from":7,"to":8}"#,
            Command::MoveKeys {
                clip,
                from: 7,
                to: 8,
            },
        ),
        (
            r#"{"type":"setCurve","clip":3,"frame":7,"property":"angle","curve":"hold"}"#,
            Command::SetCurve {
                clip,
                frame,
                property: Property::Angle,
                curve: Curve::Hold,
            },
        ),
        (
            r#"{"type":"setCurve","clip":3,"frame":7,"property":"angle","curve":[420,0,580,1000]}"#,
            Command::SetCurve {
                clip,
                frame,
                property: Property::Angle,
                curve: smooth(),
            },
        ),
    ] {
        assert_eq!(Command::from_json(text.as_bytes()).unwrap(), command);
    }
    let extra = r#"{"type":"setValues","clip":3,"frame":7,"values":{"size":4}}"#;
    assert!(Command::from_json(extra.as_bytes()).is_err());
}

#[test]
fn a_value_without_keys_is_the_same_everywhere() {
    let (mut s, id) = start();
    let values = Values {
        position: Some(Position { x: 1, y: 2 }),
        scale: Some(Scale(3_000)),
        angle: Some(Angle(4)),
    };
    // It doesn't matter where the playhead is.
    set(&mut s, id, 500, values);
    let expected = Placement {
        mode: FitMode::Fit,
        offset_x: 1,
        offset_y: 2,
        scale: 3_000,
        angle: 4,
    };
    assert_eq!(clip(&s, id).placement, expected);
    assert!(clip(&s, id).animation.is_empty());
    let (frame, values) = (0, scale(0));
    let command = Command::SetValues {
        clip: id,
        frame,
        values,
    };
    assert_eq!(s.apply(&command), Err(Error::InvalidPlacement));
}

#[test]
fn setting_an_animated_value_makes_a_key() {
    let (mut s, clip) = start();
    add(&mut s, clip, 10, Property::Scale);
    assert_eq!(scales(&s, clip), [(10, 1_000_000, Curve::Linear)]);
    set(&mut s, clip, 20, scale(2_000_000));
    set(&mut s, clip, 10, scale(3_000_000));
    let expected = [
        (10, 3_000_000, Curve::Linear),
        (20, 2_000_000, Curve::Linear),
    ];
    assert_eq!(scales(&s, clip), expected);
    assert_eq!(scale_at(&s, clip, 0), 3_000_000);
    assert_eq!(scale_at(&s, clip, 15), 2_500_000);
    assert_eq!(scale_at(&s, clip, 99), 2_000_000);

    // Moving a picture sends all of its values, and only those that changed need a key.
    let revision = s.revision();
    set(&mut s, clip, 15, scale(2_500_000));
    assert_eq!((scales(&s, clip).len(), s.revision()), (2, revision));
    let values = scale(0);
    let command = Command::SetValues {
        clip,
        frame: 15,
        values,
    };
    assert_eq!(s.apply(&command), Err(Error::InvalidKeys));
}

#[test]
fn keys_are_only_made_inside_the_clip() {
    let (mut s, clip) = start();
    add(&mut s, clip, 99, Property::Scale);
    for frame in [-1, 100] {
        let property = Property::Scale;
        let add = Command::AddKey {
            clip,
            frame,
            property,
        };
        let set = Command::SetValues {
            clip,
            frame,
            values: scale(5_000),
        };
        for command in [add, set] {
            let error = s.apply(&command).unwrap_err();
            assert!(matches!(
                error,
                Error::KeyOutsideClip | Error::FrameOutOfRange
            ));
        }
    }
}

#[test]
fn a_new_key_takes_over_the_curve() {
    let (mut s, clip) = start();
    add_scale(&mut s, clip, 10, 1_000_000);
    add_scale(&mut s, clip, 50, 2_000_000);
    curve(&mut s, clip, 10, Property::Scale, smooth());
    add(&mut s, clip, 30, Property::Scale);
    add(&mut s, clip, 5, Property::Scale);
    let expected = [
        (5, 1_000_000, Curve::Linear),
        (10, 1_000_000, smooth()),
        (30, 1_500_000, smooth()),
        (50, 2_000_000, Curve::Linear),
    ];
    assert_eq!(scales(&s, clip), expected);

    // Adding one that is there already changes nothing.
    let revision = s.revision();
    add(&mut s, clip, 30, Property::Scale);
    assert_eq!((scales(&s, clip).len(), s.revision()), (4, revision));
}

#[test]
fn a_curve_belongs_to_the_way_to_the_next_key() {
    let (mut s, clip) = start();
    let property = Property::Scale;
    let hold = |frame| Command::SetCurve {
        clip,
        frame,
        property,
        curve: Curve::Hold,
    };
    assert_eq!(s.apply(&hold(10)), Err(Error::UnknownKey));
    add_scale(&mut s, clip, 10, 1_000_000);
    add_scale(&mut s, clip, 20, 2_000_000);
    assert_eq!(s.apply(&hold(9)), Err(Error::UnknownKey));
    assert_eq!(s.apply(&hold(20)), Err(Error::UnknownKey));
    s.apply(&hold(19)).unwrap();
    assert_eq!(scale_at(&s, clip, 19), 1_000_000);
    assert_eq!(scale_at(&s, clip, 20), 2_000_000);
}

#[test]
fn the_last_key_leaves_its_value() {
    let (mut s, id) = start();
    add_scale(&mut s, id, 10, 2_000_000);
    add_scale(&mut s, id, 20, 3_000_000);
    let property = Property::Scale;
    let delete = |frame| Command::DeleteKey {
        clip: id,
        frame,
        property,
    };
    assert_eq!(s.apply(&delete(15)), Err(Error::UnknownKey));
    s.apply(&delete(10)).unwrap();
    assert_eq!(scale_at(&s, id, 0), 3_000_000);
    s.apply(&delete(20)).unwrap();
    assert!(clip(&s, id).animation.is_empty());
    assert_eq!(clip(&s, id).placement.scale, 3_000_000);
}

#[test]
fn clearing_keeps_what_is_seen_now() {
    let (mut s, id) = start();
    add_scale(&mut s, id, 10, 2_000_000);
    add_scale(&mut s, id, 20, 3_000_000);
    add(&mut s, id, 20, Property::Angle);
    let (frame, property) = (15, Property::Scale);
    s.apply(&Command::ClearKeys {
        clip: id,
        frame,
        property,
    })
    .unwrap();
    assert_eq!(clip(&s, id).placement.scale, 2_500_000);
    assert!(scales(&s, id).is_empty());
    assert!(
        !clip(&s, id).animation.is_empty(),
        "the angle still has one"
    );
}

#[test]
fn fit_and_fill_leave_keys_alone() {
    let (mut s, id) = start();
    add_scale(&mut s, id, 10, 2_000_000);
    set(&mut s, id, 10, position(5, 5));
    let placement = Placement {
        mode: FitMode::Fill,
        ..Placement::default()
    };
    s.apply(&Command::SetPlacement {
        clip: id,
        placement,
    })
    .unwrap();
    let expected = Placement {
        scale: 2_000_000,
        ..placement
    };
    assert_eq!(clip(&s, id).placement_at(50), expected);
}

#[test]
fn all_keys_of_a_frame_move_together() {
    let (mut s, id) = start();
    add_scale(&mut s, id, 10, 2_000_000);
    add_scale(&mut s, id, 30, 3_000_000);
    add(&mut s, id, 30, Property::Angle);
    add(&mut s, id, 50, Property::Position);
    let moved = |from, to| Command::MoveKeys { clip: id, from, to };
    s.apply(&moved(30, 49)).unwrap();
    assert_eq!(scales(&s, id).last().unwrap().0, 49);
    assert_eq!(clip(&s, id).animation.angle.iter().next().unwrap().at, 49);
    assert_eq!(s.apply(&moved(30, 31)), Err(Error::UnknownKey));
    for to in [50, 51, 10, 9] {
        assert_eq!(s.apply(&moved(49, to)), Err(Error::KeyOverlap), "{to}");
    }
    assert_eq!(s.apply(&moved(50, 100)), Err(Error::KeyOutsideClip));
    s.apply(&moved(50, 99)).unwrap();
    s.apply(&moved(10, 0)).unwrap();
    let revision = s.revision();
    s.apply(&moved(0, 0)).unwrap();
    assert_eq!(s.revision(), revision);
}

// Dragging and reading keys

#[test]
fn a_dragged_key_stays_between_its_neighbours() {
    let (mut s, clip) = start();
    add(&mut s, clip, 10, Property::Scale);
    add(&mut s, clip, 30, Property::Angle);
    add(&mut s, clip, 50, Property::Scale);
    let drag = |from, to| s.drag_key(clip, from, to, Some(40), 3);
    assert_eq!(drag(30, 33), Ok(33));
    assert_eq!(drag(30, 37), Ok(40), "it snaps to the playhead");
    assert_eq!(drag(30, 36), Ok(36));
    assert_eq!(drag(30, 80), Ok(49));
    assert_eq!(drag(30, -80), Ok(11));
    assert_eq!(drag(10, -80), Ok(0));
    assert_eq!(drag(50, 1_000), Ok(99));
    assert_eq!(drag(10, 42), Ok(29), "the playhead is behind the next key");
    assert_eq!(drag(31, 32), Err(Error::UnknownKey));
    assert_eq!(s.drag_key(clip, 30, 39, None, 3), Ok(39));
}

#[test]
fn keys_can_be_looked_up() {
    let (mut s, clip) = start();
    let info = |s: &Session, frame| s.key_info(clip, Property::Scale, frame).unwrap();
    let nothing = KeyInfo {
        is_animated: false,
        is_key: false,
        previous: None,
        next: None,
        curve: None,
    };
    assert_eq!(info(&s, 20), nothing);
    add(&mut s, clip, 10, Property::Scale);
    add(&mut s, clip, 30, Property::Scale);
    curve(&mut s, clip, 10, Property::Scale, smooth());
    let (is_animated, curve) = (true, Some(smooth()));
    let before = KeyInfo {
        is_animated,
        next: Some(10),
        ..nothing
    };
    assert_eq!(info(&s, 5), before);
    let first = KeyInfo {
        is_key: true,
        next: Some(30),
        curve,
        ..before
    };
    assert_eq!(info(&s, 10), first);
    let between = KeyInfo {
        is_key: false,
        previous: Some(10),
        ..first
    };
    assert_eq!(info(&s, 20), between);
    let last = KeyInfo {
        is_key: true,
        next: None,
        curve: None,
        ..between
    };
    assert_eq!(info(&s, 30), last);

    // There is no way to go to a key that is hidden.
    s.apply(&Command::TrimStart { clip, to: 15 }).unwrap();
    assert_eq!(
        info(&s, 20),
        KeyInfo {
            previous: None,
            ..between
        }
    );
}

#[test]
fn the_app_gets_the_frames_with_keys() {
    let (mut s, clip) = start();
    let state = |s: &Session| String::from_utf8(s.state_json().unwrap()).unwrap();
    assert!(state(&s).contains(r#""keys":[],"undoChangesRate""#));
    for (frame, property) in [
        (10, Property::Scale),
        (50, Property::Angle),
        (50, Property::Scale),
    ] {
        add(&mut s, clip, frame, property);
    }
    let all = format!(r#""keys":[{{"clip":{},"frames":[10,50]}}],"#, clip.0);
    assert!(state(&s).contains(&all), "{}", state(&s));
    s.apply(&Command::TrimStart { clip, to: 20 }).unwrap();
    s.apply(&Command::MoveClip { clip, start: 25 }).unwrap();
    let visible = format!(r#""keys":[{{"clip":{},"frames":[55]}}],"#, clip.0);
    assert!(state(&s).contains(&visible), "{}", state(&s));
}

// Moving a picture

#[test]
fn a_moved_picture_starts_from_what_is_seen() {
    let (mut s, clip) = start();
    add_scale(&mut s, clip, 10, 1_000_000);
    add_scale(&mut s, clip, 20, 2_000_000);
    let gesture = Gesture {
        dx: 192 * 256,
        dy: 0,
        zoom: 2_000_000,
        turn: 1_000,
    };
    let moved = s.move_picture(clip, 15, gesture, 0).unwrap();
    let expected = Placement {
        mode: FitMode::Fit,
        offset_x: 100_000,
        offset_y: 0,
        scale: 3_000_000,
        angle: 1_000,
    };
    assert_eq!(moved.placement, expected);
}

/// Otherwise it would get a key for something nobody has touched.
#[test]
fn what_is_not_moved_keeps_its_exact_value() {
    let (mut s, clip) = start();
    set(&mut s, clip, 0, position(1, -1));
    let gesture = Gesture {
        dx: 0,
        dy: 0,
        zoom: 1_500_000,
        turn: 0,
    };
    for threshold in [0, 2_000] {
        let moved = s
            .move_picture(clip, 0, gesture, threshold)
            .unwrap()
            .placement;
        assert_eq!((moved.offset_x, moved.offset_y), (1, -1));
    }
}

#[test]
fn a_picture_is_adjusted_in_hundredths() {
    let (mut s, clip) = start();
    let adjusted = |s: &Session, part, by| s.adjust_picture(clip, 0, part, by).unwrap();
    // 120.5 pixels to the right of the middle, 40 up, 50% and 12.34 degrees.
    for (part, to) in [
        (Part::X, 12_050),
        (Part::Y, -4_000),
        (Part::Scale, 5_000),
        (Part::Angle, 1_234),
    ] {
        let Placement {
            offset_x,
            offset_y,
            scale,
            angle,
            ..
        } = adjusted(&s, part, Adjust::To(to)).placement;
        let values = Values {
            position: Some(Position {
                x: offset_x,
                y: offset_y,
            }),
            scale: Some(Scale(i32::try_from(scale).unwrap())),
            angle: Some(Angle(angle)),
        };
        set(&mut s, clip, 0, values);
    }
    let expected = Placement {
        mode: FitMode::Fit,
        offset_x: 62_760,
        offset_y: -37_037,
        scale: 500_000,
        angle: 12_340,
    };
    assert_eq!(clip_placement(&s, clip), expected);

    let moved = adjusted(&s, Part::X, Adjust::By(0));
    assert_eq!(moved.placement, expected);
    let shown = moved.shown;
    assert_eq!(
        (shown.x, shown.y, shown.scale, shown.angle),
        (12_050, -4_000, 5_000, 1_234)
    );
    assert_eq!((shown.width, shown.height), (96_000, 54_000));
    assert_eq!(moved.turn, turn(Angle(12_340)));
    let VideoFrame::Picture { rect, .. } = s.resolve_video(TrackId(1), 0).unwrap() else {
        panic!()
    };
    assert_eq!(moved.rect, rect);

    // Many steps end exactly where one does.
    assert_eq!(
        adjusted(&s, Part::X, Adjust::By(-12_050))
            .placement
            .offset_x,
        0
    );
    assert_eq!(adjusted(&s, Part::Scale, Adjust::By(10)).shown.scale, 5_010);
    // It can go anywhere a placement can, but not further.
    assert_eq!(
        adjusted(&s, Part::X, Adjust::To(i64::MAX))
            .placement
            .offset_x,
        10_000_000
    );
    assert_eq!(
        adjusted(&s, Part::Y, Adjust::By(i64::MIN))
            .placement
            .offset_y,
        -10_000_000
    );
    assert_eq!(
        adjusted(&s, Part::Scale, Adjust::To(-5)).placement.scale,
        1_000
    );
    assert_eq!(
        adjusted(&s, Part::Angle, Adjust::To(i64::MAX))
            .placement
            .angle,
        36_000_000
    );
}

fn clip_placement(s: &Session, id: ClipId) -> Placement {
    clip(s, id).placement
}

/// What is only shown with two decimals must not lose the others.
#[test]
fn adjusting_one_value_keeps_the_others_exact() {
    let (mut s, clip) = start();
    let values = Values {
        position: Some(Position { x: 1, y: 3 }),
        scale: Some(Scale(1_000_001)),
        angle: Some(Angle(7)),
    };
    set(&mut s, clip, 0, values);
    let before = clip_placement(&s, clip);
    let by = |part, by| {
        s.adjust_picture(clip, 0, part, Adjust::By(by))
            .unwrap()
            .placement
    };
    for part in [Part::X, Part::Y, Part::Scale, Part::Angle] {
        assert_eq!(by(part, 0), before);
    }
    assert_eq!(
        by(Part::Angle, 100),
        Placement {
            angle: 1_010,
            ..before
        }
    );
}

// What is seen

fn text_clip(s: &mut Session) -> (TrackId, ClipId) {
    let text = Text {
        text: "Hello".to_owned(),
        font: Font::Sans,
        size: 100_000,
        color: 0xFF_FFFF,
        align: Align::Center,
    };
    s.apply(&Command::AddText { text, start: 0 }).unwrap();
    let track = s.project().tracks.last().unwrap();
    (track.id, track.clips[0].id)
}

#[test]
fn an_animated_picture_has_soft_edges() {
    let (mut s, clip) = start();
    let image = NewImage {
        uri: "content://media/3".to_owned(),
        name: "logo.png".to_owned(),
        width: 1920,
        height: 1080,
    };
    s.add_to_layer(image, Vec::new(), 0).unwrap();
    let image = s.project().tracks[1].clips[0].id;
    let (_, text) = text_clip(&mut s);
    for (layer, clip) in [clip, image, text].into_iter().enumerate() {
        let track = s.project().tracks[layer].id;
        for expected in [false, true] {
            let is_soft = match s.resolve_video(track, 0).unwrap() {
                VideoFrame::Picture { is_soft, .. }
                | VideoFrame::Image { is_soft, .. }
                | VideoFrame::Text { is_soft, .. } => is_soft,
                other => panic!("{other:?}"),
            };
            assert_eq!(is_soft, expected);
            add(&mut s, clip, 0, Property::Position);
        }
    }
}

#[test]
fn the_largest_letters_of_a_clip_are_known() {
    let (mut s, _) = start();
    let (track, clip) = text_clip(&mut s);
    let sizes = |s: &Session, frame| match s.resolve_video(track, frame).unwrap() {
        VideoFrame::Text { size, largest, .. } => (size, largest),
        other => panic!("{other:?}"),
    };
    assert_eq!(sizes(&s, 0), (108 * 256, 108 * 256));
    add_scale(&mut s, clip, 10, 1_000_000);
    add_scale(&mut s, clip, 20, 3_000_000);
    assert_eq!(sizes(&s, 0), (108 * 256, 324 * 256));
    // Only what can be seen counts.
    s.apply(&Command::TrimEnd { clip, to: 10 }).unwrap();
    assert_eq!(sizes(&s, 0), (108 * 256, 108 * 256));
}

/// It is drawn the same while fingers still hold it.
#[test]
fn a_moved_picture_has_the_edges_it_will_have() {
    let (mut s, clip) = start();
    let is_soft = |s: &Session, turn| {
        let gesture = Gesture {
            dx: 0,
            dy: 0,
            zoom: 1_000_000,
            turn,
        };
        s.move_picture(clip, 0, gesture, 0).unwrap().is_soft
    };
    assert!(!is_soft(&s, 0) && is_soft(&s, 1_000) && !is_soft(&s, 360_000));
    set(&mut s, clip, 0, angle(1_000));
    assert!(is_soft(&s, 0) && !is_soft(&s, -1_000));
    add(&mut s, clip, 0, Property::Scale);
    assert!(is_soft(&s, -1_000));
}

// Everything else that changes a clip

type Shown = (salep_core::Rect, Turn, Option<i64>);

fn shown(s: &Session, track: TrackId, frame: i64) -> Option<Shown> {
    match s.resolve_video(track, frame).unwrap() {
        VideoFrame::Picture {
            rect,
            turn,
            source_us,
            ..
        } => Some((rect, turn, Some(source_us))),
        VideoFrame::Text {
            rect, turn, size, ..
        } => Some((rect, turn, Some(size))),
        VideoFrame::Gap { .. } => None,
        other => panic!("{other:?}"),
    }
}

fn all_shown(s: &Session, track: TrackId) -> Vec<Option<Shown>> {
    (0..=s.length()).map(|n| shown(s, track, n)).collect()
}

fn a_curve() -> impl Strategy<Value = Curve> {
    prop_oneof![
        2 => Just(Curve::Linear),
        1 => Just(Curve::Hold),
        3 => (0..=1_000, -1_000..=2_000, 0..=1_000, -1_000..=2_000)
            .prop_map(|(x1, y1, x2, y2)| Curve::bezier(x1, y1, x2, y2).unwrap()),
    ]
}

/// A video and a text of 100 frames, from frame 20, with keys anywhere.
fn animated() -> impl Strategy<Value = (Session, [(TrackId, ClipId); 2])> {
    let key = (0usize..3, 20i64..120, 1i32..200, a_curve());
    prop::collection::vec(key, 1..12).prop_map(|keys| {
        let (mut s, video) = start();
        let (text, words) = text_clip(&mut s);
        let clips = [(s.project().tracks[0].id, video), (text, words)];
        s.apply(&Command::TrimEnd {
            clip: words,
            to: 100,
        })
        .unwrap();
        for (_, clip) in clips {
            s.apply(&Command::MoveClip { clip, start: 20 }).unwrap();
            for (kind, frame, value, curve) in &keys {
                let property = [Property::Position, Property::Scale, Property::Angle][*kind];
                let values = [
                    position(value * 3_000, -value * 1_000),
                    scale(value * 20_000),
                    angle(value * 5_000),
                ][*kind];
                let frame = *frame;
                add(&mut s, clip, frame, property);
                set(&mut s, clip, frame, values);
                let curve = *curve;
                let _ = s.apply(&Command::SetCurve {
                    clip,
                    frame,
                    property,
                    curve,
                });
            }
        }
        (s, clips)
    })
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(100))]

    #[test]
    fn cutting_changes_no_remaining_frame((mut s, clips) in animated(), at in 21i64..119) {
        for (track, clip) in clips {
            let before = all_shown(&s, track);
            s.apply(&Command::Split { clip, at }).unwrap();
            prop_assert_eq!(&all_shown(&s, track), &before);
            s.undo().unwrap();
            s.apply(&Command::TrimStart { clip, to: at }).unwrap();
            let after = all_shown(&s, track);
            let cut = usize::try_from(at).unwrap();
            prop_assert!(after[..cut].iter().all(Option::is_none));
            prop_assert_eq!(&after[cut..], &before[cut..]);
            s.apply(&Command::TrimStart { clip, to: 20 }).unwrap();
            prop_assert_eq!(&all_shown(&s, track), &before);
        }
    }

    #[test]
    fn keys_go_along_with_their_clip((mut s, clips) in animated(), by in -20i64..500) {
        for (track, clip) in clips {
            let before: Vec<_> = (20..120).map(|n| shown(&s, track, n)).collect();
            s.apply(&Command::MoveClip { clip, start: 20 + by }).unwrap();
            let after: Vec<_> = (20..120).map(|n| shown(&s, track, n + by)).collect();
            prop_assert_eq!(after, before);
        }
    }

    /// Every key is at the frame that is nearest to where it was, also in both halves of a cut.
    #[test]
    fn a_faster_rate_and_back_is_exact((mut s, clips) in animated(), at in 21i64..119) {
        for (_, clip) in clips {
            s.apply(&Command::Split { clip, at }).unwrap();
        }
        let before = json(&s);
        for num in [30, 50, 60] {
            set_rate(&mut s, num);
            let keys = json(&s).matches("\"at\"").count();
            prop_assert_eq!(keys, before.matches("\"at\"").count());
            set_rate(&mut s, 25);
            prop_assert_eq!(json(&s), before.clone());
        }
    }

    #[test]
    fn a_cut_stays_seamless_at_every_rate(
        (mut s, clips) in animated(), at in 21i64..119, num in prop::sample::select(vec![24, 30, 50, 60])
    ) {
        let mut whole = open(&json(&s)).unwrap();
        for (_, clip) in clips {
            s.apply(&Command::Split { clip, at }).unwrap();
        }
        set_rate(&mut s, num);
        set_rate(&mut whole, num);
        let track = clips[1].0;
        prop_assert_eq!(all_shown(&s, track), all_shown(&whole, track));
    }

    #[test]
    fn letters_never_get_larger_than_the_largest((s, clips) in animated()) {
        for frame in 20..120 {
            if let VideoFrame::Text { size, largest, .. } = s.resolve_video(clips[1].0, frame).unwrap() {
                prop_assert!(size <= largest);
            }
        }
    }

    #[test]
    fn a_dragged_key_can_be_committed(
        (mut s, clips) in animated(), pick in 0usize..20, to in -50i64..200,
        playhead in prop::option::of(0i64..130), threshold in 0i64..20
    ) {
        let (_, clip) = clips[0];
        let state: serde_json::Value = serde_json::from_slice(&s.state_json().unwrap()).unwrap();
        let frames = state["keys"][0]["frames"].as_array().unwrap();
        let from = frames[pick % frames.len()].as_i64().unwrap();
        let to = s.drag_key(clip, from, to, playhead, threshold).unwrap();
        s.apply(&Command::MoveKeys { clip, from, to }).unwrap();
        prop_assert_eq!(s.drag_key(clip, to, to, None, 0), Ok(to));
    }
}

/// At a slower rate, several keys can end up at the same frame.
#[test]
fn keys_that_meet_keep_a_jump_sudden() {
    let (mut s, clip) = start();
    s.apply(&Command::SetTimebase { num: 60, den: 1 }).unwrap();
    for (frame, to) in [
        (0, 1_000),
        (40, 2_000),
        (41, 3_000),
        (42, 4_000),
        (80, 5_000),
    ] {
        add_scale(&mut s, clip, frame, to);
    }
    set_rate(&mut s, 24);
    let found: Vec<_> = scales(&s, clip)
        .iter()
        .map(|(at, value, _)| (*at, *value))
        .collect();
    // 40, 41 and 42 are at 16, 16.4 and 16.8.
    assert_eq!(
        found,
        [
            (0, 1_000),
            (15, 2_000),
            (16, 3_000),
            (17, 4_000),
            (32, 5_000)
        ]
    );
}

#[test]
fn keys_that_meet_go_when_there_is_no_room() {
    let (mut s, clip) = start();
    s.apply(&Command::SetTimebase { num: 60, den: 1 }).unwrap();
    for frame in 40..=46 {
        add_scale(&mut s, clip, frame, i32::try_from(frame).unwrap() * 1_000);
    }
    set_rate(&mut s, 24);
    let found: Vec<_> = scales(&s, clip)
        .iter()
        .map(|(at, value, _)| (*at, *value))
        .collect();
    // They are at 16, 16.4, 16.8, 17.2, 17.6, 18 and 18.4.
    assert_eq!(
        found,
        [(15, 40_000), (16, 41_000), (17, 43_000), (18, 46_000)]
    );
}
