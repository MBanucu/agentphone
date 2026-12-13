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

# Enable the service before the app starts, and never force-stop it afterwards:
# that would drop the binding the system just made.
adb shell am force-stop "$PKG"
adb shell settings put secure accessibility_enabled 0
adb shell settings put secure enabled_accessibility_services "$SERVICE"
adb shell settings put secure accessibility_enabled 1
sleep 2

if [ "$(value enabled_accessibility_services)" != "$SERVICE" ]; then
    echo "accessibility setting did not stick, retrying for user 0"
    adb shell settings put --user 0 secure enabled_accessibility_services "$SERVICE"
    adb shell settings put --user 0 secure accessibility_enabled 1
    sleep 2
fi

echo "accessibility_enabled=$(value accessibility_enabled)"
echo "enabled_accessibility_services=$(value enabled_accessibility_services)"

python3 scripts/emulator_smoke.py
