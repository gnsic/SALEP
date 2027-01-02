// SPDX-License-Identifier: GPL-3.0-or-later
//! ARCHITECTURE.md sections 3.2 and 4: layers of video, images, sound and text.
#![allow(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

mod common;

use common::{KeyStep, NTSC_30, check_keys, json, key_step, media, new_session};
use proptest::prelude::*;
use salep_core::{
    Align, AssetId, AssetKind, AudioSegment, Clip, ClipId, Command, Error, FitMode, Font, Gesture,
    Grip, NewAudio, NewImage, NewMedia, Placement, Project, Rect, Session, Span, Text, Timebase,
    Track, TrackId, TrackKind, Turn, VideoFrame,
};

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

fn image(width: u32, height: u32) -> NewImage {
    NewImage {
        uri: "content://media/2".to_owned(),
        name: "logo.png".to_owned(),
        width,
        height,
    }
}

/// A song of `frames` frames at 25 fps, whose first stored 1,024 samples are not meant to be heard.
fn song(frames: i64) -> NewAudio {
    NewAudio {
        uri: "content://media/3".to_owned(),
        name: "song.m4a".to_owned(),
        duration_us: frames * 40_000,
        audio_origin_us: -21_334,
    }
}

fn words(text: &str) -> Text {
    Text {
        text: text.to_owned(),
        font: Font::Sans,
        size: 100_000,
        color: 0xFF_FFFF,
        align: Align::Center,
    }
}

/// A 25 fps project on a 1920 by 1080 canvas with a video of 100 frames in it.
fn start() -> (Session, AssetId) {
    let mut s = new_session((25, 1));
    let (video, times) = media((25, 1), 100);
    let main = s.project().tracks[0].id;
    let asset = s.add_asset(video, times, Some((main, 0))).unwrap();
    (s, asset)
}

fn kinds(s: &Session) -> Vec<TrackKind> {
    s.project().tracks.iter().map(|t| t.kind).collect()
}

fn top(s: &Session) -> &Track {
    s.project().tracks.last().unwrap()
}

/// Start and length of every clip on a layer.
fn spans(track: &Track) -> Vec<(i64, i64)> {
    track.clips.iter().map(|c| (c.start, c.length)).collect()
}

fn add_text(s: &mut Session, start: i64) -> ClipId {
    let text = words("Hello");
    s.apply(&Command::AddText { text, start }).unwrap();
    top(s).clips.iter().find(|c| c.start == start).unwrap().id
}

fn place(s: &mut Session, clip: ClipId, placement: Placement) {
    s.apply(&Command::SetPlacement { clip, placement }).unwrap();
}

// Adding

#[test]
fn media_is_read_from_json() {
    let image_json =
        r#"{"kind":"image","uri":"content://media/2","name":"logo.png","width":640,"height":480}"#;
    let media = NewMedia::from_json(image_json.as_bytes()).unwrap();
    assert_eq!(media, NewMedia::Image(image(640, 480)));
    let song_json = r#"{"kind":"audio","uri":"content://media/3","name":"song.m4a","durationUs":4000000,"audioOriginUs":-21334}"#;
    let media = NewMedia::from_json(song_json.as_bytes()).unwrap();
    assert_eq!(media, NewMedia::Audio(song(100)));
    // Without a kind it is a video, as in v0.1.0.
    let video = r#"{"uri":"a","name":"b","durationUs":1,"audioOriginUs":null,"width":1,"height":1,"rotation":0}"#;
    assert!(matches!(
        NewMedia::from_json(video.as_bytes()),
        Ok(NewMedia::Video(_))
    ));
    for bad in [
        image_json.replace("image", "other"),
        image_json.replace("\"width\"", "\"wide\""),
    ] {
        assert!(NewMedia::from_json(bad.as_bytes()).is_err(), "{bad}");
    }
}

