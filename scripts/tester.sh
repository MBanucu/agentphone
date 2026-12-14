#!/usr/bin/env bash
# Runs the on-device tester: builds and installs it, enables its accessibility
# service next to the app's, starts one run, and prints the verdict.
#
#   scripts/tester.sh            build both APKs, install, run, report
#   scripts/tester.sh --run      skip the build and install, just run
#
# The run itself is two adb calls (one broadcast, one logcat read); every check
# happens on the phone.
set -euo pipefail
cd "$(dirname "$0")/.."

APP=dev.agentphone
TESTER=dev.agentphone.tester
SERIAL_ARGS=()
[ -n "${ANDROID_SERIAL:-}" ] && SERIAL_ARGS=(-s "$ANDROID_SERIAL")
adb_() { adb "${SERIAL_ARGS[@]}" "$@"; }

# The first app that hides the system bars on a fresh device gets the system's
# "Viewing full screen" confirmation. It covers the top of the tester's blank
# surface and takes the active window, so the trail and opacity checks see a
# teal panel instead of the surface. A phone that has seen it once has this set.
adb_ shell settings put secure immersive_mode_confirmations confirmed >/dev/null 2>&1 || true

if [ "${1:-}" != "--run" ]; then
    ./build.sh app >/dev/null
    ./build.sh tester >/dev/null
    adb_ install -r build/agentphone.apk >/dev/null
    adb_ install -r build/agentphone-tester.apk >/dev/null
    adb_ shell appops set "$APP" SYSTEM_ALERT_WINDOW allow
    adb_ shell appops set "$TESTER" SYSTEM_ALERT_WINDOW allow
    # Both, or the app's cursor loses its overlay: the setting replaces the list.
    adb_ shell settings put secure enabled_accessibility_services \
        "$APP/$APP.TapListenerService:$TESTER/$TESTER.TesterService"
    adb_ shell settings put secure accessibility_enabled 1
fi

# Explicit component: some ROMs drop implicit broadcasts to background apps,
# and -f 0x20 (include stopped packages) covers a freshly installed tester.
# A shade or dialog covering the screen would leave the tester with no app window.
adb_ shell cmd statusbar collapse >/dev/null 2>&1 || true
adb_ logcat -c
adb_ shell am broadcast -f 0x20 -n "$TESTER/.TesterReceiver" -a "$TESTER.RUN" >/dev/null
start=$(date +%s)
while true; do
    verdict=$(adb_ logcat -d -s Tester:I | grep -E "SELF-TEST (OK|FAILED)" | tail -1 || true)
    [ -n "$verdict" ] && break
    if [ $(( $(date +%s) - start )) -gt 120 ]; then
        echo "no verdict after 120s; log:" >&2
        adb_ logcat -d -s Tester:I >&2
        exit 1
    fi
    sleep 1
done

elapsed=$(( $(date +%s) - start ))
adb_ logcat -d -s Tester:I | sed 's/^.*Tester: //' | tail -40
echo
echo "took ${elapsed}s of adb polling; the run itself happened on the phone."
case "$verdict" in
    *"SELF-TEST OK"*) exit 0 ;;
    *) exit 1 ;;
esac
