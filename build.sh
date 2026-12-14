#!/usr/bin/env bash
# Builds the signed Agent Phone APK with the plain Android command line tools
# (aapt, javac, d8, zipalign, apksigner). No Gradle, no SDK manager.
set -euo pipefail
cd "$(dirname "$0")"

# ./build.sh        builds the app
# ./build.sh tester builds the tester app that drives it from inside the phone
APP="${1:-app}"
case "$APP" in
    app) NAME=agentphone ;;
    tester) NAME=agentphone-tester ;;
    *) echo "usage: $0 [app|tester]" >&2; exit 2 ;;
esac

SDK_JAR="${ANDROID_JAR:-.build/android-34-ext12/android.jar}"
OUT=build
APK="$OUT/$NAME.apk"
KS=debug.keystore
KS_ALIAS=agentphone

for tool in aapt javac d8 zipalign apksigner keytool; do
    command -v "$tool" >/dev/null 2>&1 || {
        echo "missing $tool - install the Android build tools (or: pkg install openjdk-17)" >&2
        exit 1
    }
done
[ -f "$SDK_JAR" ] || {
    echo "missing $SDK_JAR - put an android.jar there or set ANDROID_JAR" >&2
    exit 1
}

# Only this app's intermediates: building the tester must not delete the app.
rm -rf "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/app-unsigned.apk" "$OUT/classes.dex"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

# Resources -> R.java, then compile, then dex.
aapt package -f -m \
    -J "$OUT/gen" \
    -M "$APP/AndroidManifest.xml" \
    -S "$APP/res" \
    -I "$SDK_JAR"
javac -source 8 -target 8 -nowarn \
    -classpath "$SDK_JAR" \
    -d "$OUT/classes" \
    $(find "$APP/src" "$OUT/gen" -name '*.java')
d8 --lib "$SDK_JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

# Package, align, sign.
aapt package -f -F "$OUT/app-unsigned.apk" \
    -M "$APP/AndroidManifest.xml" \
    -S "$APP/res" \
    -I "$SDK_JAR"
cp "$OUT/dex/classes.dex" "$OUT/classes.dex"
( cd "$OUT" && aapt add app-unsigned.apk classes.dex >/dev/null )
zipalign -f 4 "$OUT/app-unsigned.apk" "$APK"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -storepass android -keypass android \
        -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Agent Phone" >/dev/null 2>&1
fi
apksigner sign --ks "$KS" --ks-key-alias "$KS_ALIAS" \
    --ks-pass pass:android --key-pass pass:android "$APK"

echo "built $APK"
