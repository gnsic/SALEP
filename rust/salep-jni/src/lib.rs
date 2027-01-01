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
    AssetId, Canvas, ClipId, Command, Error, NewAsset, Session, Timebase, TrackId, VideoFrame,
};

/// These match the constants in `NativeCore.kt`.
const NONE: jlong = -1;
const VIDEO_GAP: jint = 0;
const VIDEO_PICTURE: jint = 1;
const VIDEO_MISSING: jint = 2;
const VIDEO_VALUES: usize = 9;
const AUDIO_VALUES: usize = 4;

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
    append_to: jlong,
) -> jlong {
    call(&mut env, |env| {
        let meta = NewAsset::from_json(&env.convert_byte_array(&meta_json)?)?;
        let timestamps = longs(env, &timestamps_us)?;
        let append_to = optional(append_to).map(|track| TrackId(id(track)));
        let asset = registry::with(project, |open| {
            Ok(open.session.add_asset(meta, timestamps, append_to)?)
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
        let (status, values): (jint, [jlong; VIDEO_VALUES]) = match shown {
            VideoFrame::Gap { output_us } => (VIDEO_GAP, [0, 0, 0, 0, 0, 0, 0, 0, output_us]),
            VideoFrame::Missing { asset, output_us } => (
                VIDEO_MISSING,
                [from_id(asset.0)?, 0, 0, 0, 0, 0, 0, 0, output_us],
            ),
            VideoFrame::Picture {
                asset,
                source_frame,
                source_us,
                rect,
                rotation,
                output_us,
            } => (
                VIDEO_PICTURE,
                [
                    from_id(asset.0)?,
                    source_frame,
                    source_us,
                    rect.x,
                    rect.y,
                    rect.width,
                    rect.height,
                    u16::from(rotation).into(),
                    output_us,
                ],
            ),
        };
        if out.len(env)? < VIDEO_VALUES {
            let message = format!("the array needs {VIDEO_VALUES} values");
            return Err(Failure::Bridge("bufferTooSmall", message));
        }
        out.set_region(env, 0, &values)?;
        Ok(status)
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