#[test]
fn every_kind_gets_a_layer_of_its_own() {
    let (mut s, video) = start();
    let logo = s.add_to_layer(image(640, 480), Vec::new(), 10).unwrap();
    let sound = s.add_to_layer(song(50), Vec::new(), 20).unwrap();
    add_text(&mut s, 30);
    s.apply(&Command::AddToLayer {
        asset: video,
        start: 40,
    })
    .unwrap();

    use TrackKind as K;
    assert_eq!(kinds(&s), [K::Audio, K::Video, K::Image, K::Text, K::Video]);
    let tracks = &s.project().tracks;
    // Images and text take five seconds, everything else as long as it is.
    let all: Vec<_> = tracks.iter().map(|t| spans(t)).collect();
    assert_eq!(
        all,
        [
            [(20, 50)],
            [(0, 100)],
            [(10, 125)],
            [(30, 125)],
            [(40, 100)]
        ]
    );
    assert_eq!(
        (tracks[0].clips[0].asset, tracks[2].clips[0].asset),
        (sound, logo)
    );
    assert_eq!(s.project().assets[1].kind, AssetKind::Image);
    assert_eq!(s.length(), 155);

    // Each of them was one step.
    for left in (1..=4).rev() {
        s.undo().unwrap();
        assert_eq!(s.project().tracks.len(), left);
    }
}

#[test]
fn a_new_item_uses_a_layer_that_is_free() {
    let (mut s, video) = start();
    add_text(&mut s, 0);
    // The first text is still there at frame 124, and gone at 125.
    add_text(&mut s, 124);
    assert_eq!(s.project().tracks.len(), 3);
    s.apply(&Command::AddText {
        text: words("Hello"),
        start: 249,
    })
    .unwrap();
    assert_eq!(spans(top(&s)), [(124, 125), (249, 125)]);
    // The top one is taken here, but the one below is free.
    s.apply(&Command::AddText {
        text: words("Hello"),
        start: 130,
    })
    .unwrap();
    assert_eq!(spans(&s.project().tracks[1]), [(0, 125), (130, 125)]);

    // A video never lands on the main layer like this, even if there is room.
    s.apply(&Command::AddToLayer {
        asset: video,
        start: 500,
    })
    .unwrap();
    assert_eq!(s.project().tracks.len(), 4);
    assert_eq!(spans(&s.project().tracks[0]), [(0, 100)]);
}

#[test]
fn stills_take_five_seconds_at_every_rate() {
    for (rate, frames) in [(NTSC_30, 150), ((24_000, 1001), 120), ((50, 1), 250)] {
        let mut s = new_session(rate);
        s.add_to_layer(image(10, 10), Vec::new(), 0).unwrap();
        assert_eq!(s.length(), frames);
    }
}

#[test]
fn a_first_video_on_a_layer_replaces_the_empty_one() {
    let mut s = new_session((25, 1));
    add_text(&mut s, 0);
    assert_eq!(kinds(&s), [TrackKind::Video, TrackKind::Text]);
    let (video, times) = media((25, 1), 10);
    s.add_to_layer(video, times, 0).unwrap();
    assert_eq!(kinds(&s), [TrackKind::Text, TrackKind::Video]);
}

#[test]
fn an_image_can_be_put_on_a_given_layer() {
    let (mut s, _) = start();
    let logo = s.add_to_layer(image(640, 480), Vec::new(), 200).unwrap();
    let layer = top(&s).id;
    assert_eq!(
        s.place(layer, logo, 100),
        Ok(Span {
            start: 100,
            length: 100,
            source_in: 0
        })
    );
    assert_eq!(
        s.place(layer, logo, 250),
        Ok(Span {
            start: 325,
            length: 125,
            source_in: 0
        })
    );
    s.add_asset(image(1, 1), Vec::new(), Some((layer, 100)))
        .unwrap();
    assert_eq!(spans(top(&s)), [(100, 100), (200, 125)]);
}

#[test]
fn clips_only_go_on_layers_of_their_kind() {
    let (mut s, video) = start();
    let logo = s.add_to_layer(image(640, 480), Vec::new(), 0).unwrap();
    let (main, images) = (s.project().tracks[0].id, top(&s).id);
    let before = json(&s);
    for (track, asset) in [(main, logo), (images, video)] {
        let command = Command::InsertClip {
            track,
            asset,
            start: 300,
            length: 1,
            source_in: 0,
        };
        assert_eq!(s.apply(&command), Err(Error::WrongLayer(track)));
    }
    let skips = Command::InsertClip {
        track: images,
        asset: logo,
        start: 300,
        length: 1,
        source_in: 1,
    };
    assert_eq!(s.apply(&skips), Err(Error::SourceOutOfRange));
    assert_eq!(json(&s), before);
}

#[test]
fn there_can_be_sixteen_layers() {
    let (mut s, _) = start();
    for _ in 1..16 {
        add_text(&mut s, 0);
    }
    let before = json(&s);
    let one_more = Command::AddText {
        text: words("Hello"),
        start: 0,
    };
    assert_eq!(s.apply(&one_more), Err(Error::TooManyLayers));
    assert_eq!(json(&s), before);
    // There is still room on the ones that exist.
    add_text(&mut s, 125);
}

