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

echo "accessibility_enabled=$(value accessibility_enabled)"
echo "enabled_accessibility_services=$(value enabled_accessibility_services)"

python3 scripts/emulator_smoke.py
