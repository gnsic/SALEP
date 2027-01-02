# SALEP architecture

SALEP is a precise, offline Android video editor. Rust owns every editing decision. Kotlin owns the screen and the media hardware.

**Status:** v0.1.0 was released on 2 January 2027. Layers (sections 3 to 6), keyframes (section 2.7) and turning (section 3.2) are new since then and belong to v0.2.

| Fixed decision | Value |
|---|---|
| Application ID and Kotlin namespace | `io.github.gnsic.salep` (permanent) |
| License | GPL-3.0-or-later |
| Android support | minSdk 29 (Android 10) |
| Release ABI | `arm64-v8a` only |
| Debug ABIs | `arm64-v8a` and `x86_64` (CI emulators need `x86_64`) |
| UI | Jetpack Compose, with a custom Canvas timeline |
| Bridge | Hand-written JNI using the `jni` crate |

## 1. Modules

```
Cargo.toml              Rust workspace
rust/salep-core/        Pure Rust: time, model, commands, undo, snapping, resolving, JSON
rust/salep-jni/         Thin cdylib bridge, built as libsalep_jni.so
app/                    Android app, io.github.gnsic.salep
  core/                 Kotlin wrapper around the bridge, and the project files
  media/                Index, decode, render, audio, export
  ui/                   Compose screens and the timeline
  ui/kit/               Controls, dialogs, icons and colours that every screen uses
scripts/                verify-apk.sh, make-fixtures.sh
.github/workflows/      ci.yml, release.yml
```

Dependencies point one way: `ui` → `media` → `core` → `salep-jni` → `salep-core`.

| Question | Decided by |
|---|---|
| Where can a clip go? Where does a drag snap, and where does it have to stop? | Rust |
| Which source frame does each thumbnail show? How far apart are the ruler's marks? | Rust |
| Which source frame appears at project frame *n*, and where on the canvas? | Rust |
| Which layers can be seen? Where does a picture go that fingers move? | Rust |
| What is the value between two keys? Where can a key go? How far is a picture turned? | Rust |
| Which audio samples play between two frames? | Rust |
| How is that frame decoded, drawn, mixed, played or encoded? | Kotlin |
| How do the letters of a text look, and where does a line end? | Kotlin |
| How many screen pixels wide is a frame at this zoom? | Kotlin |

`salep-core` depends only on `serde` and `serde_json`, plus `proptest` for tests. It has no Android or JNI code, so all editing logic is tested with plain `cargo test`.

## 2. Time

**There are no floating-point numbers in `salep-core`.**

### 2.1 Timebase

The timebase is the project's frame rate, a reduced fraction. It is chosen when the project is created and can be changed later (section 2.6):

| Label | Fraction | Label | Fraction |
|---|---|---|---|
| 23.976 | 24000/1001 | 30 | 30/1 |
| 24 | 24/1 | 50 | 50/1 |
| 25 | 25/1 | 59.94 | 60000/1001 |
| 29.97 | 30000/1001 | 60 | 60/1 |

Rust rejects any other value.

### 2.2 Everything is a whole number of project frames

Timeline positions, clip lengths and offsets into source media are all stored as integer project frames. A cut between frames is not rejected; it cannot be written down. All frame numbers of a project count in its one timebase. `setTimebase` is the only command that changes it, and it converts all of them in the same step.

### 2.3 Conversions

With timebase `num/den`, both conversions start from the absolute frame number, use signed 128-bit integers (`i128`), and round towards negative infinity:

```
microseconds(n) = (n * den * 1_000_000).div_euclid(num)
samples(n)      = (n * den * 48_000).div_euclid(num)
```

**`n` can be negative.** Section 2.5 passes `sourceIn - start`, which is below zero for most clips after the first. Rust's `/` rounds towards zero, so it gives a different answer there: at 29.97 fps, `samples(-1)` is -1601.6 before rounding, which must become **-1602**, not -1601. `div_euclid` is a true floor here because `num` is always positive. Plain `/` is never used for a time conversion, and tests cover negative values.

Durations are never added up, so rounding errors cannot accumulate. For comparison, adding 33,367 µs per frame at 29.97 fps drifts by about 36 ms per hour.

### 2.4 Which source frame is shown

Phone cameras often record at a variable frame rate, so `time × fps` is not reliable. At import, SALEP builds a sorted table of every frame's real timestamp, shifted so the first frame is at zero.

A clip has a timeline `start`, a `length` and a `sourceIn`. For project frame `n` inside it:

```
k     = n - start + sourceIn
t(k)  = (k + 3/7) * den / num seconds
shown = the last source frame with timestamp <= t(k)
```

The comparison is done exactly, in integers: `timestamp_us * 7 * num <= (7k + 3) * den * 1_000_000`.

**Why 3/7?** Timestamps in files are rounded. If the sampling point lands exactly on a source frame boundary, that rounding decides which frame wins, and the video stutters. Common frame rates differ by factors of 2, 3 and 5, so sampling at the start, the middle or a third of the way in does hit boundaries. A fraction with 7 underneath does not.

This was checked numerically over 80 source/project rate pairs, 3,000 frames each. The figures are the worst share of wrong frames for any pair:

| Sampling point | Timestamps rounded to nearest µs | 90 kHz timestamps |
|---|---|---|
| Start of frame | 33% | 50% |
| Middle of frame | 33% (includes 60 → 30 fps) | 100% (59.94 → 29.97 fps) |
| One third in | 20% | 0% |
| **3/7 in** | **0.3%** | **0.1%** |

"Wrong" means one source frame away from the choice that unrounded timestamps would give. The remaining misses occur only when a whole-number rate meets a 1001-based one, such as a 240 fps clip in a 23.976 fps project. The two rates slowly slide past each other, so no sampling point avoids every boundary. Files with coarse millisecond timestamps, such as WebM, can reach 6% in those cases.

An asset's usable length is the number of `k` values for which `t(k)` falls before the end of its video.

### 2.5 Which audio is heard

Project audio is 48 kHz stereo. For a clip, the source sample at timeline sample `s` is:

```
source_sample = s + samples(sourceIn - start) - audioLead
audioLead     = ((audioOriginUs - originUs) * 48_000).div_euclid(1_000_000)
```

