// SPDX-License-Identifier: GPL-3.0-or-later
//! The bridge between Kotlin's `NativeCore` and `salep-core`.
//!
//! Every function here matches one `external fun` in `NativeCore.kt`. They only convert
//! values: every decision is made in `salep-core`.

// JNI finds functions by exported name, and `no_mangle` counts as unsafe code.
#![allow(unsafe_code)]

mod failure;
mod registry;

use failure::{Failure, call};
use jni::objects::{JByteArray, JLongArray, JObject, JString};
use jni::sys::{jint, jlong};
use jni::{Env, EnvUnowned};
use salep_core::{
    Adjust, AssetId, Canvas, ClipId, Command, Curve, Error, Gesture, Grip, KeyInfo, Moved,
    NewMedia, Part, Property, Rect, Session, Span, Timebase, TrackId, Turn, VideoFrame,
};

/// These match the constants in `NativeCore.kt`.
const NONE: jlong = -1;
const LAYER: jlong = -2;
const VIDEO_GAP: jint = 0;
const VIDEO_PICTURE: jint = 1;
const VIDEO_MISSING: jint = 2;
const VIDEO_IMAGE: jint = 3;
const VIDEO_TEXT: jint = 4;
const VIDEO_VALUES: usize = 12;
const AUDIO_VALUES: usize = 4;
const GRIP_CLIP: jint = 0;
const GRIP_START: jint = 1;
const GRIP_END: jint = 2;
const SPAN_VALUES: usize = 3;
const THUMBNAIL_VALUES: usize = 4;
const PICTURE_VALUES: usize = 19;
const PART_X: jint = 0;
const PART_Y: jint = 1;
const PART_SCALE: jint = 2;
const PART_ANGLE: jint = 3;
const ADJUST_BY: jint = 0;
const ADJUST_TO: jint = 1;
const PROPERTY_POSITION: jint = 0;
const PROPERTY_SCALE: jint = 1;
const PROPERTY_ANGLE: jint = 2;
const KEY_VALUES: usize = 9;
const CURVE_NONE: jlong = 0;
const CURVE_LINEAR: jlong = 1;
const CURVE_HOLD: jlong = 2;
const CURVE_BEZIER: jlong = 3;

/// Kotlin has no unsigned types here, so a negative ID is one that does not exist.
fn id(value: jlong) -> u64 {
    u64::try_from(value).unwrap_or(0)
}

/// IDs start at 1 and always fit.
fn from_id(value: u64) -> Result<jlong, Failure> {
    jlong::try_from(value).map_err(|_| Error::InvalidIds.into())
}

fn optional(value: jlong) -> Option<jlong> {
    (value != NONE).then_some(value)
}

/// A number that stands for nothing in `NativeCore.kt`.
fn unknown(code: &'static str, what: &str, number: jint) -> Failure {
    Failure::Bridge(code, format!("there is no {what} {number}"))
}

fn canvas(width: jint, height: jint) -> Result<Canvas, Error> {
    let side = |value: jint| u32::try_from(value).map_err(|_| Error::InvalidCanvas);
    Ok(Canvas {
        width: side(width)?,
        height: side(height)?,
    })
}

fn timebase(num: jint, den: jint) -> Result<Timebase, Error> {
    let part = |value: jint| u32::try_from(value).map_err(|_| Error::InvalidTimebase);
    Timebase::new(part(num)?, part(den)?)
}

fn longs(env: &Env<'_>, array: &JLongArray<'_>) -> Result<Vec<i64>, Failure> {
    let mut values = vec![0; array.len(env)?];
    array.get_region(env, 0, &mut values)?;
    Ok(values)
}

/// Fills the start of `out`, or refuses if it is too small.
fn fill(env: &Env<'_>, out: &JLongArray<'_>, values: &[jlong]) -> Result<(), Failure> {
    if out.len(env)? < values.len() {
        let message = format!("the array needs {} values", values.len());
        return Err(Failure::Bridge("bufferTooSmall", message));
    }
    Ok(out.set_region(env, 0, values)?)
}

fn span_values(span: Span) -> [jlong; SPAN_VALUES] {
    [span.start, span.length, span.source_in]
}

