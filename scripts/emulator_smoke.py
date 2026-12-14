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
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "client"))

from agentphone import Phone, PhoneError  # noqa: E402

PACKAGE = "dev.agentphone"
ACCESSIBILITY_SERVICE = PACKAGE + "/.TapListenerService"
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

    def tap(self, x, y):
        self.adb("shell", "input", "tap", str(x), str(y))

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
    """Answers the app's 'Allow USB debugging?' dialog once.

    A fresh install gets a new key, so on an image that asks for one the app's
    first connection to the guest's adbd has to be authorised by the user.
    'Always allow' writes the key to adb_keys; a later connection must then be
    verified silently, which is what the second half of this check asserts.

    `ro.adb.secure=0` (the `google_apis` default) means adbd takes any key, so
    there is no dialog to answer. Polling for one anyway costs three 25-second
    timeouts, all of them guaranteed to end in "no dialog appeared"; read the
    property instead and go straight to the restart check.
    """
    service = PACKAGE + "/.CursorService"
    answered = False
    if device.secure_adbd():
        for attempt in range(1, 4):
            device.adb("shell", "am", "force-stop", PACKAGE)
            device.adb("shell", "am", "start-foreground-service", "-n", service)
            deadline = time.time() + 25
            while time.time() < deadline:
                if device.answer_authorisation():
                    answered = True
                    break
                time.sleep(1)
            print("   attempt %d: dialog answered: %s" % (attempt, answered), flush=True)
            if answered:
                break
        if not answered and device.dialog_root() is None:
            # adbd may trust the app's key already (re-install over an
            # authorised install); the restart below still has to connect
            # without a prompt.
            print("   no dialog appeared, checking the restart anyway", flush=True)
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


def run(device):
    phone = device.phone

    if device.guest_adb_5555():
        step("the app's adb key is authorised once and then trusted")
        authorise_app_adb(device)
    else:
        print("-- skipping the adb authorisation check: adbd is not on guest port 5555")

    step("app launches and shows the cursor window")
    phone.start()
    wait_for(device.window_type, "the cursor window")
    # A fresh install starts with the untrusted window and upgrades once the
    # accessibility service connects; some images never bind it.
    trusted = bool(wait_for(
        lambda: device.window_type() in TRUSTED_WINDOW_TYPES or None,
        "the trusted cursor window", timeout=45, quiet=True))
    print("   window:", device.window_type(), "(trusted)" if trusted else "(untrusted)")

    width, height, _ = device.screen()
    print("   screen: %dx%d" % (width, height))

    step("MOVE puts an opaque cursor on the exact point")
    x, y = width // 2, height // 2
    # The app remembers the last opacity, so a phone whose slider was left at 0
    # draws an invisible cursor: make the precondition explicit instead of
    # depending on the state of the last install.
    phone.opacity(100)
    phone.move(x, y)
    time.sleep(0.5)
    pixel = wait_for_pixel(device, x, y, lambda p: close(p, CURSOR_RGB), "the cursor pixel")
    device.screenshot("move")
    print("   pixel(%d,%d)=%s" % (x, y, pixel))

    step("TRAIL draws and clears")
    target = (width // 2, height // 4)
    background = device.pixel(*target)
    if close(background, CURSOR_RGB):
        raise SmokeError("background at %s already looks like the cursor" % (target,))
    phone.trail([(x, y), target])
    time.sleep(0.5)
    drawn = wait_for_pixel(device, target[0], target[1],
                           lambda p: not close(p, background), "the trail")
    device.screenshot("trail")
    phone.clear_trail()
    time.sleep(0.5)
    wait_for_pixel(device, target[0], target[1], lambda p: close(p, background), "the trail to clear")
    print("   trail pixel: %s -> %s" % (drawn, background))

    step("OPACITY changes how solid the cursor looks")
    phone.opacity(100)
    time.sleep(0.5)
    solid = wait_for_pixel(device, x, y, lambda p: close(p, CURSOR_RGB), "the cursor at 100%")
    phone.opacity(40)
    time.sleep(0.5)
    faded = wait_for_pixel(device, x, y, lambda p: p[0] < solid[0] - 30, "the cursor at 40%")
    phone.opacity(100)
    device.screenshot("opacity")
    print("   100%%: %s   40%%: %s" % (solid, faded))

    if not trusted:
        print(device.diagnostics(), flush=True)
        raise SmokeError("the cursor is in an untrusted overlay (type %s): the "
                         "accessibility service is not bound" % device.window_type())

    step("CLICK opens the drawer, KEY BACK closes it")
    menu = device.bounds_of("btn_menu")
    phone.click(*menu)
    wait_for(lambda: device.ui_has("nav_display"), "the drawer")
    device.screenshot("drawer")
    phone.back()
    wait_for(lambda: not device.ui_has("nav_display"), "the drawer to close")

    step("TEXT types into the test field")
    phone.click(*device.bounds_of("btn_menu"))          # the drawer is a menu, so reopen it
    phone.click(*device.bounds_of("nav_keyboard"))
    field = device.bounds_of("kb_test_field")
    phone.click(*field)
    message = "hello emulator"
    phone.text(message)
    wait_for(lambda: device.text_visible(message), "the typed text")
    device.screenshot("text")
    print("   typed:", message)

    # The Display page reads wm size and density over the app's own adb
    # connection, which only exists for the plaintext guest port.
    if device.guest_adb_5555():
        step("Display page reads the device over the app's own adb connection")
        phone.click(*device.bounds_of("btn_menu"))
        phone.click(*device.bounds_of("nav_display"))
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
    try:
        run(device)
    except (SmokeError, PhoneError) as error:
        print(device.diagnostics(), flush=True)
        try:
            print("   screenshot:", device.screenshot("failure"), flush=True)
        except Exception:
            pass
        print("SMOKE FAILED: %s" % error, file=sys.stderr)
        return 1
    print("SMOKE OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
