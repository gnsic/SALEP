#!/usr/bin/env python3
"""Uses an installed APK like a person would, and kills it to prove that edits survive.

It also imports a test clip with the system's file picker, makes every kind of edit on the
timeline, and reads the number of the frame from the pixels on the screen. Then it exports the
project, imports the result, and reads the numbers again.

Needs one connected device or emulator, and only Python's standard library.
Usage: scripts/smoke-test.py <apk> [folder for screenshots]
"""

import pathlib
import re
import struct
import subprocess
import sys
import tempfile
import time
import zlib
import xml.etree.ElementTree as ET

APP = "io.github.gnsic.salep"
ROOT = pathlib.Path(__file__).resolve().parent.parent
VERSION = re.search(r'^version = "(.+)"$', (ROOT / "Cargo.toml").read_text(), re.M)[1]
TIMEOUT = 60
MIN_TOUCH_DP = 48
CLIPS = ROOT / "app/src/androidTest/assets/fixtures"
DOWNLOADS = "/sdcard/Download"
# Emulators refuse the first one, and every device can play the second.
HDR = ("hdr-hlg", "hdr-8bit")


def adb(*args, check=True):
    result = subprocess.run(["adb", *args], capture_output=True, check=False)
    if check and result.returncode != 0:
        raise SystemExit(f"FAIL: adb {' '.join(args)}: {result.stderr.decode()}{result.stdout.decode()}")
    return result.stdout


def shell(command, check=True):
    return adb("shell", command, check=check).decode()


def nodes():
    """Everything on screen, or nothing if the screen is still changing."""
    text = adb("exec-out", "uiautomator dump /dev/tty", check=False).decode(errors="replace")
    end = text.rfind("</hierarchy>")
    if end < 0:
        return []
    return list(ET.fromstring(text[text.index("<?xml") : end + len("</hierarchy>")]).iter("node"))


def bounds(node):
    return [int(n) for n in re.findall(r"-?\d+", node.get("bounds"))]


def named(node, name):
    if name in (node.get("text"), node.get("content-desc")):
        return True
    # The file picker shows images without their names, and only describes them: name, size, date.
    return "documentsui" in node.get("package", "") and node.get("content-desc", "").startswith(f"{name}, ")


def find(name, screen):
    """Descriptions come first, because they tell a text field from the caption above it."""
    matches = [n for n in screen if named(n, name)]
    return min(matches, key=lambda n: n.get("content-desc") != name, default=None)


def is_enabled(name, screen):
    """A button's name is a node of its own. Only the button around it says if it is disabled."""
    node = find(name, screen)
    if node is None:
        return False
    left, top, right, bottom = bounds(node)
    disabled = [bounds(n) for n in screen if n.get("enabled") == "false"]
    return not any(l <= left and t <= top and r >= right and b >= bottom for l, t, r, b in disabled)


def scroll_tools(name, screen, tries):
    """On a narrow screen, some tools are further right. Returns whether that may bring one back."""
    tools = find("Tools", screen)
    if tools is None or not re.fullmatch(r"Add \w+|Layers|Canvas .+|[\d.]+ fps|Edit text|Transform|Delete( and close gap)?", name):
        return False
    left, top, right, bottom = bounds(tools)
    # Further out, Android would take this for going back.
    near, far, y = left + (right - left) // 5, right - (right - left) // 5, (top + bottom) // 2
    start, end = (far, near) if tries % 4 < 2 else (near, far)
    shell(f"input swipe {start} {y} {end} {y} 300")
    return True


def wait(*names, gone=()):
    """Waits until all names are on screen, and returns what is on it."""
    deadline = time.monotonic() + TIMEOUT
    tries = 0
    while time.monotonic() < deadline:
        screen = nodes()
        missing = [n for n in names if find(n, screen) is None]
        if missing and scroll_tools(missing[0], screen, tries):
            tries += 1
        if screen and all(find(n, screen) is not None for n in names) and not any(
            find(n, screen) is not None for n in gone
        ):
            print("ok: shows", ", ".join(names))
            return screen
        time.sleep(0.5)
    seen = sorted({n.get(k) for n in nodes() for k in ("text", "content-desc") if n.get(k)})
    raise SystemExit(f"FAIL: {names} never appeared (or {gone} never left). On screen: {seen}")


