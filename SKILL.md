---
name: agentphone
description: Drive an Android phone from the host with the Agent Phone app (dev.agentphone) - a cursor that shows up in screenshots plus taps, typing, swipes and key presses over adb broadcasts, through client/agentphone.py or plain `am broadcast`. Use when an agent needs to see where it is pointing before it acts, or when `adb shell input` is too blunt or does not reach the app.
---

# Agent Phone

One Android app that gives an agent hands on a device: a cursor window that
appears in `adb exec-out screencap`, and taps, typing, swipes and key presses
that go through its own accessibility service. Control it from the host with
`adb shell am broadcast` or with `client/agentphone.py`.

Use this instead of `adb shell input` when you want to **see the point before
acting on it** — move, screenshot, then click. `input tap` gives you no cursor
and no trail to check.

## The one thing that goes wrong

Every control command is a broadcast. `am broadcast` exits 0 even when the app
did nothing with it, so **a silent no-op looks like success**. Three rules:

1. Call `phone.start()` once before driving a phone that is not already showing
   the cursor (a background broadcast cannot start the app's foreground service).
2. Re-run `./install.sh` after **every** APK update. An update unbinds the
   accessibility service and the app cannot rebind itself. Until you do, `MOVE`
   / `TRAIL` / `OPACITY` still work and `CLICK` / `TEXT` / `SWIPE` / `KEY` do
   nothing at all, with no error.
3. Set the opacity before you rely on seeing the cursor. The app **remembers**
   the last opacity; if the slider on the Cursor page was left at 0, `start()`
   brings the service up and every `MOVE` moves an invisible dot. Begin a
   session with `phone.opacity(100)`.

Verify the effect with a screenshot; verify the service with
`adb shell settings get secure enabled_accessibility_services`, which should
contain `dev.agentphone/dev.agentphone.TapListenerService`.

## Setup

```sh
./build.sh        # build/agentphone.apk; needs aapt, javac, d8, zipalign,
                  # apksigner and an android.jar at .build/... or $ANDROID_JAR
./install.sh      # adb install -r, allow SYSTEM_ALERT_WINDOW, grant
                  # WRITE_SECURE_SETTINGS, bind accessibility, launch
```

`install.sh` needs `adb devices` to show the phone, and it **replaces** the
enabled accessibility services list with this app alone, which turns off any
other accessibility service the phone was using. Overlay permission is what
draws the cursor; the accessibility service is what makes a tap reach the app
underneath, and what allows the cursor to be fully opaque — without it Android
12+ caps a non-accessibility overlay at 80%.

## Python client

Stdlib only, no dependency beyond `adb` on PATH:

```python
import sys; sys.path.insert(0, "client")   # or the checkout's client/ dir
from agentphone import Phone, PhoneError

phone = Phone()                            # or Phone(serial="127.0.0.1:5555")
phone.start()                              # launch the app so the cursor is up
phone.opacity(100)                         # the saved opacity may be 0
phone.move(720, 1600)                      # cursor only
phone.trail([(720, 1600), (720, 1000)])    # preview a swipe, then clear
phone.clear_trail()
phone.click(160, 300)                      # cursor + accessibility tap
phone.text("hello agent")                  # into the focused field
phone.enter()
phone.swipe(720, 2500, 720, 1000, duration=300)
phone.back()
phone.tap_text("query", submit=True)       # text + optional ENTER
```

`Phone(adb=...)` points at a specific adb binary. Every method raises
`PhoneError` when **adb** fails or no device is reachable — that is not the same
as the phone ignoring the command, which raises nothing.

`Phone()` picks the only attached phone, including one that `adb devices` lists
twice (host transport plus wireless debugging): a ready transport first, USB
before TCP. Two *different* phones raise `PhoneError` instead of a guess — pass
`serial` then. The pick happens on the first command, so `phone.serial` is still
`None` right after construction.

## Broadcasts by hand

All coordinates are screen pixels in the current orientation. Extras are
`--ei` (int) and `--es` (string), with `PKG=dev.agentphone`.

| action | extras | needs |
|---|---|---|
| `$PKG.MOVE` | `x`, `y` | app running |
| `$PKG.TRAIL` | `points` `"x,y;x,y"`, `""` clears | app running |
| `$PKG.OPACITY` | `opacity` 0-100 | app running |
| `$PKG.CLICK` | `x`, `y` | accessibility bound |
| `$PKG.TEXT` | `text` | accessibility bound |
| `$PKG.SWIPE` | `x`, `y`, `x2`, `y2`, `duration` | accessibility bound |
| `$PKG.KEY` | `key` | accessibility bound |

```sh
adb shell am broadcast -a dev.agentphone.TRAIL --es points "100,200;400,800;900,1200"
adb shell am broadcast -a dev.agentphone.CLICK --ei x 160 --ei y 300
```

Coordinates are absolute screen coordinates, so `CLICK` and `SWIPE` land on
whatever is on top — another app included, if Agent Phone is not in the
foreground. Check with `dumpsys window | grep mCurrentFocus` before clicking;
`start()` brings the app forward. The cursor itself stays drawn over other apps
(that is the point), so seeing the dot is no proof the app you mean to drive is
focused. `KEY` with a global action (`BACK`, `HOME`) also acts on that top
window, not on Agent Phone specifically.

Rules the app enforces, quietly:

- A point with a negative `x` or `y` is dropped. There are no negative
  coordinates, so this is always a caller bug.
- `duration` is clamped to 50-2000 ms; the default is 300.
- `TRAIL` points split on `;` or `|`; a malformed pair is skipped and the rest
  still draw. `""` clears.
- `OPACITY` is clamped to 0-100.

## Key names

`KEY` takes a name, never free text:

- editing keys: `ENTER`/`RETURN`, `TAB`, `SPACE`, `DEL`/`DELETE`/`FORWARD_DEL`,
  `BACKSPACE`, `ESCAPE`/`ESC`, `UP`, `DOWN`, `LEFT`, `RIGHT`
- global actions: `BACK`, `HOME`, `RECENTS`/`APP_SWITCH`,
  `NOTIFICATIONS`/`NOTIFICATION_SHADE`, `QUICK_SETTINGS`, `POWER`/`POWER_DIALOG`,
  and on API 28+: `LOCK`, `SCREENSHOT`
- a raw integer keycode, e.g. `"66"` for ENTER

An unknown name is ignored, not reported.

## Recipes

See before you tap:

```python
phone.opacity(100)          # otherwise a saved 0% shows nothing
phone.move(720, 1600)
# screencap, look at where the dot is, then:
phone.click(720, 1600)
```

Preview a drag before doing it:

```python
phone.trail([(720, 2500), (720, 1000)])
# screencap confirms the line starts and ends where you meant
phone.clear_trail()
phone.swipe(720, 2500, 720, 1000, duration=300)
```

Type into a field that the built-in keyboard must not cover: switch the system
IME to the app's no-op IME on the Keyboard page, then `TEXT` works without a
soft keyboard popping up over the screen.

## What this cannot do

- **Wake, unlock or reboot the phone.** Use the `phone-tools` skill first; a
  locked phone takes no taps. Those commands exit 5 when no PIN resolves, and a
  non-interactive shell does not read `.bashrc`, so export the secrets file
  yourself before the suite:

  ```sh
  export PHONE_SECRETS="$HOME/.config/phone-tools/env"   # PHONE_PIN=... , mode 0600
  phone-unlock --attempts 1 --json
  ```
- **Read pixels or the view tree.** `TEXT` needs a focused editable field, and
  nothing reports which view has focus. Use `adb exec-out screencap` /
  `uiautomator dump` alongside this, or the `chrome-cdp` skill for web content.
- **Read resolution or density without a reachable adbd.** The Display and
  Debug pages use the app's own connection to `127.0.0.1`: the cached wireless
  debugging (TLS) port when it answers, else the legacy plaintext `5555`. The
  plaintext path needs this app's adb key authorised once — an "Allow USB
  debugging?" dialog with *Always allow* ticked — and reconnects silently after
  that. With no adbd on loopback, those two pages stay empty while everything
  above still works.
- **Follow a real finger on any hardware.** The digitizer path is hardcoded to
  `/dev/input/event4`; change `TOUCH_DEVICE` in `AdbTapTracker` for other
  phones.

## Checking a build

```sh
python3 -m unittest discover -s client -v     # client command building, fake adb, no device
scripts/emulator-smoke.sh                     # installs, grants, drives the app, checks pixels
python3 scripts/emulator_smoke.py --serial 127.0.0.1:5555   # no reinstall
scripts/tester.sh                             # builds both APKs and runs the on-device tester
```

The tester is a second app (`tester/`, package `dev.agentphone.tester`), not code inside this one:
its accessibility service observes the UI and takes screenshots, and it drives the app through the
broadcast API, so a run is one broadcast plus one logcat read. It ends with `SELF-TEST OK` or
`SELF-TEST FAILED (n check(s))` under the `Tester` tag. Enabling it means naming both services in
`enabled_accessibility_services`, colon-separated, or the app's cursor loses its overlay.

`emulator-smoke.sh` uninstalls and reinstalls first; running `emulator_smoke.py`
by itself checks the install the phone already has. On a phone whose adbd asks
for keys, the smoke test starts by clearing the app's data so it generates a
fresh one and the "Allow USB debugging?" dialog appears; that also wipes the
saved opacity, page and drawer state, which the test sets again as it goes.
Both set the opacity to 100 before the cursor checks, because the app's saved
opacity is not a precondition anyone can assume.

The smoke test writes screenshots to `artifacts/` and covers what unit tests
cannot: the cursor is trusted and opaque, `MOVE` lands on the exact point,
`TRAIL` draws and clears, `OPACITY` changes the dot, `CLICK`/`BACK` open and
close the drawer, `TEXT` lands in the test field.