// Changing layers

#[test]
fn layers_move_up_and_down() {
    let (mut s, _) = start();
    add_text(&mut s, 0);
    s.add_to_layer(image(640, 480), Vec::new(), 0).unwrap();
    s.add_to_layer(song(50), Vec::new(), 0).unwrap();
    let ids = |s: &Session| -> Vec<TrackId> { s.project().tracks.iter().map(|t| t.id).collect() };
    let [sound, main, text, logo] = ids(&s)[..] else {
        panic!()
    };

    s.apply(&Command::MoveTrack {
        track: main,
        up: true,
    })
    .unwrap();
    assert_eq!(ids(&s), [sound, text, main, logo]);
    s.apply(&Command::MoveTrack {
        track: logo,
        up: false,
    })
    .unwrap();
    assert_eq!(ids(&s), [sound, text, logo, main]);
    // At the end of its kind nothing happens, and there is nothing to undo.
    let revision = s.revision();
    for (track, up) in [(main, true), (text, false), (sound, true), (sound, false)] {
        s.apply(&Command::MoveTrack { track, up }).unwrap();
    }
    assert_eq!(
        (s.revision(), ids(&s)),
        (revision, vec![sound, text, logo, main])
    );
    let nobody = Command::MoveTrack {
        track: TrackId(99),
        up: true,
    };
    assert_eq!(s.apply(&nobody), Err(Error::UnknownTrack(TrackId(99))));
}

#[test]
fn a_layer_is_deleted_with_all_its_clips() {
    let (mut s, _) = start();
    add_text(&mut s, 0);
    add_text(&mut s, 200);
    let (main, text) = (s.project().tracks[0].id, top(&s).id);
    s.apply(&Command::DeleteTrack { track: text }).unwrap();
    assert_eq!(kinds(&s), [TrackKind::Video]);
    s.undo().unwrap();
    assert_eq!(top(&s).clips.len(), 2);

    // The last layer for video stays, but empty and like new.
    s.apply(&Command::SetVolume {
        track: main,
        volume: 5,
    })
    .unwrap();
    s.apply(&Command::DeleteTrack { track: main }).unwrap();
    let track = &s.project().tracks[0];
    assert_eq!((track.id, track.clips.len(), track.volume), (main, 0, 100));
}

#[test]
fn a_layer_goes_with_its_last_clip() {
    let (mut s, video) = start();
    let text = add_text(&mut s, 0);
    s.apply(&Command::DeleteClip { clip: text }).unwrap();
    assert_eq!(kinds(&s), [TrackKind::Video]);
    s.undo().unwrap();
    s.apply(&Command::RippleDelete { clip: text }).unwrap();
    assert_eq!(kinds(&s), [TrackKind::Video]);

    // With two layers of video, either can go. The last one stays.
    s.apply(&Command::AddToLayer {
        asset: video,
        start: 0,
    })
    .unwrap();
    let (first, second) = (s.project().tracks[0].clips[0].id, top(&s).clips[0].id);
    s.apply(&Command::DeleteClip { clip: first }).unwrap();
    assert_eq!(s.project().tracks.len(), 1);
    s.apply(&Command::DeleteClip { clip: second }).unwrap();
    assert_eq!(s.project().tracks.len(), 1);
}

#[test]
fn the_volume_belongs_to_layers_with_sound() {
    let (mut s, _) = start();
    add_text(&mut s, 0);
    s.add_to_layer(song(50), Vec::new(), 0).unwrap();
    let [sound, main, text] = [0, 1, 2].map(|n: usize| s.project().tracks[n].id);
    for (track, volume) in [(sound, 0), (main, 200)] {
        s.apply(&Command::SetVolume { track, volume }).unwrap();
    }
    assert_eq!(
        (s.project().tracks[0].volume, s.project().tracks[1].volume),
        (0, 200)
    );
    let loud = Command::SetVolume {
        track: main,
        volume: 201,
    };
    assert_eq!(s.apply(&loud), Err(Error::InvalidVolume));
    let silent_kind = Command::SetVolume {
        track: text,
        volume: 50,
    };
    assert_eq!(s.apply(&silent_kind), Err(Error::WrongLayer(text)));
}