`source_sample` 0 is the first sample of the asset's audio track. Samples before the start or after the end of that track are silent.

**Audio and video can start at different times.** The tracks in a real MP4 often have different first timestamps. The asset records both: `originUs` for the first video frame and `audioOriginUs` for the first audio sample. Asset time zero is always the first video frame, so `audioLead` is positive when audio starts later and negative when it starts earlier. Ignoring it would put every clip from that file out of sync by a constant amount.

Rust applies this offset inside `resolveAudio`. Kotlin only fetches the sample numbers it is given and never compares audio and video timestamps itself.

**Splits are seamless.** Splitting or trimming a clip changes neither `sourceIn - start` nor `audioLead`, so a split you don't move leaves the audio bit-identical: decoding simply goes on. Calculating each clip's audio start separately would instead cause a one-sample jump at about a third of split points at 29.97 and 59.94 fps.

### 2.6 Changing the frame rate

`setTimebase` moves every cut to the nearest frame of the new rate. Exactly between two frames, the later one wins:

```
convert(n) = floor(n * new / old + 1/2)        new and old are frames per second

start'    = convert(start)
end'      = convert(start + length)
origin'   = convert(start - sourceIn)          where the first frame of the media would be
length'   = end' - start'
sourceIn' = start' - origin'
```

It is calculated exactly, in `i128` with `div_euclid`, and from the absolute frame number as in section 2.3.

- **No drift:** every cut is at most half a new frame from where it was, however long the project is.
- **No new gaps:** clips that touch share an edge, and an edge has only one result.
- **In sync:** picture and sound both depend only on `sourceIn - start` (sections 2.4 and 2.5), so they move together.
- **Splits stay seamless:** the parts of a split clip have the same origin. Converting `sourceIn` or `length` instead would give them different ones.

**The last picture can be held.** The last frame of a clip can reach past the end of its media, because only its sampling point has to be before the end. At a new rate, that rest can be a frame or two of its own. Leaving them out would show black at about one in five cuts between whole videos. A clip therefore has a `hold`: the number of frames that it may go on after its media. They show its last picture, in silence. Only `setTimebase` sets it.

**There and back:** a faster rate and back gives exactly the same project. A slower rate has fewer places for a cut, so afterwards a cut can be a frame from where it was. Undo is always exact.

**Refused:** a rate at which a clip would have no frame left, or an asset would have no usable length. A clip never disappears silently.

Images and texts have no source time, so only their two edges are converted.

Keys (section 2.7) are converted from their absolute frame too, so they stay where they were in the picture. If several of a property land on one frame, the last one stays there, the first one goes one frame earlier if that is free, and any others go. A sudden jump therefore stays sudden.

The app moves the playhead with the same formula, so it stays on its cut.

### 2.7 Keyframes

A property can have keys: values at certain frames. Position, scale and angle can have them now. X and Y are one property, so that a path stays a path.

- **Between two keys** the value goes from one to the other. Before the first and after the last one, it stays. A property with keys ignores its value in `placement`.
- **`at` counts timeline frames from the start of the clip.** Moving a clip takes its keys along. `trimStart` and `split` change `at` by as much as the start moves, so every frame that is left looks as before, also in the middle of a curve. Keys can therefore lie outside their clip. They still count, but can't be seen or moved.
- **Each frame on its own:** a value depends only on the keys and the frame, never on the frame before. So preview, export and jumps always agree.

**Curves.** A key says how its value goes on to the next key:

| `curve` | Meaning |
|---|---|
| left out | Steady |
| `"hold"` | The value stays and then jumps |
| `[x1, y1, x2, y2]` | A cubic Bézier curve as in CSS, in thousandths |

`x1` and `x2` are from 0 to 1000, because otherwise time would run backwards. `y1` and `y2` are from -1000 to 2000, so a value can overshoot. Anything else is refused, also in a file. The names in the app, such as "Smooth", are only numbers in the file, so new ones need no new format.

With `n` of `d` frames done, a value between `a` and `b` is:

```
steady    a + round((b - a) * n / d)
Bézier    a + round((b - a) * y(t) / 2^32)     t is the first place with x(t) >= n / d
```

It is calculated in `i128`. Halving finds `t` to 1/2^32, always in the same number of steps. A result outside the range of its property becomes the nearest allowed value.

**For later:** `Keys<V>` in `keys.rs` doesn't know what its values mean. Anything that says how to get from one value to another can be animated. Volume, speed and effects get a field or a struct of their own with such lists. What exists already stays as it is in the file.

## 3. Canvas

The canvas belongs to the project and is independent of every clip. Width and height are even numbers of pixels, from presets (16:9, 9:16, 1:1, 4:5) or custom. Rust accepts sides from 16 to 16,384 pixels; the app also refuses sizes that the phone's H.264 encoders can't export in either orientation (section 6). Presets have a short side of 1080, or 720 on phones that can't export 1080.

Each clip stores its placement relative to the canvas:

- `mode`: `fit` (whole picture visible) or `fill` (canvas covered)
- `offsetX`, `offsetY`: millionths of the canvas width and height
- `scale`: millionths, applied on top of `mode`, from 0.1% to 100 times
- `angle`: thousandths of a degree, clockwise around the middle of the picture, up to 100 turns either way. It is written only if it is not 0.

Offsets reach at most ten canvases away.

Changing the canvas edits one field and no clips, so timing is untouched, every clip re-fits itself, and undo restores the previous size exactly.

**Moving a picture:** one finger on the preview moves the picture of the selected clip, and two also change its size and turn it. Kotlin measures the fingers in 1/256 canvas pixels, and `movePicture` answers with a placement, a rectangle and a turn. The preview shows exactly those, and the command is sent once, when the last finger lifts.

- **Snapping:** a picture that comes near the middle or an edge of the canvas jumps to it. For a turned one, the upright box around it counts. Angles jump to every eighth of a turn. Lines show what it snapped to.
- **Turning** starts only after a clear twist, so that changing the size doesn't tilt the picture.

**Exact numbers:** `adjustPicture` changes one number by a step or to a typed value: x and y in pixels from the middle of the canvas, size in percent, or the angle in degrees, all to 1/100. It never snaps.

