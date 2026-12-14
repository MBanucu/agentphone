"""Unit tests for the Agent Phone client, using a fake adb binary.

Run with:  python3 -m unittest discover -s client -v
"""

import os
import stat
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from agentphone import Phone, PhoneError  # noqa: E402

FAKE_ADB = """#!/bin/sh
for arg in "$@"; do
    printf '%s\\n' "$arg" >> "$FAKE_ADB_LOG"
done
printf -- '---\\n' >> "$FAKE_ADB_LOG"
if [ -n "$FAKE_ADB_FAIL" ]; then
    echo "adb: device offline" >&2
    exit 1
fi
if [ "$1" = "devices" ]; then
    printf 'List of devices attached\\n'
    [ -n "$FAKE_ADB_DEVICES" ] && printf '%s\\n' "$FAKE_ADB_DEVICES"
    exit 0
fi
exit 0
"""


class ClientTestCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.adb = os.path.join(self.tmp.name, "adb")
        with open(self.adb, "w") as handle:
            handle.write(FAKE_ADB)
        os.chmod(self.adb, os.stat(self.adb).st_mode | stat.S_IEXEC)
        self.log = os.path.join(self.tmp.name, "calls.log")
        os.environ["FAKE_ADB_LOG"] = self.log
        os.environ.pop("FAKE_ADB_FAIL", None)
        self.set_devices("emulator-5554 device product:sdk model:Pixel device:generic transport_id:1")
        self.phone = Phone(adb=self.adb)

    def set_devices(self, *lines):
        """What the fake adb reports from `devices -l`."""
        os.environ["FAKE_ADB_DEVICES"] = "\n".join(lines)

    def raw_calls(self):
        """One list of argv per adb invocation."""
        calls = []
        current = []
        with open(self.log) as handle:
            for line in handle:
                line = line.rstrip("\n")
                if line == "---":
                    calls.append(current)
                    current = []
                elif line:
                    current.append(line)
        return [call for call in calls if call]

    def calls(self):
        """Every adb argument, minus the `devices -l` probe used to resolve one."""
        return [arg for call in self.raw_calls() if call[0] != "devices" for arg in call]

    def broadcast(self, action, *extras):
        """Expected argv for one broadcast, starting after `shell am broadcast -a`."""
        return ["shell", "am", "broadcast", "-a", "dev.agentphone." + action] + list(extras)

    # -- commands ---------------------------------------------------------

    def test_move(self):
        self.phone.move(720, 1600)
        self.assertEqual(self.calls(), self.broadcast("MOVE", "--ei", "x", "720", "--ei", "y", "1600"))

    def test_click(self):
        self.phone.click(160, 300)
        self.assertEqual(self.calls(), self.broadcast("CLICK", "--ei", "x", "160", "--ei", "y", "300"))

    def test_trail_keeps_separators_quoted(self):
        self.phone.trail([(100, 200), (400, 800)])
        self.assertEqual(
            self.calls(),
            self.broadcast("TRAIL", "--es", "points", "'100,200;400,800'"),
        )

    def test_clear_trail(self):
        self.phone.clear_trail()
        self.assertEqual(self.calls(), self.broadcast("TRAIL", "--es", "points", "''"))

    def test_text_quotes_spaces(self):
        self.phone.text("hello agent")
        self.assertEqual(
            self.calls(),
            self.broadcast("TEXT", "--es", "text", "'hello agent'"),
        )

    def test_text_quotes_shell_metacharacters(self):
        self.phone.text("a;b && c")
        self.assertEqual(
            self.calls(),
            self.broadcast("TEXT", "--es", "text", "'a;b && c'"),
        )

    def test_swipe(self):
        self.phone.swipe(720, 2500, 720, 1000, duration=350)
        self.assertEqual(
            self.calls(),
            self.broadcast(
                "SWIPE", "--ei", "x", "720", "--ei", "y", "2500",
                "--ei", "x2", "720", "--ei", "y2", "1000", "--ei", "duration", "350",
            ),
        )

    def test_key(self):
        self.phone.key("ENTER")
        self.assertEqual(self.calls(), self.broadcast("KEY", "--es", "key", "ENTER"))

    def test_opacity(self):
        self.phone.opacity(40)
        self.assertEqual(self.calls(), self.broadcast("OPACITY", "--ei", "opacity", "40"))

    def test_enter_back_home(self):
        self.phone.enter()
        self.phone.back()
        self.phone.home()
        self.assertEqual(
            self.calls(),
            self.broadcast("KEY", "--es", "key", "ENTER")
            + self.broadcast("KEY", "--es", "key", "BACK")
            + self.broadcast("KEY", "--es", "key", "HOME"),
        )

    # -- plumbing ---------------------------------------------------------

    def test_start_launches_the_activity_first(self):
        self.phone.start(wait=0)
        self.assertEqual(
            self.calls(),
            ["shell", "am", "start", "-n", "dev.agentphone/.MainActivity"],
        )

    def test_serial_is_passed_to_adb(self):
        Phone(serial="127.0.0.1:5555", adb=self.adb).move(1, 2)
        self.assertEqual(self.calls()[:2], ["-s", "127.0.0.1:5555"])

    def test_failure_surfaces_as_phone_error(self):
        os.environ["FAKE_ADB_FAIL"] = "1"
        try:
            with self.assertRaises(PhoneError) as caught:
                self.phone.move(1, 2)
            self.assertIn("device offline", str(caught.exception))
        finally:
            os.environ.pop("FAKE_ADB_FAIL", None)

    def test_missing_adb_surfaces_as_phone_error(self):
        with self.assertRaises(PhoneError):
            Phone(adb=os.path.join(self.tmp.name, "nope")).move(1, 2)

    # -- one phone, two transports ---------------------------------------

    def test_one_phone_listed_twice_picks_one_transport(self):
        self.set_devices(
            "127.0.0.1:5555 device product:XPLORE2_EEA model:XPLORE_2 device:XPLORE2 transport_id:2",
            "emulator-5554 device product:XPLORE2_EEA model:XPLORE_2 device:XPLORE2 transport_id:427",
        )
        self.phone.move(1, 2)
        self.assertEqual(self.calls()[:2], ["-s", "127.0.0.1:5555"])

    def test_usb_is_preferred_over_the_other_transport(self):
        self.set_devices(
            "emulator-5554 device product:sdk model:Pixel device:generic transport_id:2",
            "R58M12345 device usb:1-1 product:pixel model:Pixel device:generic transport_id:3",
        )
        self.phone.key("HOME")
        self.assertEqual(self.calls()[:2], ["-s", "R58M12345"])

    def test_offline_transport_is_not_preferred(self):
        self.set_devices(
            "R58M12345 offline product:pixel model:Pixel device:generic transport_id:3",
            "127.0.0.1:5555 device product:pixel model:Pixel device:generic transport_id:4",
        )
        self.phone.key("HOME")
        self.assertEqual(self.calls()[:2], ["-s", "127.0.0.1:5555"])

    def test_two_different_phones_is_an_error(self):
        self.set_devices(
            "R58M12345 device product:pixel model:Pixel device:sailfish",
            "emulator-5554 device product:sdk model:XPLORE_2 device:XPLORE2",
        )
        with self.assertRaises(PhoneError) as caught:
            self.phone.move(1, 2)
        self.assertIn("R58M12345", str(caught.exception))
        self.assertIn("emulator-5554", str(caught.exception))
        self.assertEqual(self.raw_calls(), [["devices", "-l"]])

    def test_one_transport_is_left_to_adb(self):
        self.set_devices("127.0.0.1:5555 device product:XPLORE2_EEA model:XPLORE_2 device:XPLORE2")
        self.phone.move(1, 2)
        self.assertEqual(self.calls()[0], "shell")

    def test_explicit_serial_skips_the_device_probe(self):
        Phone(serial="R58M12345", adb=self.adb).move(1, 2)
        self.assertEqual(self.raw_calls(), [["-s", "R58M12345", "shell", "am", "broadcast",
                                             "-a", "dev.agentphone.MOVE", "--ei", "x", "1",
                                             "--ei", "y", "2"]])


if __name__ == "__main__":
    unittest.main()