#[test]
fn text_can_be_changed() {
    let (mut s, _) = start();
    let clip = add_text(&mut s, 0);
    let mut text = words("Two\nlines");
    text.font = Font::Cursive;
    s.apply(&Command::SetText {
        clip,
        text: text.clone(),
    })
    .unwrap();
    assert_eq!(top(&s).clips[0].text.as_ref(), Some(&text));
    let blank = Command::SetText {
        clip,
        text: words(" "),
    };
    assert_eq!(s.apply(&blank), Err(Error::InvalidText));
    let main = &s.project().tracks[0];
    let (video, main) = (main.clips[0].id, main.id);
    assert_eq!(
        s.apply(&Command::SetText { clip: video, text }),
        Err(Error::WrongLayer(main))
    );
}

#[test]
fn layer_commands_have_a_fixed_json_form() {
    let track = TrackId(1);
    let cases = [
        (
            r#"{"type":"addToLayer","asset":2,"start":3}"#,
            Command::AddToLayer {
                asset: AssetId(2),
                start: 3,
            },
        ),
        (
            r#"{"type":"addText","text":{"text":"Hello","font":"sans","size":100000,"color":16777215,"align":"center"},"start":3}"#,
            Command::AddText {
                text: words("Hello"),
                start: 3,
            },
        ),
        (
            r#"{"type":"setText","clip":4,"text":{"text":"Hello","font":"sans","size":100000,"color":16777215,"align":"center"}}"#,
            Command::SetText {
                clip: ClipId(4),
                text: words("Hello"),
            },
        ),
        (
            r#"{"type":"moveTrack","track":1,"up":true}"#,
            Command::MoveTrack { track, up: true },
        ),
        (
            r#"{"type":"deleteTrack","track":1}"#,
            Command::DeleteTrack { track },
        ),
        (
            r#"{"type":"setVolume","track":1,"volume":40}"#,
            Command::SetVolume { track, volume: 40 },
        ),
    ];
    for (text, command) in cases {
        assert_eq!(Command::from_json(text.as_bytes()).unwrap(), command);
    }
}

// Editing stills

#[test]
fn stills_can_be_any_length() {
    let (mut s, _) = start();
    let clip = add_text(&mut s, 100);
    s.apply(&Command::TrimEnd { clip, to: 9_000 }).unwrap();
    s.apply(&Command::TrimStart { clip, to: 0 }).unwrap();
    assert_eq!(spans(top(&s)), [(0, 9_000)]);
    s.apply(&Command::Split { clip, at: 4_000 }).unwrap();
    let [first, second] = &top(&s).clips[..] else {
        panic!()
    };
    assert_eq!(
        (second.start, second.length, second.source_in),
        (4_000, 5_000, 0)
    );
    assert_eq!(first.text, second.text);

    // A finger can do the same.
    let second = second.id;
    s.apply(&Command::DeleteClip { clip }).unwrap();
    let span = |start, length| Span {
        start,
        length,
        source_in: 0,
    };
    assert_eq!(
        s.drag(second, Grip::Start, 7, None, 0),
        Ok((7, span(7, 8_993)))
    );
    assert_eq!(
        s.drag(second, Grip::End, 20_000, None, 0),
        Ok((20_000, span(4_000, 16_000)))
    );
}

#[test]
fn a_rate_change_keeps_stills_and_sound_in_place() {
    let (mut s, _) = start();
    add_text(&mut s, 10);
    s.add_to_layer(song(80), Vec::new(), 20).unwrap();
    let sound = s.project().tracks[0].clips[0].id;
    s.apply(&Command::TrimStart {
        clip: sound,
        to: 30,
    })
    .unwrap();
    s.apply(&Command::SetTimebase { num: 50, den: 1 }).unwrap();
    let numbers = |c: &Clip| (c.start, c.length, c.source_in, c.hold);
    assert_eq!(numbers(&top(&s).clips[0]), (20, 250, 0, 0));
    assert_eq!(numbers(&s.project().tracks[0].clips[0]), (60, 140, 20, 0));
}

// What is seen and heard

/// What every picture has that is not turned.
const UPRIGHT: Turn = Turn {
    sin: 0,
    cos: 1 << 30,
};

fn full() -> Rect {
    Rect {
        x: 0,
        y: 0,
        width: 1920 * 256,
        height: 1080 * 256,
    }
}