**Layers:** the pictures of all layers are drawn over each other, the lowest first. Only a video clip that can be shown and covers the whole canvas hides what is below it. Images and texts can be transparent, so they never hide anything.

### 3.1 Rotated video

Phones usually store portrait video as landscape pixels plus a rotation tag. An asset therefore records its `width` and `height` **as stored**, and `rotation`, the clockwise turn needed to show it upright: 0, 90, 180 or 270. Rust rejects any other value.

**Rust places the upright picture.** It works out the display size first, and only that size is used for `fit` and `fill`:

```
display = (height, width) when rotation is 90 or 270
display = (width, height) when rotation is 0 or 180
```

A 1920×1080 file tagged 90 is therefore placed as 1080×1920, and exactly fills a 1080×1920 canvas.

**The renderer rotates explicitly, exactly once.** `MediaCodec` can also apply the tag itself, through the `SurfaceTexture` matrix. Doing both would turn the picture twice, so:

1. Set `MediaFormat.KEY_ROTATION` to 0 before configuring the decoder. The `SurfaceTexture` matrix then holds only the decoder's crop and vertical flip.
2. Draw a quad at the upright rectangle from `resolveVideo`.
3. Turn the quad's texture coordinates by `rotation`, then apply the `SurfaceTexture` matrix, which is always required.

Preview, filmstrip and export all use this path. M3 tests it with clips tagged 0, 90, 180 and 270 whose four corners are different, so a sideways, mirrored, stretched or double-turned picture fails.

### 3.2 Turning

`angle` turns the upright picture after it was placed, around its own middle. This is independent of the rotation tag in section 3.1.

Floating-point sines differ between processors and libraries, so `turn.rs` works out sine and cosine in whole numbers, in 1/2^30. Quarter turns are exact. The same two numbers are used everywhere:

- The renderer puts the corners where they say, without any trigonometry of its own.
- A turned video hides the layers below only if it covers all four corners of the canvas.
- Snapping and the outline on the preview use them too.

A turned picture, or one with keys, has soft edges (section 6).

## 4. Data model

```json
{
  "schemaVersion": 1,
  "name": "Beach trip",
  "timebase": { "num": 30000, "den": 1001 },
  "canvas": { "width": 1920, "height": 1080 },
  "nextId": 4,
  "assets": [
    {
      "id": 2, "uri": "content://...", "name": "VID_0001.mp4",
      "originUs": 0, "durationUs": 10010000, "frameCount": 300,
      "audioOriginUs": 23000,
      "width": 1920, "height": 1080, "rotation": 90
    }
  ],
  "tracks": [
    {
      "id": 1, "kind": "video",
      "clips": [
        {
          "id": 3, "asset": 2, "start": 0, "length": 300, "sourceIn": 0,
          "placement": { "mode": "fit", "offsetX": 0, "offsetY": 0, "scale": 1000000 }
        }
      ]
    }
  ]
}
```

`name` is what the project list shows: 1 to 100 characters on one line, without spaces around it.

**Asset fields**
- `originUs` is the first video timestamp as `MediaExtractor` gives it. Rust works out `originUs` and `frameCount` from the timestamp table.
- `audioOriginUs` is when the first stored audio sample plays, on the same clock, or `null` when there is no audio. MP4 files keep this distance in edit lists, which Android 10 ignores, so `Mp4Start` reads them directly. The first stored sample includes the encoder's own lead-in, 1,024 samples for most AAC. Playback counts from there. See section 2.5.
- `width` and `height` are the stored size, before `rotation`. See section 3.1.
- `durationUs` is the length of the video track.

**Clip fields:** `hold` comes after `sourceIn`, and only if it is not 0 (section 2.6). v0.1.0 does not know it. `animation` comes last, and only if there are keys (section 2.7):

```json
"animation": {
  "position": [
    { "at": 0, "value": [-600000, 0], "curve": [420, 0, 580, 1000] },
    { "at": 50, "value": [0, 0] }
  ],
  "scale": [{ "at": 0, "value": 1000000 }],
  "angle": [{ "at": 0, "value": 45000 }]
}
```

**Always true, checked after every command and on open:**
- Clips on a track are sorted by `start` and never overlap.
- `start >= 0`, `length >= 1`, `sourceIn >= 0`, `hold >= 0`, and `sourceIn + length` fits within the asset's usable length plus `hold`.
- The keys of a property are sorted by `at`, two are never at the same frame, and every value is in the range of its property. Only clips with a picture have keys.
- IDs are unique and come from `nextId`, never from random values.
- `nextId` **does not go back on undo**. Otherwise a new asset could reuse an undone asset's ID and show its cached thumbnails.

**Layers**

A track is a layer. `tracks` lists them from the lowest to the highest, and sound is below all pictures. There are at most 16.

| `kind` | Its clips | Picture | Sound |
|---|---|---|---|
| `video` | Part of a video | Yes | Yes |
| `image` | An image, for any length | Yes | No |
| `text` | Words, for any length | Yes | No |
| `audio` | Part of a sound file | No | Yes |

- A layer holds clips of one kind. Two videos overlap by being on two layers.
- `volume` is in percent, from 0 to 200, for the whole layer.
- An image asset has a size, but no times. A sound asset has times, but no size. Neither has a timestamp table.
- A text clip has no asset, and a `text`: 1 to 500 characters, `font`, `size` in millionths of the canvas's shorter side, `color` as RGB, and `align`.
- A layer that loses its last clip goes away. Only the last video layer stays, because "Add video" needs one.

The lowest video layer is the **main layer**.

### 4.1 Commands

