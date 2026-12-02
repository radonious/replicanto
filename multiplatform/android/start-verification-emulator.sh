#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")/../.."
sdk="$ANDROID_HOME/cmdline-tools/latest/bin"
image='system-images;android-36;default;arm64-v8a'
"$sdk/sdkmanager" "$image"
printf 'no\n' | "$sdk/avdmanager" create avd --name ReplicantoVerification --package "$image"
log="${RUNNER_TEMP:-/tmp}/replicanto-verification-emulator.log"
ANDROID_I_WANT_MY_TCG=yes "$ANDROID_HOME/emulator/emulator" -avd ReplicantoVerification \
    -no-window -no-audio -no-snapshot -accel off -gpu swiftshader -cores 2 -memory 2048 > "$log" 2>&1 &
emulator_pid=$!
sh ./gradlew --no-daemon -p multiplatform/android assembleDebug
adb="$ANDROID_HOME/platform-tools/adb"
for ((attempt=0; attempt<120; attempt++)); do
    if ! kill -0 "$emulator_pid" 2>/dev/null; then
        cat "$log"
        exit 1
    fi
    if [[ $("$adb" -e shell getprop sys.boot_completed 2>/dev/null || true) == 1 ]]; then
        "$adb" -e shell input keyevent 82
        "$adb" -e install multiplatform/android/build/outputs/apk/debug/replicanto-android-note-debug.apk
        exit 0
    fi
    sleep 3
done
cat "$log"
exit 1