#[test]
fn stills_are_resolved() {
    let (mut s, _) = start();
    let logo = s.add_to_layer(image(960, 1080), Vec::new(), 10).unwrap();
    let images = top(&s).id;
    let clip = add_text(&mut s, 20);
    let text = top(&s).id;

    assert_eq!(
        s.resolve_video(images, 9),
        Ok(VideoFrame::Gap { output_us: 360_000 })
    );
    let rect = Rect {
        x: 480 * 256,
        width: 960 * 256,
        ..full()
    };
    assert_eq!(
        s.resolve_video(images, 10),
        Ok(VideoFrame::Image {
            asset: logo,
            rect,
            turn: UPRIGHT,
            is_soft: false,
            output_us: 400_000
        })
    );
    // The letters are 10% of 1080 pixels high, and the lines are as wide as the canvas.
    let shown = VideoFrame::Text {
        clip,
        size: 108 * 256,
        largest: 108 * 256,
        rect: full(),
        turn: UPRIGHT,
        is_soft: false,
        output_us: 800_000,
    };
    assert_eq!(s.resolve_video(text, 20), Ok(shown));
    // The size of the text follows its rectangle.
    place(
        &mut s,
        clip,
        Placement {
            scale: 500_000,
            offset_y: 250_000,
            ..Placement::default()
        },
    );
    let rect = Rect {
        x: 480 * 256,
        y: 540 * 256,
        width: 960 * 256,
        height: 540 * 256,
    };
    let shown = VideoFrame::Text {
        clip,
        size: 54 * 256,
        largest: 54 * 256,
        rect,
        turn: UPRIGHT,
        is_soft: false,
        output_us: 800_000,
    };
    assert_eq!(s.resolve_video(text, 20), Ok(shown));

    // They are silent, and sound is invisible.
    s.add_to_layer(song(50), Vec::new(), 0).unwrap();
    let sound = s.project().tracks[0].id;
    assert_eq!(
        s.resolve_video(sound, 0),
        Ok(VideoFrame::Gap { output_us: 0 })
    );
    let mut heard = vec![];
    for track in [images, text] {
        s.resolve_audio(track, 0, 100, &mut heard).unwrap();
        assert!(heard.is_empty());
    }
}

#[test]
fn a_song_starts_where_its_file_says() {
    let mut s = new_session((25, 1));
    let asset = s.add_to_layer(song(50), Vec::new(), 10).unwrap();
    let mut heard = vec![];
    s.resolve_audio(s.project().tracks[0].id, 0, 100, &mut heard)
        .unwrap();
    // 1,920 samples are one frame. The first 1,024 stored ones are left out.
    let expected = AudioSegment {
        asset,
        timeline_sample: 19_200,
        source_sample: 1_025,
        count: 96_000,
    };
    assert_eq!(heard, [expected]);
}

/// Two videos on top of each other, and the IDs of their layers and the upper clip.
fn two_videos() -> (Session, TrackId, TrackId, ClipId) {
    let (mut s, video) = start();
    s.apply(&Command::AddToLayer {
        asset: video,
        start: 50,
    })
    .unwrap();
    let (main, upper, clip) = (s.project().tracks[0].id, top(&s).id, top(&s).clips[0].id);
    (s, main, upper, clip)
}

#[test]
fn a_video_that_covers_the_canvas_hides_what_is_below() {
    let (mut s, main, upper, clip) = two_videos();
    assert_eq!(s.lowest_visible(49), Ok(main));
    assert_eq!(s.lowest_visible(50), Ok(upper));
    assert_eq!(s.lowest_visible(149), Ok(upper));
    assert_eq!(s.lowest_visible(150), Ok(main));

    // Only if nothing of the canvas is left, down to a part of a pixel.
    let placements = [
        (
            Placement {
                offset_x: 2,
                ..Placement::default()
            },
            main,
        ),
        (
            Placement {
                offset_y: -2,
                ..Placement::default()
            },
            main,
        ),
        (
            Placement {
                scale: 999_990,
                ..Placement::default()
            },
            main,
        ),
        (
            Placement {
                scale: 1_000_001,
                ..Placement::default()
            },
            upper,
        ),
        (
            Placement {
                scale: 1_200_000,
                offset_x: 100_000,
                offset_y: -100_000,
                ..Placement::default()
            },
            upper,
        ),
        (
            Placement {
                scale: 1_200_000,
                offset_x: 101_000,
                ..Placement::default()
            },
            main,
        ),
    ];
    for (placement, expected) in placements {
        place(&mut s, clip, placement);
        assert_eq!(s.lowest_visible(60), Ok(expected), "{placement:?}");
    }

    // Another shape of canvas leaves bars, unless the picture fills it.
    place(&mut s, clip, Placement::default());
    s.apply(&Command::SetCanvas {
        width: 1080,
        height: 1080,
    })
    .unwrap();
    assert_eq!(s.lowest_visible(60), Ok(main));
    place(
        &mut s,
        clip,
        Placement {
            mode: FitMode::Fill,
            ..Placement::default()
        },
    );
    assert_eq!(s.lowest_visible(60), Ok(upper));
}