| Command | Effect |
|---|---|
| `addAsset` | Registers imported media, and can also add a clip of it in the same step (sent through `assetAdd`, because it carries the timestamp table) |
| `insertClip` | Places part of an asset at a frame |
| `moveClip` | Changes `start` |
| `trimStart`, `trimEnd` | Moves one edge to a frame; the picture under the other frames does not shift |
| `split` | Cuts one clip into two at a frame |
| `deleteClip` | Removes a clip and leaves a gap |
| `rippleDelete` | Removes a clip and moves later clips on its track earlier by its length. Gaps that were already there stay. |
| `rename` | Changes the project's name |
| `setCanvas` | Changes width and height |
| `setTimebase` | Changes the frame rate, and moves every cut to its nearest frame (section 2.6) |
| `setPlacement` | Changes one clip's placement. Properties with keys keep them. |
| `setValues` | Changes position, scale or angle at a frame. A property with keys gets one there, unless its value is the same; any other changes its `placement`. |
| `addKey` | Makes a key of the value at a frame. It goes on like the key before it. |
| `deleteKey`, `clearKeys` | Removes one key, or all keys of a property. Without keys, the value at that frame stays. |
| `moveKeys` | Moves all keys at a frame, whatever their property |
| `setCurve` | Changes how the value goes on from the last key at or before a frame |
| `addToLayer` | Puts all of an asset on a layer above the main one, or on one for sound. Images are 5 seconds long. |
| `addText`, `setText` | Adds a text of 5 seconds, or changes what one says |
| `moveTrack` | Swaps a layer with the next one. Pictures stay above sound. |
| `deleteTrack` | Removes a layer with its clips |
| `setVolume` | Changes how loud a layer is |

- Commands for keys count frames on the timeline. A key can only be added, changed or moved inside its clip.
- A command applies fully, or returns a typed error and changes nothing. Overlaps are errors; SALEP never overwrites a clip silently.
- A command that would change nothing succeeds, but adds no undo step.
- Gaps render black and silent.
- The same sequence of commands always produces byte-identical JSON.

### 4.2 Undo and redo

Each command produces a new immutable project state. Undo and redo move between states, so there is no reverse-edit logic to get wrong. Unchanged tracks and assets are shared between states. History is capped at 200 steps and ends when the project closes.

A drag commits once, when the finger lifts, so it is one undo step.

**Timestamp tables are not part of the history.** An open project holds two separate things:

```
history   the undo and redo states
indexes   asset ID -> timestamp table
```

- `assetAdd` and `assetAttachIndex` add a table. Undo and redo never touch `indexes`, so undoing and redoing an import needs no re-indexing.
- A table can't be matched to the wrong asset, because asset IDs are never reused.
- Tables stay in memory until `projectClose`, even if their asset can no longer be reached by redo. That costs 8 bytes per source frame.
- Kotlin follows the same rule on disk: undo never deletes a `.pts` file. Files that `project.json` doesn't mention are removed when the project is next opened, once the old history is gone.

### 4.3 Snapping

Snap targets are frame 0, the playhead and every clip edge except those of the clip being dragged. When a whole clip moves, both of its edges are tested. The nearest target within the threshold wins, and a tie goes to the earlier frame. The playhead can be left out, because it must not snap to itself. A drag past the start stops at frame 0.

**A drag only shows what it can do.** While a finger holds a clip, `drag` snaps in the same way, but only to places where the edit works. If there is none near enough, it takes the nearest place that does:

- A moved clip goes to the nearest gap that it fits in. There is always room after the last clip.
- A trimmed edge stops at the next clip, at the end of the media and its `hold`, or when one frame is left.

So the clip on the screen is always where it will be, and the command on release never fails. Of two places that are equally near, the earlier one wins.

**Keys** move in the same way with `dragKey`: they snap to the playhead, and stay in their clip and between their neighbours.

**New clips** use the gap at the playhead: they start at the playhead and stop at the next clip. If there is no gap there, all of the media goes after the last clip. Nothing that is already there moves.

**New layers:** `addToLayer` and `addText` use the highest layer of the same kind that is free from the playhead on for the whole clip. If there is none, a new layer goes on top of all others, or below all others for sound. They never use the main layer.

### 4.4 Files

```
files/projects/<n>/project.json      the project
files/projects/<n>/index/<asset>.pts timestamps and keyframes as read from the media, so it can be rebuilt
```

- Every committed edit autosaves. Rust produces the bytes and Kotlin writes them with Android's `AtomicFile`, so a crash leaves either the old or the new version.
- **An edit is saved before it is shown.** Edits, undo and redo run on one background thread: change the project in Rust, write the file, then update the screen. If you can see an edit, it survives the app being killed. A drag saves once, when the finger lifts. On CI's Android 10 emulator, one edit in a project of 301 clips takes 7 ms with saving; `ProjectStoreTest` measures it.
- New `.pts` files are written before `project.json`, so a saved project never lacks one. If one is damaged or lost, the app reads the video again when the project opens.
- If a save fails, for example because the phone is full, the edit stays in memory, the editor says it isn't saved and offers to save again. Leaving asks first.
- Deleting renames the folder to `<n>.deleted` first, so an interrupted delete is finished the next time the list is read.
- A project that is damaged or was made by a newer version stays in the list with the reason, and its file is not touched.
- **Two versions:** the fields for layers, turning and keys are written only if they are used. A project without them still has `schemaVersion` 1 and the same bytes as in v0.1.0, which can open it. Any other project has 2, so v0.1.0 says that a newer version made it.
- Older `schemaVersion` values are migrated in Rust. A newer one is refused and the file is left untouched.
- Source media is referenced, never copied or modified.
- Cloud backup is off (`allowBackup` and `dataExtractionRules`), so projects are never uploaded. Moving directly to a new phone still copies them. Uninstalling the app deletes them.

## 5. FFI contract

One Kotlin object, `io.github.gnsic.salep.core.NativeCore`, declares every `external` function. `System.loadLibrary("salep_jni")` loads them.

