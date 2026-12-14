#!/usr/bin/env python3
"""Smoke test for Agent Phone, run against a device or emulator over adb.

Checks the parts that do not depend on the phone's own adb connection: the
cursor window, the broadcast control API, and the drawing that proves it.

    python3 scripts/emulator_smoke.py [--serial 127.0.0.1:5555]

Screenshots are written to $ARTIFACTS (default: artifacts/) so a failure in CI
can be looked at afterwards.
"""

import argparse
import os
import re
import struct
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "client"))

from agentphone import Phone, PhoneError  # noqa: E402

PACKAGE = "dev.agentphone"
ACCESSIBILITY_SERVICE = PACKAGE + "/.TapListenerService"
# The blank surface lives in the tester app, so nothing test-only ships in the
# app the checks measure.
BLANK_ACTIVITY = "dev.agentphone.tester/.BlankActivity"
# The colour BlankActivity paints edge to edge, and the one value it is
# requested with; #ff101010 is far from CURSOR_RGB, so a stray pixel cannot be
# mistaken for the cursor.
BLANK_COLOR = "#ff101010"
BLANK_RGB = (16, 16, 16)
# dumpsys prints the window type by name on some images and as the number on
# others (2032 is TYPE_ACCESSIBILITY_OVERLAY).
TRUSTED_WINDOW_TYPES = ("ACCESSIBILITY_OVERLAY", "2032")
CURSOR_RGB = (255, 45, 85)
ARTIFACTS = os.environ.get("ARTIFACTS", "artifacts")


class SmokeError(AssertionError):
    pass


