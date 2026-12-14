# Agent Phone

A phone that an AI agent can drive.

Agent Phone is a single Android app that gives an agent hands on a device. It draws a cursor
that is visible in screenshots, and it can move that cursor, tap, type, swipe and press keys on
the real phone — through the accessibility service and through its own adb connection. It also
exposes the device settings an agent usually needs to "set up" a phone (screen size, density,
developer-option toggles, status bar), so setup and interaction happen from the same tool.

The app talks to `adbd` directly over loopback — the wireless-debugging TLS port, or the legacy
plaintext 5555. No Termux, no helper script on the host, no companion server: install the APK and
it is self-contained.

## Why a visible cursor

An agent needs to show what it is about to do before it does it. Agent Phone's cursor is a window
of its own, so it appears in `adb exec-out screencap` captures: you can see exactly where the
agent is pointing, trace a path before a swipe, and confirm a tap landed where it was meant to.

## Requirements

- Android 8.0+ (API 26), a stylus/tablet or phone form factor.
- A reachable `adbd` on `127.0.0.1`, for the Display and Debug pages: wireless debugging
  (paired once from the phone's developer options) or the legacy plaintext port 5555, which an
  emulator exposes by default and a phone gets from `adb tcpip 5555`. The app uses the cached
  wireless port while it still answers with a TLS greeting, otherwise plaintext 5555 when
  something adb-like is listening there, otherwise it scans 32768-60999 for the
  wireless-debugging port. The plaintext port needs this app's key authorised once: the first
  Display or Debug read raises the phone's "Allow USB debugging?" dialog, and *Always allow*
  means it reconnects silently afterwards. With no adbd on loopback those two pages stay empty
  and everything else still works.
- One-time setup: overlay permission and the accessibility service (see [Install](#install)).

The accessibility service is what makes the app more than a pointer: taps, typing, swipes and
key presses all go through it, and it is also what allows the cursor window to be fully opaque.
Without it the cursor still follows the finger, but is limited to 80% opacity and the control
broadcasts do nothing.

## Install

```sh
./build.sh                # builds build/agentphone.apk
./install.sh              # installs, grants overlay, binds accessibility, opens the app
```

`install.sh` uses adb, so `adb devices` must show the phone. Re-run it after every APK update:
an update unbinds the accessibility service, and the app cannot silently rebind itself.

## Agent control API

The agent drives the phone with ordinary adb broadcasts. All coordinates are screen pixels.

```sh
PKG=dev.agentphone

# move the cursor to an exact point
adb shell am broadcast -a $PKG.MOVE   --ei x 720 --ei y 1600

# trace a path (then clear it with an empty list)
adb shell am broadcast -a $PKG.TRAIL  --es points "100,200;400,800;900,1200"
adb shell am broadcast -a $PKG.TRAIL  --es points ""

# tap whatever is under the point
adb shell am broadcast -a $PKG.CLICK  --ei x 160 --ei y 300

# type into the focused field
adb shell am broadcast -a $PKG.TEXT   --es text "hello adb"

# drag
adb shell am broadcast -a $PKG.SWIPE  --ei x 720 --ei y 2500 --ei x2 720 --ei y2 1000 --ei duration 300

# press a key: ENTER, BACK, HOME, or a raw keycode
adb shell am broadcast -a $PKG.KEY    --es key ENTER

# cursor opacity, 0-100
adb shell am broadcast -a $PKG.OPACITY --ei opacity 100
```

Launching the app starts the cursor service, unless the cursor was hidden with HIDE on the
Cursor page; `Phone.start()` in the Python client does this for you. The app also remembers the
opacity you last chose, so a phone whose slider was left at 0% starts with a cursor that moves
but cannot be seen: send `OPACITY` 100 (or `phone.opacity(100)`) before you rely on the dot in
a screenshot. After an app update, re-run `install.sh`: the accessibility service does not rebind
by itself. `MOVE`/`TRAIL`/`OPACITY` only need the app process; `CLICK`/`TEXT`/`SWIPE`/`KEY` need
the accessibility service bound.

Reading the phone state goes through the app's own adb connection, so it works without root and
without a bridge: the Display and Debug pages show `wm size`, `wm density`, and the values of the
developer-option toggles they control.

## Python client

`client/agentphone.py` wraps the broadcasts so an agent can call them as methods. It has no
dependencies beyond `adb` on PATH.

```python
import sys; sys.path.insert(0, "client")
from agentphone import Phone

phone = Phone(serial="127.0.0.1:5555")   # or Phone() for the only phone
phone.start()                        # launch the app so the cursor service is up
phone.opacity(100)                   # the saved opacity may be 0, which hides the dot
phone.move(720, 1600)
phone.trail([(720, 1600), (720, 1000)])   # preview a swipe
phone.clear_trail()
phone.click(160, 300)
phone.text("hello agent")
phone.enter()
phone.swipe(720, 2500, 720, 1000, duration=300)
phone.opacity(100)
```

Every method raises `agentphone.PhoneError` if adb fails or no device is reachable. `Phone()`
takes the only attached phone, and a phone that `adb devices` lists twice — a host transport plus
wireless debugging — is narrowed to one of its transports instead of failing with
`adb: more than one device/emulator`: a ready transport first, USB before TCP. Two *different*
phones attached at once raise `PhoneError` rather than guessing, so name the one you mean with
`serial`. The choice is made by the first command, so `phone.serial` is still `None` until then.

## What is in the app

| Page | Purpose |
| --- | --- |
| Cursor | Show/hide cursor, opacity, overlay and accessibility status |
| Keyboard | Switch between the system IME and the built-in no-op IME (so typing does not pop a keyboard over the screen) |
| Display | Read and set resolution/density overrides, reset to physical |
| Debug | Live device state, pointer-location and show-taps toggles, status bar hide/show |

Two pieces do the real work:

- `AdbClient` / `AdbShell` — minimal adb protocol client (TLS or plaintext adbd over loopback,
  CNXN/AUTH/OPEN/WRTE), used for shell commands and for reading the digitizer.
- `AdbTapTracker` — reads `getevent -lt /dev/input/event4` so the cursor can follow a real finger
  or stylus, and `TapListenerService` — the accessibility service that clicks, types, swipes and
  presses keys, and that hosts the trusted overlay window.

## Build without Gradle

`build.sh` uses only the platform build tools (`aapt`, `javac`, `d8`, `zipalign`, `apksigner`) and
an `android.jar` at `.build/android-34-ext12/android.jar` (or `$ANDROID_JAR`). On Termux:
`pkg install openjdk-17 aapt apksigner zipalign d8`.

The signing key is `debug.keystore`, generated on first build. Do not ship it; use your own key
for releases.

## Tests

`client/test_agentphone.py` covers the client's command building against a fake `adb`, so it needs
no device:

```sh
python3 -m unittest discover -s client -v
```

`scripts/emulator-smoke.sh` installs a fresh build on the connected device or emulator, grants
overlay and accessibility, and runs `scripts/emulator_smoke.py`. That test drives the app through
the broadcast API and checks pixels: the cursor window is trusted, `MOVE` puts an opaque dot on the
exact point, `TRAIL` draws and clears, `OPACITY` changes the dot, `CLICK`/`BACK` open and close the
drawer, and `TEXT` lands in the test field. It sets the opacity to 100 before the cursor checks,
because the app remembers the last opacity and a phone left at 0% draws an invisible cursor.
Screenshots are written to `artifacts/`.

`tester/` builds a second APK, `agentphone-tester`, which is the test itself running on the phone: it
has its own accessibility service (events, gestures and `takeScreenshot`) and drives the app through
the same broadcast API, so a whole run costs two adb calls — one broadcast to start it, one logcat
read for the verdict — instead of one per step, and the pixel checks come from screenshots the
platform composites on the GPU rather than from `adb exec-out screencap`. The blank surface the
pixel checks use lives in that app, so nothing test-only ships in the app being measured.
`scripts/tester.sh` builds both APKs, installs them, enables both accessibility services (the
setting replaces the list, so both must be named), runs the tester and prints the verdict; a run
takes about 8 seconds on a phone.

CI (`.github/workflows/test.yml`) runs the unit tests on every push to `main` and the smoke test on
an API 34 x86_64 emulator. The app's own adb connection is covered there when the guest's
plaintext 5555 is listening: the smoke test clears the app's data so it has to generate a new key,
answers the "Allow USB debugging?" dialog that follows (ticking *Always allow*), and then restarts
the service to check the same key is trusted silently. On an image where `ro.adb.secure=0` there is
no key check to make, so it skips both and goes straight to reading the Display page. What the emulator
cannot cover is following a real finger or stylus, which needs this device's digitizer node.

## Limitations

- Touch injection needs the accessibility service; adb `input` never reaches the digitizer, and a
  non-accessibility overlay is capped at 80% opacity by Android 12+.
- The digitizer path is device specific (`/dev/input/event4`); change `TOUCH_DEVICE` in
  `AdbTapTracker` for other hardware.
- The in-app adb connection (Display and Debug pages) needs adbd reachable on `127.0.0.1`:
  wireless debugging left on, or plaintext 5555 with this app's key authorised once. Without
  one of those the two pages stay empty; the cursor and the input broadcasts are unaffected.

## License

MIT — see [LICENSE](LICENSE).