| Function | Returns |
|---|---|
| `coreVersion()` | Version string, checked at startup |
| `projectCreate(name, num, den, width, height)` | Project handle |
| `projectOpen(json)` | Project handle |
| `projectSerialize(handle)` | Project file bytes |
| `projectClose(handle)` | Nothing |
| `assetAdd(handle, metaJson, timestampsUs, track, frame)` | New asset ID; the table is kept until the project closes. Unless `track` is `NONE`, a clip of it also goes where `place` says, as one undo step. With `LAYER` (-2), it goes where `addToLayer` puts one. Images and sounds have no timestamps. Timestamps are passed exactly as the file has them, in any order; Rust sorts and shifts them. |
| `assetAttachIndex(handle, assetId, timestampsUs)` | Nothing; used once per asset after opening, never after undo or redo |
| `apply(handle, commandJson)` | New state |
| `undo(handle)`, `redo(handle)` | New state |
| `snapshot(handle)` | Current state |
| `snap(handle, frame, length, playhead, threshold, excludeClip)` | Snapped frame. `NONE` (-1) means no playhead or no clip. |
| `drag(handle, clip, grip, frame, playhead, threshold, out)` | The frame for the matching command; fills `out` with the clip as it would be (section 4.3). `grip` is the whole clip, its start or its end. |
| `place(handle, track, asset, frame, out)` | Nothing; fills `out` with where a new clip goes (section 4.3) |
| `filmstrip(handle, asset, start, length, sourceIn, from, to, atLeast, out)` | Thumbnail count; fills `out` if it is large enough for all of them (section 6) |
| `rulerStep(handle, atLeast)` | The smallest round distance between ruler marks that is at least `atLeast` frames: a whole fraction of a second, or a usual number of seconds, minutes or hours |
| `lowestVisible(handle, frame)` | The lowest layer that can be seen (section 3), or `NONE`. Drawing starts there. |
| `movePicture(handle, clip, frame, dx, dy, zoom, turn, threshold, out)` | Nothing; fills `out` with where a picture goes that fingers move from its place at a frame (section 3) |
| `adjustPicture(handle, clip, frame, part, how, value, out)` | Nothing; fills `out` in the same way after one number has changed: x, y, size or angle, by or to a number of hundredths |
| `keyInfo(handle, clip, property, frame, out)` | Nothing; fills `out` with what to show about the keys of a property at a frame (section 2.7) |
| `dragKey(handle, clip, from, to, playhead, threshold)` | The frame where the keys at `from` would land, for `moveKeys` (section 4.3) |
| `resolveVideo(handle, track, frame, out)` | Status; fills `out` |
| `resolveAudio(handle, track, startFrame, endFrame, out)` | Segment count; fills `out` if it is large enough for all of them |
| `sampleAt(handle, frame)` | The first audio sample of a frame (section 2.3) |
| `frameAtSample(handle, sample)` | The frame to show while that sample is heard: the last one that starts at or before it |
| `frameFrom(fromNum, fromDen, toNum, toDen, frame)` | The nearest frame at another frame rate (section 2.6). It needs no project, because the playhead has to move after the rate has changed. |
| `timecode(handle, frame)` | `HH:MM:SS:FF`, non-drop |

All JSON crosses as UTF-8 bytes, because JNI strings store emoji differently.

**State** is JSON: the project plus its length in frames, a revision number, whether undo and redo are available and whether they change the frame rate, the timeline frames with keys of each animated clip, and, for each asset, its usable length, its upright size and whether its timestamp table is attached. A command looks like `{"type":"split","clip":3,"at":120}`.

**Per-frame calls** fill a reused `LongArray`, so playback allocates nothing:
- `resolveVideo`: asset ID, source frame index, source timestamp in the file, x, y, width and height in 1/256 canvas pixels, rotation, sine and cosine of the turn in 1/2^30, whether its edges are soft, and output timestamp. The rectangle is for the upright picture (section 3.1), before it is turned (section 3.2). The status says whether the frame is a picture of a video, an image, a text, a gap or missing media. An image has no source frame. For a text, the first three numbers are the clip ID, the height of the letters in 1/256 canvas pixels, and the largest height that they have in the whole clip.
- `resolveAudio`: for each segment, asset ID, timeline sample, source sample and sample count. The source sample counts from the start of the audio track, with the audio/video offset already applied (section 2.5). It can be negative, which means silence.

**Calls while a finger moves** return numbers in the same way:
- `drag` and `place`: start, length, and frames skipped in the media.
- `filmstrip`: for each thumbnail, its first timeline frame, the frame after its last, source frame index, and source timestamp in the file. It takes the clip's numbers instead of its ID, so it also works for a clip that is being dragged.
- `movePicture` and `adjustPicture`: both offsets, scale and angle; the rectangle, sine, cosine and soft edges as in `resolveVideo`; the upright and the level guide that it snapped to, or `NONE`; and for people, in hundredths: x and y in pixels from the middle of the canvas, percent, degrees, width and height.
- `keyInfo`: whether there are keys at all, whether one is at the frame, the frames of the keys before and after it or `NONE`, and the curve: none, steady, hold or Bézier, with its four numbers.

**Safety rules**
- Handles are registry IDs, never raw pointers. A closed or invalid handle throws an exception.
- Every entry point catches panics. Errors and panics become `SalepCoreException` with a stable code. After a panic, that project refuses further calls, so a half-changed state is never saved over a good file.
- No pixels, audio data or floating-point time cross the bridge.
- `unsafe` appears only in `salep-jni`.
- The bridge is thread-safe, because playback resolves frames while the UI edits.

## 6. Media pipeline (Kotlin)