class Device:
    def __init__(self, phone):
        self.phone = phone
        self.serial = phone.serial
        os.makedirs(ARTIFACTS, exist_ok=True)

    def adb(self, *args, binary=False):
        command = [self.phone.adb]
        if self.serial:
            command += ["-s", self.serial]
        command += list(args)
        done = subprocess.run(command, capture_output=True)
        if done.returncode != 0:
            raise SmokeError(done.stderr.decode(errors="replace").strip() or "adb failed")
        return done.stdout if binary else done.stdout.decode(errors="replace")

    def screenshot(self, name):
        path = os.path.join(ARTIFACTS, name + ".png")
        with open(path, "wb") as handle:
            handle.write(self.adb("exec-out", "screencap", "-p", binary=True))
        return path

    def screen(self):
        """Returns (width, height, pixels) with pixels as raw RGBA bytes."""
        data = self.adb("exec-out", "screencap", binary=True)
        if len(data) < 12:
            raise SmokeError("screencap returned no data")
        width, height, pixel_format = struct.unpack("<III", data[:12])
        # Android 9+ adds a colorspace int to the header.
        header = 16 if len(data) >= width * height * 4 + 16 else 12
        if pixel_format != 1:
            raise SmokeError("unexpected screencap format %d" % pixel_format)
        return width, height, data[header:]

    def pixel(self, x, y):
        width, height, pixels = self.screen()
        offset = (y * width + x) * 4
        if offset + 4 > len(pixels):
            raise SmokeError("pixel %d,%d outside the screen" % (x, y))
        return tuple(pixels[offset:offset + 3])

    def pixels(self, points):
        """Several pixels from one screencap, for sampling a whole surface."""
        width, height, data = self.screen()
        out = []
        for x, y in points:
            offset = (y * width + x) * 4
            if offset + 4 > len(data):
                raise SmokeError("pixel %d,%d outside the screen" % (x, y))
            out.append(tuple(data[offset:offset + 3]))
        return out

    def window_type(self):
        """Type of the cursor window, ignoring the app's activity window."""
        dump = self.adb("shell", "dumpsys", "window", "windows")
        for block in dump.split("Window #"):
            # The dump titles look like "Window{8b8a3c6 u0 dev.agentphone}:".
            title = block.split("\n", 1)[0].strip().rstrip(":")
            # The cursor window is titled "<pkg>}"; the activity appends a class name.
            if not title.endswith(PACKAGE + "}"):
                continue
            for line in block.splitlines():
                if "ty=" in line:
                    return line.split("ty=", 1)[1].split()[0]
        return None

    def accessibility_bound(self):
        dump = self.adb("shell", "dumpsys", "accessibility")
        return any("Bound services" in line and "label=Agent Phone" in line
                   for line in dump.splitlines())

    def enable_accessibility(self):
        """Re-attaches the tap service after force-stopping the app."""
        for _ in range(3):
            self.adb("shell", "settings", "put", "secure", "accessibility_enabled", "0")
            self.adb("shell", "settings", "put", "secure", "enabled_accessibility_services",
                     ACCESSIBILITY_SERVICE)
            self.adb("shell", "settings", "put", "secure", "accessibility_enabled", "1")
            if wait_for(self.accessibility_bound, "the accessibility service",
                        timeout=15, quiet=True):
                return True
            time.sleep(2)
        return False

    def forget_app_key(self):
        """Clears the app's data so its next connection uses a new adb key.

        The key is generated once and kept in the app's own prefs
        (`adb_key_priv`/`adb_key_pub`), and the app is not debuggable, so
        `pm clear` is the only way to drop it. That also unbinds the
        accessibility service and resets the saved opacity and page, which the
        caller re-establishes.
        """
        out = self.adb("shell", "pm", "clear", PACKAGE)
        if "Success" not in out:
            raise SmokeError("could not clear the app's data: %s" % out.strip())

    def tap(self, x, y):
        self.adb("shell", "input", "tap", str(x), str(y))

    def focused_window(self):
        """The line `dumpsys window` reports as the focused window."""
        for line in self.adb("shell", "dumpsys", "window").splitlines():
            if "mCurrentFocus" in line:
                return line
        return ""

    def show_app(self):
        """Bring the app's own UI back over the blank surface."""
        self.adb("shell", "am", "start", "--activity-clear-top", "-n",
                 PACKAGE + "/.MainActivity")
        wait_for(lambda: "MainActivity" in self.focused_window(),
                 "the app's own window", timeout=20)

    def blank_surface(self):
        """Open the app's plain full-screen surface and return its colour.

        Pixel checks want one background colour everywhere: no title bar, no
        status bar, no navigation bar, nothing but the cursor the test asked
        the app to draw.
        """
        # The device shell treats an unquoted '#' as a comment, so quote the value.
        self.adb("shell", "am", "start", "-n", BLANK_ACTIVITY, "--es", "color",
                 "'%s'" % BLANK_COLOR)
        wait_for(lambda: "BlankActivity" in self.adb("shell", "dumpsys", "window", "windows"),
                 "the blank surface", timeout=20)
        # dumpsys lists a window as soon as it is added, before its first frame
        # is composited, so a screenshot taken now can still show the activity
        # underneath. Wait for the colour itself.
        width, height, _ = self.screen()
        deadline = time.time() + 20
        while time.time() < deadline:
            if close(self.pixel(width // 8, height // 8), BLANK_RGB, tolerance=2):
                return BLANK_RGB
            time.sleep(0.2)
        raise SmokeError("the blank surface never painted %r; %d,%d is still %r"
                         % (BLANK_RGB, width // 8, height // 8,
                            self.pixel(width // 8, height // 8)))

    def dialog_root(self):
        """Base of the adb authorisation dialog, or None when it is not showing."""
        try:
            root = self.ui()
        except ET.ParseError:
            return None
        for node in root.iter("node"):
            if (node.get("text") or "").startswith("Allow USB debugging"):
                return root
        return None

    def answer_authorisation(self):
        """Ticks 'always allow' and presses Allow; True when a dialog was answered."""
        root = self.dialog_root()
        if root is None:
            return False

        def find(text):
            for node in root.iter("node"):
                if (node.get("text") or "") == text:
                    return node
            return None

        always = find("Always allow from this computer")
        allow = find("Allow")
        if always is None or allow is None:
            raise SmokeError("unexpected authorisation dialog layout")
        if always.get("checked") != "true":
            self.tap(*parse_bounds(always.get("bounds")))
            time.sleep(1)
            root = self.dialog_root()
            if root is None:
                raise SmokeError("authorisation dialog vanished before Allow")
            for node in root.iter("node"):
                if (node.get("text") or "") == "Always allow from this computer" and node.get("checked") != "true":
                    raise SmokeError("could not tick 'Always allow'")
            for node in root.iter("node"):
                if (node.get("text") or "") == "Allow":
                    allow = node
        self.tap(*parse_bounds(allow.get("bounds")))
        return True

    def agentadb_log(self):
        try:
            return self.adb("shell", "logcat", "-d", "-s", "AgentAdb:I")
        except SmokeError:
            return ""

    def guest_adb_5555(self):
        """Whether adbd listens on the guest's plaintext 5555 (legacy tcpip mode)."""
        table = self.adb("shell", "cat", "/proc/net/tcp", "/proc/net/tcp6")
        return any(":15B3" in line and " 0A " in line for line in table.splitlines())

    def secure_adbd(self):
        """Whether adbd asks for key authorisation (`ro.adb.secure=1`)."""
        return self.adb("shell", "getprop", "ro.adb.secure").strip() == "1"

    def diagnostics(self):
        """What to look at when a check fails: process, service binding, windows, log."""
        lines = []
        try:
            lines.append("pid: %s" % self.adb("shell", "pidof", PACKAGE).strip())
        except Exception as error:
            lines.append("pid: %s" % error)
        try:
            dump = self.adb("shell", "dumpsys", "accessibility")
            lines.append("accessibility dump (first 40 lines):\n    "
                         + "\n    ".join(dump.splitlines()[:40]))
        except Exception as error:
            lines.append("accessibility: %s" % error)
        try:
            services = self.adb("shell", "cmd", "package", "query-services", "--components",
                                "-a", "android.accessibilityservice.AccessibilityService")
            listed = [line.strip() for line in services.splitlines() if PACKAGE in line]
            lines.append("query-services sees us: %s" % (listed or "no"))
            count = self.adb("shell", "dumpsys", "accessibility").split("installedServiceCount=")
            if len(count) > 1:
                lines.append("installedServiceCount=%s" % count[1].split(",")[0].split("}")[0])
        except Exception as error:
            lines.append("services: %s" % error)
        try:
            lines.append("cursor window type: %s" % self.window_type())
            lines.append("guest adb on 5555: %s" % self.guest_adb_5555())
        except Exception as error:
            lines.append("cursor window: %s" % error)
        try:
            lines.append("cursor window type: %s" % self.window_type())
            lines.append("guest adb on 5555: %s" % self.guest_adb_5555())
            windows = [line.strip() for line in
                       self.adb("shell", "dumpsys", "window", "windows").splitlines()
                       if PACKAGE in line]
            lines.append("windows: %s" % (windows or "none"))
        except Exception as error:
            lines.append("windows: %s" % error)
        try:
            interesting = [line for line in self.adb("shell", "logcat", "-d", "-t", "300").splitlines()
                           if PACKAGE in line or "AndroidRuntime" in line or "AgentCursor" in line]
            lines.append("logcat:\n    " + "\n    ".join(interesting[-25:]))
        except Exception as error:
            lines.append("logcat: %s" % error)
        return "\n".join(lines)

    def ui(self):
        self.adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        xml = self.adb("exec-out", "cat", "/sdcard/ui.xml")
        return ET.fromstring(xml)

    def bounds_of(self, resource_id, timeout=20):
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                root = self.ui()
            except ET.ParseError:
                root = None
            if root is not None:
                for node in root.iter("node"):
                    if node.get("resource-id", "").endswith("/" + resource_id):
                        return parse_bounds(node.get("bounds"))
            time.sleep(1)
        raise SmokeError("no view with id %s" % resource_id)

    def ui_has(self, resource_id):
        try:
            root = self.ui()
        except ET.ParseError:
            return False
        return any(node.get("resource-id", "").endswith("/" + resource_id)
                   for node in root.iter("node"))

    def text_prefix(self, prefix):
        try:
            root = self.ui()
        except ET.ParseError:
            return None
        for node in root.iter("node"):
            text = (node.get("text") or "").strip()
            if text.startswith(prefix):
                return text
        return None

    def text_visible(self, text):
        try:
            root = self.ui()
        except ET.ParseError:
            return False
        return any((node.get("text") or "") == text for node in root.iter("node"))


def parse_bounds(bounds):
    left, rest = bounds.strip("[]").split("][")
    x1, y1 = (int(v) for v in left.split(","))
    x2, y2 = (int(v) for v in rest.split(","))
    return (x1 + x2) // 2, (y1 + y2) // 2


class Logcat:
    """The app's own log lines, read as they arrive.

    The app logs one line when a command is applied (`AgentInput: move 720,1600`,
    `click 160,300 completed`, `type 11 chars ok=true`) and one per accessibility
    event that carries a payload (`AgentEvent: TYPE_VIEW_CLICKED ...
    text=KEYBOARD`). Waiting for those turns fixed sleeps and view-tree polls
    into waits on the event itself. The reader is a thread over a long-lived
    `adb logcat`, so a wait costs no adb call at all.
    """

    TAGS = ("AgentInput:I", "AgentEvent:I", "AgentCursor:I")

    def __init__(self, device):
        self.device = device
        self.lines = []
        self.changed = threading.Condition()
        device.adb("logcat", "-b", "main", "-c")
        command = [device.phone.adb]
        if device.serial:
            command += ["-s", device.serial]
        command += ["logcat", "-v", "epoch", "-s"] + list(self.TAGS)
        self.proc = subprocess.Popen(command, stdout=subprocess.PIPE,
                                     stderr=subprocess.DEVNULL, text=True)
        self.thread = threading.Thread(target=self._read, daemon=True)
        self.thread.start()

    def _read(self):
        for line in self.proc.stdout:
            with self.changed:
                self.lines.append(line.rstrip("\n"))
                self.changed.notify_all()

    def mark(self):
        with self.changed:
            return len(self.lines)

    def expect(self, pattern, timeout=20, since=None):
        """The first line at or after `since` matching `pattern`."""
        rx = re.compile(pattern)
        index = self.mark() if since is None else since
        deadline = time.time() + timeout
        while True:
            with self.changed:
                pending = self.lines[index:]
                index += len(pending)
            for line in pending:
                if rx.search(line):
                    return line
            remaining = deadline - time.time()
            if remaining <= 0:
                break
            with self.changed:
                self.changed.wait(min(remaining, 0.5))
        raise SmokeError("timed out waiting for %r in the app's log; last lines:\n    %s"
                         % (pattern, "\n    ".join(self.recent())))

    def recent(self, count=5):
        """The last lines, without the logcat prefix, for a failure message."""
        with self.changed:
            return [re.sub(r"^\S+\s+\d+\s+\d+\s+[IWED]\s+", "", line)
                    for line in self.lines[-count:]]

    def close(self):
        self.proc.terminate()


def wait_for(check, what, timeout=60, quiet=False):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = check()
        if last:
            return last
        time.sleep(1)
    if quiet:
        return None
    raise SmokeError("timed out waiting for %s (last=%r)" % (what, last))


def wait_for_pixel(device, x, y, predicate, what, timeout=20):
    """Polls one pixel until predicate(pixel) holds, returning that pixel."""
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = device.pixel(x, y)
        if predicate(last):
            return last
        time.sleep(0.5)
    raise SmokeError("timed out waiting for %s at %d,%d (last=%r)" % (what, x, y, last))


def step(name):
    print("-- " + name, flush=True)


def authorise_app_adb(device):
    """Forgets the app's adb key, then answers the dialog that causes.

    The key is wiped first, so this check does not depend on what an earlier run
    left in adb_keys: the app generates a new one, adbd has never seen it, and
    has to ask. 'Always allow' writes that key to adb_keys; a later connection
    must then be verified silently, which is what the second half of this check
    asserts.

    `ro.adb.secure=0` (the `google_apis` default) means adbd takes any key, so
    there is no dialog to answer and no key worth forgetting; read the property
    and go straight to the restart check.
    """
    service = PACKAGE + "/.CursorService"
    if device.secure_adbd():
        device.forget_app_key()
        device.adb("shell", "am", "start-foreground-service", "-n", service)
        if not wait_for(device.answer_authorisation, "the authorisation dialog",
                        timeout=25, quiet=True):
            raise SmokeError("the app's key was cleared, but no 'Allow USB debugging?' "
                             "dialog appeared; is the screen unlocked?")
        print("   dialog answered, the new key ticked as always allowed", flush=True)
    else:
        print("   ro.adb.secure=0: adbd takes any key, nothing to answer", flush=True)

    before = device.agentadb_log().count("connected, reading")
    device.adb("shell", "am", "force-stop", PACKAGE)
    device.adb("shell", "am", "start-foreground-service", "-n", service)
    wait_for(lambda: device.agentadb_log().count("connected, reading") > before,
             "the app's adb connection after a restart", timeout=45)
    if device.dialog_root() is not None:
        raise SmokeError("the same adb key was asked for authorisation again")
    print("   reconnected after a restart without a dialog", flush=True)

    # force-stop drops the accessibility binding, and an unbound service puts
    # the cursor in an untrusted overlay the platform caps at 0.8 alpha, which
    # no longer paints the colour the rest of the smoke test looks for.
    if not device.enable_accessibility():
        raise SmokeError("the accessibility service did not come back after the restarts")
    print("   accessibility service is bound again")


def close(actual, expected, tolerance=6):
    return all(abs(a - b) <= tolerance for a, b in zip(actual, expected))


def run(device, log):
    phone = device.phone

    if device.guest_adb_5555():
        step("the app's adb key is authorised once and then trusted")
        authorise_app_adb(device)
    else:
        print("-- skipping the adb authorisation check: adbd is not on guest port 5555")

    step("app launches and shows the cursor window")
    phone.start()
    # The window may already be attached before this run starts (install.sh
    # launches the app), so this one is read rather than waited for; a fresh
    # install starts untrusted and upgrades once the accessibility service
    # connects.
    wait_for(device.window_type, "the cursor window")
    trusted = bool(wait_for(
        lambda: device.window_type() in TRUSTED_WINDOW_TYPES or None,
        "the trusted cursor window", timeout=45, quiet=True))
    print("   window:", device.window_type(), "(trusted)" if trusted else "(untrusted)")

    width, height, _ = device.screen()
    print("   screen: %dx%d" % (width, height))

    step("the pixel checks run on a blank surface")
    blank = device.blank_surface()
    samples = [(width // 8, height // 8), (width // 2, height // 8), (7 * width // 8, height // 8),
               (width // 8, height // 2), (7 * width // 8, height // 2),
               (width // 8, 7 * height // 8), (width // 2, 7 * height // 8),
               (7 * width // 8, 7 * height // 8)]
    for (px, py), sample in zip(samples, device.pixels(samples)):
        if not close(sample, blank, tolerance=2):
            raise SmokeError("the blank surface is not one colour: %d,%d is %r, not %r"
                             % (px, py, sample, blank))
    print("   blank:", blank)

    step("MOVE puts an opaque cursor on the exact point")
    x, y = width // 2, height // 2
    # The app remembers the last opacity, so a phone whose slider was left at 0
    # draws an invisible cursor: make the precondition explicit instead of
    # depending on the state of the last install.
    marked = log.mark()
    phone.opacity(100)
    log.expect(r"opacity 100", since=marked)
    marked = log.mark()
    phone.move(x, y)
    log.expect(r"move %d,%d" % (x, y), since=marked)
    pixel = wait_for_pixel(device, x, y, lambda p: close(p, CURSOR_RGB), "the cursor pixel")
    device.screenshot("move")
    print("   pixel(%d,%d)=%s" % (x, y, pixel))

    step("TRAIL draws and clears")
    # Re-assert the surface: the app's own window can come back to the front
    # between steps, and this check compares against the background it samples.
    device.blank_surface()
    target = (width // 2, height // 4)
    background = device.pixel(*target)
    if not close(background, blank, tolerance=2):
        raise SmokeError("background at %s is %r, not the blank surface %r"
                         % (target, background, blank))
    marked = log.mark()
    phone.trail([(x, y), target])
    log.expect(r"trail points=2", since=marked)
    drawn = wait_for_pixel(device, target[0], target[1],
                           lambda p: not close(p, background), "the trail")
    device.screenshot("trail")
    marked = log.mark()
    phone.clear_trail()
    log.expect(r"trail points=0", since=marked)
    wait_for_pixel(device, target[0], target[1], lambda p: close(p, background), "the trail to clear")
    print("   trail pixel: %s -> %s" % (drawn, background))

    step("OPACITY changes how solid the cursor looks")
    marked = log.mark()
    phone.opacity(100)
    log.expect(r"opacity 100", since=marked)
    solid = wait_for_pixel(device, x, y, lambda p: close(p, CURSOR_RGB), "the cursor at 100%")
    marked = log.mark()
    phone.opacity(40)
    log.expect(r"opacity 40", since=marked)
    faded = wait_for_pixel(device, x, y, lambda p: p[0] < solid[0] - 30, "the cursor at 40%")
    marked = log.mark()
    phone.opacity(100)
    log.expect(r"opacity 100", since=marked)
    device.screenshot("opacity")
    print("   100%%: %s   40%%: %s" % (solid, faded))

    if not trusted:
        print(device.diagnostics(), flush=True)
        raise SmokeError("the cursor is in an untrusted overlay (type %s): the "
                         "accessibility service is not bound" % device.window_type())

    step("CLICK opens the drawer, KEY BACK closes it")
    device.show_app()                                   # leave the blank surface
    menu = device.bounds_of("btn_menu")
    marked = log.mark()
    phone.click(*menu)
    log.expect(r"click %d,%d completed" % menu, since=marked)
    wait_for(lambda: device.ui_has("nav_display"), "the drawer")
    device.screenshot("drawer")
    marked = log.mark()
    phone.back()
    log.expect(r"key BACK ok=true", since=marked)
    wait_for(lambda: not device.ui_has("nav_display"), "the drawer to close")

    step("TEXT types into the test field")
    menu = device.bounds_of("btn_menu")
    marked = log.mark()
    phone.click(*menu)                                  # the drawer is a menu, so reopen it
    log.expect(r"click %d,%d completed" % menu, since=marked)
    marked = log.mark()
    phone.click(*device.bounds_of("nav_keyboard"))
    log.expect(r"TYPE_VIEW_CLICKED .*text=KEYBOARD", since=marked)
    field = device.bounds_of("kb_test_field")
    marked = log.mark()
    phone.click(*field)
    log.expect(r"click %d,%d completed" % field, since=marked)
    message = "hello emulator"
    marked = log.mark()
    phone.text(message)
    # ACTION_SET_TEXT does not echo back as a TYPE_VIEW_TEXT_CHANGED event, so
    # the app's own completion line is the event to wait for here.
    log.expect(r"type %d chars ok=true" % len(message), since=marked)
    wait_for(lambda: device.text_visible(message), "the typed text")
    device.screenshot("text")
    print("   typed:", message)

    # The Display page reads wm size and density over the app's own adb
    # connection, which only exists for the plaintext guest port.
    if device.guest_adb_5555():
        step("Display page reads the device over the app's own adb connection")
        menu = device.bounds_of("btn_menu")
        marked = log.mark()
        phone.click(*menu)
        log.expect(r"click %d,%d completed" % menu, since=marked)
        marked = log.mark()
        phone.click(*device.bounds_of("nav_display"))
        log.expect(r"TYPE_VIEW_CLICKED .*text=DISPLAY", since=marked)
        state = wait_for(lambda: device.text_prefix("Resolution:"), "the display state", timeout=40)
        device.screenshot("display")
        print("   state:", state.replace("\n", " "))
    else:
        print("-- skipping the Display page read: adbd is not on guest port 5555")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
    args = parser.parse_args()

    device = Device(Phone(serial=args.serial))
    log = Logcat(device)
    try:
        run(device, log)
    except (SmokeError, PhoneError) as error:
        print(device.diagnostics(), flush=True)
        try:
            print("   screenshot:", device.screenshot("failure"), flush=True)
        except Exception:
            pass
        print("SMOKE FAILED: %s" % error, file=sys.stderr)
        return 1
    finally:
        log.close()
    print("SMOKE OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