/// They can be transparent, so what is below still has to be drawn.
#[test]
fn images_and_text_never_hide_anything() {
    let (mut s, main, ..) = two_videos();
    s.add_to_layer(image(1920, 1080), Vec::new(), 0).unwrap();
    add_text(&mut s, 0);
    assert_eq!(s.lowest_visible(0), Ok(main));
}

#[test]
fn a_video_that_cannot_be_shown_hides_nothing() {
    let (s, main, ..) = two_videos();
    let opened = Session::open(&s.to_json().unwrap()).unwrap();
    assert_eq!(opened.lowest_visible(60), Ok(main));
    assert_eq!(opened.lowest_visible(-1), Err(Error::FrameOutOfRange));
}

// Moving a picture with the fingers

const ONE: i64 = 1_000_000;

/// Moves and zooms, but doesn't turn.
fn move_picture(
    s: &Session,
    clip: ClipId,
    dx: i64,
    dy: i64,
    zoom: i64,
    threshold: i64,
) -> Result<(Placement, Rect), Error> {
    let turn = 0;
    s.move_picture(clip, 0, Gesture { dx, dy, zoom, turn }, threshold)
        .map(|moved| (moved.placement, moved.rect))
}

#[test]
fn a_picture_follows_the_fingers() {
    let (s, _, _, clip) = two_videos();
    // Half as large, and 192 pixels to the right and 108 up: a tenth of the canvas.
    let (placement, rect) = move_picture(&s, clip, 192 * 256, -108 * 256, ONE / 2, 0).unwrap();
    let expected = Placement {
        mode: FitMode::Fit,
        offset_x: 100_000,
        offset_y: -100_000,
        scale: 500_000,
        angle: 0,
    };
    assert_eq!(placement, expected);
    let wanted = Rect {
        x: 672 * 256,
        y: 162 * 256,
        width: 960 * 256,
        height: 540 * 256,
    };
    assert_eq!(rect, wanted);
}

#[test]
fn a_moved_picture_snaps_to_the_middle_and_the_edges() {
    let (mut s, _, _, clip) = two_videos();
    place(
        &mut s,
        clip,
        Placement {
            scale: 500_000,
            offset_x: 100_000,
            ..Placement::default()
        },
    );
    let x = |dx: i64, threshold: i64| {
        move_picture(&s, clip, dx * 256, 0, ONE, threshold * 256)
            .unwrap()
            .1
            .x
            / 256
    };
    // It is at 672. In the middle it is at 480, and at the right edge at 960.
    assert_eq!(x(-190, 5), 480);
    assert_eq!(x(-190, 1), 482);
    assert_eq!(x(290, 5), 960);
    assert_eq!(x(-675, 5), 0);
}

#[test]
fn a_picture_never_gets_lost() {
    let (s, _, _, clip) = two_videos();
    let far = 1_000_000 * 256;
    let (placement, _) = move_picture(&s, clip, far, -far, ONE, 0).unwrap();
    assert_eq!(
        (placement.offset_x, placement.offset_y),
        (500_000, -500_000)
    );
    assert_eq!(move_picture(&s, clip, 0, 0, 1, 0).unwrap().0.scale, 1_000);
    assert_eq!(
        move_picture(&s, clip, 0, 0, 1_000 * ONE, 0)
            .unwrap()
            .0
            .scale,
        100_000_000
    );
    for zoom in [0, -1] {
        assert_eq!(
            move_picture(&s, clip, 0, 0, zoom, 0),
            Err(Error::InvalidPlacement)
        );
    }
}

#[test]
fn sound_has_no_picture_to_move() {
    let (mut s, ..) = two_videos();
    s.add_to_layer(song(50), Vec::new(), 0).unwrap();
    let (layer, clip) = (s.project().tracks[0].id, s.project().tracks[0].clips[0].id);
    assert_eq!(
        move_picture(&s, clip, 0, 0, ONE, 0),
        Err(Error::WrongLayer(layer))
    );
    let command = Command::SetPlacement {
        clip,
        placement: Placement::default(),
    };
    assert_eq!(s.apply(&command), Err(Error::WrongLayer(layer)));
}

// Random editing