def wait_for_one(*names):
    """Waits until one of the names is on screen, and returns it."""
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        screen = nodes()
        for name in names:
            if find(name, screen) is not None:
                print("ok: shows", name)
                return name
        time.sleep(0.5)
    return wait(*names)


def picture_number():
    """The number in the preview. scripts/make-fixtures.sh explains how it is written."""
    left, top, right, bottom = bounds(find("Preview", wait("Preview")))
    pixels = adb("exec-out", "screencap")
    width, height = struct.unpack("<II", pixels[:8])
    header = len(pixels) - width * height * 4

    def is_white(column, row):
        x = int(left + (column + 0.5) * (right - left) / 8)
        y = int(top + (row + 0.5) * (bottom - top) / 5)
        return pixels[header + (y * width + x) * 4 + 1] > 120

    bits = [is_white(column, 1) for column in range(8)]
    if bits == [not is_white(column, 3) for column in range(8)]:
        return sum(128 >> column for column in range(8) if bits[column])
    return None


def check_picture(number):
    """The preview follows the rest of the screen, so this may take a moment."""
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        seen = picture_number()
        if seen == number:
            print(f"ok: the preview shows frame {number}")
            return
        time.sleep(0.5)
    raise SystemExit(f"FAIL: the preview shows frame {seen} instead of {number}")


