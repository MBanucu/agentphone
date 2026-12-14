"""Python client for Agent Phone.

Wraps the app's adb broadcast control surface so an agent can drive a phone:

    from agentphone import Phone

    phone = Phone(serial="127.0.0.1:5555")  # or Phone() for the only device
    phone.start()                   # launch the app so the cursor service is up
    phone.opacity(100)              # the remembered opacity may be 0: invisible dot
    phone.move(720, 1600)           # put the cursor on a point
    phone.click(160, 300)           # tap it
    phone.text("hello")             # type into the focused field
    phone.key("ENTER")
    phone.swipe(720, 2500, 720, 1000)
    phone.opacity(100)

Coordinates are screen pixels in the device's current display orientation. The
app has to be running for the cursor calls, and needs its accessibility service
bound for clicks, typing, swipes and keys - see install.sh in the repository.
"""

from __future__ import annotations

import shlex
import shutil
import subprocess
import time
from typing import Iterable, Optional, Tuple

__all__ = ["Phone", "PhoneError"]

Point = Tuple[int, int]


def _is_usb(row: dict) -> bool:
    """Whether a row is a USB transport rather than TCP or an emulator."""
    serial = row["serial"]
    return "usb" in row or (":" not in serial and not serial.startswith("emulator-"))


class PhoneError(RuntimeError):
    """An adb command failed, or no device was reachable."""


class Phone:
    """One Android device running Agent Phone."""

    PACKAGE = "dev.agentphone"

    def __init__(self, serial: Optional[str] = None, adb: Optional[str] = None) -> None:
        """Bind to a device.

        serial: adb serial (e.g. "127.0.0.1:5555"). Omitted means the only
                attached device, including a phone that adb lists twice (USB
                plus wireless debugging): the same phone's transports are
                grouped and one is chosen, because adb itself refuses to pick.
        adb:    path to the adb binary. Omitted means whatever is on PATH.
        """
        self.serial = serial
        self.adb = adb or shutil.which("adb") or "adb"
        self._resolved = False

    # -- plumbing ---------------------------------------------------------

    def _run(self, *args: str) -> str:
        if not self.serial:
            self._select_transport()
        command = [self.adb]
        if self.serial:
            command += ["-s", self.serial]
        command += list(args)
        return self._invoke(command)

    def _invoke(self, command: list) -> str:
        try:
            done = subprocess.run(command, capture_output=True, text=True)
        except FileNotFoundError as exc:
            raise PhoneError(f"adb not found: {self.adb}") from exc
        if done.returncode != 0:
            raise PhoneError(done.stderr.strip() or f"{' '.join(command)} failed")
        return done.stdout.strip()

    def _select_transport(self) -> None:
        """Name a transport when adb lists one phone more than once.

        A phone with wireless debugging on appears as a USB or TCP entry plus
        its wireless port, and adb then refuses every command with "more than
        one device/emulator". Group what `adb devices -l` reports by
        model/device, and use the only group's preferred transport: a ready
        (`device`) one first, USB before TCP. One transport is left to adb, and
        two different phones are an error rather than a guess.
        """
        if self._resolved:
            return
        rows = self._devices()
        self._resolved = True
        groups: dict = {}
        for row in rows:
            if row.get("model"):
                key = (row["model"], row.get("device", ""))
            else:
                key = (row["serial"],)
            groups.setdefault(key, []).append(row)
        if len(groups) > 1:
            listed = ", ".join(f"{r['serial']} ({r.get('state', '?')})" for r in rows)
            raise PhoneError(
                f"more than one device is attached: {listed}. Choose one with "
                'Phone(serial="...").'
            )
        if len(groups) == 1:
            entries = next(iter(groups.values()))
            if len(entries) > 1:
                ready = [row for row in entries if row.get("state") == "device"] or entries
                usb = [row for row in ready if _is_usb(row)]
                self.serial = (usb or ready)[0]["serial"]

    def _devices(self) -> list:
        """`adb devices -l` as property rows, in adb's order."""
        rows = []
        for line in self._invoke([self.adb, "devices", "-l"]).splitlines():
            line = line.strip()
            if not line or line.startswith("List of devices") or line.startswith("*"):
                continue
            parts = line.split()
            row = {"serial": parts[0], "state": parts[1] if len(parts) > 1 else ""}
            for part in parts[2:]:
                key, _, value = part.partition(":")
                row[key] = value
            rows.append(row)
        return rows

    def _broadcast(self, action: str, **extras: object) -> None:
        args = ["shell", "am", "broadcast", "-a", f"{self.PACKAGE}.{action}"]
        for key, value in extras.items():
            if isinstance(value, bool):
                args += ["--ez", key, "true" if value else "false"]
            elif isinstance(value, int):
                args += ["--ei", key, str(value)]
            else:
                # The device shell runs this, so keep ; and spaces inside the value.
                args += ["--es", key, shlex.quote(str(value))]
        self._run(*args)

    # -- app --------------------------------------------------------------

    def start(self, wait: float = 1.5) -> None:
        """Launch the app, which brings the cursor service up.

        The broadcasts only reach a running app: Android does not let a
        background broadcast start the app's foreground service, so call this
        once before driving a phone that is not already showing the cursor.
        """
        self._run("shell", "am", "start", "-n", f"{self.PACKAGE}/.MainActivity")
        time.sleep(wait)

    # -- cursor -----------------------------------------------------------

    def move(self, x: int, y: int) -> None:
        """Move the cursor to a point."""
        self._broadcast("MOVE", x=int(x), y=int(y))

    def trail(self, points: Iterable[Point]) -> None:
        """Draw a path through points, e.g. to preview a swipe."""
        encoded = ";".join(f"{int(x)},{int(y)}" for x, y in points)
        self._broadcast("TRAIL", points=encoded)

    def clear_trail(self) -> None:
        """Remove the trail."""
        self._broadcast("TRAIL", points="")

    def opacity(self, percent: int) -> None:
        """Set cursor opacity, 0-100."""
        self._broadcast("OPACITY", opacity=int(percent))

    # -- input ------------------------------------------------------------

    def click(self, x: int, y: int) -> None:
        """Tap whatever is at a point."""
        self._broadcast("CLICK", x=int(x), y=int(y))

    def text(self, value: str) -> None:
        """Type into the focused field."""
        self._broadcast("TEXT", text=value)

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration: int = 300) -> None:
        """Drag from one point to another over duration milliseconds."""
        self._broadcast(
            "SWIPE",
            x=int(x1),
            y=int(y1),
            x2=int(x2),
            y2=int(y2),
            duration=int(duration),
        )

    def key(self, name: str) -> None:
        """Press a key: ENTER, BACK, HOME, or a raw keycode such as 66."""
        self._broadcast("KEY", key=name)

    # -- small conveniences ----------------------------------------------

    def enter(self) -> None:
        self.key("ENTER")

    def back(self) -> None:
        self.key("BACK")

    def home(self) -> None:
        self.key("HOME")

    def tap_text(self, value: str, submit: bool = False) -> None:
        """Type a value and optionally submit it with ENTER."""
        self.text(value)
        if submit:
            self.enter()
