#!/usr/bin/env bash
# Installs a fresh build on the connected device/emulator, grants what the app
# needs, and runs scripts/emulator_smoke.py. Used by the CI emulator job.
set -euo pipefail
cd "$(dirname "$0")/.."

PKG=dev.agentphone
APK=build/agentphone.apk
[ -f "$APK" ] || { echo "no APK at $APK - run ./build.sh first" >&2; exit 1; }

adb wait-for-device
adb uninstall "$PKG" >/dev/null 2>&1 || true
adb install -r "$APK"

adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow
adb shell pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true

# Stop the app first, then toggle accessibility: writing the list on an already
# running app often leaves the service unbound, and force-stopping afterwards
# would drop the binding it just made.
adb shell am force-stop "$PKG"
sleep 1
adb shell settings put secure accessibility_enabled 0
sleep 1
adb shell settings put secure enabled_accessibility_services "$PKG/$PKG.TapListenerService"
sleep 1
adb shell settings put secure accessibility_enabled 1
sleep 2

python3 scripts/emulator_smoke.py