def check_middle(red, green, blue):
    """The colour in the middle of the preview."""
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        left, top, right, bottom = bounds(find("Preview", wait("Preview")))
        pixels = adb("exec-out", "screencap")
        width, height = struct.unpack("<II", pixels[:8])
        at = len(pixels) - width * height * 4 + ((top + bottom) // 2 * width + (left + right) // 2) * 4
        seen = tuple(pixels[at : at + 3])
        if max(abs(a - b) for a, b in zip(seen, (red, green, blue))) < 10:
            print(f"ok: the middle of the preview is {seen}")
            return
        time.sleep(0.5)
    raise SystemExit(f"FAIL: the middle of the preview is {seen}")


def png(side, red, green, blue):
    """A square image of one colour."""
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = struct.pack(">IIBBBBB", side, side, 8, 2, 0, 0, 0)
    rows = (b"\0" + bytes((red, green, blue)) * side) * side
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")


def add_layer(kind, file):
    """Adds a file on a layer of its own. Its clip is selected afterwards, so this lets go of it."""
    tap("Add layer")
    tap(kind)
    choose(file)
    clip = f"{kind} 1, {file}"
    wait(clip, "Delete and close gap")
    tap(clip)
    wait("Add layer", gone=["Delete and close gap"])


def add_video(file):
    """Chooses a clip in the project, or in the system's file picker."""
    tap("Add video")
    if wait_for_one("Choose from phone", file, "Show roots") == "Choose from phone":
        tap("Choose from phone")
    choose(file)


def choose(file):
    """Chooses a file in the system's file picker, which remembers the last folder."""
    if wait_for_one(file, "Show roots") != file:
        tap("Show roots")
        tap("Downloads")
    tap(file)


def file_size(name):
    """The size of a file among the downloads, or None if it is not there."""
    size = shell(f"stat -c %s '{DOWNLOADS}/{name}' 2>/dev/null", check=False).strip()
    return int(size) if size.isdigit() else None


def start_export():
    """Saves into the folder that the system's file picker used last. Returns the name of the file."""
    tap("Export")
    # Android 10 writes this button in capitals.
    save = wait_for_one("SAVE", "Save")
    name = next(n.get("text") for n in nodes() if n.get("text", "").endswith(".mp4") and n.get("class", "").endswith("EditText"))
    tap(save)
    return name


def wait_for_file(name, what, is_right):
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        size = file_size(name)
        if is_right(size):
            print(f"ok: {what}: {name} has {size} bytes")
            return
        time.sleep(0.2)
    raise SystemExit(f"FAIL: {what}: {name} has {size} bytes")


def import_result(*messages):
    """Waits for an import to end. Returns the message it ended with, or None if it just worked."""
    deadline = time.monotonic() + TIMEOUT
    worked = False
    while time.monotonic() < deadline:
        screen = nodes()
        for message in messages:
            if find(message, screen) is not None:
                print("ok: the import ended with:", message)
                return message
        if worked:
            print("ok: the import worked without a warning")
            return None
        # There is something to undo now. A warning may still be on its way, so look once more.
        worked = is_enabled("Undo", screen)
        time.sleep(1)
    raise SystemExit("FAIL: the import never ended")


def preset_size(label, screen):
    """The size written under a canvas preset. It depends on what the device can export."""
    texts = [n.get("text") for n in screen]
    return next(t for t in texts[texts.index(label) :] if re.fullmatch(r"\d+ × \d+", t))


def tap(name, screen=None):
    left, top, right, bottom = bounds(find(name, screen or wait(name)))
    shell(f"input tap {(left + right) // 2} {(top + bottom) // 2}")


def timecode(screen):
    """The frame that the playhead is at. The test projects have 30 frames for every second."""
    code = next(t for t in (n.get("text") for n in screen) if re.fullmatch(r"\d\d(:\d\d){3}", t))
    hours, minutes, seconds, frames = (int(part) for part in code.split(":"))
    return ((hours * 60 + minutes) * 60 + seconds) * 30 + frames


def clips(screen=None):
    """Where the clips are on the screen, from left to right."""
    found = [n for n in screen or nodes() if re.match(r"Clip \d+, ", n.get("content-desc", ""))]
    return [bounds(n) for n in found]


def wait_for_clips(what, is_right):
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        seen = clips()
        if seen and is_right(seen):
            print("ok:", what, seen)
            return seen
        time.sleep(0.5)
    raise SystemExit(f"FAIL: {what}: the clips are at {seen}")


def drag(name, across, hold=False):
    """Drags something sideways. With hold, it is picked up first."""
    left, top, right, bottom = bounds(find(name, wait(name)))
    x, y = (left + right) // 2, (top + bottom) // 2
    shell(f"input {'draganddrop' if hold else 'swipe'} {x} {y} {x + across} {y} 1500")


def scroll_timeline(across):
    """Scrolls with a finger on the times at the top, where it can't pick anything up."""
    left, top, right, bottom = bounds(find("Timeline", wait("Timeline")))
    x, y = (left + right) // 2, top + 20
    shell(f"input swipe {x} {y} {x + across} {y} 1000")


def keys(screen=None):
    """The times of the keys of the selected clip."""
    found = [n.get("content-desc", "") for n in screen or nodes()]
    return sorted(name for name in found if name.startswith("Key at "))


def wait_for_keys(what, is_right):
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        seen = keys()
        if is_right(seen):
            print("ok:", what, seen)
            return seen
        time.sleep(0.5)
    raise SystemExit(f"FAIL: {what}: the keys are {seen}")


def type_into(field, text):
    tap(field)
    shell("input keyevent KEYCODE_MOVE_END")
    shell("input keyevent " + " ".join(["KEYCODE_DEL"] * 12))
    shell(f"input text '{text.replace(' ', '%s')}'")
    # Closes the keyboard, which could cover the next button.
    shell("input keyevent KEYCODE_ENTER")


def check_touch_targets(where, screen=None):
    """Everything that can be touched must be at least 48 dp wide and high."""
    density = int(re.findall(r"\d+", shell("wm density"))[-1]) / 160
    targets = [n for n in screen or nodes() if n.get("clickable") == "true" and n.get("package") == APP]
    if not targets:
        raise SystemExit(f"FAIL: nothing can be touched in {where}")
    for node in targets:
        left, top, right, bottom = bounds(node)
        # Rounding to whole pixels can lose one.
        if min(right - left, bottom - top) + 1 < MIN_TOUCH_DP * density:
            size = f"{(right - left) / density:.1f} x {(bottom - top) / density:.1f} dp"
            raise SystemExit(f"FAIL: a touch target in {where} is only {size}: {ET.tostring(node)}")
    print(f"ok: {len(targets)} touch targets in {where}")


def start():
    shell(f"am start -W -n {APP}/.MainActivity")


def kill():
    """Ends the process at once, without telling the app."""
    before = shell(f"pidof {APP}", check=False).strip()
    shell(f"am force-stop {APP}")
    after = shell(f"pidof {APP}", check=False).strip()
    if not before or after:
        raise SystemExit(f"FAIL: the app was not killed (before: {before!r}, after: {after!r})")
    print("ok: killed the app")


def main(apk, pictures):
    def picture(name):
        if pictures:
            pictures.mkdir(parents=True, exist_ok=True)
            (pictures / f"{name}.png").write_bytes(adb("exec-out", "screencap -p"))

    # Another build type may be installed with a different signature.
    adb("uninstall", APP, check=False)
    adb("install", apk)
    adb("logcat", "-c", check=False)
    for clip in ("bframes.mp4", "song.mp3", *(f"{hdr}.mp4" for hdr in HDR)):
        adb("push", str(CLIPS / clip), f"{DOWNLOADS}/salep-{clip}")
    with tempfile.NamedTemporaryFile(suffix=".png") as logo:
        logo.write(png(100, 220, 0, 0))
        logo.flush()
        adb("push", logo.name, f"{DOWNLOADS}/salep-logo.png")
    for clip in shell(f"ls {DOWNLOADS}").split():
        # The picker only lists files that Android has noticed.
        path = f"file://{DOWNLOADS}/{clip}"
        shell(f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d {path}", check=False)

    start()
    # The version comes from Rust.
    wait("No projects yet", f"SALEP {VERSION}")
    check_touch_targets("the empty list")
    picture("1-empty-list")

    tap("Licenses")
    wait("Third-party licenses", "Part 1: Apache License 2.0")
    check_touch_targets("the licenses")
    picture("1-licenses")
    tap("Back")
    wait("No projects yet")

    tap("New project")
    screen = wait("Create project")
    tall, square, portrait = (preset_size(p, screen) for p in ("9:16", "1:1", "4:5"))
    check_touch_targets("the new project screen")
    picture("2-new-project")

    # Rust refuses this size. The words show that its exception arrived in one piece.
    type_into("Name", "Beach trip")
    tap("Custom")
    type_into("Width", "17")
    tap("Create project")
    wait("Width and height must be even numbers from 16 to 16384.")
    picture("3-refused-size")

    tap("9:16")
    tap("29.97")
    tap("Create project")
    wait("Beach trip", f"Canvas {tall}", "29.97 fps")
    check_touch_targets("the editor")
    picture("4-editor")

    tap("29.97 fps")
    wait("Change frame rate")
    check_touch_targets("the frame rate dialog")
    picture("4-frame-rate-dialog")
    tap("25")
    tap("Change frame rate")
    wait("25 fps", gone=["Change frame rate"])
    tap("Undo")
    wait("29.97 fps", gone=["25 fps"])

    tap(f"Canvas {tall}")
    wait("Change canvas")
    check_touch_targets("the canvas dialog")
    picture("5-canvas-dialog")
    tap("1:1")
    tap("Change canvas")
    wait(f"Canvas {square}", gone=["Change canvas"])
    # An edit is saved before it is shown, so there is no need to wait here.
    kill()

    start()
    wait("Beach trip", f"{square}, 29.97 fps")
    check_touch_targets("the list")
    picture("6-list-after-kill")
    tap("Beach trip")
    wait(f"Canvas {square}", "29.97 fps")

    tap(f"Canvas {square}")
    tap("4:5")
    tap("Change canvas")
    wait(f"Canvas {portrait}", gone=["Change canvas"])
    tap("Undo")
    wait(f"Canvas {square}")
    kill()

    start()
    wait(f"{square}, 29.97 fps")
    tap("Beach trip")
    add_video("salep-bframes.mp4")
    clip = "Clip 1, salep-bframes.mp4"
    wait("00:00:00:00", clip, "Timeline", gone=["Reading video"])
    check_touch_targets("the editor with a video")
    tap(clip)
    wait("Fit", "Start of clip", "End of clip")
    check_touch_targets("the editor with a selected clip")
    tap("Fill")
    tap("Undo")
    tap("Undo")
    wait("Add video", gone=["Fit", clip])
    tap("Redo")
    wait(clip)
    tap(f"Canvas {square}")
    tap("16:9")
    tap("Change canvas")
    wait(clip, gone=["Change canvas"])
    check_picture(0)
    picture("7-video")
    tap("Next frame")
    tap("Next frame")
    wait("00:00:00:02")
    check_picture(2)
    # Scrolling ends somewhere in the clip. The timecode says where.
    drag("Timeline", -200)
    at = timecode(wait("Timeline", gone=["00:00:00:02"]))
    check_picture(at)

    # Every edit on the timeline. Each is one step to undo.
    tap("Split")
    first, second = wait_for_clips("split", lambda c: len(c) == 2)
    tap("Undo")
    wait_for_clips("joined again", lambda c: len(c) == 1)
    tap("Redo")
    wait_for_clips("split again", lambda c: c == [first, second])
    second_clip = "Clip 2, salep-bframes.mp4"

    def is_back(c):
        """The handles of the selected clip cover a part of the other one, but never its start."""
        return len(c) == 2 and c[0][0] == first[0] and c[1] == second

    drag(second_clip, 150, hold=True)
    wait_for_clips("moved", lambda c: c[0][0] == first[0] and c[1][0] > second[0] + 50)
    tap("Undo")
    wait_for_clips("moved back", is_back)
    drag("End of clip", -100)
    wait_for_clips("trimmed the end", lambda c: c[1][0] == second[0] and c[1][2] < second[2] - 20)
    tap("Undo")
    wait_for_clips("the end is back", is_back)
    drag("Start of clip", 100)
    wait_for_clips("trimmed the start", lambda c: c[1][0] > second[0] + 20 and c[1][2] == second[2])
    picture("8-timeline")
    kill()

    # The edits are still there, and the first clip can go without leaving a gap.
    start()
    tap("Beach trip")
    wait("00:00:00:00", second_clip)
    check_picture(0)
    tap(clip)
    tap("Delete")
    wait_for_clips("deleted with a gap", lambda c: len(c) == 1)
    tap("Undo")
    wait(second_clip)
    tap(clip)
    tap("Delete and close gap")
    wait(clip, gone=[second_clip, "Fit"])
    tap(clip)
    tap("Delete")
    wait("Add video", gone=["Timeline"])
    tap("Add video")
    tap("salep-bframes.mp4")
    wait("00:00:00:00", clip)
    check_picture(0)
    kill()

    start()
    tap("Beach trip")
    wait("00:00:00:00", clip)
    check_picture(0)

    # Plays to the end. The picture has to arrive there too, and the button comes back by itself.
    tap("Play")
    wait("Play", "00:00:02:29", gone=["Pause"])
    check_picture(89)
    # From the end, it starts again.
    tap("Play")
    picture("9-playing")
    wait("Play", "00:00:02:29", gone=["Pause"])
    check_picture(89)

    # An export that is cancelled, or whose app is killed, leaves nothing behind.
    for file in shell(f"ls {DOWNLOADS}").split("\n"):
        if file.startswith("Beach trip"):
            shell(f"rm '{DOWNLOADS}/{file}'")
    file = start_export()
    # The screen is read only once, because that can take long while the progress changes.
    warning = "Keep SALEP open until this is done. If you leave, the export may stop."
    screen = wait("Exporting video", warning, "Cancel")
    tap("Cancel", screen)
    check_touch_targets("the export window", screen)
    wait("Export", gone=["Exporting video"])
    wait_for_file(file, "cancelled the export", lambda size: size is None)
    file = start_export()
    wait_for_file(file, "the export has begun", lambda size: size)
    picture("10-exporting")
    kill()
    start()
    wait("The last export stopped because SALEP was closed. The unfinished file has been removed.")
    wait_for_file(file, "cleaned up", lambda size: size is None)
    tap("Close")
    tap("Beach trip")

    # A finished one is a video like any other. Here it follows itself on the timeline.
    wait(clip)
    file = start_export()
    wait("Video saved", f"{file} is ready.")
    picture("11-exported")
    tap("Close")
    wait_for_file(file, "exported", lambda size: size)
    add_video(file)
    wait("00:00:03:00", f"Clip 2, {file}", gone=["Reading video"])
    check_picture(0)
    tap("Next frame")
    wait("00:00:03:01")
    check_picture(1)
    tap("Undo")
    wait(clip, gone=[f"Clip 2, {file}"])

    # A title, an image and a song, each on a layer of its own. The project opens at its start.
    kill()
    start()
    tap("Beach trip")
    wait("00:00:00:00", clip)
    tap("Add layer")
    screen = wait("Video", "Image", "Sound", "Text")
    check_touch_targets("the window for a new layer", screen)
    picture("12-add-layer")
    tap("Text", screen)
    wait("New text", "Words", "Serif")
    check_touch_targets("the text editor")
    picture("12-new-text")
    tap("Words")
    shell("input text Title")
    tap("Add text")
    title = "Text 1, Title"
    wait(title, "Edit text", gone=["New text"])
    picture("12-title")

    # The title moves down: a key at the start, and another one where a number is typed.
    tap("Transform")
    wait("More X", "More Y", "Add key")
    tap("Add key")
    wait("Delete key", "Key at 00:00:00:00")
    check_touch_targets("the panel for the position")
    scroll_timeline(-250)
    wait("Add key", gone=["00:00:00:00"])
    tap("Y: 0 px")
    wait("Set")
    check_touch_targets("the window for a number")
    # The old number is selected, so this replaces it.
    shell("input text 300")
    tap("Set")
    wait("Y: 300 px", "Delete key", gone=["Set"])
    both = wait_for_keys("two keys", lambda k: len(k) == 2)
    tap("Previous key")
    wait("Y: 0 px", "00:00:00:00")
    tap("Curve: Steady")
    wait("Steady", "Smooth", "Jump")
    check_touch_targets("the window for a curve")
    picture("12-curves")
    tap("Smooth")
    wait("Curve: Smooth", gone=["Jump"])
    drag(both[1], 100, hold=True)
    moved = wait_for_keys("moved a key", lambda k: len(k) == 2 and k[0] == both[0] and k[1] > both[1])
    tap("Undo")
    wait_for_keys("moved it back", lambda k: k == both)
    tap("Redo")
    wait_for_keys("moved it again", lambda k: k == moved)
    tap("Rotation")
    tap("More Angle")
    wait("Angle: 1°", "Add key")
    check_touch_targets("the panel for the rotation")
    picture("12-transform")
    kill()

    start()
    tap("Beach trip")
    tap(title)
    wait_for_keys("the keys are still there", lambda k: k == moved)
    tap("Transform")
    wait("Y: 0 px", "Curve: Smooth")
    tap("Next key")
    wait("Y: 300 px", "Delete key")
    tap("Delete key")
    wait_for_keys("deleted a key", lambda k: k == moved[:1])
    wait("Y: 0 px")
    tap("Close")
    tap(title)
    wait("Add layer", gone=["Edit text"])
    add_layer("Image", "salep-logo.png")
    check_middle(220, 0, 0)
    add_layer("Sound", "salep-song.mp3")
    picture("12-layers")
    kill()

    start()
    tap("Beach trip")
    wait("00:00:00:00", clip, title, "Image 1, salep-logo.png")
    check_middle(220, 0, 0)
    tap("Layers")
    layers = ["Image: salep-logo.png", "Text: Title", "Sound: salep-song.mp3"]
    wait(*layers, "Video: salep-bframes.mp4", "Volume of Sound: salep-song.mp3")
    check_touch_targets("the window with the layers")
    picture("12-layers-window")
    for layer in layers:
        tap(f"Delete {layer}")
        wait("Close", gone=[layer])
    tap("Close")
    wait(clip, gone=[title, "Layers"])
    check_picture(0)
    kill()
    start()
    tap("Beach trip")
    wait("00:00:00:00", clip)

    # What happens to HDR depends on the phone, but it is never silent about a problem.
    refused, warned = "This phone can't play this kind of video.", "Colours may look wrong"
    for hdr in HDR:
        add_video(f"salep-{hdr}.mp4")
        ending = import_result(refused, warned)
        picture(f"13-{hdr}")
        if hdr == "hdr-8bit" and ending == refused:
            raise SystemExit("FAIL: every device can play the 8-bit HDR clip")
        if ending is not None:
            tap("Close")
    tap("Back")
    tap("More actions for Beach trip")
    tap("Rename")
    type_into("Name", "Harbour")
    tap("Rename")
    wait("Harbour", gone=["Beach trip", "Cancel"])
    kill()

    start()
    tap("More actions for Harbour")
    tap("Delete")
    wait("Delete Harbour?")
    picture("14-delete")
    tap("Delete")
    wait("No projects yet")
    kill()
    start()
    wait("No projects yet")
    print("PASS: every edit survived a forced restart")


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3):
        raise SystemExit(__doc__)
    try:
        main(sys.argv[1], pathlib.Path(sys.argv[2]) if len(sys.argv) == 3 else None)
    except SystemExit as failure:
        if failure.code:
            log = adb("logcat", "-d", "-b", "crash", "-t", "100", check=False)
            print(log.decode(errors="replace"), file=sys.stderr)
            if len(sys.argv) == 3:
                (pathlib.Path(sys.argv[2]) / "failure.png").write_bytes(adb("exec-out", "screencap -p", check=False))
        raise