#[derive(Debug, Clone)]
enum Step {
    Add { kind: usize, start: i64 },
    Move { pick: usize, start: i64 },
    Trim { pick: usize, by: i64, end: bool },
    Split { pick: usize, by: i64 },
    Delete { pick: usize, ripple: bool },
    Order { layer: usize, up: bool },
    DeleteLayer { layer: usize },
    Volume { layer: usize, volume: u32 },
    Rate { rate: usize },
    Key { pick: usize, step: KeyStep },
    Undo,
    Redo,
}

fn step() -> impl Strategy<Value = Step> {
    let (pick, layer) = (0usize..30, 0usize..20);
    prop_oneof![
        6 => (0usize..4, -1i64..300).prop_map(|(kind, start)| Step::Add { kind, start }),
        3 => (pick.clone(), -2i64..400).prop_map(|(pick, start)| Step::Move { pick, start }),
        3 => (pick.clone(), -40i64..40, any::<bool>()).prop_map(|(pick, by, end)| Step::Trim { pick, by, end }),
        2 => (pick.clone(), 0i64..40).prop_map(|(pick, by)| Step::Split { pick, by }),
        5 => (pick.clone(), key_step()).prop_map(|(pick, step)| Step::Key { pick, step }),
        2 => (pick, any::<bool>()).prop_map(|(pick, ripple)| Step::Delete { pick, ripple }),
        2 => (layer.clone(), any::<bool>()).prop_map(|(layer, up)| Step::Order { layer, up }),
        1 => layer.clone().prop_map(|layer| Step::DeleteLayer { layer }),
        1 => (layer, 0u32..220).prop_map(|(layer, volume)| Step::Volume { layer, volume }),
        1 => (0usize..8).prop_map(|rate| Step::Rate { rate }),
        2 => Just(Step::Undo),
        2 => Just(Step::Redo),
    ]
}