/// Runs one edit and returns the new state.
fn edit<'local>(
    env: &mut EnvUnowned<'local>,
    project: jlong,
    body: impl FnOnce(&mut Env<'local>, &mut Session) -> Result<(), Failure>,
) -> JByteArray<'local> {
    call(env, |env| {
        let state = registry::with(project, |open| {
            body(env, &mut open.session)?;
            Ok(open.session.state_json()?)
        })?;
        Ok(env.byte_array_from_slice(&state)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_coreVersion<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    call(&mut env, |env| {
        Ok(JString::from_str(env, salep_core::VERSION)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_projectCreate<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    name: JString<'local>,
    num: jint,
    den: jint,
    width: jint,
    height: jint,
) -> jlong {
    call(&mut env, |env| {
        let name = name.try_to_string(env)?;
        let session = Session::create(&name, timebase(num, den)?, canvas(width, height)?)?;
        Ok(registry::add(session))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_projectOpen<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    json: JByteArray<'local>,
) -> jlong {
    call(&mut env, |env| {
        let json = env.convert_byte_array(&json)?;
        Ok(registry::add(Session::open(&json)?))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_projectSerialize<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
) -> JByteArray<'local> {
    call(&mut env, |env| {
        let json = registry::with(project, |open| Ok(open.session.to_json()?))?;
        Ok(env.byte_array_from_slice(&json)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_projectClose<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
) {
    call(&mut env, |_| registry::close(project));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_assetAdd<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    meta_json: JByteArray<'local>,
    timestamps_us: JLongArray<'local>,
    track: jlong,
    frame: jlong,
) -> jlong {
    call(&mut env, |env| {
        let meta = NewMedia::from_json(&env.convert_byte_array(&meta_json)?)?;
        let timestamps = longs(env, &timestamps_us)?;
        let asset = registry::with(project, |open| {
            Ok(if track == LAYER {
                open.session.add_to_layer(meta, timestamps, frame)?
            } else {
                let place = optional(track).map(|track| (TrackId(id(track)), frame));
                open.session.add_asset(meta, timestamps, place)?
            })
        })?;
        from_id(asset.0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_assetAttachIndex<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    asset: jlong,
    timestamps_us: JLongArray<'local>,
) {
    call(&mut env, |env| {
        let timestamps = longs(env, &timestamps_us)?;
        registry::with(project, |open| {
            Ok(open.session.attach_index(AssetId(id(asset)), timestamps)?)
        })
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_apply<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    command_json: JByteArray<'local>,
) -> JByteArray<'local> {
    edit(&mut env, project, |env, session| {
        let command = Command::from_json(&env.convert_byte_array(&command_json)?)?;
        Ok(session.apply(&command)?)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_undo<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
) -> JByteArray<'local> {
    edit(&mut env, project, |_, session| Ok(session.undo()?))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_redo<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
) -> JByteArray<'local> {
    edit(&mut env, project, |_, session| Ok(session.redo()?))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_snapshot<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
) -> JByteArray<'local> {
    edit(&mut env, project, |_, _| Ok(()))
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)] // The Kotlin declaration decides the arguments.
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_snap<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    frame: jlong,
    length: jlong,
    playhead: jlong,
    threshold: jlong,
    exclude_clip: jlong,
) -> jlong {
    call(&mut env, |_| {
        let exclude = optional(exclude_clip).map(|clip| ClipId(id(clip)));
        registry::with(project, |open| {
            let playhead = optional(playhead);
            Ok(open
                .session
                .snap(frame, length, playhead, threshold, exclude)?)
        })
    })
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)] // The Kotlin declaration decides the arguments.
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_drag<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    clip: jlong,
    grip: jint,
    frame: jlong,
    playhead: jlong,
    threshold: jlong,
    out: JLongArray<'local>,
) -> jlong {
    call(&mut env, |env| {
        let grip = match grip {
            GRIP_CLIP => Grip::Clip,
            GRIP_START => Grip::Start,
            GRIP_END => Grip::End,
            _ => return Err(unknown("invalidGrip", "grip", grip)),
        };
        let (to, span) = registry::with(project, |open| {
            let clip = ClipId(id(clip));
            Ok(open
                .session
                .drag(clip, grip, frame, optional(playhead), threshold)?)
        })?;
        fill(env, &out, &span_values(span))?;
        Ok(to)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_place<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    track: jlong,
    asset: jlong,
    frame: jlong,
    out: JLongArray<'local>,
) {
    call(&mut env, |env| {
        let span = registry::with(project, |open| {
            let (track, asset) = (TrackId(id(track)), AssetId(id(asset)));
            Ok(open.session.place(track, asset, frame)?)
        })?;
        fill(env, &out, &span_values(span))
    });
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)] // The Kotlin declaration decides the arguments.
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_filmstrip<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    asset: jlong,
    start: jlong,
    length: jlong,
    source_in: jlong,
    from: jlong,
    to: jlong,
    at_least: jlong,
    out: JLongArray<'local>,
) -> jint {
    call(&mut env, |env| {
        registry::with(project, |open| {
            let clip = Span {
                start,
                length,
                source_in,
            };
            let thumbnails = &mut open.thumbnails;
            let asset = AssetId(id(asset));
            open.session
                .filmstrip(asset, clip, from, to, at_least, thumbnails)?;
            if thumbnails.len() * THUMBNAIL_VALUES <= out.len(env)? {
                for (thumbnail, at) in thumbnails.iter().zip((0..).step_by(THUMBNAIL_VALUES)) {
                    let values = [
                        thumbnail.start,
                        thumbnail.end,
                        thumbnail.source_frame,
                        thumbnail.source_us,
                    ];
                    out.set_region(env, at, &values)?;
                }
            }
            jint::try_from(thumbnails.len()).map_err(|_| Error::FrameOutOfRange.into())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_rulerStep<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    at_least: jlong,
) -> jlong {
    call(&mut env, |_| {
        registry::with(project, |open| {
            Ok(open.session.timebase().ruler_step(at_least)?)
        })
    })
}

/// What [`resolveVideo`](Java_io_github_gnsic_salep_core_NativeCore_resolveVideo) says about the
/// place of a picture.
fn place_values(rect: Rect, rotation: jlong, turn: Turn, is_soft: bool) -> [jlong; 8] {
    let Rect {
        x,
        y,
        width,
        height,
    } = rect;
    let Turn { sin, cos } = turn;
    [x, y, width, height, rotation, sin, cos, is_soft.into()]
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_resolveVideo<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    track: jlong,
    frame: jlong,
    out: JLongArray<'local>,
) -> jint {
    call(&mut env, |env| {
        let shown = registry::with(project, |open| {
            Ok(open.session.resolve_video(TrackId(id(track)), frame)?)
        })?;
        let (status, what, place, output_us) = match shown {
            VideoFrame::Gap { output_us } => (VIDEO_GAP, [0; 3], [0; 8], output_us),
            VideoFrame::Missing { asset, output_us } => {
                (VIDEO_MISSING, [from_id(asset.0)?, 0, 0], [0; 8], output_us)
            }
            VideoFrame::Picture {
                asset,
                source_frame,
                source_us,
                rect,
                rotation,
                turn,
                is_soft,
                output_us,
            } => (
                VIDEO_PICTURE,
                [from_id(asset.0)?, source_frame, source_us],
                place_values(rect, u16::from(rotation).into(), turn, is_soft),
                output_us,
            ),
            VideoFrame::Image {
                asset,
                rect,
                turn,
                is_soft,
                output_us,
            } => (
                VIDEO_IMAGE,
                [from_id(asset.0)?, 0, 0],
                place_values(rect, 0, turn, is_soft),
                output_us,
            ),
            VideoFrame::Text {
                clip,
                size,
                largest,
                rect,
                turn,
                is_soft,
                output_us,
            } => (
                VIDEO_TEXT,
                [from_id(clip.0)?, size, largest],
                place_values(rect, 0, turn, is_soft),
                output_us,
            ),
        };
        let [a, b, c] = what;
        let [x, y, width, height, rotation, sin, cos, soft] = place;
        let values: [jlong; VIDEO_VALUES] = [
            a, b, c, x, y, width, height, rotation, sin, cos, soft, output_us,
        ];
        fill(env, &out, &values)?;
        Ok(status)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_lowestVisible<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    frame: jlong,
) -> jlong {
    call(&mut env, |_| {
        let track = registry::with(project, |open| Ok(open.session.lowest_visible(frame)?))?;
        from_id(track.0)
    })
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)] // The Kotlin declaration decides the arguments.
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_movePicture<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    clip: jlong,
    frame: jlong,
    dx: jlong,
    dy: jlong,
    zoom: jlong,
    turn: jlong,
    threshold: jlong,
    out: JLongArray<'local>,
) {
    call(&mut env, |env| {
        let moved = registry::with(project, |open| {
            let (clip, gesture) = (ClipId(id(clip)), Gesture { dx, dy, zoom, turn });
            Ok(open.session.move_picture(clip, frame, gesture, threshold)?)
        })?;
        fill(env, &out, &picture_values(moved))
    });
}

fn picture_values(moved: Moved) -> [jlong; PICTURE_VALUES] {
    let Moved {
        placement,
        rect,
        turn,
        is_soft,
        guide_x,
        guide_y,
        shown,
    } = moved;
    [
        placement.offset_x.into(),
        placement.offset_y.into(),
        placement.scale.into(),
        placement.angle.into(),
        rect.x,
        rect.y,
        rect.width,
        rect.height,
        turn.sin,
        turn.cos,
        is_soft.into(),
        guide_x.unwrap_or(NONE),
        guide_y.unwrap_or(NONE),
        shown.x,
        shown.y,
        shown.scale,
        shown.angle,
        shown.width,
        shown.height,
    ]
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)] // The Kotlin declaration decides the arguments.
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_adjustPicture<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    clip: jlong,
    frame: jlong,
    part: jint,
    how: jint,
    value: jlong,
    out: JLongArray<'local>,
) {
    call(&mut env, |env| {
        let part = match part {
            PART_X => Part::X,
            PART_Y => Part::Y,
            PART_SCALE => Part::Scale,
            PART_ANGLE => Part::Angle,
            _ => return Err(unknown("invalidPart", "part of a placement", part)),
        };
        let change = match how {
            ADJUST_BY => Adjust::By(value),
            ADJUST_TO => Adjust::To(value),
            _ => return Err(unknown("invalidAdjust", "way to adjust", how)),
        };
        let moved = registry::with(project, |open| {
            let clip = ClipId(id(clip));
            Ok(open.session.adjust_picture(clip, frame, part, change)?)
        })?;
        fill(env, &out, &picture_values(moved))
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_keyInfo<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    clip: jlong,
    property: jint,
    frame: jlong,
    out: JLongArray<'local>,
) {
    call(&mut env, |env| {
        let property = match property {
            PROPERTY_POSITION => Property::Position,
            PROPERTY_SCALE => Property::Scale,
            PROPERTY_ANGLE => Property::Angle,
            _ => return Err(unknown("invalidProperty", "property", property)),
        };
        let KeyInfo {
            is_animated,
            is_key,
            previous,
            next,
            curve,
        } = registry::with(project, |open| {
            Ok(open.session.key_info(ClipId(id(clip)), property, frame)?)
        })?;
        let (kind, [x1, y1, x2, y2]) = match curve {
            None => (CURVE_NONE, [0; 4]),
            Some(Curve::Linear) => (CURVE_LINEAR, [0; 4]),
            Some(Curve::Hold) => (CURVE_HOLD, [0; 4]),
            Some(Curve::Bezier(bezier)) => (CURVE_BEZIER, bezier.numbers()),
        };
        let values: [jlong; KEY_VALUES] = [
            is_animated.into(),
            is_key.into(),
            previous.unwrap_or(NONE),
            next.unwrap_or(NONE),
            kind,
            x1.into(),
            y1.into(),
            x2.into(),
            y2.into(),
        ];
        fill(env, &out, &values)
    });
}

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)] // The Kotlin declaration decides the arguments.
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_dragKey<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    clip: jlong,
    from: jlong,
    to: jlong,
    playhead: jlong,
    threshold: jlong,
) -> jlong {
    call(&mut env, |_| {
        registry::with(project, |open| {
            let (clip, playhead) = (ClipId(id(clip)), optional(playhead));
            Ok(open.session.drag_key(clip, from, to, playhead, threshold)?)
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_resolveAudio<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    track: jlong,
    start_frame: jlong,
    end_frame: jlong,
    out: JLongArray<'local>,
) -> jint {
    call(&mut env, |env| {
        registry::with(project, |open| {
            let segments = &mut open.segments;
            let track = TrackId(id(track));
            open.session
                .resolve_audio(track, start_frame, end_frame, segments)?;
            if segments.len() * AUDIO_VALUES <= out.len(env)? {
                for (segment, at) in segments.iter().zip((0..).step_by(AUDIO_VALUES)) {
                    let values = [
                        from_id(segment.asset.0)?,
                        segment.timeline_sample,
                        segment.source_sample,
                        segment.count,
                    ];
                    out.set_region(env, at, &values)?;
                }
            }
            jint::try_from(segments.len()).map_err(|_| Error::FrameOutOfRange.into())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_sampleAt<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    frame: jlong,
) -> jlong {
    call(&mut env, |_| {
        registry::with(project, |open| Ok(open.session.sample_at(frame)?))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_frameAtSample<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    sample: jlong,
) -> jlong {
    call(&mut env, |_| {
        registry::with(project, |open| Ok(open.session.frame_at_sample(sample)?))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_frameFrom<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    from_num: jint,
    from_den: jint,
    to_num: jint,
    to_den: jint,
    frame: jlong,
) -> jlong {
    call(&mut env, |_| {
        let (from, to) = (timebase(from_num, from_den)?, timebase(to_num, to_den)?);
        jlong::try_from(to.frame_from(from, frame)).map_err(|_| Error::FrameOutOfRange.into())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_gnsic_salep_core_NativeCore_timecode<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    project: jlong,
    frame: jlong,
) -> JString<'local> {
    call(&mut env, |env| {
        let text = registry::with(project, |open| {
            Ok(open.session.timebase().timecode(frame)?)
        })?;
        Ok(JString::from_str(env, text)?)
    })
}
