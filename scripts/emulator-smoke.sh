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

# Writing the settings is not enough on a fresh emulator: the accessibility
# manager sometimes misses the newly installed package, so check that it really
# enabled the service and retry (with a reboot) when it did not.
enabled() {
    adb shell dumpsys accessibility | grep "Enabled services" | grep -q "$SERVICE"
}

for attempt in 1 2 3; do
    adb shell settings put secure accessibility_enabled 0
    adb shell settings put secure enabled_accessibility_services "$SERVICE"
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

python3 scripts/emulator_smoke.py
