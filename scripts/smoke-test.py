#!/usr/bin/env python3
"""Uses an installed APK like a person would, and kills it to prove that edits survive.

Needs one connected device or emulator, and only Python's standard library.
Usage: scripts/smoke-test.py <apk> [folder for screenshots]
"""

import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

APP = "io.github.gnsic.salep"
ROOT = pathlib.Path(__file__).resolve().parent.parent
VERSION = re.search(r'^version = "(.+)"$', (ROOT / "Cargo.toml").read_text(), re.M)[1]
TIMEOUT = 60
MIN_TOUCH_DP = 48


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
    return name in (node.get("text"), node.get("content-desc"))


def find(name, screen):
    """Descriptions come first, because they tell a text field from the caption above it."""
    matches = [n for n in screen if named(n, name)]
    return min(matches, key=lambda n: n.get("content-desc") != name, default=None)


def wait(*names, gone=()):
    """Waits until all names are on screen, and returns what is on it."""
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        screen = nodes()
        if screen and all(find(n, screen) is not None for n in names) and not any(
            find(n, screen) is not None for n in gone
        ):
            print("ok: shows", ", ".join(names))
            return screen
        time.sleep(0.5)
    seen = sorted({n.get(k) for n in nodes() for k in ("text", "content-desc") if n.get(k)})
    raise SystemExit(f"FAIL: {names} never appeared (or {gone} never left). On screen: {seen}")


def preset_size(label, screen):
    """The size written under a canvas preset. It depends on what the device can export."""
    texts = [n.get("text") for n in screen]
    return next(t for t in texts[texts.index(label) :] if re.fullmatch(r"\d+ × \d+", t))


def tap(name):
    left, top, right, bottom = bounds(find(name, wait(name)))
    shell(f"input tap {(left + right) // 2} {(top + bottom) // 2}")


def type_into(field, text):
    tap(field)
    shell("input keyevent KEYCODE_MOVE_END")
    shell("input keyevent " + " ".join(["KEYCODE_DEL"] * 12))
    shell(f"input text '{text.replace(' ', '%s')}'")
    # Closes the keyboard, which could cover the next button.
    shell("input keyevent KEYCODE_ENTER")


def check_touch_targets(where):
    """Everything that can be touched must be at least 48 dp wide and high."""
    density = int(re.findall(r"\d+", shell("wm density"))[-1]) / 160
    targets = [n for n in nodes() if n.get("clickable") == "true" and n.get("package") == APP]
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

    start()
    # The version comes from Rust.
    wait("No projects yet", f"SALEP {VERSION}")
    check_touch_targets("the empty list")
    picture("1-empty-list")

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
    picture("7-delete")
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
            log = adb("logcat", "-d", "-t", "300", "AndroidRuntime:E", "DEBUG:F", "*:S", check=False)
            print(log.decode(errors="replace"), file=sys.stderr)
        raise
