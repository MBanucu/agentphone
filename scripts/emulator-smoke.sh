#!/usr/bin/env bash
# Installs a fresh build on the connected device/emulator, grants what the app
# needs, and runs scripts/emulator_smoke.py. Used by the CI emulator job.
set -euo pipefail
cd "$(dirname "$0")/.."

PKG=dev.agentphone
SERVICE="$PKG/$PKG.TapListenerService"
APK=build/agentphone.apk
[ -f "$APK" ] || { echo "no APK at $APK - run ./build.sh first" >&2; exit 1; }

adb wait-for-device
adb uninstall "$PKG" >/dev/null 2>&1 || true
adb install --no-incremental -r "$APK"

# A freshly installed package is not always picked up by the accessibility
# manager until the device restarts, which would leave the service unbound.
adb reboot || true
sleep 15                      # let it actually go down before waiting for it
adb wait-for-device
for _ in $(seq 120); do
    if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
        break
    fi
    sleep 2
done
sleep 10                      # give the accessibility manager time to scan packages

adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow
adb shell pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true

# The service must be enabled before the app starts, and the app must not be
# force-stopped afterwards or the binding is dropped.
adb shell am force-stop "$PKG"

enable_accessibility() {
    adb shell settings put secure accessibility_enabled 0
    adb shell settings put secure enabled_accessibility_services "$SERVICE"
    adb shell settings put secure accessibility_enabled 1
}

value() {
    adb shell settings get secure "$1" | tr -d '\r'
}

enable_accessibility
sleep 2
if [ "$(value enabled_accessibility_services)" != "$SERVICE" ]; then
    echo "accessibility setting did not stick, retrying for user 0"
    adb shell settings put --user 0 secure enabled_accessibility_services "$SERVICE"
    adb shell settings put --user 0 secure accessibility_enabled 1
    sleep 2
fi

echo "accessibility_enabled=$(value accessibility_enabled)"
adb shell logcat -d -s AccessibilityManagerService:* -t 40 | tail -25
echo "enabled_accessibility_services=$(value enabled_accessibility_services)"

python3 scripts/emulator_smoke.py
