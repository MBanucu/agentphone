#!/usr/bin/env bash
# Installs Agent Phone and sets up the permissions it needs, over adb.
set -euo pipefail
cd "$(dirname "$0")"

PKG=dev.agentphone
APK="${1:-build/agentphone.apk}"

[ -f "$APK" ] || { echo "no APK at $APK - run ./build.sh first" >&2; exit 1; }

adb install -r "$APK"
# Draw the cursor on top of other apps.
adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow
# Optional: lets the Keyboard page switch the system IME from inside the app.
adb shell pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS 2>/dev/null || true
# The accessibility service is what lets the cursor tap, type, swipe and press keys.
adb shell settings put secure enabled_accessibility_services "$PKG/$PKG.TapListenerService"
adb shell settings put secure accessibility_enabled 1
adb shell am start -n "$PKG/.MainActivity"

echo
echo "Agent Phone installed."
echo "If the cursor is not fully opaque, or taps/typing do nothing, re-run this script:"
echo "every APK update can leave the accessibility service unbound."