- **Import:** the system file picker with persisted read access, so no storage permission is needed. `MediaExtractor` builds the timestamp table in the background, with progress and cancel. The app keeps only the video's address, so it refuses a video that another app won't let it keep reading.
- **Exact frame:** seek to a keyframe, then decode forward until the timestamp matches. Going forward keeps decoding without seeking, unless that skips a keyframe. If the timestamp never comes, the preview says so instead of showing another frame.
- **Finished pictures:** a picture is shown only once the decoder has put out the next one or has ended. Android's own decoders (`c2.android.avc.decoder` and `c2.android.hevc.decoder`) announce some pictures before they have finished writing them: reordered ones in HEVC, and the last ones of a file in both. Until they finish, the screen shows an older frame with the right timestamp, so checking the time is not enough. They finish a picture before they start the next one, so this needs no guessed delay.
- **Which keyframe:** the index lists every keyframe, because Android's own search can return one *after* the target. A keyframe is *open* when frames shown before it are stored after it. HEVC decoders can start there. For H.264, Android's own decoder then loses and damages later frames, so decoding starts at the last keyframe that is not open.
- **HDR:** on Android 12 and later the decoder is asked to convert HDR to normal colours, and says whether it will. If not, the app warns after the import. If the phone has no decoder at all, the import is refused.
- **Render:** `MediaCodec` decodes to a `SurfaceTexture`, and OpenGL ES 3.0 draws it onto a canvas-sized framebuffer. Preview and export share this renderer, so they match.
- **Layers:** `FrameRenderer` clears the canvas once and draws every visible layer, the lowest first. Each one is drawn right after it was decoded. The worst result of all layers counts, so an export stops if any of them can't be shown.
- **Too few decoders:** each layer keeps its own decoder. Phones don't say how many they have, so if one can't be opened, or Android takes one away, `DecoderHolder` closes the others, tries once more and remembers the lower number. The layers then take turns. A decoder waits until OpenGL has drawn its picture before it closes, because the memory of the picture goes with it. Every picture stays exact, and a test compares one decoder with many, pixel by pixel. It is slower: the preview leaves out pictures and says why, and an export takes longer. No layer is dropped and no quality is lowered.
- **Images:** `ImageDecoder` reads them upright, in sRGB and at most 4,096 pixels wide or high. OpenGL makes smaller copies, so a large photo doesn't flicker.
- **Texts:** Android's `StaticLayout` writes them into a bitmap as large as they are on the canvas, with the fonts of the phone. So a text can look a little different on another phone. Lines are always worked out at one size and then scaled, so changing the size of a picture moves no word to another line. A text that is turned or has keys is written only once, as large as it gets in its clip but at most 4,096 pixels wide or high, and OpenGL draws it in the size of each frame.
- **Transparency:** Android multiplies the colours of images and texts by their transparency. They are blended with `GL_ONE, GL_ONE_MINUS_SRC_ALPHA`. `GL_SRC_ALPHA` would multiply twice and make soft edges dark. Video is not blended, except for soft edges.
- **Soft edges:** a picture that is turned or has keys lies between pixels, and sharp edges would show steps and jump while it moves. So its outermost pixel is mixed with what is below, as far as the picture covers it. All other pixels stay as they are, and a picture without a turn or keys has no soft edge. The place in the picture is limited to the picture before it is turned and cropped, so nothing from outside it gets in. Blending is off again right after.
- **Kept pictures:** images and texts are kept as textures, up to 256 MB. Drawing one again makes no object. What the current frame needs is never removed.
- **Filmstrip:** thumbnails are cached in memory by asset, source frame and height. The spacing between them is the smallest power of two of frames that fits a thumbnail, down to one per frame at full zoom. Visible thumbnails decode first, and requests that scroll off screen are cancelled, even halfway through decoding. Each one shows exactly its source frame, with the same decoder and renderer as the preview. Until it is ready, its place stays grey.
- **Where thumbnails are:** they are counted from the start of the media, not of the clip. Moving, trimming or splitting a clip therefore reuses them, and zooming out keeps every other one. Only the first can be in between: it shows the clip's first frame, never one that was trimmed away.
- **Decoders:** phones have few, so the filmstrip frees its own after two seconds without work, and at once for an export.
- **Rows:** each layer is a row, the highest first, with the main layer and sound at the bottom. About three are visible, and the others scroll. `TimelineRows` works out where they are. With one layer, the timeline looks as it did in v0.1.0.
- **Keys on the timeline:** each clip shows its keys as diamonds in one line. On the selected clip, a tap goes to a key, and holding picks it up. All keys at one frame move together.
- **Timeline:** the playhead stays in the middle and the clips move under it, so zooming always stays on the current frame. When the frame rate changes, clips keep their width on the screen. `TimelineView` turns pixels into frames and back, and nothing else does. A drag from the side of the screen edits; it is never Android's gesture for going back.
- **Audio:** `SoundReader` decodes a source with `MediaCodec` and turns it into 48 kHz stereo with a small built-in resampler. `SoundRenderer` asks Rust which samples of each layer a frame needs, and the rest is silent. Playback and export share it.
- **Mixing:** `Mixer` adds the layers as whole numbers, each with its volume, and rounds and limits only the sum. One sound at 100% comes out bit for bit. Two loud sounds can reach the limit. An automatic limiter would depend on where playback started, so the volume is the cure.
- **Sound sources:** every layer has its own decoder for each file, so the same file on two layers doesn't jump back and forth. One that is heard now is never closed.
- **Sound files:** `SoundFile` reads the time of every packet, because some files name a wrong length. In MP3 files, Android guesses where a moment is and then names the wrong time. `SoundReader` therefore counts the packets from the start, without decoding them.
- **Sound positions:** they count from the first stored sample, so the decoder is told not to cut off the encoder's lead-in. Each resampled value depends only on its position, never on where reading started. Going on reads on without a seek. After a jump, decoding starts 0.2 seconds early, because a decoder's first samples are not the real ones.
- **Invented noise:** AAC files can leave out noise above a few kHz, and the decoder makes up its own. Decoding from the start gives the same noise every time; decoding after a jump gives the right samples with other noise. Export therefore has to use a new `SoundRenderer`.
- **Playback:** `AudioTrack` is the clock. It says which sample is heard, and Rust says which frame that is. `Preview` draws that frame, goes on decoding without seeking, and leaves out frames that come too late. If the sound runs dry, time stands still, so sound and picture never drift apart. `AudioTrack` holds half a second of sound, enough to open the next video while this one is heard.
- **Editing during playback:** playback goes on with the new clips. Up to half a second of the old sound is still heard; after a split it is the same sound. Scrolling, dragging, stepping and seeking pause it, because a finger and the sound cannot both say where the playhead is. Changing the frame rate pauses too, also by undo or redo, because playback counts frames.
- **No garbage:** SALEP's own code makes no object for a frame. Android's `MediaCodec` makes a few small ones for each buffer, which an app cannot prevent. Android 17 also makes one for every task that is posted to a thread, and the preview posts one per frame.
- **Good manners:** playback pauses when the app is left, a call comes in, another app plays, or headphones are pulled out. None of this needs a permission.
- **Export:** H.264 and AAC in MP4, written straight to the file you choose. It uses the same renderer classes as the preview, but with a new `SoundRenderer`, because a used one would add other noise. **Export never drops a frame**; it waits for each one, and checks that the encoder gives back every picture with the time that Rust gave it. If a frame can't be shown, the export stops and the playhead goes there. It opens the files of all layers before it starts, so a missing one is not noticed only at the end.
- **Portrait:** some encoders accept only landscape sizes, such as 1920×1088 at most. Export then encodes the picture on its side and marks the file as rotated with `MediaMuxer.setOrientationHint`, so it plays upright. The encoder of the Android 10 emulator is one of these, so CI tests both ways.
- **Sound delay:** AAC encoders put silence in front of the sound: 2,048 samples (43 ms) for Android's own, and other encoders may differ. So each export first sends a few clicks through the phone's encoder and measures how late they are. A file could say how much to skip, but Android's muxer can't write that and Android 10 ignores it. Instead, a little more silence makes the delay a whole number of AAC blocks, and export leaves those blocks out. Sound is then right to the sample in every player. The price: the first 21 ms fade in, because a decoder needs the block before it.
- **Colours:** files use BT.709. Before Android 13, Android's own encoder always used BT.601 and ignored what it was asked for, so its files are labelled BT.601. `ExportTest` compares the stored pixels with that label, without OpenGL: the emulators' OpenGL takes every video for BT.601, which can hide a wrong label.
- **File times:** a file counts time in units, and Android's choice of 90,000 per second doesn't fit every frame rate. Its muxer then evens out the frame lengths, which adds up: after an hour at 59.94 fps the picture would be 0.7 seconds early. Export therefore chooses units that make every frame a whole number of them, such as 1,001 of 60,000. Times in the file are then right to 1 µs at any length.
- **Whole files only:** Android 10 doesn't notice when the phone is too full to write. After every export, the app therefore checks that the file has everything that it says it has. A cancelled or failed export is removed. If the app is closed during one, its next start removes the rest. An older file can be replaced, unless the project uses it.
- **While exporting:** the screen stays on, nothing can be edited, and the window says not to leave the app. Only its button cancels; a touch beside it does nothing.

