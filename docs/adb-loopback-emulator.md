# adb over TCP on 127.0.0.1:5555 inside an emulator guest
Research note for Agent Phone (`dev.agentphone`), 2026-12-13. No app code changed by
this note; the fourth bottom-line bullet was rewritten on 2026-12-14, after the app
gained the plaintext path the original text said was missing.

## Bottom line
- **Yes.** adbd in an Android emulator guest can listen on TCP 5555, and a process
  inside the guest can connect to `127.0.0.1:5555`.
- On **Android 12+/API 31+**, including the CI API 34 `google_apis` image, adbd
  most likely **already listens on guest TCP 5555 with no setup**: the emulator
  has no USB adbd endpoint, so adbd's fallback listeners are `tcp:5555` and
  `vsock:5555`. [High from AOSP source; not measured on this repo's CI image]
- **Port 5555 is legacy `tcpip` mode and is plaintext**, even on Android 11+.
  TLS applies only to the separate wireless-debugging TLSServer on a random
  ephemeral port. [Documented]
- **Agent Phone uses 5555 when nothing speaks TLS.** `AdbTapTracker.resolvePort()`
  takes the cached wireless-debugging port while it still greets with `A_STLS`,
  else plaintext 5555 when `AdbClient.isAdbPort()` gets `A_CNXN` or `A_AUTH` back
  from it, else it scans 32768-60999 for a TLS port (`AdbTapTracker.java`). The
  plaintext attempt runs once per process and only from a page that needs the
  shell (`AdbShell.run` → `authorizePlaintextPort`), so the first Display or
  Debug read is what raises the on-device "Allow USB debugging?" dialog; the
  answer is remembered as `adb_5555_ok`. Measured on a retail XPLORE_2 whose
  adbd listens on 5555: logcat shows `plaintext port 5555 authorised` and
  `using plaintext adbd on 5555`, and the Display page read
  `Resolution: 1440x3200 Density: 640` over it.

## Is 5555 already listening?
AOSP `daemon/main.cpp` (Android 14 and main): if `service.adb.listen_addrs` is
empty and neither `service.adb.tcp.port` nor `persist.adb.tcp.port` is set, and
there is no USB adbd interface, adbd calls `setup_adb({"tcp:5555",
"vsock:5555"})`. Since commit `24db172c` ("Retire the qemu pipe from adbd",
Mar 2021), `local_init("tcp:...")` always creates a real TCP listener; before
that, an emulator (`ro.kernel.qemu=1`) substituted a qemu pipe, which is why old
reports show `adbd listening on tcp:5555` while `nc localhost 5555` inside the
guest says connection refused.

Check the actual AVD:
```sh
adb shell 'cat /proc/net/tcp /proc/net/tcp6 | grep -i ":15B3 "'
# 15B3 = 5555.  st 0A = LISTEN; local address 00000000 or 0100007F both work
adb shell netstat -ltn 2>/dev/null | grep 5555
adb shell getprop ro.build.version.sdk   # expect 34
adb shell getprop ro.adb.secure          # expect 0 on google_apis
```
Do **not** test guest reachability with host `adb connect 127.0.0.1:5555`: the
host 5555 belongs to the emulator's own ADB proxy and is a different socket.

## Forcing 5555 (if the probe shows nothing)
```sh
adb tcpip 5555            # standard, no root: adbd sets service.adb.tcp.port
                          # and restarts itself; host transport reconnects
```
or, manually on a rootable image:
```sh
adb root                  # google_apis/AOSP only; playstore refuses
adb shell setprop service.adb.tcp.port 5555
adb shell setprop ctl.restart adbd
```
`service.adb.listen_addrs=tcp:5555` also works and takes precedence; avoid
`tcp:127.0.0.1:5555` on older builds (an errno bug broke host:port specs until
AOSP commit `f57e56c`, Dec 2024). `tcp:5555` binds all interfaces, loopback
included, so it satisfies the app's `127.0.0.1` target.

`service.adb.tcp.port` is not persistent across reboot, but on an emulator the
no-USB default re-creates 5555 anyway. `persist.adb.tcp.port=5555` survives
reboots and needs root. `adb reboot` is used by `scripts/emulator-smoke.sh`, so
do not rely on a one-shot property unless it is the default.

## Authorization
- `google_apis` is `userdebug`: `ro.adb.secure` defaults to 0, so adbd skips
  adb-key authentication (this was measured on an API 35 emulator: any client
  reaching adbd gets a shell). No `adb_keys` work is needed for the app's 5555
  connection. [Documented build-variant default + third-party measurement]
- If `getprop ro.adb.secure` is 1 (typically `google_apis_playstore`, a `user`
  build), the app's public key must be in `/data/misc/adb/adb_keys`. The app
  stores it in `/data/data/dev.agentphone/shared_prefs/cursor.xml` as
  `adb_key_pub` (it is not debuggable, so `run-as` will not work):
  ```sh
  adb root
  adb shell 'cat /data/data/dev.agentphone/shared_prefs/cursor.xml'
  adb shell "printf '%s agentphone\n' '<BASE64>' >> /data/misc/adb/adb_keys"
  adb shell 'chown system:shell /data/misc/adb/adb_keys; chmod 640 \
      /data/misc/adb/adb_keys; restorecon /data/misc/adb/adb_keys'
  adb shell setprop ctl.restart adbd
  ```
  Without root, the only alternative is accepting the on-device "Allow USB
  debugging?" dialog, which a headless `-no-window` CI run cannot do reliably.
- On a retail phone (`ro.adb.secure=1`) the plaintext path needs exactly that
  dialog once: *Always allow* writes this app's key to `adb_keys`, and the app
  records `adb_5555_ok` so later reads reconnect without asking.

## TLS: does Android 11+ apply to 5555?
No. AOSP `docs/dev/adb_wifi.md` states the legacy `tcpip` socket "greets all
communication attempts with an A_AUTH packet", while the wireless-debugging
socket starts with `A_STLS` and is TLS-encrypted. The TLSServer is controlled by
`persist.adb.tls_server.enable` and chooses its own random port
(`service.adb.tls.port` is an output); there is no documented way to pin TLS to
5555. So 5555 is always plaintext adb, and `AdbClient.isTlsPort()` must return
false for it. [Documented]

## Image differences
| Image | Build | `adb root` | `ro.adb.secure` | Guest 5555 |
|---|---|---|---|---|
| `google_apis` | userdebug | yes | usually 0 | default listener on API 31+ |
| AOSP/default | eng/userdebug | yes | usually 0 | same |
| `google_apis_playstore` | user | no | 1 | can be requested with `adb tcpip 5555`, but the key needs authorization |
| API 30 and older | any | varies | varies | `tcp:5555` is a qemu pipe, not a real guest socket |

For CI, `google_apis` is the right image: root works and no key prompt appears.
A playstore image makes 5555 possible but not unattended-friendly.

## Related work
`MBanucu/wireless-adb-keeper` pins adbd to 5555 from inside the guest by sending
the `tcpip:5555` service request over an already-authenticated TLS connection
(no root). Its API 35 emulator test notes the guest's adbd already owns 5555,
and falls back to `adb reverse tcp:5555 tcp:15555` only to expose *some*
listener; that reverse path is a dummy forward, not adb. Agent Phone's port
selection already accepts a 5555 that is up; the `tcpip:5555` request is still
the way to *create* one from inside the guest without root, by connecting to
the paired TLS port first and reconnecting plaintext afterwards.

## Confidence
- **Documented/high:** property precedence and default listeners; plaintext
  legacy 5555 vs TLS wireless port; `tcpip:` service command; image build
  variants and `adb root`; the app's port order (cached TLS port, plaintext
  5555, then a 32768-60999 TLS scan).
- **Measured 2026-12-14:** the plaintext 5555 path on a retail XPLORE_2 — one
  authorisation, then `Resolution`/`Density` read over it.
- **Medium-high:** API 34 `google_apis` has a real guest `0.0.0.0:5555`
  listener by default. Source says yes; only API 35 was independently measured.
- **Unverified here:** the exact CI AVD (API 34, `google_apis`, x86_64) was not
  booted; whether `ro.adb.secure` is 0 on that revision; whether adbd's restart
  blips the `android-emulator-runner` transport. Run the probe commands above.
