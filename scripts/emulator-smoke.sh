#!/usr/bin/env bash
# Installs a fresh build on the connected device/emulator, grants what the app
# needs, and runs scripts/emulator_smoke.py. Used by the CI emulator job.
set -euo pipefail
cd "$(dirname "$0")/.."

PKG=dev.agentphone
SERVICE="$PKG/$PKG.TapListenerService"
APK=build/agentphone.apk
[ -f "$APK" ] || { echo "no APK at $APK - run ./build.sh first" >&2; exit 1; }

value() {
    adb shell settings get secure "$1" | tr -d '\r'
}

# An emulator picks a fresh install up only after a restart, but rebooting the
# phone this script might be running on is not acceptable, so only reboot when
# the target is an emulator (or on request).
maybe_reboot() {
    if [ "${REBOOT_AFTER_INSTALL:-0}" = "1" ] || [[ "${ANDROID_SERIAL:-}" == emulator-* ]]; then
        adb reboot || true
        sleep 15
        adb wait-for-device
        for _ in $(seq 120); do
            if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
                break
            fi
            sleep 2
        done
        sleep 10
    else
        echo "not rebooting: set REBOOT_AFTER_INSTALL=1 to allow it"
    fi
}

adb wait-for-device
adb uninstall "$PKG" >/dev/null 2>&1 || true
adb install --no-incremental -r "$APK"
maybe_reboot

adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow
adb shell pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true

# The pixel checks run on the tester app's blank surface, so it has to be here.
TESTER_PKG=dev.agentphone.tester
TESTER_APK=build/agentphone-tester.apk
[ -f "$TESTER_APK" ] || { echo "no APK at $TESTER_APK - run ./build.sh tester first" >&2; exit 1; }
TESTER_SERVICE="$TESTER_PKG/$TESTER_PKG.TesterService"
adb uninstall "$TESTER_PKG" >/dev/null 2>&1 || true
adb install --no-incremental -r "$TESTER_APK"
# Lets the tester bring its blank surface up without adb, as it does on a phone.
adb shell appops set "$TESTER_PKG" SYSTEM_ALERT_WINDOW allow
# Both services, or the app's cursor loses its overlay: the setting is a list.
# A bound service also keeps the tester's process alive, which is what lets its
# blank surface stay on screen between the pixel checks.
SERVICES="$SERVICE:$TESTER_SERVICE"

# Writing the settings is not enough on a fresh emulator: the accessibility
# manager sometimes misses the newly installed package, so check that it really
# enabled the service and retry (with a reboot) when it did not.
enabled() {
    local dump
    dump="$(adb shell dumpsys accessibility | grep "Enabled services")"
    [[ "$dump" == *"$SERVICE"* && "$dump" == *"$TESTER_SERVICE"* ]]
}

for attempt in 1 2 3; do
    adb shell settings put secure accessibility_enabled 0
    adb shell settings put secure enabled_accessibility_services "$SERVICES"
    adb shell settings put secure accessibility_enabled 1
    for _ in $(seq 15); do
        if enabled; then
            echo "accessibility enabled (attempt $attempt)"
            break 2
        fi
        sleep 1
    done
    echo "accessibility not enabled after attempt $attempt"
    maybe_reboot
done

enabled || { echo "accessibility service could not be enabled" >&2; exit 1; }

# Put adbd on the guest's own plaintext port so the app's in-app adb client has
# something to talk to. It still has to be authorised; emulator_smoke.py
# answers that dialog once and checks a later restart is not asked again.
listens_on_5555() {
    adb shell cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | grep ":15B3" | grep -q " 0A "
}

if ! listens_on_5555; then
    echo "restarting adbd on guest port 5555"
    adb tcpip 5555 || true
    for _ in $(seq 30); do
        adb wait-for-device
        listens_on_5555 && break
        sleep 1
    done
fi
if listens_on_5555; then
    echo "adbd listens on the guest's 5555"
else
    echo "warning: adbd is not on the guest's 5555, the app's adb checks will be skipped"
fi

echo "accessibility_enabled=$(value accessibility_enabled)"
echo "enabled_accessibility_services=$(value enabled_accessibility_services)"

SS_PKG=io.github.mbanucu.screenstream.app
SS_AUTH=content://io.github.mbanucu.screenstream.control
SS_URL=${SCREENSTREAM_URL:-https://github.com/MBanucu/screenstream/releases/download/v0.6.3/screenstream-0.6.3.apk}

# Debug output: screenstream records the emulator's screen to an MP4 while the
# smoke runs, so a failed pixel check can be watched instead of guessed at.
# Best effort - a broken recorder must not fail the smoke test itself.
ss() {
    adb shell content call --uri "$SS_AUTH" --method "$@"
}

screenstream_start() {
    [ "${USE_SCREENSTREAM:-1}" = "1" ] || return 0
    local apk
    apk="$(mktemp -d)/screenstream.apk"
    if ! curl -fsSL --retry 2 -o "$apk" "$SS_URL"; then
        echo "screenstream: could not download $SS_URL"
        return 0
    fi
    if ! adb install -r "$apk" >/dev/null 2>&1; then
        echo "screenstream: install failed"
        return 0
    fi
    # Headless consent: this app-op lets the platform answer for the dialog.
    adb shell appops set --uid "$SS_PKG" PROJECT_MEDIA allow >/dev/null 2>&1 || true
    adb shell am start -W -n "$SS_PKG/io.github.mbanucu.screenstream.ScreenStreamActivity" \
        --ei scale 2 --ei port 0 --ei encoded_port 0 >/dev/null 2>&1 || true
    ss start --extra port:i:0 --extra encoded_port:i:0 | sed 's/^/screenstream: /' || true
    # `record` restarts a capture that has not produced a frame yet, and that
    # second start is what used to fail to open its MP4.
    for _ in $(seq 20); do
        ss status | grep -Eq 'frames_looked=([2-9]|[0-9]{2,})' && break
        sleep 1
    done
    ss record | sed 's/^/screenstream: /' || true
    sleep 2
    if ss status | grep -q 'recording=-'; then
        echo "screenstream: recording did not start, asking once more"
        ss record | sed 's/^/screenstream: /' || true
        sleep 2
    fi
    adb shell input keyevent KEYCODE_HOME >/dev/null 2>&1 || true
}

screenstream_stop() {
    [ "${USE_SCREENSTREAM:-1}" = "1" ] || return 0
    ss recording 2>/dev/null | sed 's/^/screenstream: /' || true
    mkdir -p artifacts/screenstream
    adb pull "/sdcard/Android/data/$SS_PKG/files/recordings/." artifacts/screenstream/ >/dev/null 2>&1 || true
    ss stop >/dev/null 2>&1 || true
    adb shell appops set --uid "$SS_PKG" PROJECT_MEDIA default >/dev/null 2>&1 || true
    ls -l artifacts/screenstream 2>/dev/null || true
}

trap screenstream_stop EXIT
screenstream_start

# The tester app is the tester: it drives the app from inside the phone and
# reports one verdict, so no check depends on which window happens to be on
# screen. SMOKE=adb runs the older harness that drives the app from the host.
if [ "${SMOKE:-tester}" = "adb" ]; then
    python3 scripts/emulator_smoke.py
else
    bash scripts/tester.sh --run
fi