## 7. Privacy and size

- The app requests **no permissions, including INTERNET**, so it cannot send anything anywhere. CI fails if one appears in the merged manifest. The only exception is the private, app-scoped permission that AndroidX adds for its own use.
- There is no analytics, crash reporting, account, ad or bundled codec library.
- JSON on the Kotlin side uses Android's built-in `org.json`.

## 8. Testing

| Layer | How | Where |
|---|---|---|
| Time, model, commands, undo | Unit and property tests, including the section 2 guarantees | `cargo test` |
| Layers | `layers.rs` edits several layers at random and checks every rule, undo and redo, and that a file without layers stays as it was. `LayersTest` reads pixels: order, transparency and soft edges, upright photos, texts, and the same picture with one decoder as with many. | `cargo test` and CI emulator |
| Keyframes | `keys.rs`, `turn.rs`, `animation.rs` and the random editing in `layers.rs` check curves, ranges and turns, that cutting changes no frame that is left, and that saved keys come back byte for byte. `LayersTest` draws an animated project in order and in random jumps, and every pixel has to be the same. `ExportTest` compares every frame of an exported one with the preview. `TimelineTest` and the smoke test add, edit, move and delete keys by touch. | `cargo test` and CI emulator |
| Bridge, desktop | `NativeCoreTest` calls every function in a desktop build of `salep-jni` | Local and CI |
| Bridge, Android | The same test file, on Android | CI emulator |
| Autosave | `ProjectStoreTest` stops a save halfway, makes one fail, and opens damaged files | CI emulator |
| Minified release build | The `smoke` build type is the release build compiled for `x86_64`. `smoke-test.py` uses it like a person: it creates, edits, undoes, renames and deletes a project, and kills the app right after an edit, an undo, a rename and a delete to check that nothing is lost. It also makes Rust refuse a size, because shrinking can break JNI names and exceptions, and measures every touch target. | CI emulator |
| Decode accuracy | `ExactFrameTest` reads the number that every frame of a test clip shows, in order, backwards and in random jumps. It also jumps around the end of each clip. CI gives Android's decoders the lowest priority, so that a picture shown too early is caught. `PreviewTest` reads it from a window while the canvas and the window change. The smoke test reads it from the screen after importing with the system's file picker. | CI emulator |
| Export accuracy | `ExportTest` exports projects with cuts, gaps and several frame rates, imports the files again, and reads the number of every frame. It also checks ten minutes of frame times, portrait pictures, colours, and that clicks are at the same sample as in the preview. One project has all four kinds of layers: its file has to show the same frame of both videos, the same colours and the same sound. Files of cancelled and failed exports, and replaced ones, are checked too. The smoke test exports with the system's file picker, cancels, kills the app halfway, and imports a finished file. | CI emulator |
| Filmstrip | `FilmstripTest` reads the number in every thumbnail, and checks their order, the cache, and that nothing is made that has left the screen. | CI emulator |
| Timeline | `TimelineTest` puts one or two real fingers on the real screen. It reads the result from the project file, checks that each drag is one undo step, and reads frame numbers from the filmstrip at single-frame zoom. It also adds, orders and deletes layers, and moves a picture on the preview. `TimelineRowsTest` checks the rows on the desktop. The smoke test makes the same edits in the minified build. | CI emulator |
| Sound | `ResamplerTest` and `PcmTest` check pitch, timing, noise and every sample format on the desktop. `SoundTest` decodes the test clips, whose tones differ at every moment: it checks where they are to one sample, that splits change no bit, that gaps are silent, and that starting anywhere gives the same sound. `MixerTest` and sounds made of random numbers check every sample of a mix. `SoundFileTest` checks imports. | Local and CI emulator |
| Playback | `PlaybackTest` reads the number in every picture that reaches a window, and compares it with what is heard then, across cuts and a gap. It also edits, starts and stops as fast as possible while playing, and counts objects. `TimelineTest` plays, splits, scrolls and leaves the app on the real screen. | CI emulator |
| Import | `VideoFileTest` compares times, sizes and the sound's start with FFmpeg's. `IndexSpeedTest` prints how long reading takes. | CI emulator |
| APK contents | `scripts/verify-apk.sh` | Local and CI |
| Real hardware | Manual check on an arm64 phone before each release | You |