fn run(s: &mut Session, step: &Step) -> Result<(), Error> {
    let clips: Vec<Clip> = s
        .project()
        .tracks
        .iter()
        .flat_map(|t| t.clips.clone())
        .collect();
    let clip = |pick: usize| {
        clips
            .get(pick % clips.len().max(1))
            .map_or((ClipId(999), 0, 1), |c| (c.id, c.start, c.end()))
    };
    let tracks = &s.project().tracks;
    let track = |layer: usize| tracks[layer % tracks.len()].id;
    let command = match *step {
        Step::Add { kind: 0, start } => Command::AddText {
            text: words("Hello"),
            start,
        },
        Step::Add { kind, start } => {
            // See `library`. Undo can take them away, and then there is an error.
            let asset = [AssetId(2), AssetId(3), AssetId(4)][kind - 1];
            Command::AddToLayer { asset, start }
        }
        Step::Move { pick, start } => Command::MoveClip {
            clip: clip(pick).0,
            start,
        },
        Step::Trim {
            pick,
            by,
            end: false,
        } => Command::TrimStart {
            clip: clip(pick).0,
            to: clip(pick).1 + by,
        },
        Step::Trim {
            pick,
            by,
            end: true,
        } => Command::TrimEnd {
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
        Step::Order { layer, up } => Command::MoveTrack {
            track: track(layer),
            up,
        },
        Step::DeleteLayer { layer } => Command::DeleteTrack {
            track: track(layer),
        },
        Step::Volume { layer, volume } => Command::SetVolume {
            track: track(layer),
            volume,
        },
        Step::Rate { rate } => {
            let to = Timebase::ALL[rate];
            Command::SetTimebase {
                num: to.num(),
                den: to.den(),
            }
        }
        Step::Key { pick, ref step } => step.command(clip(pick).0, clip(pick).1),
        Step::Undo => return s.undo(),
        Step::Redo => return s.redo(),
    };
    s.apply(&command)
}

/// The rules for layers, checked without using the core's own validation.
fn check_rules(s: &Session) {
    let p: &Project = s.project();
    assert!((1..=16).contains(&p.tracks.len()));
    let is = |kind| p.tracks.iter().filter(move |t| t.kind == kind);
    let sounds = is(TrackKind::Audio).count();
    assert!(
        p.tracks[..sounds]
            .iter()
            .all(|t| t.kind == TrackKind::Audio),
        "sound is below"
    );
    let videos = is(TrackKind::Video).count();
    assert!(videos >= 1);
    for track in &p.tracks {
        assert!(!track.clips.is_empty() || (track.kind == TrackKind::Video && videos == 1));
        let mut end = 0;
        for c in &track.clips {
            assert!(c.start >= end && c.length >= 1);
            end = c.end();
            check_keys(c);
            assert!(c.animation.is_empty() || track.kind != TrackKind::Audio);
            let asset = p.assets.iter().find(|a| a.id == c.asset).map(|a| a.kind);
            let (wanted, still) = match track.kind {
                TrackKind::Video => (Some(AssetKind::Video), false),
                TrackKind::Image => (Some(AssetKind::Image), true),
                TrackKind::Audio => (Some(AssetKind::Audio), false),
                TrackKind::Text => (None, true),
            };
            assert_eq!(asset, wanted);
            assert_eq!(c.text.is_some(), track.kind == TrackKind::Text);
            assert!(!still || (c.source_in, c.hold) == (0, 0));
            if track.kind != TrackKind::Audio {
                assert!(!matches!(
                    s.resolve_video(track.id, c.start).unwrap(),
                    VideoFrame::Gap { .. } | VideoFrame::Missing { .. }
                ));
            }
        }
    }
}

/// A project with a video, an image and a song that are not on the timeline yet.
fn library() -> Session {
    let mut s = new_session((25, 1));
    let (video, times) = media((25, 1), 60);
    s.add_asset(video, times, None).unwrap();
    s.add_asset(image(640, 480), Vec::new(), None).unwrap();
    s.add_asset(song(90), Vec::new(), None).unwrap();
    s
}

fn without_next_id(s: &Session) -> String {
    json(s)
        .lines()
        .filter(|l| !l.starts_with("  \"nextId\""))
        .collect()
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(250))]

    #[test]
    fn random_editing_of_layers_keeps_every_rule(steps in prop::collection::vec(step(), 1..50)) {
        let mut s = library();
        for step in &steps {
            let (before, revision) = (json(&s), s.revision());
            match run(&mut s, step) {
                Err(_) => prop_assert_eq!(json(&s), before),
                Ok(()) if s.revision() == revision => prop_assert_eq!(json(&s), before),
                Ok(()) => {}
            }
            check_rules(&s);
            let opened = Session::open(json(&s).as_bytes()).unwrap();
            prop_assert_eq!(json(&opened), json(&s));
        }
        // All the way back and forth ends at the same place.
        let end = without_next_id(&s);
        let mut undone = 0;
        while s.undo().is_ok() { undone += 1; }
        for _ in 0..undone { s.redo().unwrap(); }
        prop_assert_eq!(without_next_id(&s), end);
    }

    /// Also on layers of images, sound and text.
    #[test]
    fn a_drag_on_any_layer_can_be_committed(
        steps in prop::collection::vec(step(), 5..30),
        pick in 0usize..30,
        grip in 0usize..3,
        frame in -40i64..400,
        threshold in 0i64..12,
    ) {
        let mut s = library();
        for step in &steps { let _ = run(&mut s, step); }
        let clips: Vec<Clip> = s.project().tracks.iter().flat_map(|t| t.clips.clone()).collect();
        prop_assume!(!clips.is_empty());
        let clip = clips[pick % clips.len()].id;
        let grip = [Grip::Clip, Grip::Start, Grip::End][grip];
        let (to, shown) = s.drag(clip, grip, frame, Some(33), threshold).unwrap();
        s.apply(&match grip {
            Grip::Clip => Command::MoveClip { clip, start: to },
            Grip::Start => Command::TrimStart { clip, to },
            Grip::End => Command::TrimEnd { clip, to },
        }).unwrap();
        let after = s.project().tracks.iter().flat_map(|t| &t.clips).find(|c| c.id == clip).unwrap();
        prop_assert_eq!(shown, Span { start: after.start, length: after.length, source_in: after.source_in });
    }

    /// What the fingers show is what is saved.
    #[test]
    fn a_moved_picture_can_be_committed(
        dx in -600_000i64..600_000, dy in -600_000i64..600_000,
        zoom in 1i64..50_000_000, threshold in 0i64..20_000,
        scale in 1_000u32..3_000_000, offset in -900_000i32..900_000,
    ) {
        let (mut s, _, upper, clip) = two_videos();
        place(&mut s, clip, Placement { scale, offset_x: offset, offset_y: -offset, ..Placement::default() });
        let (placement, shown) = move_picture(&s, clip, dx, dy, zoom, threshold).unwrap();
        place(&mut s, clip, placement);
        let VideoFrame::Picture { rect, .. } = s.resolve_video(upper, 60).unwrap() else { panic!() };
        prop_assert_eq!(rect, shown);
    }
}