Test clips cover constant and variable frame rates, B-frames, open groups in H.264 and HEVC, all four rotations, HDR, audio that starts before and after the video, and sound without a video as M4A and MP3. `make-fixtures.sh` made them with FFmpeg; they are committed, take under 300 KB, and nothing else uses FFmpeg. Tests read the number from decoded frames, and again from re-decoded exports, so an off-by-one frame fails the build.

**What emulators cannot show:** how late sound is on a real loudspeaker or Bluetooth headphones, and whether a phone keeps up with 4K or with several videos at once. The emulator draws the bytes of 10-bit pictures as if they were colours, and none of its decoders converts HDR. So CI checks 10-bit clips only for exact times, and reads frame numbers from an 8-bit HDR clip. Whether 10-bit HDR looks right is part of the check on a real phone.

`verify-apk.sh` checks that `lib/<abi>/libsalep_jni.so` exists for exactly the expected ABIs, is built for the right CPU, exports a symbol for every Kotlin `external`, supports 16 KB memory pages, that the APK has the version from `Cargo.toml` and the license texts from the repository, and that it requests no permissions.

`make-licenses.py` writes `THIRD_PARTY_LICENSES.txt` from the libraries that Gradle and Cargo really put into the release. CI checks that the file is up to date, and a library with an unknown license stops it. The app shows the file and SALEP's own license without a network, and both are also release files.

The emulators can't run the arm64 release, so they test the `smoke` build. `compare-apks.sh` checks that the two APKs differ only in their native libraries.

## 9. CI and releases

**`ci.yml`**, on pull requests and pushes to `main`: Rust format, lint and tests; debug and release APK builds; APK verification; emulator tests on Android 10 and on Android 17 with 16 KB memory pages. The APK is kept as a build artifact.

**`release.yml`**, on tags matching `v*`, which are only pushed after the owner approves the version:
1. Check that the tag matches the version in `Cargo.toml`, which Gradle also uses; that the tagged commit is on `main`; and that `release-notes/<tag>.md` exists.
2. Run everything in `ci.yml` again.
3. Build and sign the minified release. `collect-release.sh` verifies the APK and its signature, checks that the expected kind of key was used, and writes the SHA-256 checksums and the final release notes. The license texts are added to the release files.
4. Publish exactly those files as a GitHub Release, after checking the checksums.

The signing secrets decide how step 3 works:

| | No secrets, as in v0.1.0 | All four secrets |
|---|---|---|
| Key | A debug key that Gradle makes for this run and that is gone afterwards | The owner's release key |
| Files | APK | APK and AAB, with the same signer |
| Approvals after the tag | None | Two, on the protected `release` environment: before signing and before publishing. The workflow stops if the environment has no reviewer. |
| Later updates | Impossible. Every later version needs an uninstall, which deletes the projects. | Work as usual |

If only some secrets exist, the workflow stops. It also stops if there are none and the release notes don't say that a debug key is used, so a lost secret can't change how a later version is signed.

The signing secrets belong to the `release` environment and not to the repository: any workflow on any branch could read repository secrets. The release key exists only in the owner's backup and in GitHub Secrets. Losing it means existing users can never update.

`versionCode` is `major * 10000 + minor * 100 + patch`, so v0.1.0 is 100.

## 10. Roadmap

### v0.1.0: one track, start to finish (released on 2 January 2027)

Import, frame-exact editing, canvas changes, filmstrip zoom to single frames, preview with sound, undo, autosave and MP4 export.

| | Milestone | Done when |
|---|---|---|
| M0 | Scaffold, license, CI | A real Rust call returns its value inside the APK on an emulator |
| M1 | Rust core | Section 2 and section 4 guarantees pass as tests |
| M2 | Full bridge, project list, autosave | A project survives a forced app restart |
| M3 | Import and exact preview | The frame number read from the preview matches for every test clip |
| M4 | Timeline | Every command works by touch, down to single-frame zoom |
| M5 | Playback with audio | Sound and picture stay in sync across cuts |
| M6 | Export | Re-decoded exports have the exact expected frame at every position |
| M7 | Release preparation | Signed build passes every check and the owner approves. v0.1.0 has a debug key; the permanent key follows later. |

Every milestone must also pass `cargo test`, a real APK build, `verify-apk.sh` and the bridge round-trip tests.

### Later

- **v0.2:** layers for video, images, sound and text, with order, position, size and volume, and keyframes for position, size and rotation (both done, not released); background export; relinking missing media
- **v0.3:** moving clips between layers, waveforms, HEVC and HDR

## 11. Known risks

| Risk | Plan |
|---|---|
| Indexing long 4K files with `MediaExtractor` may be slow | Ten minutes of 4K took 2 to 9 seconds on CI emulators, with the file in memory. Measure on a real phone. If it is too slow there, read the MP4 tables directly in Rust. |
| HDR clips may show wrong colours | Section 6. The app never says colours are right when the decoder did not promise it. |
| H.264 files made only of open groups are slow to scrub, because decoding starts at the beginning | Accepted, because the frames are right. Check with recordings from real phones. |
| AAC encoders add a short delay that could shift exported audio | Solved in M6: measured with clicks on the phone before every export, and left out (section 6). |
| Android 10 can't write files over 4 GB | The export stops and says so. Newer versions have no such limit. |
| Android's muxer takes microseconds and evens out frame lengths | Export chooses units that fit the frame rate (section 6). The error stays at 1 µs and never adds up. |
| Some phones report badly when a sample is heard, most of all with Bluetooth | Playback uses `AudioTrack.getTimestamp`, which includes the delay. Without it, the picture is early by that delay. Check on a real phone. |
| At a cut, the next picture can be late, because its decoder starts at an earlier keyframe | Accepted in preview: the sound goes on and the picture catches up. Export waits for every frame. |
| Leaving the app may stop an export | The screen stays on and the window warns about it. Background export is planned for v0.2. |
| Several large videos at once may need more decoders or speed than a phone has | Section 6: the layers take turns, and the preview says so. Try two or three 1080p and 4K videos on a real phone before the next release. |
| Decoders vary between phone models | Compare decoded timestamps with the index, and report a mismatch instead of showing a wrong frame. |
